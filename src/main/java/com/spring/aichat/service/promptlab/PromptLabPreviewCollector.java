package com.spring.aichat.service.promptlab;

import com.spring.aichat.domain.character.Character;
import com.spring.aichat.domain.chat.ChatRoom;
import com.spring.aichat.domain.chat.ChatRoomRepository;
import com.spring.aichat.domain.enums.ChatMode;
import com.spring.aichat.domain.heroine.ChatRoomHeroine;
import com.spring.aichat.domain.heroine.ChatRoomHeroineRepository;
import com.spring.aichat.domain.user.User;
import com.spring.aichat.dto.openai.OpenAiMessage;
import com.spring.aichat.exception.BusinessException;
import com.spring.aichat.exception.ErrorCode;
import com.spring.aichat.security.PromptInjectionGuard;
import com.spring.aichat.service.prompt.CharacterPromptAssembler;
import com.spring.aichat.service.prompt.StoryDirectorPromptAssemblerV2;
import com.spring.aichat.service.prompt.fragment.PromptFragment;
import com.spring.aichat.service.prompt.fragment.PromptFragments;
import com.spring.aichat.service.prompt.legacy.LegacyCharacterPromptAssembler;
import com.spring.aichat.service.prompt.legacy.LegacyStoryDirectorPromptAssemblerV2;
import com.spring.aichat.service.story.ChatStreamServiceV2;
import com.spring.aichat.service.stream.ChatStreamService;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * [프롬프트 실험실 1c · docs/67 §4 "턴 입력 스냅샷 수집기"] 미리보기·시험·게이트 dry-run용 <b>읽기 전용</b> 수집기.
 *
 * <p>턴 함수(ChatStreamService·V2의 send/스트림 흐름)는 부르지 않는다 — 그쪽은 유저 메시지 저장·에너지 차감·1회용 값 소비·
 * 스토리 위치 갱신 같은 부수효과가 있다. 여기서 쓰는 것은 모두 읽기다:
 * 조립기의 {@code fragments()}·{@code axes()}(읽기 전용 — 0c/1a 계약), 서비스의 {@code labPreviewMessages*}·{@code labOpenThreads}
 * (대화 기록·서사 스레드 조회만), 방·히로인 조회. 호출부는 읽기 전용 트랜잭션 안에서 부른다(실수로 엔티티를 바꿔도 flush되지 않는다).
 *
 * <p>차이: RAG 장기 기억은 조회하지 않는다(외부 임베딩 호출) — v1.memory·v2.memory 블록의 기억 부분은 비어 있다.
 * 시크릿·부스트는 요청한 칸이 정한다 — 단 미리보기·시험은 칸의 시크릿 여부가 방의 시크릿 실효 상태({@link #effectiveSecret})와 같아야 한다
 * (서비스가 400으로 막는다, 리뷰 중-3). 게이트 dry-run은 외부 호출이 없어 두 변형을 다 조립한다.
 */
@Component
public class PromptLabPreviewCollector {

    /** 표본 dry-run 방 수(모드별 최근 활성). */
    public static final int SAMPLE_ROOMS = 15;
    static final String MASK_NICKNAME = "⟦닉네임⟧";
    static final String MASK_PERSONA = "⟦페르소나⟧";

    private final ChatRoomRepository chatRoomRepository;
    private final ChatRoomHeroineRepository heroineRepository;
    private final CharacterPromptAssembler v1;
    private final StoryDirectorPromptAssemblerV2 v2;
    private final ObjectProvider<ChatStreamService> v1Service;
    private final ObjectProvider<ChatStreamServiceV2> v2Service;
    private final PromptInjectionGuard injectionGuard;
    private final EntityManager em;
    /** [1단계 수리 · 리뷰 중-2] 동결 오라클(0단계 섀도와 같은 빈) — 게이트가 빈 설정 렌더와 바이트 비교한다. null이면 오라클 대조 불가. */
    private final LegacyCharacterPromptAssembler legacyV1;
    private final LegacyStoryDirectorPromptAssemblerV2 legacyV2;

    /** 테스트용 — 오라클 없음(게이트 오라클 대조는 미측정 = 실패). */
    public PromptLabPreviewCollector(ChatRoomRepository chatRoomRepository, ChatRoomHeroineRepository heroineRepository,
                                     CharacterPromptAssembler v1, StoryDirectorPromptAssemblerV2 v2,
                                     ObjectProvider<ChatStreamService> v1Service, ObjectProvider<ChatStreamServiceV2> v2Service,
                                     PromptInjectionGuard injectionGuard, EntityManager em) {
        this(chatRoomRepository, heroineRepository, v1, v2, v1Service, v2Service, injectionGuard, em, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PromptLabPreviewCollector(ChatRoomRepository chatRoomRepository, ChatRoomHeroineRepository heroineRepository,
                                     CharacterPromptAssembler v1, StoryDirectorPromptAssemblerV2 v2,
                                     ObjectProvider<ChatStreamService> v1Service, ObjectProvider<ChatStreamServiceV2> v2Service,
                                     PromptInjectionGuard injectionGuard, EntityManager em,
                                     LegacyCharacterPromptAssembler legacyV1, LegacyStoryDirectorPromptAssemblerV2 legacyV2) {
        this.chatRoomRepository = chatRoomRepository;
        this.heroineRepository = heroineRepository;
        this.v1 = v1;
        this.v2 = v2;
        this.v1Service = v1Service;
        this.v2Service = v2Service;
        this.injectionGuard = injectionGuard;
        this.em = em;
        this.legacyV1 = legacyV1;
        this.legacyV2 = legacyV2;
    }

    /**
     * 조립 입력 1벌(방·칸·변형). {@code defaults}는 코드 경로 조각(= 서버 기본 구성). {@code openThreads}는 STORY 오라클 렌더용
     * (조립기와 같은 값).
     */
    public record Input(String mode, ChatRoom room, boolean secret, boolean opening, Long speakerId,
                        List<PromptFragment> defaults, Set<String> axes, Function<String, Map<String, String>> vars,
                        List<String> openThreads) {
        public Input(String mode, ChatRoom room, boolean secret, boolean opening, Long speakerId,
                     List<PromptFragment> defaults, Set<String> axes, Function<String, Map<String, String>> vars) {
            this(mode, room, secret, opening, speakerId, defaults, axes, vars, List.of());
        }
    }

    /** 방 → 실험실 모드. 극장 방은 실험실 범위 밖(항상 코드 경로)이라 null. */
    public static String modeOf(ChatRoom room) {
        if (room == null || room.getChatMode() == null) return null;
        return switch (room.getChatMode()) {
            case STORY -> PromptLabCatalog.STORY;
            case SANDBOX -> PromptLabCatalog.FREE;
            case THEATER -> null;
        };
    }

    public ChatRoom loadRoom(Long roomId) {
        if (roomId == null) throw new BusinessException(ErrorCode.BAD_REQUEST, "roomId 필요");
        return chatRoomRepository.findById(roomId)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "방 없음: " + roomId));
    }

    /** 모드별 최근 활성 방(표본 dry-run). 극장 방 제외. */
    public List<ChatRoom> sampleRooms(String mode, int limit) {
        ChatMode chatMode = PromptLabCatalog.STORY.equals(mode) ? ChatMode.STORY
            : PromptLabCatalog.FREE.equals(mode) ? ChatMode.SANDBOX : null;
        if (chatMode == null) return List.of();
        // [docs/73] 「만약에」 가정 방(sim_parent_room_id 있음)은 표본에서 뺀다 — 아래 liveTestRoom 후보 쿼리도 같다.
        return em.createQuery("select r from ChatRoom r where r.chatMode = :m and r.simParentRoomId is null order by r.lastActiveAt desc nulls last, r.id desc",
                ChatRoom.class)
            .setParameter("m", chatMode)
            .setMaxResults(limit)
            .getResultList();
    }

    /**
     * 조립 입력 수집(읽기 전용). STORY의 기본 화자 = 방의 첫 히로인(요청이 정하지 않으면).
     *
     * @param speakerId STORY 현재 화자(null = 첫 히로인)
     */
    public Input collect(String mode, ChatRoom room, boolean secret, boolean opening, Long speakerId) {
        if (PromptLabCatalog.FREE.equals(mode)) {
            Character character = room.getCharacter();
            User user = room.getUser();
            List<PromptFragment> defaults = v1.fragments(character, room, user, "", secret);
            Set<String> axes = v1.axes(character, room, user, "", secret);
            return new Input(mode, room, secret, false, null, defaults, axes,
                PromptLabAssembler.freeVariables(character, room));
        }
        if (PromptLabCatalog.STORY.equals(mode)) {
            User user = room.getUser();
            Long speaker = speakerId != null ? speakerId : firstHeroine(room);
            List<String> threads = openThreads(room);
            List<PromptFragment> defaults = v2.fragments(room, user, speaker, "", secret, opening, threads);
            Set<String> axes = v2.axes(room, user, speaker, "", secret, opening, threads);
            Map<String, String> vars = v2.templateVariables(room, user);
            return new Input(mode, room, secret, opening, speaker, defaults, axes, id -> vars, threads);
        }
        throw new BusinessException(ErrorCode.BAD_REQUEST, mode + "는 이 수집기 대상이 아니다(극장 배치는 TheaterLabInputs)");
    }

    /**
     * [1단계 수리 · 리뷰 중-2] 같은 입력으로 동결 오라클(Legacy*)을 렌더한 그룹별 system 텍스트 — 0단계 섀도 대조와 같은 호출
     * ({@code PromptShadowComparator.compareFree/compareStory}). 읽기 전용. 오라클 빈이 없으면 {@link IllegalStateException}.
     */
    public LinkedHashMap<String, String> oracle(Input in) {
        LinkedHashMap<String, String> m = new LinkedHashMap<>();
        if (PromptLabCatalog.FREE.equals(in.mode())) {
            if (legacyV1 == null) throw new IllegalStateException("동결 오라클(LegacyCharacterPromptAssembler) 없음");
            ChatRoom room = in.room();
            var p = legacyV1.assembleSystemPrompt(room.getCharacter(), room, room.getUser(), "", in.secret());
            m.put(CharacterPromptAssembler.GROUP_STATIC, p.staticRules());
            m.put(CharacterPromptAssembler.GROUP_DYNAMIC, p.dynamicRules());
            m.put(CharacterPromptAssembler.GROUP_OUTPUT, p.outputFormat());
            return m;
        }
        if (PromptLabCatalog.STORY.equals(in.mode())) {
            if (legacyV2 == null) throw new IllegalStateException("동결 오라클(LegacyStoryDirectorPromptAssemblerV2) 없음");
            ChatRoom room = in.room();
            var p = legacyV2.assemble(room, room.getUser(), in.speakerId(), "", in.secret(), in.opening(),
                in.openThreads() == null ? List.of() : in.openThreads());
            m.put(StoryDirectorPromptAssemblerV2.GROUP_STATIC, p.staticPart());
            m.put(StoryDirectorPromptAssemblerV2.GROUP_DYNAMIC, p.dynamicPart());
            return m;
        }
        throw new IllegalStateException(in.mode() + "는 오라클 대조 대상이 아니다");
    }

    /**
     * [1단계 수리 · 리뷰 중-3] 이 방의 시크릿 실효 상태 — 운영 턴과 같은 판정(V1·V2 서비스의 resolveSecretMode). 읽기 전용.
     * 서비스 빈이 없으면 판정할 수 없으니 예외(호출부는 400/실패로 다룬다 — 모르는 채로 Claude 칸을 허용하지 않는다).
     */
    public boolean effectiveSecret(String mode, ChatRoom room) {
        if (PromptLabCatalog.FREE.equals(mode)) return v1Service.getObject().labEffectiveSecret(room);
        if (PromptLabCatalog.STORY.equals(mode)) return v2Service.getObject().labEffectiveSecret(room);
        throw new IllegalStateException(mode + "는 시크릿 실효 판정 대상이 아니다");
    }

    /** 게이트 실제 프롬프트 시험의 표본 방 후보 수(최근 활성순). */
    public static final int LIVE_SAMPLE_CANDIDATES = 50;

    /**
     * [1단계 수리 · 리뷰 상-1] 게이트 실제 프롬프트 시험용 표본 방 — 시크릿 실효 상태가 {@code secret}인 가장 최근 활성 방(극장 제외).
     * 시크릿 방은 방 플래그가 켜진 방 중에서 실효 판정(접근권·월드 허용)까지 통과한 방만. 없으면 null.
     */
    public ChatRoom liveTestRoom(String mode, boolean secret) {
        ChatMode chatMode = PromptLabCatalog.STORY.equals(mode) ? ChatMode.STORY
            : PromptLabCatalog.FREE.equals(mode) ? ChatMode.SANDBOX : null;
        if (chatMode == null) return null;
        List<ChatRoom> candidates = em.createQuery("select r from ChatRoom r where r.chatMode = :m and r.simParentRoomId is null and r.secretModeActive = "
                    + (secret ? "true" : "false") + " order by r.lastActiveAt desc nulls last, r.id desc", ChatRoom.class)
            .setParameter("m", chatMode)
            .setMaxResults(LIVE_SAMPLE_CANDIDATES)
            .getResultList();
        for (ChatRoom r : candidates) {
            try {
                if (effectiveSecret(mode, r) == secret) return r;
            } catch (RuntimeException ignored) {
                // 판정 못 하는 방(캐릭터 없음 등)은 건너뛴다
            }
        }
        return null;
    }

    private Long firstHeroine(ChatRoom room) {
        return heroineRepository.findByChatRoom_Id(room.getId()).stream()
            .map(ChatRoomHeroine::getCharacter).filter(Objects::nonNull)
            .map(Character::getId).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
    }

    private List<String> openThreads(ChatRoom room) {
        ChatStreamServiceV2 s = v2Service.getIfAvailable();
        return s == null ? List.of() : s.labOpenThreads(room.getId());
    }

    /** 조각 목록 → 그룹별 system 텍스트(모드의 그룹 순서). */
    public static LinkedHashMap<String, String> join(String mode, List<PromptFragment> fragments) {
        LinkedHashMap<String, String> m = new LinkedHashMap<>();
        for (String g : PromptLabCatalog.mode(mode).groups()) m.put(g, PromptFragments.join(fragments, g));
        return m;
    }

    /**
     * 시험 호출 메시지 — 운영 턴과 같은 메시지 조립부(서비스의 대화 기록 조립, 읽기 전용)에 이번 메시지를 유저 턴으로 넣는다.
     * V1: [M1, 대화 기록…, 유저 메시지, D, O] / V2: [M1, M2, 대화 기록…, 유저 메시지].
     */
    public List<OpenAiMessage> messages(Input in, Map<String, String> groups, String cachePolicy, String userMessage) {
        ChatRoom room = in.room();
        List<OpenAiMessage> msgs;
        if (PromptLabCatalog.FREE.equals(in.mode())) {
            ChatStreamService s = v1Service.getObject();
            msgs = new ArrayList<>(s.labPreviewMessages(room.getId(),
                new CharacterPromptAssembler.SystemPromptPayload(groups.get(CharacterPromptAssembler.GROUP_STATIC),
                    groups.get(CharacterPromptAssembler.GROUP_DYNAMIC), groups.get(CharacterPromptAssembler.GROUP_OUTPUT)),
                room.getCharacter() == null ? null : room.getCharacter().getName(),
                room.getUser() == null ? null : room.getUser().getNickname(), cachePolicy));
            if (userMessage != null && !userMessage.isBlank()) msgs.add(Math.max(1, msgs.size() - 2), OpenAiMessage.user(userMessage));
        } else {
            ChatStreamServiceV2 s = v2Service.getObject();
            msgs = new ArrayList<>(s.labPreviewMessagesV2(room.getId(),
                new StoryDirectorPromptAssemblerV2.SystemPromptPayload(groups.get(StoryDirectorPromptAssemblerV2.GROUP_STATIC),
                    groups.get(StoryDirectorPromptAssemblerV2.GROUP_DYNAMIC))));
            if (userMessage != null && !userMessage.isBlank()) msgs.add(OpenAiMessage.user(userMessage));
        }
        return msgs;
    }

    /**
     * 유저 닉네임·페르소나 가림(정확 일치 치환, 원문과 프롬프트 살균본 둘 다). 2자 미만 값은 가리지 않는다(본문 전체가 망가진다).
     * 대화 기록 본문 속 자유 텍스트는 가리지 못한다 — best-effort.
     */
    public UnaryOperator<String> masker(ChatRoom room) {
        User user = room.getUser();
        Map<String, String> repl = new LinkedHashMap<>();
        List<String> personas = new ArrayList<>();
        List<String> names = new ArrayList<>();
        try {
            personas.add(room.getEffectivePersona(user));
        } catch (RuntimeException ignored) { }
        try {
            names.add(room.getEffectiveNickname(user));
        } catch (RuntimeException ignored) { }
        if (user != null) names.add(user.getNickname());
        for (String p : new ArrayList<>(personas)) if (p != null) personas.add(injectionGuard.sanitizePersona(p));
        for (String n : new ArrayList<>(names)) if (n != null) names.add(injectionGuard.sanitizeNickname(n));
        // 긴 값부터 — 페르소나 안의 닉네임보다 페르소나 전체를 먼저 가린다
        for (String p : personas) if (p != null && p.strip().length() >= 2) repl.putIfAbsent(p.strip(), MASK_PERSONA);
        for (String n : names) if (n != null && n.strip().length() >= 2 && !"유저".equals(n.strip())) repl.putIfAbsent(n.strip(), MASK_NICKNAME);
        List<Map.Entry<String, String>> ordered = new ArrayList<>(repl.entrySet());
        ordered.sort((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length()));
        return s -> {
            if (s == null || s.isEmpty()) return s;
            String out = s;
            for (Map.Entry<String, String> e : ordered) out = out.replace(e.getKey(), e.getValue());
            return out;
        };
    }
}
