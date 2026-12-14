package com.spring.aichat.service;

import com.spring.aichat.domain.character.Character;
import com.spring.aichat.domain.character.CharacterRepository;
import com.spring.aichat.domain.chat.ChatRoom;
import com.spring.aichat.domain.chat.ChatRoomRepository;
import com.spring.aichat.domain.enums.ChatMode;
import com.spring.aichat.domain.ugc.UgcWorldLocation;
import com.spring.aichat.domain.ugc.UgcWorldLocationRepository;
import com.spring.aichat.domain.ugc.UgcWorldRepository;
import com.spring.aichat.domain.ugc.WorldReviewStatus;
import com.spring.aichat.domain.world.WorldRef;
import com.spring.aichat.domain.user.User;
import com.spring.aichat.domain.user.UserRepository;
import com.spring.aichat.dto.lobby.CharacterProfileResponse;
import com.spring.aichat.dto.lobby.CharacterResponse;
import com.spring.aichat.dto.lobby.CreateRoomRequest;
import com.spring.aichat.dto.lobby.LobbyPublicDtos;
import com.spring.aichat.dto.lobby.RoomSummaryResponse;
import com.spring.aichat.exception.BadRequestException;
import com.spring.aichat.exception.NotFoundException;
import com.spring.aichat.service.cache.RedisCacheService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * [Phase 4.5] 로비 서비스
 *
 * 캐릭터 목록, 채팅방 목록, 채팅방 생성 비즈니스 로직
 *
 * [Phase 5.5-Fix] toRoomSummary: 지배 스탯 정보 추가
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class LobbyService {

    private final CharacterRepository characterRepository;
    private final ChatRoomRepository chatRoomRepository;
    private final UserRepository userRepository;
    private final RedisCacheService cacheService;
    private final UgcWorldLocationRepository ugcWorldLocationRepository; // [세계관 빌더] 방 생성 배경 시딩
    private final UgcWorldRepository ugcWorldRepository; // [프로필 뷰] 소속 월드 이름 해석
    private final com.spring.aichat.config.UgcModeProperties ugcModeProperties; // [docs/55] UGC 스토리 게이트 — 이어가기 자격 계산
    // [2026-08-04 페르소나] 카드 선택 → 신규 방 스냅샷
    private final com.spring.aichat.service.persona.UserPersonaService userPersonaService;

    /**
     * 전체 캐릭터 목록 조회
     *
     * <p>[UGC v1] 공식 캐릭터만 — UGC는 스튜디오 탭(/ugc/characters/mine·explore) 전용.
     * PRIVATE UGC가 공용 로비에 노출되는 것을 여기서 차단한다.
     * <p>[블록 A] hidden 필터 추가 — 관리자 숨김 캐릭터가 목록에 노출되던 결함 교정
     * (프로필 조회는 이미 필터함). 게스트 개방의 선행 조건.
     */
    public List<CharacterResponse> getAllCharacters() {
        return characterRepository.findAll().stream()
            .filter(c -> !c.isUgc())
            .filter(c -> !c.isHidden())
            .map(this::toCharacterResponse)
            .toList();
    }

    /**
     * [Phase 7-V2 Pivot] 세계관별 캐릭터 목록 — 통합 로비의 캐릭터 선택 단계용.
     * worldId가 null/blank면 전체 반환 (getAllCharacters와 동일).
     * 그 외엔 해당 World 소속 캐릭터만 필터 (Character.worldId 매칭).
     */
    public List<CharacterResponse> getCharactersByWorld(String worldId) {
        if (worldId == null || worldId.isBlank()) {
            return getAllCharacters();
        }
        return characterRepository.findAll().stream()
            .filter(c -> !c.isUgc()) // [UGC v1] 공식 전용
            .filter(c -> !c.isHidden()) // [블록 A] 숨김 캐릭터 노출 차단
            .filter(c -> c.getWorldId() != null && c.getWorldId().name().equals(worldId))
            .map(this::toCharacterResponse)
            .toList();
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [블록 A] 홈 피드 — 공식 + PUBLIC UGC 통합 (회원·게스트 공용)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** 피드의 UGC 구간 상한 — 공식 큐레이션 뒤에 붙는 최신 PUBLIC UGC 수. */
    private static final int FEED_UGC_LIMIT = 60;

    /**
     * 홈 탭 캐릭터 피드 — 공식(큐레이션 순 = 시드 id 순) 먼저, 이어서 PUBLIC UGC 최신순.
     * (2026-08-13 종원 확정 정렬 — 인기 지표 도입 전까지의 기본값.)
     *
     * <p>게스트에게 그대로 직렬화되는 응답 — 필드 구성은 {@link LobbyPublicDtos.FeedItem}의
     * 스코프 계약을 따른다(시크릿 메타·프롬프트성 필드 유입 금지).
     */
    @Transactional(readOnly = true)
    public LobbyPublicDtos.FeedResponse getHomeFeed() {
        List<Character> all = characterRepository.findAll();

        List<Character> officials = all.stream()
            .filter(c -> !c.isUgc())
            .filter(c -> !c.isHidden())
            .sorted(java.util.Comparator.comparing(Character::getId))
            .toList();

        List<Character> publicUgc = all.stream()
            .filter(Character::isUgc)
            .filter(c -> !c.isHidden())
            .filter(c -> c.getVisibility().isPubliclyVisible())
            .sorted(java.util.Comparator.comparing(Character::getId).reversed())
            .limit(FEED_UGC_LIMIT)
            .toList();

        // 크리에이터 닉네임 배치 해석 (UgcCharacterService.explore 관례와 동일)
        java.util.Set<Long> ownerIds = publicUgc.stream()
            .map(Character::getOwnerUserId)
            .filter(java.util.Objects::nonNull)
            .collect(java.util.stream.Collectors.toSet());
        java.util.Map<Long, String> nicknameByOwner = userRepository.findAllById(ownerIds).stream()
            .collect(java.util.stream.Collectors.toMap(
                User::getId,
                u -> (u.getNickname() != null && !u.getNickname().isBlank()) ? u.getNickname() : "크리에이터"));

        List<LobbyPublicDtos.FeedItem> items = new java.util.ArrayList<>(officials.size() + publicUgc.size());
        for (Character c : officials) {
            items.add(toFeedItem(c, null));
        }
        for (Character c : publicUgc) {
            items.add(toFeedItem(c, nicknameByOwner.getOrDefault(c.getOwnerUserId(), "크리에이터")));
        }
        return new LobbyPublicDtos.FeedResponse(items);
    }

    private LobbyPublicDtos.FeedItem toFeedItem(Character c, String creatorNickname) {
        return new LobbyPublicDtos.FeedItem(
            c.getId(),
            c.getName(),
            c.getSlug(),
            c.getTagline(),
            c.getThumbnailUrl(),
            c.getDefaultImageUrl(),
            c.getDifficultyOrDefault().name(),
            c.getGenderOrDefault().name(),
            c.isUgc(),
            creatorNickname,
            c.getWorldId() != null ? c.getWorldId().name() : null
        );
    }

    /**
     * 유저의 모든 채팅방 목록 조회 (최근 활동 순).
     *
     * <p>[V2 호환] {@code @Transactional(readOnly = true)} — character/world LAZY FK 접근 시
     * 세션 닫힘 방지. V2 STORY 방은 character가 null이고 world FK가 존재 → toRoomSummary에서 분기.
     */
    @Transactional(readOnly = true)
    public List<RoomSummaryResponse> getMyRooms(String username) {
        User user = findUserByUsername(username);
        // [docs/73 §B-8] 「만약에」 가정 방은 로비·보관함에 뜨지 않는다 — 리포지토리 쿼리가 sim_parent_room_id IS NULL로 거른다.
        List<ChatRoom> rooms = chatRoomRepository.findMainRoomsByUserOrderByLastActiveAtDesc(user.getId());
        return rooms.stream()
            // [E-1 A-3] THEATER 방 제외 — TheaterLobbyService가 별도 세션 목록을 제공하므로
            //   (1) 로비 "기억의 끈"에서 중복 표시 방지, (2) V1 스탯 경로(getDominantStatName 등)로
            //   새어 발생하던 requireSandbox 계열 충돌을 원천 차단.
            .filter(r -> r.getChatMode() != ChatMode.THEATER)
            .map(this::toRoomSummary)
            .toList();
    }

    /**
     * 채팅방 생성 또는 기존 방 반환 (Idempotent)
     *
     * 동일 유저 + 캐릭터 + 모드 조합이 이미 존재하면 기존 방을 반환
     */
    @Transactional
    public RoomSummaryResponse createOrGetRoom(String username, CreateRoomRequest request) {
        User user = findUserByUsername(username);

        Character character = characterRepository.findById(request.characterId())
            .orElseThrow(() -> new NotFoundException("존재하지 않는 캐릭터입니다. characterId=" + request.characterId()));

        ChatMode chatMode;
        try {
            chatMode = ChatMode.valueOf(request.chatMode().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("올바르지 않은 채팅 모드입니다: " + request.chatMode());
        }

        // [블록 D · docs/14 §G-2 / docs/13 C-0] V1 STORY 트랙 폐지 — 이 경로의 STORY 생성은 불가능하다.
        //   V2 피벗 때 STORY 생성이 ChatRoom.createStoryV2()로 옮겨졌는데 V1 로비의 진입 배선만 남아,
        //   생성자가 던지는 IllegalArgumentException이 핸들러 부재로 500이 되고 있었다.
        //   프론트 진입점은 로비 R2에서 이미 사라졌지만 API는 열린 채였다 — 여기서 서버가 닫는다.
        //   임시방편이 아니라 최종 정책 표현이다: STORY 방은 POST /v2/story/rooms로만 만든다.
        if (chatMode == ChatMode.STORY) {
            throw new BadRequestException("스토리 모드는 세계관에서 시작해 주세요.");
        }

        // [UGC v1] 접근 규칙: PUBLIC은 전체, PRIVATE/PENDING_PUBLIC은 소유자만 (존재 은닉)
        if (!character.isAccessibleBy(user.getId())) {
            throw new NotFoundException("존재하지 않는 캐릭터입니다. characterId=" + request.characterId());
        }
        // [UGC v1] v1 스코프: UGC 캐릭터는 SANDBOX 전용 (story/theaterAvailable=false와 이중 방어)
        if (character.isUgc() && chatMode != ChatMode.SANDBOX) {
            throw new BadRequestException("커스텀 캐릭터는 자유 대화 모드만 지원해요.");
        }

        // 기존 방이 있으면 반환 (Idempotent)
        ChatRoom room = chatRoomRepository
            .findByUser_IdAndCharacter_IdAndChatMode(user.getId(), character.getId(), chatMode)
            .orElseGet(() -> {
                ChatRoom created = new ChatRoom(user, character, chatMode);
                // [블록 B 페르소나] 피커 없이 현재 프로필 자동 스냅샷 — FE 전 생성 경로 공통(신규 방에만).
                // 재적용(대화 기록 초기화·설정창 액션)은 ChatService가 같은 메서드로 다시 찍는다.
                userPersonaService.applyProfileSnapshot(created, user);
                ChatRoom newRoom = chatRoomRepository.save(created);
                // [세계관 빌더] UGC 월드 캐릭터 — 첫 장소 대표 배경을 초기 동적 배경으로 시딩
                //   (UGC는 slug 정적 배경 에셋이 없어 dynamicBg가 유일한 실효 렌더 소스)
                seedUgcWorldBackground(newRoom, character);
                // AuthGuard 소유권 캐싱
                cacheService.cacheRoomOwner(newRoom.getId(), user.getUsername());
                log.info("🏠 [LOBBY] New room created: roomId={}, character={}, mode={}",
                    newRoom.getId(), character.getName(), chatMode);
                return newRoom;
            });

        return toRoomSummary(room);
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [2026-07-22 프로필 뷰] 몰입형 캐릭터 프로필 (카드 클릭 → 프로필 → 대화)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** 접근 규칙: 공개 캐릭터 전체 + 비공개는 소유자만 — 그 외 404 은닉. hidden도 404. */
    @Transactional(readOnly = true)
    public CharacterProfileResponse getCharacterProfile(String username, Long characterId) {
        User user = findUserByUsername(username);
        Character c = characterRepository.findById(characterId)
            .filter(ch -> !ch.isHidden())
            .filter(ch -> ch.isAccessibleBy(user.getId()))
            .orElseThrow(() -> new NotFoundException("존재하지 않는 캐릭터입니다. characterId=" + characterId));
        return toProfileResponse(c);
    }

    /**
     * [블록 A 게스트] 비로그인 프로필 조회 — 소유자 판정 없이 공개분만(공식 전체 + PUBLIC UGC).
     * 그 외 404 은닉. 응답 DTO는 회원과 동일({@link CharacterProfileResponse}) — 시크릿 메타·
     * 프롬프트 원문이 원래 실리지 않는 DTO임을 검수 완료(2026-08-13).
     *
     * <p>[적대적 리뷰 P2] 단, greetingExcerpt·introTeaser·(profileQuote 미설정 시의) firstGreeting
     * 폴백은 <b>프롬프트성 텍스트(firstGreeting/introNarration)의 첫 문장 발췌</b>다. docs/14 부록 §3이
     * firstGreeting을 게스트 금지 필드로 명시하므로, 게스트에게는 이 파생 티저를 <b>제외</b>한다
     * (회원은 종전대로 발췌 노출 — 로그인 유인 겸 계약 준수). 별도로 authored된 profileQuote는 공개 카피라 유지.
     */
    @Transactional(readOnly = true)
    public CharacterProfileResponse getCharacterProfileForGuest(Long characterId) {
        Character c = characterRepository.findById(characterId)
            .filter(ch -> !ch.isHidden())
            .filter(ch -> !ch.isUgc() || ch.getVisibility().isPubliclyVisible())
            .orElseThrow(() -> new NotFoundException("존재하지 않는 캐릭터입니다. characterId=" + characterId));
        return toProfileResponse(c, true);
    }

    private CharacterProfileResponse toProfileResponse(Character c) {
        return toProfileResponse(c, false);
    }

    private CharacterProfileResponse toProfileResponse(Character c, boolean guestScope) {
        String worldType = null;
        String worldName = null;
        if (c.getWorldId() != null) {
            worldType = "OFFICIAL";
            worldName = c.getWorldId().getDisplayName();
        } else if (c.getUgcWorldId() != null) {
            worldType = "UGC";
            worldName = ugcWorldRepository.findById(c.getUgcWorldId())
                .map(w -> w.getName()).orElse(null);
        }

        String creatorNickname = null;
        if (c.isUgc() && c.getOwnerUserId() != null) {
            creatorNickname = userRepository.findById(c.getOwnerUserId())
                .map(u -> (u.getNickname() != null && !u.getNickname().isBlank()) ? u.getNickname() : "크리에이터")
                .orElse(null);
        }

        boolean hasQuote = c.getProfileQuote() != null && !c.getProfileQuote().isBlank();
        // 게스트: firstGreeting 파생 발췌 제외(부록 §3). authored profileQuote만 유지, 없으면 null.
        String profileQuote = hasQuote
            ? c.getProfileQuote()
            : (guestScope ? null : firstSentence(c.getFirstGreeting()));
        String introTeaser = guestScope ? null : firstSentence(c.getIntroNarration());
        String greetingExcerpt = guestScope ? null : firstSentence(c.getFirstGreeting());

        return new CharacterProfileResponse(
            c.getId(), c.getName(), c.getSlug(), c.getAge(),
            c.getEffectiveRole(), c.getTagline(),
            splitCsv(c.getMoodTags()),
            worldType, worldName,
            c.getAppearance(), c.getClothing(),
            c.getHeight(), c.getLikes(), c.getDislikes(), c.getHobby(),
            profileQuote,
            introTeaser,
            greetingExcerpt,
            c.getDefaultImageUrl(), c.getThumbnailUrl(),
            c.isUgc(), creatorNickname,
            c.getDifficultyOrDefault().name()   // [2026-07-31 난이도] 프로필 ★칩
        );
    }

    private static List<String> splitCsv(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return java.util.Arrays.stream(csv.split(","))
            .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static final char[] SENTENCE_DELIMS = {'.', '!', '?', '…', '\n'};

    /**
     * 첫 문장 절삭 — 티저/발췌는 스포일러 방지를 위해 한 문장(최대 90자)만 노출.
     * [리뷰 픽스] "……안녕하세요" 류 말줄임표 시작 텍스트가 구분자 한 글자로 붕괴하지 않도록
     * 선행 구분자 런을 건너뛴 위치부터 경계를 찾고, 90자 절삭은 서로게이트 페어 안전 처리.
     */
    static String firstSentence(String text) {
        if (text == null || text.isBlank()) return null;
        String t = text.strip();
        int start = 0;
        while (start < t.length() && (isSentenceDelim(t.charAt(start)) || t.charAt(start) == ' ')) start++;
        if (start >= t.length()) return null; // 구분자·공백뿐인 텍스트

        int end = t.length();
        for (char delim : SENTENCE_DELIMS) {
            int idx = t.indexOf(delim, start);
            if (idx >= 0 && idx + 1 < end) end = idx + 1;
        }
        String sentence = t.substring(0, Math.min(end, t.length())).strip();
        if (sentence.length() > 90) {
            int cut = 90;
            // 이모지 페어 중간 절단 방지 (도메인 Character 엔티티 import와의 충돌로 FQN 사용)
            if (java.lang.Character.isHighSurrogate(sentence.charAt(cut - 1))) cut--;
            sentence = sentence.substring(0, cut).strip() + "…";
        }
        return sentence;
    }

    private static boolean isSentenceDelim(char c) {
        for (char d : SENTENCE_DELIMS) {
            if (c == d) return true;
        }
        return false;
    }

    // ── Private Helpers ──

    /**
     * [세계관 빌더] UGC 월드 소속 캐릭터의 방 생성 시 첫 장소(display order 0) 배경을
     * 초기 동적 배경으로 세팅 — 방 진입 즉시 세계관 배경이 보이게 한다. 실패는 비차단.
     */
    private void seedUgcWorldBackground(ChatRoom room, Character character) {
        if (character.getUgcWorldId() == null) return;
        try {
            List<UgcWorldLocation> locations = ugcWorldLocationRepository
                .findByUgcWorldIdAndActiveTrueOrderByDisplayOrderAsc(character.getUgcWorldId());
            for (UgcWorldLocation loc : locations) {
                if (loc.getBackgroundUrl() != null && !loc.getBackgroundUrl().isBlank()) {
                    room.updateDynamicBackground(loc.getDisplayName(),
                        "UGCW_" + character.getUgcWorldId() + "__" + loc.getLocationKey(),
                        loc.getBackgroundUrl());
                    return;
                }
            }
        } catch (Exception e) {
            log.warn("🏠 [LOBBY] UGC 월드 배경 시딩 실패 (non-blocking): roomId={}, {}", room.getId(), e.getMessage());
        }
    }

    private User findUserByUsername(String username) {
        return userRepository.findByUsername(username)
            .orElseThrow(() -> new NotFoundException("유저를 찾을 수 없습니다: " + username));
    }

    private CharacterResponse toCharacterResponse(Character c) {
        return new CharacterResponse(
            c.getId(),
            c.getName(),
            c.getSlug(),
            c.getTagline(),
            c.getDescription(),
            c.getThumbnailUrl(),
            c.getDefaultImageUrl(),
            c.isStoryAvailable(),
            c.getWorldId() != null ? c.getWorldId().name() : null,  // [Phase 7-V2 Pivot]
            c.isTheaterAvailable()                                   // [Phase 7-V2 Pivot]
        );
    }

    private RoomSummaryResponse toRoomSummary(ChatRoom room) {
        // [E-1 A-3] 분기 기준을 'character == null' 휴리스틱 → 'chatMode'로 교정.
        //   기존 휴리스틱은 V2 STORY(character 없음)만 걸렀고, character를 *가진* 비-SANDBOX 방
        //   (THEATER, 레거시 V1 STORY)이 V1 스탯 경로로 새어 getDominantStatName/getMaxNormalStatValue
        //   → requireSandbox 계열에서 터졌다(로비 500 → 기억의 끈 로드 실패).
        //   이제 SANDBOX만 V1 스탯 요약을 쓰고, 그 외 모드는 World 기반 V2 요약으로 안전 처리.
        if (room.getChatMode() != ChatMode.SANDBOX) {
            return toV2StoryRoomSummary(room);
        }
        Character c = room.getCharacter();
        if (c == null) {
            // SANDBOX인데 character FK가 없는 손상 row — 방어적으로 V2 요약으로 폴백.
            return toV2StoryRoomSummary(room);
        }
        return new RoomSummaryResponse(
            room.getId(),
            c.getId(),
            c.getName(),
            c.getThumbnailUrl(),
            room.getAffectionScore(),
            room.getStatusLevel().name(),
            room.getChatMode().name(),
            room.getLastEmotion() != null ? room.getLastEmotion().name() : null,
            room.getLastActiveAt(),
            room.isEndingReached(),
            room.getEndingType() != null ? room.getEndingType().name() : null,
            room.getEndingTitle(),
            room.getDominantStatName(),
            room.getMaxNormalStatValue(),
            room.getDynamicRelationTag(),
            resolveCarryOverWorldKey(room, c)   // [docs/55] 보관함 '스토리로 이어가기' 자격
        );
    }

    /**
     * [docs/55 Carry-Over] 자유 방의 캐릭터가 속한 스토리 세계관 키 — 이어가기 입구의 자격 판정을 서버가 맡는다.
     * <ul>
     *   <li>공식 캐릭터: {@code worldId} enum name (storyAvailable·비숨김일 때)</li>
     *   <li>UGC 캐릭터: {@code UGCW_{ugcWorldId}} — UGC 스토리 게이트가 켜져 있고, 그 월드가 내 것이거나 APPROVED일 때
     *       (CreateFlow의 {@code assertUgcPlayable}과 같은 기준 — 막다른 버튼을 내지 않기 위해 미리 거른다)</li>
     *   <li>그 외(월드 없음·스토리 불가·숨김·게이트 off·접근 불가) null</li>
     * </ul>
     */
    private String resolveCarryOverWorldKey(ChatRoom room, Character c) {
        try {
            if (c == null || !c.isStoryAvailable() || c.isHidden()) return null;
            if (c.getWorldId() != null) return c.getWorldId().name();
            if (c.getUgcWorldId() == null) return null;
            if (ugcModeProperties == null || !ugcModeProperties.storyOn()) return null;
            var ugcWorld = ugcWorldRepository.findById(c.getUgcWorldId()).orElse(null);
            if (ugcWorld == null) return null;
            Long userId = room.getUser() != null ? room.getUser().getId() : null;
            boolean playable = ugcWorld.isOwnedBy(userId) || ugcWorld.getReviewStatus() == WorldReviewStatus.APPROVED;
            return playable ? WorldRef.ofUgc(c.getUgcWorldId()).key() : null;
        } catch (Exception e) {
            // 자격 계산 실패는 목록 자체를 깨지 않는다 — 입구만 숨긴다
            log.warn("[CARRY-OVER] carryOverWorldKey resolve failed: roomId={} | {}", room.getId(), e.getMessage());
            return null;
        }
    }

    /**
     * [V2 STORY] character FK가 null인 V2 방의 RoomSummary 생성.
     * character* 필드를 *World 정보로 대체* — RoomSummaryResponse record 시그니처는 그대로 유지.
     *
     * <p>프론트는 {@code chatMode === "STORY"}로 분기하여 World 카드 형태로 표시 가능.
     * V2 방의 스탯은 ChatRoomHeroine에 분산 — RoomSummary는 *대표값 0* 또는 *집계*가 적절하나,
     * 단순화를 위해 0/STRANGER로 표시 (UI에서 World 정보만 노출).
     */
    private RoomSummaryResponse toV2StoryRoomSummary(ChatRoom room) {
        com.spring.aichat.domain.world.World w = room.getWorld();
        String worldName = w != null ? w.getDisplayName() : "(unknown world)";
        String worldThumb = w != null ? w.getThumbnailUrl() : null;
        // [2026-07-31 에픽 A] UGC 월드 STORY 방 — UgcWorld 메타로 대체
        if (w == null && room.getUgcWorldId() != null) {
            var ugcWorld = ugcWorldRepository.findById(room.getUgcWorldId()).orElse(null);
            if (ugcWorld != null) {
                worldName = ugcWorld.getName();
                worldThumb = ugcWorld.getThumbnailUrl();
            }
        }
        return new RoomSummaryResponse(
            room.getId(),
            null,                 // characterId — V2 방은 character 없음
            worldName,            // characterName 자리에 World 이름
            worldThumb,           // thumbnail 자리에 World 썸네일
            0,                    // affectionScore — V2는 히로인별 분산 (대표값 0)
            "STRANGER",           // statusLevel — V2는 히로인별 분산
            room.getChatMode().name(),
            room.getLastEmotion() != null ? room.getLastEmotion().name() : null,
            room.getLastActiveAt(),
            room.isEndingReached(),
            room.getEndingType() != null ? room.getEndingType().name() : null,
            room.getEndingTitle(),
            null,                 // dominantStatName — V2 무관
            0,                    // dominantStatValue
            "이야기 진행 중",       // dynamicRelationTag — V2 방 식별용 텍스트
            null                  // carryOverWorldKey — 스토리 방은 이어가기 원본이 아님
        );
    }
}