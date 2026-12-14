package com.spring.aichat.service.story;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.spring.aichat.domain.chat.ChatLogDocument;
import com.spring.aichat.domain.chat.ChatLogMongoRepository;
import com.spring.aichat.domain.chat.ChatRoom;
import com.spring.aichat.domain.chat.ChatRoomRepository;
import com.spring.aichat.domain.chat.StoryV2State;
import com.spring.aichat.domain.chat.StoryV2StateRepository;
import com.spring.aichat.domain.enums.BgmMode;
import com.spring.aichat.domain.enums.DayPart;
import com.spring.aichat.domain.enums.EmotionTag;
import com.spring.aichat.domain.enums.RelationStatus;
import com.spring.aichat.domain.heroine.ChatRoomHeroine;
import com.spring.aichat.domain.heroine.ChatRoomHeroineRepository;
import com.spring.aichat.domain.user.EnergySplit;
import com.spring.aichat.domain.user.User;
import com.spring.aichat.domain.user.UserRepository;
import com.spring.aichat.dto.chat.AiJsonOutput;
import com.spring.aichat.dto.chat.AiJsonOutputV2;
import com.spring.aichat.dto.chat.SendChatResponse.SceneResponse;
import com.spring.aichat.dto.openai.OpenAiMessage;
import com.spring.aichat.dto.story.StoryV2Requests.SendStoryV2MessageRequest;
import com.spring.aichat.dto.story.StoryV2SendResponse;
import com.spring.aichat.exception.BusinessException;
import com.spring.aichat.exception.InsufficientEnergyException;
import com.spring.aichat.exception.NotFoundException;
import com.spring.aichat.external.OpenRouterStreamClient.StreamResult;
import com.spring.aichat.dto.chat.SendChatResponse.LocationTransition;
import com.spring.aichat.security.PromptInjectionGuard;
import com.spring.aichat.service.ContentModerationService;
import com.spring.aichat.service.util.LlmOutputParser;
import com.spring.aichat.service.MemoryService;
import com.spring.aichat.service.cache.RedisCacheService;
import com.spring.aichat.service.illustration.BackgroundGenerationService;
import com.spring.aichat.service.payment.BoostModeResolver;
import com.spring.aichat.service.payment.SecretModeService;
import com.spring.aichat.service.prompt.StoryDirectorPromptAssemblerV2;
import com.spring.aichat.service.prompt.StoryDirectorPromptAssemblerV2.SystemPromptPayload;
import com.spring.aichat.service.stream.ChatLogPersister;
import com.spring.aichat.service.util.DialogueSanitizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * [V2 Story] 메인 스트리밍 파이프라인 — 멀티 씬 (4~5) 지원
 *
 * <p>V1 {@link com.spring.aichat.service.ChatStreamService}와 *별개* 운영.
 * V1은 SANDBOX 모드 전용 (이번 V2 작업 후 STORY 분기 제거).
 * 본 서비스는 STORY V2 전용 — 디렉터 시점 + 멀티 히로인 + 위치 기반 라우팅 + 4~5 씬 응답.
 *
 * <p>[V1 패턴 충실 재현 + V2 차이점]
 * - SSE 흐름: V1과 동일 (first_scene → final_result). 단 first_scene만 즉시 발사,
 *   나머지 3~4 씬은 final_result에 일괄 담아 전송. 프론트는 V1처럼 순차 표시.
 * - JSON 스키마: V2는 {@code scenes} 4~5 원소 배열.
 * - 트랜잭션 분리: V1과 동일 TX-1 → LLM (no-TX) → TX-2 패턴.
 * - 보안 레이어: 동일 인프라 재활용.
 * - 차이: 캐릭터별 스탯 갱신, 위치 기반 라우팅, LLM 자율 발동 게이트,
 *        오프스크린 알림, 액션 메시지 인젝션, **멀티 씬 화자별 갱신**.
 *
 * <p>[멀티 씬 화자별 갱신 정책 — 사용자 합의]
 * <pre>
 *   last_emotion / last_illustration_hint:
 *     씬별 화자에게 각각 적용 (한 응답에서 여러 화자 갱신 가능).
 *   character_thought (속마음):
 *     마지막 씬의 inner_thought만 그 화자에게 (가장 최근 1개).
 *   markSpoken():
 *     그 응답에서 대사한 모든 화자에게 적용.
 *   응답 DTO currentSpeaker:
 *     마지막 씬의 speaker (UI "지금 누구 차례" 표시 기준).
 * </pre>
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ChatStreamServiceV2 {

    // ── V1과 공유하는 인프라 ──
    private final ChatRoomRepository chatRoomRepository;
    private final UserRepository userRepository;
    private final ChatLogMongoRepository chatLogRepository;
    private final ChatLogPersister chatLogPersister;
    private final com.spring.aichat.service.tts.TtsService ttsService;
    private final TransactionTemplate txTemplate;
    private final ContentModerationService contentModerationService;
    private final PromptInjectionGuard injectionGuard;
    private final com.spring.aichat.service.moderation.ModerationEventService moderationEventService;
    private final SecretModeService secretModeService;
    private final BoostModeResolver boostModeResolver;
    private final MemoryService memoryService;
    private final RedisCacheService cacheService;
    private final BackgroundGenerationService backgroundGenerationService;
    private final ObjectMapper objectMapper;

    // ── V2 신규 의존성 ──
    private final ChatRoomHeroineRepository heroineRepository;
    private final StoryDirectorPromptAssemblerV2 promptAssembler;
    private final com.spring.aichat.service.prompt.fragment.PromptShadowComparator promptShadow;
    /** [프롬프트 실험실 1a] 모드별 라이브 스냅샷 + 오버라이드 적용기 — 라이브 버전이 없으면 코드 경로 그대로. */
    private final com.spring.aichat.service.promptlab.PromptLabRuntime promptLabRuntime;
    private final com.spring.aichat.service.promptlab.PromptLabAssembler promptLabAssembler;
    private final com.spring.aichat.service.promptlab.ChatModelChain modelChain;
    private final StoryV2StateRepository storyV2StateRepository;
    private final WorldRoutingService routingService;
    private final HeroineMemoryService heroineMemoryService;
    private final OffscreenNotificationService notificationService;
    private final EndingEligibilityService endingService;
    private final RelationPromotionService promotionService;
    // [2026-07-30 P2 정적-우선 배선] location_change → 시드 장소 배경 브리지
    private final com.spring.aichat.domain.world.WorldLocationRepository worldLocationRepository;
    // [2026-07-31 에픽 A] UGC 월드 STORY — 접근 재검증(월드 재잠금) + 정적 배경(대표 배경 직서빙)
    private final com.spring.aichat.domain.ugc.UgcWorldRepository ugcWorldRepository;
    private final com.spring.aichat.domain.ugc.UgcWorldLocationRepository ugcWorldLocationRepository;
    // [docs/73 스토리 시뮬레이터] 가정 방 턴 훅 — 본편 방(sim_parent_room_id IS NULL)에서는 호출되지 않는다.
    private final com.spring.aichat.service.story.sim.SimulationTurnSupport simTurnSupport;

    /** [docs/73] 가정 방 오프닝 중복 실행 방지(같은 방 두 요청이 동시에 needsOpening=true를 볼 수 있다). */
    private static final Set<Long> SIM_OPENING_IN_FLIGHT = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final int RAG_SKIP_THRESHOLD = 6;

    /**
     * [V2 액션 주입면] 액션 파라미터(장소 키 등)의 길이 상한.
     *
     * <p>이 값들은 {@code buildUserLog}가 {@code [ACTION:...]} SYSTEM 로그로 <b>영속</b>하고,
     * 히스토리 조립이 {@code [ACTION:}으로 시작하는 hidden 로그를 <b>재주입</b>한다
     * ({@code buildMessageHistoryV2}의 hidden 예외 분기). 장소 키에 120자를 넘길 정상 사유가 없다.
     */
    private static final int ACTION_VALUE_MAX = 120;

    /** 서버가 아는 액션. 이 밖의 값은 저장·주입 경로에서 UNKNOWN으로 접는다. */
    private static final Set<String> KNOWN_ACTIONS = Set.of("MOVE", "TIME_ADVANCE", "NEXT_SCENE");

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  inner records
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    // [D-1.4] energyCost(int) → energy(EnergySplit): TX-1 차감의 free/paid 분할을 실어 보상이
    //   정확히 되돌린다. 총액만 들고 다니면 compensateEnergy가 유료분을 free로 흡수시켰다.
    private record JpaPreResult(ChatRoom room, Long userId, long logCount,
                                String username, EnergySplit energy) {}

    record RollbackContext(Long userId, String username, EnergySplit energy,
                           String savedUserLogId) {}

    /**
     * V2 LLM 응답 파싱 결과.
     * @param sceneResponses  4~5 씬 (V1 SceneResponse 재활용, outfit/location/time/bgmMode는 null)
     * @param routedSpeakerId 라우팅이 결정한 *시작 화자* (참고용. 실제 응답은 LLM이 씬마다 화자 다를 수 있음)
     */
    private record ParsedV2Result(
        AiJsonOutputV2 aiOutput,
        String cleanJson,
        String combinedContent,            // 모든 씬의 narration+dialogue 합산 (ChatLog 저장용)
        EmotionTag lastEmotion,            // 마지막 씬의 emotion (응답 DTO용)
        List<SceneResponse> sceneResponses,
        String scenesJson,
        Long routedSpeakerId
    ) {}

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  메인 엔트리포인트
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    @Async
    public void sendMessageStream(Long roomId, SendStoryV2MessageRequest request, SseEmitter emitter) {
        long totalStart = System.currentTimeMillis();
        log.info("⏱ [V2-STREAM] ====== START ====== roomId={}, actionType={}",
            roomId, request.actionType());

        String userMessage = request.message() != null ? request.message() : "";
        String actionType = request.actionType();

        // [D-2.a] 최외곽 catch가 보상 판정을 할 수 있도록 호이스팅한다.
        //   종전에는 이 catch에 보상이 없어, 차감(TX-1) 이후 TX-2 전에 예외가 나면 2~10E가
        //   무보상으로 소멸하고 유저 로그만 남았다(다음 턴 프롬프트에 '유저가 두 번 말하고
        //   캐릭터는 침묵'한 히스토리가 들어간다). V1 4경로와 같은 처방.
        //   ⚠ jpa는 TX-2 람다가 캡처하므로 호이스팅 금지 — rollbackCtx만 옮긴다.
        RollbackContext rollbackCtx = null;
        boolean committed = false;

        try {
            // ── 1. Content Moderation ──
            ChatRoom roomForCheck = chatRoomRepository.findWithMemberAndWorldById(roomId)
                .orElseThrow(() -> new NotFoundException("채팅방이 존재하지 않습니다."));
            if (!roomForCheck.isStoryMode()) {
                sendSseError(emitter, "INVALID_MODE", "V2 STORY 전용 엔드포인트입니다.");
                return;
            }
            // [에픽 A] UGC 접근 재검증 — 철회/재잠금된 캐릭터·월드의 기존 방 차단 (V1 blockIfUgcInaccessible의 V2판)
            if (blockIfUgcStoryInaccessible(roomForCheck, emitter)) return;
            // [docs/73 §B-7] 「만약에」 가정 방 — 차감 전에 거른다.
            //   ① 장소 이동·시간 넘기기 액션은 쓰지 않는다(NEXT_SCENE은 허용 — 흐름 진행은 가정 안에서도 필요).
            //   ② 끝났거나 턴 상한에 닿은 가정은 SIM_FINISHED. TX-1 안에서 한 번 더 확인한다(그 사이 끝날 수 있다).
            final boolean simRoom = roomForCheck.isSimulation();
            if (simRoom) {
                String at = actionType == null ? "" : actionType.toUpperCase();
                if ("MOVE".equals(at) || "TIME_ADVANCE".equals(at)) {
                    sendSseError(emitter, "SIM_ACTION_NOT_ALLOWED", "가정 안에서는 장소 이동이나 시간 넘기기를 쓸 수 없어요.");
                    return;
                }
                if (simTurnSupport.findBySimRoom(roomId).map(s -> !s.acceptsTurn()).orElse(true)) {
                    sendSseError(emitter, "SIM_FINISHED", "이 가정은 더 이어갈 수 없어요. 이야기를 정리해 주세요.");
                    return;
                }
            }
            // [에픽 A] UGC 월드 방(world==null)은 시크릿 불허 확정 — null 가드 겸 정책
            boolean isSecretCheck = roomForCheck.isSecretModeActive()
                && roomForCheck.getWorld() != null
                && roomForCheck.getWorld().isSecretAllowed()
                && secretModeService.canAccessSecretMode(roomForCheck.getUser());

            if (!userMessage.isBlank()) {
                ContentModerationService.ModerationVerdict verdict =
                    contentModerationService.moderate(userMessage, isSecretCheck);
                if (!verdict.passed()) {
                    moderationEventService.recordModeration(
                        roomForCheck.getUser().getId(), roomId, "CHAT_V2",
                        verdict.blockedAtStep(), verdict.category(), verdict.totalLatencyMs(), userMessage);
                    sendSseError(emitter, "CONTENT_BLOCKED", verdict.userMessage());
                    return;
                }
            }

            // ── 2. TX-1 ──
            JpaPreResult jpa = txTemplate.execute(status -> {
                ChatRoom room = chatRoomRepository.findWithMemberAndWorldById(roomId)
                    .orElseThrow(() -> new NotFoundException("채팅방이 존재하지 않습니다."));
                // [docs/73] 가정 방 — 차감과 같은 트랜잭션에서 재확인. 던지면 차감도 함께 롤백된다(과금은 본편 턴과 동일).
                if (room.isSimulation()) simTurnSupport.requireAcceptsTurn(roomId);
                int cost = boostModeResolver.resolveEnergyCost(room.getChatMode(), room.getUser());
                EnergySplit charge = room.getUser().consumeEnergy(cost);
                long logCount = chatLogRepository.countByRoomId(roomId);
                return new JpaPreResult(room, room.getUser().getId(), logCount,
                    room.getUser().getUsername(), charge);
            });
            // [D-2.a] 차감 직후 보상 컨텍스트 확보 (로그 id는 아래에서 갱신).
            rollbackCtx = new RollbackContext(jpa.userId(), jpa.username(), jpa.energy(), null);
            cacheService.evictUserProfile(jpa.username());

            // ── 3. Prompt Injection Check ──
            // [V2 액션 주입면] 액션 파라미터도 검사한다. 종전에는 이 블록과 모더레이션(위)이 **둘 다**
            //   !userMessage.isBlank() 게이트라 message=""로 오는 액션 요청이 두 스캔을 통째로
            //   건너뛰었다 — 그 값은 [ACTION:...] SYSTEM 로그로 영속되고 system 롤로 재주입된다.
            //   저장값은 buildUserLog가 정규화하므로 주입 자체는 막히지만, **시도는 기록해야** 한다
            //   (V1의 E-5.1.b와 같은 감지+기록 정책 — 차단은 하지 않는다).
            String actionScanTarget = (request.actionPayload() != null
                ? String.valueOf(request.actionPayload().toLocationKey()) : "");
            if (userMessage.isBlank() && !actionScanTarget.isBlank() && !"null".equals(actionScanTarget)) {
                PromptInjectionGuard.InjectionCheckResult actInj =
                    injectionGuard.checkChatMessage(actionScanTarget, jpa.username());
                if (actInj.detected()) {
                    log.warn("⚠️ [V2-INJECTION] 액션 파라미터에서 감지 | severity={} | user={}",
                        actInj.severity(), jpa.username());
                    moderationEventService.recordInjection(
                        roomForCheck.getUser().getId(), jpa.username(), roomId, "ACTION_V2",
                        actInj.severity().name(), actInj.matchedPattern(), actionScanTarget);
                }
            }
            if (!userMessage.isBlank()) {
                PromptInjectionGuard.InjectionCheckResult injCheck =
                    injectionGuard.checkChatMessage(userMessage, jpa.username());
                if (injCheck.detected()) {
                    log.warn("⚠️ [V2-INJECTION] Detected: user={}", jpa.username());
                    moderationEventService.recordInjection(
                        roomForCheck.getUser().getId(), jpa.username(), roomId, "CHAT_V2",
                        injCheck.severity().name(), injCheck.matchedPattern(), userMessage);
                }
            }

            // ── 4. 액션 메시지 사전 처리 (MOVE 즉시 반영 + system 메시지 인젝션 결정) ──
            String systemActionInjection = buildSystemActionInjection(jpa.room(), actionType, request.actionPayload());
            // [docs/73 §B-7 · §H] 가정 방 — [SIMULATION] 블록을 히스토리 맨 끝 system 한 건으로. NEXT_SCENE의
            //   [USER_ACTION]이 있으면 한 문자열로 합친다. 조립기·동결 오라클은 건드리지 않는다(섀도 대조 무영향).
            if (simRoom) {
                systemActionInjection = com.spring.aichat.service.story.sim.SimulationTurnSupport.combine(
                    simTurnSupport.turnInjection(simTurnSupport.requireAcceptsTurn(roomId),
                        jpa.room().getEffectiveNickname(jpa.room().getUser())), systemActionInjection);
            }

            // ── 5. MongoDB USER 메시지 저장 ──
            String savedUserLogId;
            try {
                ChatLogDocument savedLog = chatLogRepository.save(
                    buildUserLog(jpa.room(), userMessage, actionType, request.actionPayload()));
                savedUserLogId = savedLog.getId();
            } catch (Exception e) {
                compensateEnergy(jpa.userId(), jpa.energy(), jpa.username());
                sendSseError(emitter, "INTERNAL_ERROR", "메시지 저장에 실패했습니다.");
                return;
            }

            // [D-2.a] 로그 id 확정 → 보상 컨텍스트 갱신.
            rollbackCtx = new RollbackContext(
                jpa.userId(), jpa.username(), jpa.energy(), savedUserLogId);

            // ── 6. V2 라우팅 — 시작 화자 결정 ──
            WorldRoutingService.RoutingResult routing = routingService.route(jpa.room(), userMessage);
            log.info("🎯 [V2-ROUTING] roomId={}, routedSpeakerId={}, ambient={}",
                roomId, routing.currentSpeakerId(), routing.isAmbient());

            // ── 7. LLM 호출 + 파싱 ──
            boolean effectiveSecretMode = resolveSecretMode(jpa.room());
            ParsedV2Result parsed = streamLlmAndParseV2(
                jpa.room(), routing.currentSpeakerId(), userMessage,
                systemActionInjection, jpa.logCount() + 1,
                effectiveSecretMode, false, emitter, rollbackCtx);
            if (parsed == null) return;

            // ── 8. TX-2 ──
            final java.util.List<com.spring.aichat.domain.chat.TurnStatDelta> statDeltas = new java.util.ArrayList<>(); // [docs/70 M-15]
            StoryV2SendResponse response;
            try {
                response = txTemplate.execute(status -> processV2Updates(
                    roomId, parsed, effectiveSecretMode, statDeltas, /* simUserTurn */ true));
            } catch (Exception e) {
                log.error("❌ [V2-TX-2] failed | roomId={}", roomId, e);
                compensateFullRollback(rollbackCtx);
                sendSseError(emitter, "TX_ERROR", "응답 처리 중 오류가 발생했습니다.");
                return;
            }
            // [D-2.a] ★ 여기부터 보상 면제 — TX-2 커밋 = 유저가 응답·스탯·로그를 이미 받았다.
            committed = true;

            // ── 9. MongoDB ASSISTANT 저장 ──
            String assistantLogId = persistAssistantLog(roomId, parsed, statDeltas);
            cacheService.evictRoomInfo(roomId);

            // ── 10. 오프스크린 알림 처리 ── [docs/73] 가정 방은 알림을 만들지 않는다(가정 속 문자가 본편처럼 뜨면 안 된다)
            if (!simRoom) processOffscreenNotifications(jpa.room(), parsed);

            // ── 11. 동적 배경 처리 (마지막 씬 기준) ── [docs/73] 본편 밖 무대(sim_ 키)는 건너뛴다 — 무대는 시작 때 정해졌다
            LocationTransition locationTransition = isSimStage(jpa.room())
                ? null : processDynamicBackground(jpa.room(), parsed);

            // ── 12. SSE final_result (모든 씬 포함) ──
            AiJsonOutputV2.SceneV2 lastSceneAi = parsed.aiOutput().lastScene();
            boolean hasInnerThought = lastSceneAi != null && lastSceneAi.hasInnerThought();
            sendFinalResult(emitter, response, hasInnerThought, assistantLogId, locationTransition, statDeltas);
            emitter.complete();

            log.info("⏱ [V2-STREAM] DONE: {}ms | sceneCount={}",
                System.currentTimeMillis() - totalStart, parsed.aiOutput().sceneCount());

            // ── 13. Post-processing (메모리 압축 async) ──
            triggerPostProcessing(roomId, jpa.userId(), jpa.logCount() + 1, parsed.aiOutput());

        } catch (Exception e) {
            // [D-2.a] TX-2 커밋 전 예외는 보상한다 — 종전엔 이 catch에 보상이 전혀 없어
            //   2~10E가 무보상 소멸하고 고아 USER 로그만 남았다. 커밋 이후는 면제(이중 지급 방지).
            if (!committed && rollbackCtx != null) {
                log.warn("↩️ [COMPENSATE] V2 TX-2 커밋 전 예외 — 차감·유저로그 되돌림 | roomId={}", roomId);
                compensateFullRollback(rollbackCtx);
            }
            // [F-8.b] 종전엔 여기서 무조건 UNEXPECTED_ERROR를 내보내 **에너지 부족까지 삼켰다** —
            //   FE의 402/INSUFFICIENT_ENERGY 분기가 사문이 되어 정식 트랙(V2 STORY)에서
            //   충전 모달이 뜨지 않았다. 구매 퍼널이 끊긴 것이다.
            //
            //   ★ catch를 셋으로 쪼개지 않은 이유: 위 D-2.a 보상 블록이 이 catch 안에 있어서,
            //   쪼갤 때 어느 한 갈래에 보상을 복사해 넣지 않으면 그대로 D-2.a 회귀가 된다.
            //   보상은 공통으로 두고 **분기는 응답 쪽에만** 넣는다.
            sendTypedStreamError(emitter, e, roomId, committed);
        }
    }

    /**
     * [F-8.b] 스트림 최외곽 예외를 타입별 SSE 에러로 변환한다.
     *
     * <p>메시지 pass-through는 <b>유저가 행동할 수 있는 코드에만</b> 허용한다 —
     * 그 외 BusinessException의 메시지에는 내부 규칙 문구가 담겨 있어(예: 접근 가드 사유)
     * 그대로 내보내면 내부 구조가 샌다. C-0.3에서 전역 핸들러에 적용한 원칙과 같다.
     */
    private void sendTypedStreamError(SseEmitter emitter, Exception e, Long roomId, boolean committed) {
        if (e instanceof InsufficientEnergyException iee) {
            log.info("⚡ [V2-STREAM] 에너지 부족 | roomId={} | {}", roomId, iee.getMessage());
            sendSseError(emitter, "INSUFFICIENT_ENERGY", iee.getMessage());
            return;
        }
        if (e instanceof BusinessException be) {
            String code = be.getErrorCode().name();
            boolean actionable = switch (be.getErrorCode()) {
                case INSUFFICIENT_ENERGY, PREMIUM_REQUIRED, CONTENT_BLOCKED, PERSONA_UNDERAGE,
                     SIM_FINISHED -> true;   // [docs/73] 가정 턴 상한·종료 — 프런트가 끝 정리로 넘긴다
                default -> false;
            };
            log.warn("⚠️ [V2-STREAM] business error | roomId={} | code={}", roomId, code, e);
            sendSseError(emitter, code,
                actionable ? be.getMessage() : "요청을 처리할 수 없습니다.");
            return;
        }
        log.error("❌ [V2-STREAM] Unexpected error | roomId={} | committed={}", roomId, committed, e);
        sendSseError(emitter, "UNEXPECTED_ERROR", "예기치 않은 오류가 발생했습니다.");
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [E-3 C-1] 오프닝 스트림 — 첫 진입 도입 자동 생성
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * 방 첫 진입 시 디렉터가 도입 장면을 자동 생성해 스트리밍한다. 일반 메시지 흐름과 분리된 전용 경로.
     *
     * <p>오프닝 고유 시맨틱:
     * <ul>
     *   <li><b>에너지 미소모</b> — 유저가 행동하기 전 자동 생성이므로 (cost 0)</li>
     *   <li><b>유저 메시지 영속/검열/인젝션 없음</b> — 유저 입력이 없음</li>
     *   <li><b>멱등</b> — 이미 로그가 있으면(오프닝/대화 존재) 재생성하지 않고 조용히 종료 (새로고침/중복 발사 방어)</li>
     *   <li>오프닝 트리거는 system 메시지로 주입, {@code openingMode=true}로 어셈블러의 도입 지시 활성</li>
     * </ul>
     * 생성·파싱·영속·스트리밍 코어는 일반 흐름과 동일 컴포넌트(streamLlmAndParseV2 / processV2Updates /
     * persistAssistantLog / sendFinalResult)를 재사용한다 — E-1 A-2의 scenesJson isSystem baking 포함.
     */
    public void generateOpeningStream(Long roomId, SseEmitter emitter) {
        long totalStart = System.currentTimeMillis();
        log.info("⏱ [V2-OPENING] ====== START ====== roomId={}", roomId);
        boolean simOpeningClaimed = false;   // [docs/73] 가정 방 오프닝 중복 방지 표지 — finally에서 푼다

        try {
            ChatRoom room = chatRoomRepository.findWithMemberAndWorldById(roomId)
                .orElseThrow(() -> new NotFoundException("채팅방이 존재하지 않습니다."));
            if (!room.isStoryMode()) {
                sendSseError(emitter, "INVALID_MODE", "V2 STORY 전용 엔드포인트입니다.");
                return;
            }
            // [에픽 A] UGC 접근 재검증 — 오프닝 경로도 동일 차단(우회 방지)
            if (blockIfUgcStoryInaccessible(room, emitter)) return;

            // 유저 턴이 없으므로 도입 생성 신호를 system 메시지(systemActionInjection)로 주입.
            String openingCue = "[OPENING] 이야기의 도입 장면을 지금 생성하라. 유저는 아직 행동하지 않았다.";
            boolean openingModeFlag = true;
            final boolean simRoom = room.isSimulation();
            if (simRoom) {
                // [docs/73 §H-3] 가정 방의 첫 장면 — 로그 수가 아니라 needsOpening으로 판정한다(HERE 시작은 맥락 로그가
                //   복사돼 있고 needsOpening=false라 열지 않는다). 어셈블러의 도입 지시(openingMode)는 쓰지 않는다 —
                //   본편 도입이 아니라 '전제의 첫 장면'이므로 [SIMULATION] 블록이 그 지시를 대신한다. 무과금·턴 미계산.
                String simUserName = room.getEffectiveNickname(room.getUser());
                String simCue = simTurnSupport.findBySimRoom(roomId)
                    .map(s -> simTurnSupport.openingInjection(s, simUserName)).orElse(null);
                if (simCue == null || !SIM_OPENING_IN_FLIGHT.add(roomId)) {
                    log.info("↩️ [V2-OPENING] sim skip — opening not needed or in flight | roomId={}", roomId);
                    try { emitter.complete(); } catch (Exception ignore) {}
                    return;
                }
                simOpeningClaimed = true;
                openingCue = simCue;
                openingModeFlag = false;
            } else {
                // 멱등 가드 — 이미 로그가 있으면 오프닝/대화가 존재 → 재생성 금지, 빈 완료
                // [docs/55 Carry-Over] 자유 모드에서 이식된 로그(importedFromRoomId != null)는 제외한다 —
                //   기록을 들고 들어온 방도 오프닝(재회)을 정확히 한 번 생성해야 한다. 프론트의 needsOpening 판정도 같은 축.
                long existingLogs = chatLogRepository.countByRoomIdAndImportedFromRoomIdIsNull(roomId);
                if (existingLogs > 0) {
                    log.info("↩️ [V2-OPENING] skip — room already has {} own logs", existingLogs);
                    try { emitter.complete(); } catch (Exception ignore) {}
                    return;
                }
            }

            Long userId = room.getUser().getId();
            String username = room.getUser().getUsername();
            // 에너지 미소모 / 유저 로그 미영속 → 롤백은 사실상 no-op (energy=ZERO, userLog=null)
            RollbackContext rollbackCtx = new RollbackContext(userId, username, EnergySplit.ZERO, null);

            // 오프닝 화자 — 시작 장소에 있는 히로인을 자연스럽게 등장(없으면 AMBIENT). route("")는 빈 입력에 안전.
            WorldRoutingService.RoutingResult routing = routingService.route(room, "");
            log.info("🎬 [V2-OPENING] roomId={}, openingSpeakerId={}, ambient={}",
                roomId, routing.currentSpeakerId(), routing.isAmbient());

            boolean effectiveSecretMode = resolveSecretMode(room);

            ParsedV2Result parsed = streamLlmAndParseV2(
                room, routing.currentSpeakerId(), "",
                openingCue, /* logCountForRag */ 1L,
                effectiveSecretMode, /* openingMode */ openingModeFlag, emitter, rollbackCtx);
            if (parsed == null) return;

            // ── TX-2 상태 반영 (오프닝은 stat/time/ending/promotion 미변경 — 프롬프트로 제약, BGM 등만 반영) ──
            final java.util.List<com.spring.aichat.domain.chat.TurnStatDelta> statDeltas = new java.util.ArrayList<>(); // [docs/70 M-15]
            StoryV2SendResponse response;
            try {
                // [docs/73] 가정 방이면 TX-2가 needsOpening=false로 닫는다(턴은 세지 않는다).
                response = txTemplate.execute(status -> processV2Updates(roomId, parsed, effectiveSecretMode, statDeltas,
                    /* simUserTurn */ false));
            } catch (Exception e) {
                log.error("❌ [V2-OPENING-TX2] failed | roomId={}", roomId, e);
                compensateFullRollback(rollbackCtx);
                sendSseError(emitter, "TX_ERROR", "오프닝 처리 중 오류가 발생했습니다.");
                return;
            }

            // ── ASSISTANT(오프닝) 영속 + 스트리밍 ──
            String assistantLogId = persistAssistantLog(roomId, parsed, statDeltas);
            cacheService.evictRoomInfo(roomId);

            if (!simRoom) processOffscreenNotifications(room, parsed);   // [docs/73] 가정 방은 알림 없음
            LocationTransition locationTransition = isSimStage(room) ? null : processDynamicBackground(room, parsed);

            AiJsonOutputV2.SceneV2 lastSceneAi = parsed.aiOutput().lastScene();
            boolean hasInnerThought = lastSceneAi != null && lastSceneAi.hasInnerThought();
            sendFinalResult(emitter, response, hasInnerThought, assistantLogId, locationTransition, statDeltas);
            emitter.complete();

            log.info("⏱ [V2-OPENING] DONE: {}ms | sceneCount={}",
                System.currentTimeMillis() - totalStart, parsed.aiOutput().sceneCount());

            triggerPostProcessing(roomId, userId, 1L, parsed.aiOutput());

        } catch (Exception e) {
            // [F-8.b] 오프닝은 차감이 없어 에너지 부족은 뜨지 않지만(rollbackCtx가 EnergySplit.ZERO),
            //   BusinessException 코드를 보존해야 FE가 접근 거부·차단을 구분할 수 있다.
            //   이 경로엔 committed 플래그가 없으므로 false를 넘긴다(보상 대상 자체가 없다).
            sendTypedStreamError(emitter, e, roomId, false);
        } finally {
            if (simOpeningClaimed) SIM_OPENING_IN_FLIGHT.remove(roomId);
        }
    }

    /** [docs/73] 본편 밖 무대(sim_ 키)에 있는 가정 방 — 디렉터 장소 이동·동적 배경 생성을 건너뛴다. */
    private static boolean isSimStage(ChatRoom room) {
        return room != null && room.isSimulation()
            && com.spring.aichat.service.story.sim.SimulationTurnSupport.isSimStageKey(room.getCurrentUserLocationKey());
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  액션 메시지 처리
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    private String buildSystemActionInjection(ChatRoom room, String actionType,
                                              com.spring.aichat.dto.story.StoryV2Requests.ActionPayload payload) {
        if (actionType == null) return null;

        return switch (actionType.toUpperCase()) {
            case "MOVE" -> {
                if (payload == null || payload.toLocationKey() == null) {
                    log.warn("⚠️ [V2-ACTION] MOVE without toLocationKey, ignored");
                    yield null;
                }
                // [V2 액션 주입면] 아래에서 이 값이 LLM 지시문에 그대로 보간되고 방에도 영속된다.
                //   개행·대괄호가 들어가면 새 지시문 줄처럼 보일 수 있으므로 정규화한 값만 쓴다.
                String to = sanitizeActionValue(payload.toLocationKey());
                if (to == null) {
                    log.warn("⚠️ [V2-ACTION] MOVE toLocationKey가 정규화 후 비었다 — 무시");
                    yield null;
                }
                // [E-3.②.14] ★ 클라이언트가 보낸 키는 선언된 장소여야 한다.
                //   종전엔 정규화만 하고 그대로 방에 영속 + LLM 지시문에 보간했다 —
                //   임의 문자열이 유저 위치가 되면 프롬프트·헤더에 유령 키가 새고,
                //   `p.isAt(userLocationKey)`가 전부 false가 되어 그 방의 라우팅이 무너진다.
                //   ⚠ 디렉터 LLM의 `new_dynamic_location`은 이 게이트와 무관하다 —
                //     그건 서버가 만드는 값이고 여기는 **클라이언트 유입구**다. 둘을 섞지 마라.
                //   현재 위치는 항상 허용한다(어떤 이유로든 미선언 위치에 있는 유저가 갇히지 않도록).
                //   [적대적 검토 반영] 술어는 WorldRoutingService 한 곳으로 통일했다 —
                //   유입구마다 술어를 복제하면 다시 갈린다.
                if (!to.equals(room.getCurrentUserLocationKey())
                    && !routingService.isDeclaredLocationKey(room, to)) {
                    log.warn("⚠️ [V2-ACTION] 미선언 MOVE 대상 무시: roomId={}, key={}", room.getId(), to);
                    yield null;
                }
                txTemplate.execute(status -> {
                    ChatRoom fresh = chatRoomRepository.findById(room.getId()).orElseThrow();
                    fresh.updateUserLocation(to);
                    return null;
                });
                log.info("📍 [V2-ACTION] MOVE: roomId={}, → {}", room.getId(), to);
                yield "[USER_ACTION] 유저가 " + to + " 장소로 이동했다. 도착 묘사 + 그곳의 캐릭터(있다면) 반응으로 응답하라.";
            }
            case "TIME_ADVANCE" -> "[USER_ACTION] 유저가 시간을 흘러가게 하고 싶어한다. 대화 맥락에 자연스러운 만큼 시간을 진전시킨 후 새 씬으로 응답하라.";
            case "NEXT_SCENE" -> "[USER_ACTION] 흐름을 진행시켜달라. 자율적으로 시간이 흐르거나 캐릭터의 행동/사건이 발생하도록 새 씬을 연출하라.";
            default -> null;
        };
    }

    /**
     * [V2 액션 주입면] 액션 로그 조립.
     *
     * <p>★ 여기서 만든 문자열은 {@code ChatRole.SYSTEM}으로 <b>영속</b>되고, 히스토리 조립이
     * {@code [ACTION:}으로 시작하는 hidden 로그를 <b>system 롤로 재주입</b>한다. 유저는 SYSTEM 로그를
     * 지울 수도 없다. 그런데 {@code actionType}·{@code toLocationKey}는 클라이언트가 완전히 제어하고
     * (요청 DTO에 제약 애노테이션이 없다), 모더레이션·인젝션 스캔은 <b>둘 다</b>
     * {@code !userMessage.isBlank()} 게이트라 {@code message=""}면 통째로 건너뛴다.
     * 즉 빈 메시지 + 조작된 actionType이면 두 스캔을 우회해 system 롤 문장을 심을 수 있었다.
     *
     * <p>→ 저장에 쓰는 값은 <b>정규화한 것만</b> 쓴다. 거부하지는 않는다 — 정상 유저를 막지 않는
     * 방향으로만 좁힌다(원문이 필요하면 로그에 WARN으로 남는다).
     */
    private ChatLogDocument buildUserLog(ChatRoom room, String userMessage, String actionType,
                                         com.spring.aichat.dto.story.StoryV2Requests.ActionPayload payload) {
        Long roomId = room.getId();
        if (actionType == null && !userMessage.isBlank()) {
            return ChatLogDocument.user(roomId, userMessage);
        }
        String safeAction = normalizeActionType(actionType);
        // [적대적 검토 반영] MOVE 게이트가 거부한 키를 여기서 저장하면, 그 값이 `[ACTION:] to=`로 영속돼
        //   히스토리 조립에서 **매 턴 프롬프트로 재주입**된다 — 게이트가 반쪽이 된다.
        //   normalizeActionType이 이미 쓰는 원칙(서버가 아는 값만 원형 보존)을 위치 키에도 적용한다.
        String safeTo = payload != null ? sanitizeActionValue(payload.toLocationKey()) : null;
        if (safeTo != null
            && !safeTo.equals(room.getCurrentUserLocationKey())
            && !routingService.isDeclaredLocationKey(room, safeTo)) {
            log.warn("⚠️ [V2-ACTION] 거부된 MOVE 키는 로그에도 남기지 않는다: roomId={}", roomId);
            safeTo = null;
        }
        String safeMessage = sanitizeActionValue(userMessage);

        String sysContent = "[ACTION:" + safeAction + "]"
            + (safeTo != null ? " to=" + safeTo : "")
            + (safeMessage != null ? " | message=" + safeMessage : "");
        return ChatLogDocument.hiddenSystem(roomId, sysContent);
    }

    /** 서버가 아는 액션만 원형을 남기고 나머지는 UNKNOWN으로 접는다 — 저장·재주입되는 값이라 원문을 남기면 안 된다. */
    private String normalizeActionType(String raw) {
        if (raw == null) return "NONE";
        String upper = raw.toUpperCase(Locale.ROOT);
        if (KNOWN_ACTIONS.contains(upper)) return upper;
        log.warn("⚠️ [V2-ACTION] 알 수 없는 actionType — UNKNOWN으로 저장 | len={}", raw.length());
        return "UNKNOWN";
    }

    /**
     * 액션 파라미터 정규화 — 개행·대괄호를 제거하고 길이를 제한한다.
     *
     * <p>개행과 {@code []}를 지우는 이유: 이 값이 {@code [ACTION:...]} 한 줄로 저장돼 system 롤로
     * 재주입되므로, 줄바꿈이나 대괄호를 넣으면 <b>새로운 지시문처럼 보이는 줄</b>을 만들 수 있다.
     * 길이 초과는 절단한다 — 거부하면 정상 유저가 막히고, 절단은 WARN으로 관측된다.
     */
    private String sanitizeActionValue(String raw) {
        if (raw == null) return null;
        String s = raw.replaceAll("[\\r\\n\\[\\]]", " ").trim();
        if (s.isEmpty()) return null;
        if (s.length() <= ACTION_VALUE_MAX) return s;
        int end = ACTION_VALUE_MAX;
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--;   // 서로게이트 페어 보호
        log.warn("✂️ [V2-ACTION] 액션 값 길이 상한 초과 — 절단 | {}자 → {}자", s.length(), end);
        return s.substring(0, end);
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  LLM 호출 + 파싱 (멀티 씬 처리)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    private ParsedV2Result streamLlmAndParseV2(ChatRoom room, Long routedSpeakerId, String userMessage,
                                               String systemActionInjection, long logCountForRag,
                                               boolean effectiveSecretMode, boolean openingMode,
                                               SseEmitter emitter, RollbackContext rollbackCtx) {
        // RAG: World-level memory (기존 MemoryService 재활용)
        String worldMemory = "";
        if (logCountForRag >= RAG_SKIP_THRESHOLD) {
            try {
                worldMemory = memoryService.retrieveContext(room.getId());
            } catch (Exception e) {
                log.warn("[V2-RAG] world memory failed (non-blocking): {}", e.getMessage());
            }
        }

        // 시스템 프롬프트 빌딩
        // [D-5b] 서사 나침반 — 열린 thread 로드(없으면 빈 리스트)
        java.util.List<String> openThreads = loadOpenThreads(room.getId());
        // [프롬프트 실험실 1a] 턴 시작에 라이브 스냅샷을 한 번만 잡는다(이 턴은 폴백까지 같은 버전).
        //   스냅샷이 없으면 아래 codePath 그대로 = 지금 경로(섀도 대조 포함). 있으면 오버라이드로 조립하고 섀도는 건너뛴다.
        //   실험실 조립이 어떤 예외로 실패해도 이 턴만 codePath로 재조립.
        final String ragMemory = worldMemory;
        final com.spring.aichat.service.promptlab.PromptLabRuntime.LiveSnapshot promptLabLive =
            promptLabRuntime.snapshot(com.spring.aichat.service.promptlab.PromptLabCatalog.STORY);
        com.spring.aichat.service.promptlab.PromptLabAssembler.Result<SystemPromptPayload> assembled = promptLabAssembler.story(promptLabLive, room, room.getUser(), routedSpeakerId,
            ragMemory, effectiveSecretMode, openingMode, openThreads,
            // [프롬프트 실험실 0d] 섀도 대조 — 동결 오라클과 바이트 비교. 불일치면 오라클 결과를 대신 쓴다(유저 영향 0).
            () -> promptShadow.compareStory(
                room, room.getUser(), routedSpeakerId, ragMemory, effectiveSecretMode, openingMode, openThreads,
                promptAssembler.assemble(
                    room, room.getUser(), routedSpeakerId, ragMemory, effectiveSecretMode, openingMode, openThreads)));
        SystemPromptPayload systemPrompt = assembled.payload();

        List<OpenAiMessage> messages = buildMessageHistoryV2(
            room.getId(), systemPrompt, systemActionInjection);

        Set<String> sanitizerSpeakers = collectSanitizerSpeakers(room);
        java.util.List<com.spring.aichat.domain.character.Character> expressionCharacters = heroineRepository.findByChatRoom_Id(room.getId()).stream().map(ChatRoomHeroine::getCharacter).filter(java.util.Objects::nonNull).toList();
        Set<String> heroineNames = collectHeroineNames(room);  // [E-1 A-2] scenesJson isSystem 판정용

        // first_scene 콜백 — V1 패턴 (배열의 첫 객체)
        Consumer<String> onFirstScene = firstSceneJson -> {
            try {
                AiJsonOutputV2.SceneV2 scene = objectMapper.readValue(firstSceneJson, AiJsonOutputV2.SceneV2.class);
                EmotionTag emotion = LlmOutputParser.parseEmotion(scene.emotion());
                String sanitizedDialogue = DialogueSanitizer.stripSpeakerPrefix(scene.dialogue(), sanitizerSpeakers);
                String sanitizedNarration = DialogueSanitizer.stripSpeakerPrefix(scene.narration(), sanitizerSpeakers);
                SceneResponse firstScene = new SceneResponse(
                    scene.speaker(),
                    sanitizedNarration, sanitizedDialogue, emotion,
                    null, null, null, null).withExpression(expressionCharacters.stream().filter(c -> com.spring.aichat.service.ugc.ExpressionResolver.matches(c, scene.speaker())).findFirst().orElse(null), scene.expressionId());
                emitter.send(SseEmitter.event().name("first_scene")
                    .data(objectMapper.writeValueAsString(firstScene)));
            } catch (Exception e) {
                log.warn("[V2-SSE] first_scene send failed: {}", e.getMessage());
            }
        };

        // event_meta 콜백은 V2에서 미사용 (event_status 필드 폐기)
        Consumer<String> onEventStatus = ignored -> { /* no-op for V2 */ };

        // [프롬프트 실험실 1b] 모델 체인: Claude 직결 1차(칸에 있으면) → OpenRouter(서킷 라우팅이면 AI Studio→Vertex, V1 패턴)
        //   칸 = (시크릿, 부스트). 라이브 설정이 없으면 칸 실효값 = 코드 기본값이라 예전 리터럴과 바이트 동일
        //   (Claude: properties·8192(+4096), OpenRouter: openai.model|pro-model·0.8/0.3/0.15·json_object·8192 — [Q2-Fix] 잘림 방지).
        //   조립이 실제로 적용한 스냅샷(assembled.applied())을 쓴다 — 실험실 조립이 실패해 코드 경로로 돌아간 턴은 칸도 코드 기본값(턴 전체가 한 버전).
        com.spring.aichat.service.promptlab.ChatModelChain.Outcome llm = modelChain.run(
            com.spring.aichat.service.promptlab.PromptLabCatalog.STORY, assembled.applied(),
            effectiveSecretMode, Boolean.TRUE.equals(room.getUser().getBoostMode()),
            messages, onFirstScene, onEventStatus, room.getId(), "V2");
        if (!llm.ok()) {
            modelChain.record(llm, null);   // [프롬프트 실험실 1c] 실행 기록(비동기 큐, 예외 없음)
            compensateFullRollback(rollbackCtx);
            sendSseError(emitter, "LLM_ERROR",
                llm.failure() == com.spring.aichat.service.promptlab.ChatModelChain.Failure.FALLBACK_FAILED
                    ? "AI 응답 생성 실패 (폴백 포함)" : "AI 응답 생성 실패");
            return null;
        }
        StreamResult streamResult = llm.result();

        // JSON 파싱
        AiJsonOutputV2 aiOutput;
        String cleanJson;
        try {
            cleanJson = LlmOutputParser.extractJson(streamResult.fullResponse());
            aiOutput = objectMapper.readValue(cleanJson, AiJsonOutputV2.class);
        } catch (JsonProcessingException e) {
            log.error("[V2-PARSE] failed: {}", streamResult.fullResponse(), e);
            modelChain.record(llm, false);   // [프롬프트 실험실 1c] 파싱 실패 기록
            compensateFullRollback(rollbackCtx);
            sendSseError(emitter, "PARSE_ERROR", "AI 응답 형식 오류");
            return null;
        }

        if (aiOutput.scenes() == null || aiOutput.scenes().isEmpty()) {
            log.error("[V2-PARSE] empty scenes | roomId={}", room.getId());
            modelChain.record(llm, false);   // [프롬프트 실험실 1c] 빈 씬도 파싱 실패로 기록
            compensateFullRollback(rollbackCtx);
            sendSseError(emitter, "PARSE_ERROR", "AI 응답에 씬이 없습니다.");
            return null;
        }
        modelChain.record(llm, true);   // [프롬프트 실험실 1c] 실행 기록(비동기 큐, 예외 없음)

        // 모든 씬 변환 + sanitize
        List<SceneResponse> sceneResponses = aiOutput.scenes().stream()
            .map(s -> new SceneResponse(
                s.speaker(),
                DialogueSanitizer.stripSpeakerPrefix(s.narration(), sanitizerSpeakers),
                DialogueSanitizer.stripSpeakerPrefix(s.dialogue(), sanitizerSpeakers),
                LlmOutputParser.parseEmotion(s.emotion()),
                null, null, null, null).withExpression(expressionCharacters.stream().filter(c -> com.spring.aichat.service.ugc.ExpressionResolver.matches(c, s.speaker())).findFirst().orElse(null), s.expressionId()))
            .collect(Collectors.toList());

        // 마지막 씬 emotion (응답 DTO 대표 emotion)
        EmotionTag lastEmotion = sceneResponses.get(sceneResponses.size() - 1).emotion();

        // 전체 narration + dialogue 합산 (ChatLog 저장용 fallback)
        String combinedContent = sceneResponses.stream()
            .map(sr -> {
                StringBuilder b = new StringBuilder();
                if (sr.narration() != null && !sr.narration().isBlank()) b.append(sr.narration());
                if (sr.dialogue() != null && !sr.dialogue().isBlank()) {
                    if (b.length() > 0) b.append("\n");
                    b.append(sr.dialogue());
                }
                return b.toString();
            })
            .filter(s -> !s.isBlank())
            .collect(Collectors.joining("\n\n"));

        String scenesJson = buildScenesJson(sceneResponses, heroineNames);

        log.info("🎬 [V2-PARSE] sceneCount={}, lastSpeaker={}",
            sceneResponses.size(),
            sceneResponses.get(sceneResponses.size() - 1).speaker());

        return new ParsedV2Result(aiOutput, cleanJson, combinedContent,
            lastEmotion, sceneResponses, scenesJson, routedSpeakerId);
    }

    private Set<String> collectSanitizerSpeakers(ChatRoom room) {
        Set<String> speakers = new LinkedHashSet<>();
        List<ChatRoomHeroine> heroines = heroineRepository.findByChatRoom_Id(room.getId());
        for (ChatRoomHeroine h : heroines) {
            // [Phase 7-V2 Pivot Fix] character/name null 방어 — 깨진 heroine이 응답 전체를 죽이지 않도록
            if (h.getCharacter() == null) continue;
            String name = h.getCharacter().getName();
            if (name != null && !name.isBlank()) speakers.add(name.trim());
        }
        if (room.getUser() != null && room.getUser().getNickname() != null) {
            speakers.add(room.getUser().getNickname().trim());
        }
        // [2026-09-11] 프롬프트가 알려준 호칭(방 스냅샷의 프로필 이름)도 넣는다 — V2는 생성 때부터
        //   프로필 이름을 쓰는데 화이트리스트엔 계정 닉네임만 있어, LLM이 붙인 '프로필이름: ' 접두를
        //   못 걷고 Mongo 로그에 그대로 저장됐다. (LinkedHashSet이라 같은 값이면 자동 dedupe)
        if (room.getUser() != null) {
            String effectiveName = room.getEffectiveNickname(room.getUser());
            if (effectiveName != null && !effectiveName.isBlank()) {
                speakers.add(effectiveName.trim());
            }
        }
        return speakers;
    }

    /**
     * [E-1 A-2] 히로인 이름 집합 — scenesJson의 isSystem 판정용.
     * collectSanitizerSpeakers와 달리 *유저 닉네임을 포함하지 않는다* (화자 후보 = 히로인만).
     */
    private Set<String> collectHeroineNames(ChatRoom room) {
        Set<String> names = new LinkedHashSet<>();
        for (ChatRoomHeroine h : heroineRepository.findByChatRoom_Id(room.getId())) {
            if (h.getCharacter() == null) continue;
            String name = h.getCharacter().getName();
            if (name != null && !name.isBlank()) names.add(name.trim());
        }
        return names;
    }

    /**
     * [프롬프트 실험실 1단계 수리 · 리뷰 중-3] 어드민 미리보기·시험 호출용 — 운영 턴과 같은 시크릿 실효 판정(resolveSecretMode — 월드 시크릿 허용·접근권 포함).
     * <b>읽기 전용</b>(방 플래그 + 접근권 조회). 시험 경로가 시크릿 방 대화를 일반 칸(Claude)으로 보내지 않게 칸과 맞춰 본다.
     */
    public boolean labEffectiveSecret(ChatRoom room) {
        return resolveSecretMode(room);
    }

    /**
     * [프롬프트 실험실 1c] 어드민 시험 호출용 — 운영 턴과 같은 메시지 조립부. <b>읽기 전용</b>(대화 기록 조회만).
     * 액션 주입은 없다(시험 메시지는 수집기가 유저 턴으로 붙인다).
     */
    public List<OpenAiMessage> labPreviewMessagesV2(Long roomId, SystemPromptPayload sysPrompt) {
        return buildMessageHistoryV2(roomId, sysPrompt, null);
    }

    /** [프롬프트 실험실 1c] 미리보기·dry-run용 열린 서사 스레드 — 읽기 전용(턴과 같은 조회). */
    public java.util.List<String> labOpenThreads(Long roomId) {
        return loadOpenThreads(roomId);
    }

    private List<OpenAiMessage> buildMessageHistoryV2(Long roomId, SystemPromptPayload sysPrompt,
                                                      String actionInjection) {
        List<OpenAiMessage> messages = new ArrayList<>();
        messages.add(OpenAiMessage.systemCached(sysPrompt.staticPart(),
            Map.of("type", "ephemeral")));
        messages.add(OpenAiMessage.system(sysPrompt.dynamicPart()));

        List<ChatLogDocument> history = chatLogRepository.findTop20ByRoomIdOrderByCreatedAtDesc(roomId);
        Collections.reverse(history);
        for (ChatLogDocument log : history) {
            if (log.isHidden() && !log.getRawContent().startsWith("[ACTION:")) {
                continue;
            }
            String role = mapChatLogRoleToOpenAi(log);
            String content = log.isHidden() ? log.getRawContent() : log.getCleanContent();
            if (content == null || content.isBlank()) continue;
            messages.add(new OpenAiMessage(role, content, null));
        }

        if (actionInjection != null) {
            messages.add(OpenAiMessage.system(actionInjection));
        }
        return messages;
    }

    private String mapChatLogRoleToOpenAi(ChatLogDocument log) {
        return switch (log.getRole()) {
            case USER -> "user";
            case ASSISTANT -> "assistant";
            case SYSTEM -> "system";
        };
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  TX-2 처리 — 멀티 씬 화자별 갱신
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    private StoryV2SendResponse processV2Updates(Long roomId, ParsedV2Result parsed,
                                                 boolean effectiveSecretMode,
                                                 java.util.List<com.spring.aichat.domain.chat.TurnStatDelta> statDeltaSink,
                                                 boolean simUserTurn) {
        statDeltaSink.clear();   // [docs/70 M-15] 트랜잭션이 다시 돌아도 한 번 치만 남게
        ChatRoom freshRoom = chatRoomRepository.findWithMemberAndWorldById(roomId)
            .orElseThrow(() -> new NotFoundException("채팅방이 존재하지 않습니다."));
        // [docs/73 §B-7] 가정 방 — 엔딩·관계 승급·승급 카운터를 돌리지 않고, 본편 밖 무대(sim_ 키)면 장소 이동도 받지 않는다.
        //   본편 방(sim_parent_room_id IS NULL)은 아래 두 값이 모두 false라 종전 경로 그대로다.
        final boolean simRoom = freshRoom.isSimulation();
        final boolean simStage = isSimStage(freshRoom);
        AiJsonOutputV2.SystemUpdates sysUpdates = parsed.aiOutput().systemUpdates();
        AiJsonOutputV2.SceneV2 lastScene = parsed.aiOutput().lastScene();

        // (a) topic_concluded
        if (sysUpdates != null && sysUpdates.topicConcluded() != null) {
            freshRoom.updateTopicConcluded(sysUpdates.isTopicConcluded());
        }
        // (b) BGM
        if (sysUpdates != null && sysUpdates.bgmMode() != null) {
            try {
                freshRoom.updateBgmMode(BgmMode.valueOf(sysUpdates.bgmMode()));
            } catch (Exception ignored) {}
        }
        // (c) 시간 진전 — character routine 재추정
        if (sysUpdates != null && sysUpdates.hasTimeAdvance()) {
            DayPart newDayPart = parseDayPart(sysUpdates.timeAdvance().dayPart());
            int days = sysUpdates.timeAdvance().days() != null ? sysUpdates.timeAdvance().days() : 0;
            freshRoom.advanceTime(days, newDayPart);
            if (newDayPart != null) {
                routingService.recomputePresencesFromRoutine(freshRoom, newDayPart);
            }
        }
        // (d) 유저 위치 변경 — *어느 씬에서든* location_change 있으면 가장 마지막 것 적용
        //     [docs/73] 본편 밖 무대의 가정 방은 무대를 떠나지 않는다(전제 밖 장소 금지 — [SIMULATION] 규칙과 같은 축)
        if (!simStage) applyLatestUserLocationChange(freshRoom, parsed.aiOutput());

        // (e) 캐릭터 위치 변경 (character_movements — 응답 전체 단위)
        if (!simStage && sysUpdates != null && sysUpdates.hasCharacterMovements()) {
            List<WorldRoutingService.Movement> movements = sysUpdates.characterMovements().stream()
                .map(m -> new WorldRoutingService.Movement(m.characterId(), m.locationKey()))
                .toList();
            routingService.applyCharacterMovements(freshRoom, movements);
        }
        // (f) 캐릭터별 스탯 갱신 (응답 전체 단위)
        //     [docs/73] 턴이 도는 사이 가정이 끝났으면(끝 정리가 먼저 커밋) 이 턴의 수치는 반영하지 않는다 —
        //     끝 정리 결과·남기기 차이와 어긋나는 늦은 변화를 막는다.
        if (!simRoom || simTurnSupport.isActive(roomId)) {
            applyHeroineStatChanges(freshRoom, sysUpdates, effectiveSecretMode, statDeltaSink);
        }

        // (g) 멀티 씬 화자별 갱신
        applyMultiSceneSpeakerUpdates(freshRoom, parsed.aiOutput());

        // (h) 엔딩/관계 승급 LLM trigger 처리
        if (sysUpdates != null) {
            // [docs/73] 가정 방은 엔딩·관계 승급을 발동하지 않는다(가정 속 사건이 본편 관계를 바꾸면 안 된다)
            if (!simRoom && sysUpdates.isEndingTriggered()) {
                endingService.processDirectorTrigger(freshRoom, true, sysUpdates.endingType());
            }
            if (!simRoom && sysUpdates.relationTransition() != null) {
                AiJsonOutputV2.RelationTransition rt = sysUpdates.relationTransition();
                promotionService.processDirectorTrigger(freshRoom,
                    new RelationPromotionService.RelationTransition(rt.characterId(), rt.from(), rt.to()));
            }
            // [UX3] 유저에 대한 *누적 인상* 적용 — 상태창 INNER THOUGHT의 단일 소스.
            if (sysUpdates.hasUserImpressions()) {
                Map<Long, ChatRoomHeroine> heroineByCharId = heroineRepository.findByChatRoom_Id(freshRoom.getId()).stream()
                    .filter(h -> h.getCharacter() != null)
                    .collect(Collectors.toMap(h -> h.getCharacter().getId(), h -> h, (a, b) -> a));
                for (AiJsonOutputV2.UserImpression ui : sysUpdates.userImpressions()) {
                    if (ui.characterId() == null || ui.impression() == null || ui.impression().isBlank()) continue;
                    ChatRoomHeroine target = heroineByCharId.get(ui.characterId());
                    if (target != null) target.updateCharacterThought(ui.impression().trim(), 0);
                }
            }
        }
        // (i) 스탯 갱신 후 자격 활성 체크 · (j) 매 턴 deferred 카운터 ++ (활성 자격 있다면)
        //     [docs/73] 가정 방은 자격을 쌓지 않는다 — 쌓이면 디렉터 프롬프트가 승급을 유도한다
        if (!simRoom) {
            endingService.checkAndActivateEligibility(freshRoom);
            promotionService.checkAndActivateEligibility(freshRoom);
            promotionService.incrementDeferredCounters(roomId);
        }
        // (k) lastActiveAt
        freshRoom.touch();
        // (k') [docs/73] 가정 턴 계산 — 이 트랜잭션 커밋이 과금 확정 시점이므로 여기서 센다. 오프닝은 열림 표지만 닫는다.
        if (simRoom) {
            if (simUserTurn) simTurnSupport.countTurn(roomId);
            else simTurnSupport.markOpened(roomId);
        }

        // (l) [D-5b] 서사 thread 델타 병합 — 디렉터가 보고한 narrative_threads를 StoryV2State에 upsert.
        mergeNarrativeThreads(roomId, parsed.aiOutput().narrativeThreads());

        // 응답 빌딩 — *마지막 씬의 speaker*를 currentSpeaker로
        Long lastSpeakerId = resolveSpeakerIdByName(freshRoom, lastScene);
        log.info("[V2-UPDATES] all updates applied in tx-scope — room={} (이후 DB에 없으면 트랜잭션 롤백 의심)", roomId);
        return buildSendChatResponseV2(freshRoom, parsed, lastSpeakerId, effectiveSecretMode);
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [D-5b] 서사 나침반 — thread 로드 / 델타 병합
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** 열린(미해소) thread를 프롬프트 주입용 문자열 리스트로. 없으면 빈 리스트. RESOLVED 제외, 상한 6개. */
    private java.util.List<String> loadOpenThreads(Long roomId) {
        try {
            String json = storyV2StateRepository.findByRoomId(roomId)
                .map(StoryV2State::getThreadsJson).orElse(null);
            if (json == null || json.isBlank()) return java.util.List.of();
            List<Map<String, Object>> all = objectMapper.readValue(json,
                new TypeReference<List<Map<String, Object>>>() {});
            List<String> open = new ArrayList<>();
            for (Map<String, Object> t : all) {
                Object status = t.get("status");
                if (status != null && "RESOLVED".equalsIgnoreCase(status.toString())) continue;
                Object label = t.get("label");
                if (label == null || label.toString().isBlank()) continue;
                String line = label.toString().trim();
                if (status != null && "ADVANCED".equalsIgnoreCase(status.toString())) line += " (진행 중)";
                open.add(line);
            }
            int cap = 6;
            if (open.size() > cap) open = new ArrayList<>(open.subList(open.size() - cap, open.size()));
            return open;
        } catch (Exception e) {
            log.warn("[D-5b] open thread load 실패 (non-blocking): {}", e.getMessage());
            return java.util.List.of();
        }
    }

    /** 디렉터가 보고한 narrative_threads 델타를 StoryV2State에 id 기준 upsert. */
    private void mergeNarrativeThreads(Long roomId, List<AiJsonOutputV2.NarrativeThread> delta) {
        if (delta == null || delta.isEmpty()) return;
        try {
            StoryV2State state = storyV2StateRepository.findByRoomId(roomId)
                .orElseGet(() -> StoryV2State.create(roomId));
            List<Map<String, Object>> current = new ArrayList<>();
            if (state.getThreadsJson() != null && !state.getThreadsJson().isBlank()) {
                current = objectMapper.readValue(state.getThreadsJson(),
                    new TypeReference<List<Map<String, Object>>>() {});
            }
            Map<String, Integer> idx = new HashMap<>();
            for (int i = 0; i < current.size(); i++) {
                Object id = current.get(i).get("id");
                if (id != null) idx.put(id.toString(), i);
            }
            for (AiJsonOutputV2.NarrativeThread d : delta) {
                if (d == null || d.id() == null || d.id().isBlank()) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", d.id().trim());
                m.put("label", d.label());
                m.put("status", d.status() != null ? d.status() : "OPEN");
                if (d.note() != null) m.put("note", d.note());
                Integer at = idx.get(d.id().trim());
                if (at != null) current.set(at, m);
                else current.add(m);
            }
            state.updateThreads(objectMapper.writeValueAsString(current));
            storyV2StateRepository.save(state);
        } catch (Exception e) {
            log.warn("[D-5b] narrative thread 병합 실패 (non-blocking): {}", e.getMessage());
        }
    }

    /**
     * 모든 씬을 역순 탐색 — 가장 마지막의 location_change가 유저 위치 갱신값.
     * 같은 응답에서 여러 씬이 location_change를 가지는 경우는 드물지만 안전을 위해.
     */
    private void applyLatestUserLocationChange(ChatRoom room, AiJsonOutputV2 ai) {
        if (ai.scenes() == null) return;
        for (int i = ai.scenes().size() - 1; i >= 0; i--) {
            AiJsonOutputV2.SceneV2 s = ai.scenes().get(i);
            if (s.hasLocationChange()) {
                // [E-3.②.13/14 후속 · 적대적 검토] 유입구 3곳 중 여기만 무검증이었다.
                //   유저만 유령 위치로 가면 `p.isAt(userLocationKey)`가 전원 false가 되어
                //   그 턴 라우팅이 통째로 정전되고, 헤더에도 미선언 키가 표시된다.
                //   캐릭터 이동(applyCharacterMovements)과 같은 술어·같은 처분(무시)으로 맞춘다.
                if (!routingService.isDeclaredLocationKey(room, s.locationChange())) {
                    log.warn("⚠️ [V2-LOC] 미선언 location_change — 유저 위치 유지: roomId={}, key={}",
                        room.getId(), s.locationChange());
                    return;
                }
                room.updateUserLocation(s.locationChange());
                log.debug("📍 [V2-LOC] User location updated: roomId={}, → {}",
                    room.getId(), s.locationChange());
                return;
            }
        }
    }

    private void applyHeroineStatChanges(ChatRoom room, AiJsonOutputV2.SystemUpdates sysUpdates,
                                         boolean effectiveSecretMode,
                                         java.util.List<com.spring.aichat.domain.chat.TurnStatDelta> statDeltaSink) {
        if (sysUpdates == null || sysUpdates.statChanges() == null) {
            log.info("[V2-STATS] no stat_changes in this turn (sysUpdates={} )", sysUpdates == null ? "null" : "present");
            return;
        }
        log.info("[V2-STATS] incoming keys={} room={}", sysUpdates.statChanges().keySet(), room.getId());
        // [Bug-Stats] LLM이 키를 캐릭터 *이름*("로제타")으로 출력하는 사례 — ID 파싱 실패→continue로
        //   전부 스킵돼 스탯이 0에 고정되던 버그. 이름 키도 해석(이름→ChatRoomHeroine 폴백)한다.
        Map<String, ChatRoomHeroine> byName = null;  // lazy — 이름 키가 실제로 올 때만 1회 빌드
        for (Map.Entry<String, AiJsonOutput.StatChanges> entry : sysUpdates.statChanges().entrySet()) {
            ChatRoomHeroine h = null;
            try {
                Long charId = Long.parseLong(entry.getKey().trim());
                h = heroineRepository.findByChatRoom_IdAndCharacter_Id(room.getId(), charId).orElse(null);
            } catch (NumberFormatException e) {
                if (byName == null) {
                    byName = heroineRepository.findByChatRoom_Id(room.getId()).stream()
                        .filter(x -> x.getCharacter() != null && x.getCharacter().getName() != null)
                        .collect(Collectors.toMap(x -> x.getCharacter().getName(), x -> x, (a, b) -> a));
                }
                h = byName.get(entry.getKey().trim());
                if (h != null) log.info("[V2-STATS] name-key resolved: '{}' → charId={}", entry.getKey(), h.getCharacter().getId());
                else log.warn("[V2-STATS] unresolvable stat key skipped: '{}'", entry.getKey());
            }
            if (h == null) {
                log.warn("[V2-STATS] numeric key but heroine NOT FOUND in room — key='{}' room={} (방 히로인의 character_id와 불일치?)",
                    entry.getKey(), room.getId());
                continue;
            }
            // [2026-07-31 난이도] 히로인별 난이도 배율 — 이중 게이트 결정론 층
            AiJsonOutput.StatChanges sc = entry.getValue()
                .scaledGains(h.getCharacter().getDifficultyOrDefault());
            int beforeAff = h.getStatAffection(), beforePlay = h.getStatPlayfulness();
            int[] statsBefore = heroineStatArray(h);   // [docs/70 M-15]
            h.applyNormalStatChanges(sc.safeIntimacy(), sc.safeAffection(),
                sc.safeDependency(), sc.safePlayfulness(), sc.safeTrust());
            log.info("[V2-STATS] applied charId={} ΔAff={} ΔPlay={} | aff {}→{} play {}→{}",
                h.getCharacter().getId(), sc.safeAffection(), sc.safePlayfulness(),
                beforeAff, h.getStatAffection(), beforePlay, h.getStatPlayfulness());
            if (effectiveSecretMode) {
                h.applySecretStatChanges(sc.safeLust(), sc.safeCorruption(), sc.safeObsession());
            }
            // [docs/70 M-15] 실제로 달라진 값만 — 지난 대화에 인물별 변화를 남긴다.
            com.spring.aichat.domain.chat.TurnStatDelta delta = com.spring.aichat.domain.chat.TurnStatDelta.between(
                h.getCharacter().getId(), h.getCharacter().getName(), statsBefore, heroineStatArray(h));
            com.spring.aichat.domain.chat.TurnStatDelta.addMerged(statDeltaSink, delta);   // 같은 인물은 한 줄로
        }
    }

    /** {@link com.spring.aichat.domain.chat.TurnStatDelta#KEYS} 순서의 8칸. */
    private static int[] heroineStatArray(ChatRoomHeroine h) {
        return new int[] {
            h.getStatIntimacy(), h.getStatAffection(), h.getStatDependency(),
            h.getStatPlayfulness(), h.getStatTrust(),
            h.getStatLust(), h.getStatCorruption(), h.getStatObsession() };
    }

    /**
     * 멀티 씬 화자별 갱신 — 사용자 합의 정책 적용:
     * <ul>
     *   <li>last_emotion / last_illustration_hint: 씬별 화자에게 각각 적용</li>
     *   <li>character_thought: 마지막 씬의 inner_thought만 그 화자에게</li>
     *   <li>markSpoken: 대사한 모든 화자에게</li>
     * </ul>
     */
    private void applyMultiSceneSpeakerUpdates(ChatRoom room, AiJsonOutputV2 ai) {
        if (ai.scenes() == null || ai.scenes().isEmpty()) return;

        // 응답 전체에서 등장한 화자 캐싱 (이름 → ChatRoomHeroine)
        // [Phase 7-V2 Pivot Fix] character/name null 방어 — toMap NPE로 매 응답 죽는 문제 차단
        Map<String, ChatRoomHeroine> heroineByName = heroineRepository.findByChatRoom_Id(room.getId()).stream()
            .filter(h -> h.getCharacter() != null && h.getCharacter().getName() != null)
            .collect(Collectors.toMap(h -> h.getCharacter().getName(), h -> h, (a, b) -> a));

        // 1. 씬별 화자에게 last_emotion / last_illustration_hint 적용 + markSpoken
        for (AiJsonOutputV2.SceneV2 scene : ai.scenes()) {
            if (scene.speaker() == null || scene.speaker().isBlank()) continue;
            ChatRoomHeroine speaker = heroineByName.get(scene.speaker());
            if (speaker == null) continue;

            EmotionTag emotion = LlmOutputParser.parseEmotion(scene.emotion());
            if (emotion != null) speaker.updateLastEmotion(emotion);
            if (scene.hasIllustrationSceneHint()) {
                speaker.updateLastIllustrationHint(scene.illustrationSceneHint());
            }
            speaker.markSpoken();
        }

        // [UX3] (제거) 마지막 씬 inner_thought를 characterThought에 복사하던 로직 —
        //   ① 순간 속마음(scenes[].inner_thought)은 로그(innerThought)·속마음 말풍선 전용,
        //   ② 누적 인상(characterThought)은 system_updates.user_impressions가 단일 소스.
        //   두 성격이 다른 데이터가 한 슬롯에 섞여 상태창에 순간 속마음이 노출되던 버그의 수정.
    }

    /**
     * 마지막 씬의 speaker 이름 → 캐릭터 ID 매핑.
     * V2 응답 DTO {@code currentSpeaker} 값으로 사용. 화자가 null이면 null 반환 (AMBIENT).
     */
    private Long resolveSpeakerIdByName(ChatRoom room, AiJsonOutputV2.SceneV2 lastScene) {
        if (lastScene == null || lastScene.speaker() == null || lastScene.speaker().isBlank()) {
            return null;
        }
        return heroineRepository.findByChatRoom_Id(room.getId()).stream()
            .filter(h -> h.getCharacter() != null && h.getCharacter().getName() != null)  // [Phase 7-V2 Pivot Fix] null 방어
            .filter(h -> h.getCharacter().getName().equals(lastScene.speaker()))
            .map(h -> h.getCharacter().getId())
            .findFirst()
            .orElse(null);
    }

    private StoryV2SendResponse buildSendChatResponseV2(ChatRoom room, ParsedV2Result parsed,
                                                        Long lastSpeakerId, boolean effectiveSecretMode) {
        // [E-2] V2 전용 응답 DTO로 전환 — V1 SendChatResponse 재사용 중단.
        //   구 A-1(언박싱 NPE)의 근본 원인이던 primitive int(currentAffection/bpm)가 DTO에서 사라졌으므로
        //   coalesce 방어가 불필요해졌고, 같은 클래스의 버그가 구조적으로 재발 불가능하다.
        //   V2 프론트는 final_result에서 scenes/dialogueOptions/topicConcluded/locationTransition만 읽고
        //   화자 스탯·관계·bpm은 방 재조회로 갱신하므로, 스탯 스냅샷을 SSE에 실을 필요가 없다.
        //   (lastSpeakerId/effectiveSecretMode 파라미터는 호출부 시그니처 호환을 위해 유지 — 본문 미사용)
        return new StoryV2SendResponse(
            room.getId(),
            parsed.sceneResponses(),         // 모든 씬 (4~5개)
            room.isTopicConcluded(),
            null,                            // locationTransition — sendFinalResult에서 주입
            parsed.aiOutput().dialogueOptions(),  // V2 디렉터 선택지 (chip UI)
            false,                           // hasInnerThought — sendFinalResult에서 주입
            null,                            // assistantLogId — sendFinalResult에서 주입
            null                             // statDeltas — sendFinalResult에서 주입 (docs/70 M-15)
        );
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  알림 / 동적 배경
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    private void processOffscreenNotifications(ChatRoom room, ParsedV2Result parsed) {
        AiJsonOutputV2 ai = parsed.aiOutput();

        // [E-4.13 후속 · 적대적 검토] ★ 응답 마킹을 **생성보다 먼저** 한다.
        //   순서가 반대면, 같은 턴에 만들어진 알림이 곧바로 respondedAt으로 덮인다
        //   (processDirectorOutput은 발신자가 오프스크린인지 검사하지 않아, 이번 턴에 말한 캐릭터가
        //    알림을 내는 조합이 실제로 성립한다). 종전 조회는 readAt만 봐서 그래도 토스트가 떴는데,
        //   배치 4가 respondedAt 필터를 넣으면서 그 알림이 **한 번도 노출되지 않게** 됐다 —
        //   내가 만든 회귀다. '이번 턴 화자가 응답한 것'은 이번 턴 **이전**의 알림이라는 뜻이므로
        //   마킹을 앞으로 옮기는 것이 의미상으로도 맞다.
        Set<Long> speakerIds = collectSpokeSpeakerIds(room, ai);
        for (Long charId : speakerIds) {
            notificationService.markRespondedByCharacter(room.getId(), charId);
        }

        if (ai.hasIncomingMessages()) {
            List<OffscreenNotificationService.IncomingMessage> msgs = ai.incomingMessages().stream()
                .map(m -> new OffscreenNotificationService.IncomingMessage(m.fromCharacterId(), m.content()))
                .toList();
            notificationService.processDirectorOutput(room, msgs);
        }
    }

    /** 응답의 모든 씬에서 대사한 캐릭터 ID 수집 (중복 제거). */
    private Set<Long> collectSpokeSpeakerIds(ChatRoom room, AiJsonOutputV2 ai) {
        if (ai.scenes() == null) return Set.of();
        // [Phase 7-V2 Pivot Fix] character/name null 방어
        Map<String, Long> idByName = heroineRepository.findByChatRoom_Id(room.getId()).stream()
            .filter(h -> h.getCharacter() != null && h.getCharacter().getName() != null)
            .collect(Collectors.toMap(h -> h.getCharacter().getName(), h -> h.getCharacter().getId(), (a, b) -> a));
        Set<Long> ids = new LinkedHashSet<>();
        for (AiJsonOutputV2.SceneV2 s : ai.scenes()) {
            if (s.speaker() == null || s.speaker().isBlank()) continue;
            Long id = idByName.get(s.speaker());
            if (id != null) ids.add(id);
        }
        return ids;
    }

    /**
     * 동적 배경은 *마지막 씬의 new_dynamic_location* 기준.
     * 같은 응답에서 여러 씬이 location을 바꾸는 경우는 드물지만, 최종 위치가 가장 늦은 씬에 있다고 본다.
     */
    private LocationTransition processDynamicBackground(ChatRoom room,
                                                        ParsedV2Result parsed) {
        AiJsonOutputV2.SceneV2 lastWithLoc = null;
        if (parsed.aiOutput().scenes() != null) {
            for (int i = parsed.aiOutput().scenes().size() - 1; i >= 0; i--) {
                AiJsonOutputV2.SceneV2 s = parsed.aiOutput().scenes().get(i);
                if (s.hasNewDynamicLocation()) { lastWithLoc = s; break; }
            }
        }
        if (lastWithLoc == null) {
            // [2026-07-30 P2 정적-우선 배선] 신규 동적 장소가 없으면 location_change(시드 장소 이동) 브리지
            return processStaticLocationBackground(room, parsed);
        }
        AiJsonOutputV2.NewDynamicLocation loc = lastWithLoc.newDynamicLocation();
        if (loc.name() == null || loc.name().isBlank()) return null;

        // 같은 canonical_key 이면 transition 생략 (V1 hotfix 패턴)
        if (room.getCurrentDynamicCanonicalKey() != null
            && loc.hasCanonicalKey()
            && room.getCurrentDynamicCanonicalKey().equals(loc.canonicalKey())) {
            log.info("🛡️ [V2-BG-GUARD] Same canonical_key — transition suppressed | roomId={}", room.getId());
            return null;
        }

        String timeOfDay = mapDayPartToTimeOfDay(room.getCurrentDayPart());
        String canonicalKey = loc.hasCanonicalKey() ? loc.canonicalKey() : null;
        Long charContextId = resolveSpeakerIdByName(room, lastWithLoc);
        if (charContextId == null) charContextId = 0L;  // 시스템

        BackgroundGenerationService.BackgroundResult bg = backgroundGenerationService.resolveBackground(
            loc.name(), canonicalKey, loc.description(), timeOfDay, charContextId);

        LocationTransition transition;
        if (bg.cacheHit()) {
            transition = LocationTransition.cached(loc.name(), bg.imageUrl());
        } else {
            transition = LocationTransition.generating(loc.name(), bg.cacheHash());
            // [블록 B 리뷰픽스 P1] 배경 트랙도 게이트 경유(resolveSecretMode) — raw 플래그 금지
            backgroundGenerationService.generateBackgroundAsync(
                loc.name(), canonicalKey, loc.description(), timeOfDay, charContextId,
                room.getWorld(), resolveSecretMode(room));
        }

        // 영속화
        final String bgUrlToStore = bg.cacheHit() ? bg.imageUrl() : null;
        final String nameToStore = loc.name();
        final String keyToStore = canonicalKey;
        try {
            txTemplate.execute(status -> {
                ChatRoom bgRoom = chatRoomRepository.findById(room.getId()).orElse(null);
                if (bgRoom != null) {
                    if (bgUrlToStore != null) {
                        bgRoom.updateDynamicBackground(nameToStore, keyToStore, bgUrlToStore);
                    } else {
                        bgRoom.updateDynamicLocationName(nameToStore, keyToStore);
                    }
                }
                return null;
            });
        } catch (Exception e) {
            log.warn("[V2-BG] persist failed (non-blocking): {}", e.getMessage());
        }
        cacheService.evictRoomInfo(room.getId());
        return transition;
    }

    private String mapDayPartToTimeOfDay(DayPart dp) {
        if (dp == null) return "DAY";
        return dp.toBackgroundTimeOfDay().name();
    }

    /**
     * [2026-07-30 P2 정적-우선 배선] 시드 Key Location 간 이동(location_change)의 배경 브리지.
     *
     * <p>기획(정적 우선 + 신규 장소만 동적)의 '정적-우선 절반'이 미배선이던 문제 수정(docs/07 §C):
     * 프롬프트 운용규칙은 시드 장소 이동을 location_change로만 강제하는데, 기존 코드는
     * new_dynamic_location만 배경을 만들어 큐레이션 장소(TEAHOUSE·GARDEN 등)는 배경이 안 떴다.
     *
     * <p>canonical key는 LLM 자유텍스트가 아니라 <b>결정론 키({WORLD}__{LOCATION_KEY})</b> —
     * 최초 1회 생성 후 영구 캐시(기존 자유텍스트 키의 적중률 0% 문제 동시 해결).
     * timeOfDay가 해시에 포함되므로 DAY/NIGHT 변형은 자연히 별도 생성·캐시된다.
     */
    private LocationTransition processStaticLocationBackground(ChatRoom room, ParsedV2Result parsed) {
        String locationKey = latestLocationChangeKey(parsed.aiOutput());
        if (locationKey == null) return null;
        // [에픽 A] UGC 월드 방 — 장소 대표 배경(빌더 확정본) 직서빙
        if (room.isUgcWorldStory()) {
            return processUgcStaticLocationBackground(room, locationKey);
        }
        if (room.getWorld() == null) return null;
        com.spring.aichat.domain.enums.WorldId worldId = room.getWorld().getId();

        com.spring.aichat.domain.world.WorldLocation loc = worldLocationRepository
            .findByWorldIdAndLocationKey(worldId, locationKey).orElse(null);
        if (loc == null) {
            // 미시드 키(유령 장소) — 조용히 무시. 루틴 시더 무검증 삽입 전례가 있어 방어적으로.
            log.debug("[V2-BG-STATIC] 미시드 location_change 키 무시: {} ({})", locationKey, worldId);
            return null;
        }

        String canonicalKey = worldId.name() + "__" + loc.getLocationKey();
        if (canonicalKey.equals(room.getCurrentDynamicCanonicalKey())) return null; // 동일 장소 재진입

        String timeOfDay = mapDayPartToTimeOfDay(room.getCurrentDayPart());
        String description = (loc.getDescription() != null && !loc.getDescription().isBlank())
            ? loc.getDescription() : loc.getDisplayName();

        BackgroundGenerationService.BackgroundResult bg = backgroundGenerationService.resolveBackground(
            loc.getDisplayName(), canonicalKey, description, timeOfDay, 0L);

        LocationTransition transition;
        if (bg.cacheHit()) {
            transition = LocationTransition.cached(loc.getDisplayName(), bg.imageUrl());
        } else {
            transition = LocationTransition.generating(loc.getDisplayName(), bg.cacheHash());
            // [블록 B 리뷰픽스 P1] 배경 트랙도 게이트 경유(resolveSecretMode) — raw 플래그 금지
            backgroundGenerationService.generateBackgroundAsync(
                loc.getDisplayName(), canonicalKey, description, timeOfDay, 0L,
                room.getWorld(), resolveSecretMode(room));
        }

        final String bgUrlToStore = bg.cacheHit() ? bg.imageUrl() : null;
        try {
            txTemplate.execute(status -> {
                ChatRoom bgRoom = chatRoomRepository.findById(room.getId()).orElse(null);
                if (bgRoom != null) {
                    if (bgUrlToStore != null) {
                        bgRoom.updateDynamicBackground(loc.getDisplayName(), canonicalKey, bgUrlToStore);
                    } else {
                        bgRoom.updateDynamicLocationName(loc.getDisplayName(), canonicalKey);
                    }
                }
                return null;
            });
        } catch (Exception e) {
            log.warn("[V2-BG-STATIC] persist failed (non-blocking): {}", e.getMessage());
        }
        cacheService.evictRoomInfo(room.getId());
        log.info("[V2-BG-STATIC] 정적 장소 배경 브리지: roomId={} key={} hit={}",
            room.getId(), canonicalKey, bg.cacheHit());
        return transition;
    }

    /** 응답 씬 역순 탐색 — 가장 마지막 location_change의 locationKey (없으면 null). */
    private String latestLocationChangeKey(AiJsonOutputV2 ai) {
        if (ai.scenes() == null) return null;
        for (int i = ai.scenes().size() - 1; i >= 0; i--) {
            AiJsonOutputV2.SceneV2 s = ai.scenes().get(i);
            if (s.hasLocationChange()) return s.locationChange();
        }
        return null;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  Post-processing
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    @Async
    public void triggerPostProcessing(Long roomId, Long userId, long currentTurnCount,
                                      AiJsonOutputV2 aiOutput) {
        try {
            AiJsonOutputV2.MemoryDelta delta = aiOutput.memoryDelta();
            if (delta == null) return;

            // World-level 메모리 — 10턴마다 압축
            if (delta.hasWorld() && currentTurnCount % 10 == 0) {
                memoryService.summarizeAndSaveMemory(roomId, userId);
            }

            // 캐릭터별 메모리 — 각 (room, character)에 대해 누적
            if (delta.hasCharacterMemories()) {
                for (Map.Entry<String, String> e : delta.byCharacter().entrySet()) {
                    Long charId;
                    try { charId = Long.parseLong(e.getKey()); }
                    catch (NumberFormatException ex) { continue; }
                    // [TODO — Phase 7 폴리싱]
                    // 현재는 N=10마다 직접 LLM 압축 호출 (간소). 향후 in-memory buffer로 누적 → 일괄 압축.
                    if (currentTurnCount % 10 == 0) {
                        heroineMemoryService.summarizeAndSave(
                            roomId, charId, userId,
                            List.of(e.getValue()), (int) currentTurnCount, "STORY_V2");
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[V2-POST] post-processing failed (non-blocking): {}", e.getMessage());
        }
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  공통 헬퍼
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    private boolean resolveSecretMode(ChatRoom room) {
        if (!room.isSecretModeActive()) return false;
        // [에픽 A] UGC 월드 방(world==null)은 시크릿 불허 확정 — 게이트 소실 방지 널가드 겸 정책
        if (room.getWorld() == null) return false;
        if (!room.getWorld().isSecretAllowed()) return false;
        return secretModeService.canAccessSecretMode(room.getUser());
    }

    /**
     * [2026-07-31 에픽 A] UGC 월드 STORY 접근 재검증 — V1 {@code blockIfUgcInaccessible}의 V2판.
     * 캐릭터 철회(PRIVATE 회귀)·월드 재잠금(수정 시 reviewStatus NONE 리셋) 이후의 기존 방
     * 우회 접근을 매 SSE 진입에서 차단한다(메시지·오프닝 공용). 소유자 본인 방은 항상 통과.
     *
     * @return true면 차단됨(SSE 에러 전송 완료) — 호출측은 즉시 return
     */
    private boolean blockIfUgcStoryInaccessible(ChatRoom room, SseEmitter emitter) {
        if (!room.isUgcWorldStory()) return false;
        Long userId = room.getUser().getId();

        com.spring.aichat.domain.ugc.UgcWorld world =
            ugcWorldRepository.findById(room.getUgcWorldId()).orElse(null);
        if (world == null) {
            sendSseError(emitter, "WORLD_UNAVAILABLE", "이 세계관은 더 이상 이용할 수 없어요.");
            return true;
        }
        if (!world.isOwnedBy(userId)
            && world.getReviewStatus() != com.spring.aichat.domain.ugc.WorldReviewStatus.APPROVED) {
            sendSseError(emitter, "WORLD_UNAVAILABLE", "이 세계관은 더 이상 이용할 수 없어요.");
            return true;
        }

        boolean anyBlocked = heroineRepository.findByChatRoom_Id(room.getId()).stream()
            .map(h -> h.getCharacter())
            .filter(java.util.Objects::nonNull)
            .anyMatch(c -> c.isUgc() && !c.isAccessibleBy(userId));
        if (anyBlocked) {
            sendSseError(emitter, "CHARACTER_UNAVAILABLE", "이 캐릭터는 더 이상 대화할 수 없어요.");
            return true;
        }
        return false;
    }

    /**
     * [2026-07-31 에픽 A] UGC 월드 방의 location_change 배경 — 장소 대표 배경 직서빙.
     * 공식 정적 브리지와 달리 생성 경로가 없다(대표 배경은 빌더에서 확정 — 미보유/생성중 장소는 무시).
     */
    private LocationTransition processUgcStaticLocationBackground(ChatRoom room, String locationKey) {
        com.spring.aichat.domain.ugc.UgcWorldLocation loc = ugcWorldLocationRepository
            .findByUgcWorldIdAndLocationKey(room.getUgcWorldId(), locationKey).orElse(null);
        if (loc == null || !loc.isActive()
            || loc.getBackgroundUrl() == null || loc.getBackgroundUrl().isBlank()) {
            return null;
        }

        String canonicalKey = "UGCW_" + room.getUgcWorldId() + "__" + loc.getLocationKey();
        if (canonicalKey.equals(room.getCurrentDynamicCanonicalKey())) return null; // 동일 장소 재진입

        LocationTransition transition = LocationTransition.cached(loc.getDisplayName(), loc.getBackgroundUrl());
        try {
            txTemplate.execute(status -> {
                ChatRoom bgRoom = chatRoomRepository.findById(room.getId()).orElse(null);
                if (bgRoom != null) {
                    bgRoom.updateDynamicBackground(loc.getDisplayName(), canonicalKey, loc.getBackgroundUrl());
                }
                return null;
            });
        } catch (Exception e) {
            log.warn("[V2-BG-UGC] persist failed (non-blocking): {}", e.getMessage());
        }
        cacheService.evictRoomInfo(room.getId());
        log.info("[V2-BG-UGC] UGC 장소 배경 직서빙: roomId={} key={}", room.getId(), canonicalKey);
        return transition;
    }

    private String persistAssistantLog(Long roomId, ParsedV2Result parsed,
                                       java.util.List<com.spring.aichat.domain.chat.TurnStatDelta> statDeltas) {
        AiJsonOutputV2.SceneV2 lastScene = parsed.aiOutput().lastScene();
        String innerThought = lastScene != null ? lastScene.innerThought() : null;
        if (innerThought != null && innerThought.isBlank()) innerThought = null;

        // [Bug-Restore] dialogue_options 영속화 — 새로고침/재진입 시 복원용 (빈 리스트는 null로 절약).
        String dialogueOptionsJson = null;
        java.util.List<String> opts = parsed.aiOutput().dialogueOptions();
        if (opts != null && !opts.isEmpty()) {
            try { dialogueOptionsJson = objectMapper.writeValueAsString(opts); }
            catch (Exception e) { log.warn("[V2-CHAT-LOG] dialogue_options serialize failed: {}", e.getMessage()); }
        }
        ChatLogDocument doc = ChatLogDocument.assistantWithThought(
            roomId, parsed.cleanJson(), parsed.combinedContent(),
            parsed.lastEmotion(), null, innerThought, parsed.scenesJson(), dialogueOptionsJson);
        doc.attachStatDeltas(statDeltas);   // [docs/70 M-15]
        ChatLogDocument saved = chatLogPersister.saveWithRetry(doc);
        if (saved != null) return saved.getId();

        log.error("⚠️ [V2-CHAT-LOG] ASSISTANT_LOG_PERSIST_FAILED | roomId={}", roomId);
        return null;
    }

    private void sendFinalResult(SseEmitter emitter, StoryV2SendResponse response,
                                 boolean hasInnerThought, String assistantLogId,
                                 LocationTransition locationTransition,
                                 java.util.List<com.spring.aichat.domain.chat.TurnStatDelta> statDeltas) {
        try {
            // [E-2] V2 전용 DTO 재구성 — locationTransition/hasInnerThought/assistantLogId만 이 시점에 주입.
            //   JSON 키(scenes/dialogueOptions/topicConcluded/locationTransition)는 그대로라 프론트 무수정.
            StoryV2SendResponse finalResponse = new StoryV2SendResponse(
                response.roomId(),
                response.scenes(),
                response.topicConcluded(),
                locationTransition,
                response.dialogueOptions(),
                hasInnerThought,
                assistantLogId,
                com.spring.aichat.domain.chat.TurnStatDelta.withoutSecret(statDeltas));
            ttsService.onResponse(response.roomId(), assistantLogId);
            emitter.send(SseEmitter.event().name("final_result")
                .data(objectMapper.writeValueAsString(finalResponse)));
        } catch (Exception e) {
            log.warn("[V2-SSE] final_result send failed: {}", e.getMessage());
        }
    }

    private void sendSseError(SseEmitter emitter, String errorCode, String message) {
        try {
            emitter.send(SseEmitter.event().name("error")
                .data(Map.of("errorCode", errorCode, "message", message)));
            emitter.complete();
        } catch (Exception ignored) {}
    }

    /** [D-1.4] TX-1 차감의 free/paid 분할을 그대로 되돌린다 — 총액 환불은 유료분을 free로 흡수시켰다. */
    void compensateEnergy(Long userId, EnergySplit charge, String username) {
        try {
            txTemplate.execute(status -> {
                User user = userRepository.findById(userId)
                    .orElseThrow(() -> new NotFoundException("User not found"));
                user.refundEnergy(charge);
                userRepository.save(user);
                return null;
            });
        } catch (Exception e) {
            log.error("⚠️ [V2-COMP] energy refund failed | userId={}", userId, e);
        }
        cacheService.evictUserProfile(username);
    }

    void compensateFullRollback(RollbackContext ctx) {
        if (ctx.savedUserLogId() != null) {
            try { chatLogRepository.deleteById(ctx.savedUserLogId()); }
            catch (Exception e) { log.warn("[V2-ROLLBACK] log delete failed: {}", e.getMessage()); }
        }
        // 오프닝 경로는 energy=ZERO → refundEnergy 내부 가드로 no-op (프로필 캐시 evict는 항상 수행).
        compensateEnergy(ctx.userId(), ctx.energy(), ctx.username());
    }

    /**
     * [E-1 A-2] 영속 scenesJson에 *권위적 isSystem* 플래그를 baking.
     *
     * <p>시스템 씬(speaker가 null/blank이거나 히로인 명단에 없는 화자)을 백엔드에서 확정해 저장하므로,
     * 새로고침 시 프론트가 "이름 매칭 휴리스틱"(단일 characterName 비교)에 의존하지 않고도
     * 결정적으로 시스템/히로인을 구분한다. (heroines state 로드 타이밍과 무관)
     *
     * <p>스키마(프론트 {@code expandLogWithScenes}가 소비): speaker / narration / dialogue / emotion / isSystem.
     * 시스템 씬은 speaker=null로 명시 저장 → 가짜 이름("캐릭터"/"null") 노출 불가능.
     * 기존 로그(isSystem 없음)는 프론트가 speaker 유무로 폴백 — 하위 호환.
     */
    private String buildScenesJson(List<SceneResponse> scenes, Set<String> heroineNames) {
        try {
            List<Map<String, Object>> out = new ArrayList<>();
            for (SceneResponse s : scenes) {
                // [D-4] 화자 3축 — system은 *화자 null/blank일 때만*. NPC·히로인은 speaker 보존(대사·이름 유지).
                boolean blank = s.speaker() == null || s.speaker().isBlank();
                boolean isNpc = !blank && !heroineNames.contains(s.speaker().trim());
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("speaker", blank ? null : s.speaker());
                m.put("narration", s.narration());
                m.put("dialogue", s.dialogue());
                m.put("emotion", s.emotion() != null ? s.emotion().name() : null);
                m.put("isSystem", blank);
                m.put("isNpc", isNpc);
                // [2026-08-07 리플레이] 씬 컨텍스트 보존(additive) — 과거 씬 재현 시 복장·장소·
                // 시간 복원용. 레거시 로그(필드 없음)는 프론트가 현재값 폴백.
                if (s.expressionId() != null) m.put("expressionId", s.expressionId());
                if (s.expressionImageUrl() != null) m.put("expressionImageUrl", s.expressionImageUrl());
                if (s.location() != null) m.put("location", s.location());
                if (s.time() != null) m.put("time", s.time());
                if (s.outfit() != null) m.put("outfit", s.outfit());
                if (s.bgmMode() != null) m.put("bgmMode", s.bgmMode());
                out.add(m);
            }
            return objectMapper.writeValueAsString(out);
        } catch (Exception e) {
            return "[]";
        }
    }

    private DayPart parseDayPart(String s) {
        if (s == null) return null;
        try { return DayPart.valueOf(s.trim().toUpperCase()); }
        catch (Exception e) { return null; }
    }
}
