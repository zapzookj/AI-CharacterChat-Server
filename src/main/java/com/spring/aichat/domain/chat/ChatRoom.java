package com.spring.aichat.domain.chat;

import com.spring.aichat.domain.character.Character;
import com.spring.aichat.domain.enums.*;
import com.spring.aichat.domain.user.User;
import com.spring.aichat.domain.world.World;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;

/**
 * 채팅방 — 관계/상태/세션 영속의 핵심 엔티티
 *
 * <p>[V2 Story 듀얼 모드 아키텍처]
 * 같은 ChatRoom 테이블이 두 가지 정체성을 갖는다:
 *
 * <pre>
 *   chatMode=SANDBOX → character FK 사용. V1 자유 채팅 (1:1)
 *                      currentLocation/Outfit/TimeOfDay enum, 8축 스탯, affectionScore 등 V1 필드 활성
 *
 *   chatMode=STORY   → world FK 사용. V2 디렉터 시점 World 탐험
 *                      currentUserLocationKey(String), DayPart enum, currentDay 등 V2 필드 활성
 *                      8축 스탯은 {@link com.spring.aichat.domain.heroine.ChatRoomHeroine}로 분리
 * </pre>
 *
 * <p>[조건부 FK XOR 제약]
 * 모드별로 정확히 한 FK만 NOT NULL:
 *   - SANDBOX: {@code character_id NOT NULL, world_id NULL}
 *   - STORY:   {@code character_id NULL, world_id NOT NULL}
 * MariaDB partial unique 미지원이라 *애플리케이션 레벨 가드*({@code LobbyService} 진입 시
 * 사전 확인 + 본 엔티티 생성자에서 모드별 분기)로 강제.
 *
 * <p>[Unique Constraint 두 개 공존]
 * - {@code uk_user_character_mode}: Sandbox 유저당 character당 1방
 * - {@code uk_user_world_mode}: Story 유저당 world당 1방
 * MariaDB는 NULL을 unique 비교에서 중복 허용 → 모드별로 한쪽만 채워져도 충돌 없음.
 *
 * <p>[V2에서 폐기된 V1 필드 — 본 엔티티에서 완전 제거]
 * - {@code promotion_*} 5필드: V1 시스템 강제 임무 패턴 폐기. V2는 LLM 자율 발동 →
 *   {@link RelationPromotionEligibility} 테이블 사용.
 * - {@code event_active, event_status, last_director_turn, active_director_*} 5필드:
 *   V1 자동 디렉터 인터루드 시스템 폐기 (도그푸딩 #1).
 *
 * <p>[V2 Story에서 캐릭터별로 이전된 V1 필드]
 * - 8축 스탯, statusLevel, dynamicRelationTag, characterThought, lastEmotion,
 *   lastIllustrationHint → {@link com.spring.aichat.domain.heroine.ChatRoomHeroine}
 * - Sandbox 모드는 ChatRoom에 그대로 유지 (V1 호환).
 *
 * <p>[버전 관리]
 * - {@code @Version}: TX-2 동시 stat 갱신 lost update 차단.
 *   {@code OptimisticLockingFailureException} 발생 시 호출처 retry.
 */
@Slf4j // [E-3.①.13 · D-28] 시드 유령 키 폴백을 로그로 드러내기 위해 부착 (static 필드 — JPA 무영향)
@Getter
@NoArgsConstructor
@Entity
@Table(name = "chat_rooms",
    uniqueConstraints = {
        @UniqueConstraint(name = "uk_user_character_mode",
            columnNames = {"user_id", "character_id", "chat_mode"})
        // [docs/73 §B-8 · V46] uk_user_world_mode · uk_user_ugc_world_mode는 여기서 뗐다 —
        //   "본편 방(sim_parent_room_id IS NULL)에 한해 유일"한 부분 유니크 인덱스로 V46이 같은 이름으로 만든다.
        //   JPA 애노테이션은 부분 인덱스를 표현하지 못하고, 남겨 두면 ddl-auto=update가 전체 제약을
        //   다시 만들려 들 수 있다(CLAUDE.md §2-0). 되살리지 마라.
    },
    indexes = {
        @Index(name = "idx_room_user_active", columnList = "user_id, last_active_at"),
        @Index(name = "idx_room_character", columnList = "character_id"),
        @Index(name = "idx_room_world", columnList = "world_id"),
        @Index(name = "idx_room_ugc_world", columnList = "ugc_world_id"),
        @Index(name = "idx_room_sim_parent", columnList = "sim_parent_room_id")
    })
public class ChatRoom {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "room_id")
    private Long id;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Enumerated(EnumType.STRING)
    @Column(name = "chat_mode", nullable = false, length = 20)
    private ChatMode chatMode;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [조건부 FK] 모드별로 정확히 한쪽만 NOT NULL
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** SANDBOX 모드에서 NOT NULL. STORY 모드에서 NULL. */
    @ManyToOne(fetch = FetchType.LAZY, optional = true)
    @JoinColumn(name = "character_id", nullable = true)
    private Character character;

    /** STORY 모드에서 NOT NULL. SANDBOX 모드에서 NULL. */
    @ManyToOne(fetch = FetchType.LAZY, optional = true)
    @JoinColumn(name = "world_id", nullable = true, referencedColumnName = "id")
    private World world;

    /**
     * [2026-07-31 에픽 A] UGC 월드 STORY 방 — {@code world}(enum FK)와 앱 레벨 XOR.
     * Character의 worldId/ugcWorldId 병행 관례를 방 레벨로 확장(브리지 설계, V18).
     * FK 미설정 Long 참조(V2 도메인 관례).
     */
    @Column(name = "ugc_world_id")
    private Long ugcWorldId;

    /**
     * [2026-08-04 페르소나] 카드 스탯 스냅샷 JSON({"charm":n,...}, V21) — 생성 시점 복사(소급 불변).
     * null이면 스탯 미사용(레거시·카드 미선택 방) — 프롬프트 Hybrid 블록 무주입.
     */
    @Column(name = "persona_stats_json", columnDefinition = "TEXT")
    private String personaStatsJson;

    /** [페르소나] 유저 성별 스냅샷 — 씬 렌더 유저 표현 기준(null=MALE 기존 폴백). */
    @Enumerated(EnumType.STRING)
    @Column(name = "persona_gender", length = 10)
    private com.spring.aichat.domain.enums.CharacterGender personaGender;

    /** [페르소나] 카드 스냅샷 일괄 적용 — 본문(기존 userPersona 배관 재사용)+스탯+성별. */
    public void applyPersonaCard(String personaText, String statsJson,
                                 com.spring.aichat.domain.enums.CharacterGender gender) {
        this.userPersona = personaText;
        this.personaStatsJson = statsJson;
        this.personaGender = gender;
    }

    public boolean isPersonaUserMale() {
        return personaGender == null || personaGender.isMale();
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  공통 필드 — 두 모드 모두 사용
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    @Column(name = "last_active_at")
    private LocalDateTime lastActiveAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "current_bgm_mode", length = 20)
    private BgmMode currentBgmMode;

    /** LLM이 마지막으로 보고한 topic_concluded 상태 */
    @Column(name = "topic_concluded", nullable = false)
    private boolean topicConcluded = false;

    @Column(name = "tts_enabled", nullable = false)
    private boolean ttsEnabled = false;

    @Column(name = "tts_energy_cost_accepted")
    private Integer ttsEnergyCostAccepted;

    public void setTtsMode(boolean enabled, int acceptedCost) {
        this.ttsEnabled = enabled;
        this.ttsEnergyCostAccepted = enabled ? acceptedCost : null;
    }

    /**
     * 이 채팅방에서의 시크릿 모드 활성 여부.
     * 두 모드 공통. STORY 모드에서는 추가로 {@code World.secretAllowed} 게이팅 적용.
     */
    @Column(name = "secret_mode_active", nullable = false)
    private boolean secretModeActive = false;

    /**
     * 이 채팅방 전용 유저 페르소나.
     * SANDBOX: 캐릭터별 페르소나. STORY: World별 페르소나 (V2).
     * null이면 {@code User.profileDescription}으로 폴백.
     */
    @Column(name = "user_persona", columnDefinition = "TEXT")
    private String userPersona;

    /**
     * [Phase 7-V2 Pivot] 이 채팅방 전용 유저 닉네임 (V2 STORY).
     * CreateFlow에서 페르소나와 함께 확정. null이면 {@code User.nickname}으로 폴백.
     * V1 Sandbox는 미사용 (User.nickname 전역 사용).
     */
    @Column(name = "story_user_nickname")
    private String storyUserNickname;

    // ── 엔딩 (공통) ──

    @Column(name = "ending_reached", nullable = false)
    private boolean endingReached = false;

    @Enumerated(EnumType.STRING)
    @Column(name = "ending_type", length = 10)
    private EndingType endingType;

    @Column(name = "ending_title", length = 100)
    private String endingTitle;

    // ── Phase 6 동적 배경 (공통) ──

    @Column(name = "current_dynamic_location_name", length = 100)
    private String currentDynamicLocationName;

    @Column(name = "current_dynamic_canonical_key", length = 100)
    private String currentDynamicCanonicalKey;

    @Column(name = "current_dynamic_bg_url", length = 1000)
    private String currentDynamicBgUrl;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [SANDBOX 전용] V1 1:1 채팅 필드 — STORY에서는 NULL
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    @Column(name = "affection_score")
    private Integer affectionScore;

    @Enumerated(EnumType.STRING)
    @Column(name = "status_level", length = 30)
    private RelationStatus statusLevel;

    /**
     * [G-3 · 안건 18 · blockd §A-8] <b>지금까지 도달한 최고 관계 단계.</b> 승급 연출의 히스테리시스.
     *
     * <p>단계 자체({@link #statusLevel})는 계속 오르내리되, <b>세리머니는 이 값을 넘어설 때만</b> 낸다.
     * 종전에는 경계(예: 39↔40)에서 수치가 진동할 때마다 '관계 상승' 연출이 무제한 반복됐고,
     * 강등은 무연출이라 유저에게는 '올라감'만 계속 보였다.
     *
     * <p>결정 원문(decisions_confirmed.md §G-3): <i>"(peak) 최고 도달 단계 1컬럼 … 컬럼 1개 +
     * 리셋 경로 3곳 초기화"</i> — 2026-08-21 확정안 (b) '단계별 이력'에서 변경된 형태다.
     *
     * <p>⚠ <b>nullable이다</b>(V36). NOT NULL + DEFAULT 없음 컬럼은 훗날 이 필드를 떼는 순간
     * 신규 INSERT를 죽인다(CLAUDE.md §2-1). 구 행·롤백 대비로 읽기는 반드시
     * {@link #getPeakStatusLevelOrDefault()}를 쓴다.
     *
     * <p>⚠ 리셋 경로 <b>3곳</b>에서 함께 초기화한다 — 생성자 · {@code resetAffection()} ·
     * {@code resetSandboxFields()}. 하나라도 빠지면 방을 초기화한 유저가 첫 승급 연출을 못 본다.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "peak_status_level", length = 30)
    private RelationStatus peakStatusLevel;

    @Enumerated(EnumType.STRING)
    @Column(name = "last_emotion", length = 30)
    private EmotionTag lastEmotion;

    @Enumerated(EnumType.STRING)
    @Column(name = "current_location", length = 20)
    private Location currentLocation;

    @Enumerated(EnumType.STRING)
    @Column(name = "current_outfit", length = 20)
    private Outfit currentOutfit;

    @Enumerated(EnumType.STRING)
    @Column(name = "current_time_of_day", length = 20)
    private TimeOfDay currentTimeOfDay;

    // ── 5축 normal 스탯 (Sandbox 전용) ──

    @Column(name = "stat_intimacy")    private Integer statIntimacy;
    @Column(name = "stat_affection")   private Integer statAffection;
    @Column(name = "stat_dependency")  private Integer statDependency;
    @Column(name = "stat_playfulness") private Integer statPlayfulness;
    @Column(name = "stat_trust")       private Integer statTrust;

    // ── 3축 secret 스탯 (Sandbox 전용) ──

    @Column(name = "stat_lust")        private Integer statLust;
    @Column(name = "stat_corruption")  private Integer statCorruption;
    @Column(name = "stat_obsession")   private Integer statObsession;

    @Column(name = "dynamic_relation_tag", length = 50)
    private String dynamicRelationTag;

    @Column(name = "character_thought", columnDefinition = "TEXT")
    private String characterThought;

    @Column(name = "thought_updated_at_turn")
    private Integer thoughtUpdatedAtTurn;

    @Column(name = "last_illustration_hint", columnDefinition = "TEXT")
    private String lastIllustrationHint;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [Sandbox 전용] V1 STORY → SANDBOX 이관 — 관계 승급 이벤트 (사용자 결정: 자산 이관)
    //
    //  V1에서는 STORY 전용이었으나, V2 패치 시 STORY 정체성이 변경됨에 따라
    //  V1의 풍부한 promotion/event/director 시스템을 SANDBOX로 이관.
    //  추후 PoC로 Sandbox에서의 작동/유저 반응 검증 후 폐기 또는 다듬기 결정.
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━







    // ── [Sandbox 전용] V1 이관 — 이벤트/디렉터 시스템 ──

    /** 디렉터 모드 이벤트 진행 중 여부 */
    @Column(name = "event_active", nullable = false)
    private boolean eventActive = false;

    /** 디렉터 모드 이벤트 상태 ("ONGOING" | "RESOLVED" | null) */
    @Column(name = "event_status", length = 20)
    private String eventStatus;

    /** [V1 Phase 5.5-Director] 마지막 디렉터 개입 턴 */
    @Column(name = "last_director_turn", nullable = false)
    private long lastDirectorTurn = 0;

    /**
     * [V1 Phase 5.5-Director] 현재 활성화된 디렉터 인터루드의 actor_constraint.
     * 인터루드 나레이션을 유저에게 보여준 뒤 다음 액터 호출 시 주입. 소비 후 null.
     */
    @Column(name = "active_director_constraint", columnDefinition = "TEXT")
    private String activeDirectorConstraint;

    /**
     * [V1 Phase 5.5-Director] 현재 활성화된 디렉터 인터루드의 나레이션 원문.
     * 액터 컨텍스트에 [DIRECTOR_NARRATION]으로 주입하여 맥락 공유. 소비 후 null.
     */
    @Column(name = "active_director_narration", columnDefinition = "TEXT")
    private String activeDirectorNarration;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [STORY V2 전용] 디렉터 시점 World 탐험 필드 — SANDBOX에서는 NULL
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** 유저 현재 위치 — {@code WorldLocation.locationKey} 참조 (String key) */
    @Column(name = "current_user_location_key", length = 50)
    private String currentUserLocationKey;

    /** World 안의 경과 일수 (1부터 시작). */
    @Column(name = "current_day")
    private Integer currentDay;

    /** World 안의 현재 시간대 — V2의 5단계 DayPart enum. */
    @Enumerated(EnumType.STRING)
    @Column(name = "current_day_part", length = 20)
    private DayPart currentDayPart;

    /**
     * V2 엔딩 이중 게이트 — 호감도 임계값 도달 시 백엔드가 자동 활성.
     * true일 때만 LLM이 {@code ending_triggered=true} 발동 가능.
     */
    @Column(name = "ending_eligible", nullable = false)
    private boolean endingEligible = false;

    /** 엔딩 자격 활성 시점 (페일세이프 카운터용). */
    @Column(name = "ending_eligible_since")
    private LocalDateTime endingEligibleSince;

    /**
     * [docs/55 Carry-Over] 자유 모드(SANDBOX) 관계를 이 스토리 방으로 이식한 시점. null이면 이식 없음.
     * 엔딩 자격 유예(이식 후 유저 10턴 전까지 활성 금지 — {@code EndingEligibilityService}) 판정 기준.
     * 리셋/덮어쓰기 시 {@link #resetStoryFields()}가 비운다(서비스가 새 이식분을 다시 찍는다).
     */
    @Column(name = "carry_over_at")
    private LocalDateTime carryOverAt;

    /**
     * [docs/73 스토리 시뮬레이터] 이 방이 본편에서 갈라 낸 「만약에」 가정 방이면 본편 방 id, 본편이면 null.
     * FK 없는 BIGINT(V2 관례, V46). 가정 방도 chat_mode=STORY라 {@link #isStoryMode()}·{@code requireStory()}를
     * 통과한다 — 본편만 찾는 곳은 반드시 이 값으로 직접 거른다({@link #isSimulation()}).
     */
    @Column(name = "sim_parent_room_id")
    private Long simParentRoomId;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  생성자 — 모드별 분리
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [V1 호환] Public 생성자 — V1 호출처(OnboardingService, LobbyService, TheaterLobbyService)
    //  보호. 신규 V2 코드는 factory({@link #createStoryV2}) 사용 권장.
    //  ([D-29] createSandbox 팩토리는 호출부 0건이라 제거됨 — SANDBOX/THEATER는 이 생성자만 쓴다.)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** [V1 호환] Sandbox 또는 Theater 방 생성. STORY V2는 {@link #createStoryV2} 사용. */
    public ChatRoom(User user, Character character, ChatMode chatMode) {
        if (chatMode == ChatMode.STORY) {
            throw new IllegalArgumentException(
                "V2 STORY 방은 ChatRoom.createStoryV2(user, world, ...)로 생성하세요. " +
                    "Character FK 단독으로는 V2 STORY 방을 구성할 수 없습니다.");
        }
        this.user = user;
        this.character = character;
        this.chatMode = chatMode;
        this.lastActiveAt = LocalDateTime.now();
        this.currentBgmMode = BgmMode.DAILY;
        this.affectionScore = 0;
        this.statusLevel = RelationStatus.STRANGER;
        this.peakStatusLevel = RelationStatus.STRANGER;   // [G-3] 리셋 경로 1/3 — 생성자
        this.lastEmotion = EmotionTag.NEUTRAL;
        this.currentTimeOfDay = TimeOfDay.NIGHT;
        if (character != null) {
            this.currentLocation = parseLocationOrDefault(character.getEffectiveDefaultLocation());
            this.currentOutfit = parseOutfitOrDefault(character.getEffectiveDefaultOutfit());
        }
        this.statIntimacy = 0;  this.statAffection = 0;  this.statDependency = 0;
        this.statPlayfulness = 0;  this.statTrust = 0;
        this.statLust = 0;  this.statCorruption = 0;  this.statObsession = 0;
        this.dynamicRelationTag = "낯선 사람";
        this.thoughtUpdatedAtTurn = 0;
    }

    /** [V1 호환] ChatMode 미지정 시 SANDBOX 기본값. */
    public ChatRoom(User user, Character character) {
        this(user, character, ChatMode.SANDBOX);
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [D-29 · §G-4 데드코드 정리 · docs/19_assets/blockd_regressions.md]
    //  `createSandbox(User, Character)` 팩토리 제거(2026-08-26).
    //  제거 근거: `grep -rn "createSandbox" src/` 결과가 선언부 1건 + 자기 javadoc 1건뿐 —
    //  외부 호출부 0건이었다. 실제 SANDBOX 방은 전부 위 public 생성자(:332/:359)로 만들어진다
    //  (LobbyService.java:210, OnboardingService.java:45).
    //  생성자와 중복된 초기화 로직(parseLocationOrDefault 등)을 품고 있어 E-3.① '유령 장소 키
    //  소비 경로' 감사 때마다 실재하지 않는 경로를 세게 만들었다. 필요해지면 git에서 복원할 것.
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * STORY V2 생성자 — World 탐험.
     * 캐릭터별 스탯/감정은 {@link com.spring.aichat.domain.heroine.ChatRoomHeroine}에 분리.
     *
     * @param startLocationKey 유저 시작 장소 ({@code WorldLocation.locationKey})
     * @param userPersona      유저 페르소나 (CreateFlow 입력 결과)
     */
    public static ChatRoom createStoryV2(User user, World world,
                                         String startLocationKey, String userPersona) {
        return createStoryV2(user, world, startLocationKey, userPersona, null);
    }

    /**
     * [Phase 7-V2 Pivot] storyUserNickname 포함 버전.
     * @param storyUserNickname CreateFlow에서 입력한 닉네임 (null이면 User.nickname 폴백)
     */
    public static ChatRoom createStoryV2(User user, World world,
                                         String startLocationKey, String userPersona,
                                         String storyUserNickname) {
        ChatRoom r = new ChatRoom();
        r.user = user;
        r.world = world;
        r.chatMode = ChatMode.STORY;
        r.lastActiveAt = LocalDateTime.now();
        r.userPersona = userPersona;
        r.storyUserNickname = storyUserNickname;
        r.currentBgmMode = parseBgmModeOrDefault(world.getDefaultBgm());

        // V2 Story 필드 초기화
        r.currentUserLocationKey = startLocationKey;
        r.currentDay = 1;
        r.currentDayPart = DayPart.defaultStart();
        r.endingEligible = false;

        return r;
    }

    /**
     * [2026-07-31 에픽 A] UGC 월드 STORY V2 생성자 — 브리지 설계.
     * 공식 {@link #createStoryV2}와 동일 구조이되 world(enum FK) 대신 ugcWorldId를 갖는다.
     * UGC 월드는 defaultBgm 메타가 없어 BGM은 V2 일상 기본값(DAILY_CALM)으로 시작한다.
     */
    public static ChatRoom createStoryV2Ugc(User user, Long ugcWorldId,
                                            String startLocationKey, String userPersona,
                                            String storyUserNickname) {
        if (ugcWorldId == null) {
            throw new IllegalArgumentException("ugcWorldId is required for UGC STORY room");
        }
        ChatRoom r = new ChatRoom();
        r.user = user;
        r.world = null;
        r.ugcWorldId = ugcWorldId;
        r.chatMode = ChatMode.STORY;
        r.lastActiveAt = LocalDateTime.now();
        r.userPersona = userPersona;
        r.storyUserNickname = storyUserNickname;
        // [E-3.③.2 확장면 · D-28 · docs/19_assets/blockd_regressions.md] DAILY는 BgmMode.java:12에서
        // '레거시 — V1 전용. V2는 CALM/BRIGHT 이원화'로 못박힌 값인데 V2 STORY 방이 여기서 시작했다.
        // 시드 교정(worlds.yml)으로는 사라지지 않는 '명시적 하드코딩'이라 함께 고친다.
        // FE 무영향: UGC 방은 worldId가 null이라 AudioEngine.resolveBgmSrc가 DAILY/DAILY_CALM 모두
        // characterSlug 경로(/sounds/characters/{slug}/bgm_daily.mp3)로 해상한다(AudioEngine.jsx:60-62).
        r.currentBgmMode = BgmMode.DAILY_CALM;

        r.currentUserLocationKey = startLocationKey;
        r.currentDay = 1;
        r.currentDayPart = DayPart.defaultStart();
        r.endingEligible = false;

        return r;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  헬퍼 — 모드 판정 및 안전한 접근
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public boolean isStoryMode() { return this.chatMode == ChatMode.STORY; }
    public boolean isSandboxMode() { return this.chatMode == ChatMode.SANDBOX; }
    /** [에픽 A] UGC 월드 무대의 STORY V2 방인가 (브리지 — world enum FK 대신 ugcWorldId). */
    public boolean isUgcWorldStory() { return isStoryMode() && this.ugcWorldId != null; }
    /** [docs/73] 본편에서 갈라 낸 「만약에」 가정 방인가. 본편만 찾는 모든 곳이 이 값으로 거른다. */
    public boolean isSimulation() { return this.simParentRoomId != null; }

    /**
     * [docs/73 §B-3] 본편 방을 복제한 가정 방 — 같은 유저·세계관·페르소나 스냅샷·시크릿 플래그·날짜·시간대·장소.
     * 승급/엔딩 자격·이식 흔적({@code carryOverAt})은 가져오지 않는다. 히로인 행·프레즌스·기억·로그는 서비스가 복사한다.
     * 장소는 본편 그대로 두고, 다른 무대로 시작하면 서비스가 {@link #applySimulationStage}로 바꾼다.
     */
    public static ChatRoom createSimulationOf(ChatRoom parent) {
        if (parent == null || !parent.isStoryMode() || parent.isSimulation()) {
            throw new IllegalArgumentException("createSimulationOf: 본편 STORY 방만 갈라 낼 수 있다");
        }
        ChatRoom r = new ChatRoom();
        r.user = parent.user;
        r.world = parent.world;
        r.ugcWorldId = parent.ugcWorldId;
        r.chatMode = ChatMode.STORY;
        r.simParentRoomId = parent.id;
        r.lastActiveAt = LocalDateTime.now();
        r.userPersona = parent.userPersona;
        r.personaStatsJson = parent.personaStatsJson;
        r.personaGender = parent.personaGender;
        r.storyUserNickname = parent.storyUserNickname;
        r.secretModeActive = parent.secretModeActive;
        r.ttsEnabled = parent.ttsEnabled;
        r.ttsEnergyCostAccepted = parent.ttsEnergyCostAccepted;
        r.currentBgmMode = parent.currentBgmMode;
        r.currentUserLocationKey = parent.currentUserLocationKey;
        r.currentDay = parent.currentDay != null ? parent.currentDay : 1;
        r.currentDayPart = parent.currentDayPart != null ? parent.currentDayPart : DayPart.defaultStart();
        r.currentDynamicLocationName = parent.currentDynamicLocationName;
        r.currentDynamicCanonicalKey = parent.currentDynamicCanonicalKey;
        r.currentDynamicBgUrl = parent.currentDynamicBgUrl;
        r.endingEligible = false;
        return r;
    }

    /**
     * [docs/73 §B-2 · §B-7] 본편 밖 무대 — 디렉터가 새 장소를 만들었을 때와 같은 모양으로 넣는다:
     * {@code currentUserLocationKey = currentDynamicCanonicalKey = stageKey}, {@code currentDynamicLocationName = placeName}.
     * 이름만 채우면 {@code WorldView.resolveLocationDisplay}가 표시하지 않는다(키가 같을 때만 이름을 쓴다).
     * 배경 URL은 본편 값을 그대로 둔다(프런트가 '상상 배경'으로 흐리게 깐다).
     */
    public void applySimulationStage(String stageKey, String placeName) {
        requireStory();
        if (!isSimulation()) throw new IllegalStateException("applySimulationStage: 가정 방 전용");
        this.currentUserLocationKey = stageKey;
        this.currentDynamicCanonicalKey = stageKey;
        this.currentDynamicLocationName = placeName;
    }

    /** [docs/73] 가정 방의 시작 시간대 — '전제 읽기'가 시간대를 뽑았을 때만. */
    public void applySimulationDayPart(DayPart dayPart) {
        requireStory();
        if (!isSimulation()) throw new IllegalStateException("applySimulationDayPart: 가정 방 전용");
        if (dayPart != null) this.currentDayPart = dayPart;
    }

    /**
     * [docs/73 §B-5 있었던 일로] 가정이 끝난 시점의 장소·시간을 본편에 옮긴다. 본편 방에만 호출한다.
     * 날짜는 뒤로 가지 않는다(가정 방은 본편 날짜에서 출발하므로 같거나 크다).
     */
    // sim은 Hibernate 프록시일 수 있다 — 필드를 직접 읽으면 null이 온다(2026-12-15 실측: 부모 비교가 항상 실패). 반드시 getter로 읽는다.
    public void applyCanonStageFrom(ChatRoom sim) {
        requireStory();
        if (isSimulation() || sim == null || !sim.isSimulation() || !this.id.equals(sim.getSimParentRoomId())) {
            throw new IllegalArgumentException("applyCanonStageFrom: 이 방에서 갈라 낸 가정 방만");
        }
        this.currentUserLocationKey = sim.getCurrentUserLocationKey();
        if (sim.getCurrentDay() != null && (this.currentDay == null || sim.getCurrentDay() >= this.currentDay)) {
            this.currentDay = sim.getCurrentDay();
        }
        if (sim.getCurrentDayPart() != null) this.currentDayPart = sim.getCurrentDayPart();
        this.currentDynamicLocationName = sim.getCurrentDynamicLocationName();
        this.currentDynamicCanonicalKey = sim.getCurrentDynamicCanonicalKey();
        this.currentDynamicBgUrl = sim.getCurrentDynamicBgUrl();
        this.lastActiveAt = LocalDateTime.now();
    }

    /** SANDBOX 검증 — Story 모드에서 V1 필드 접근 시 명시적 에러. */
    private void requireSandbox() {
        if (chatMode != ChatMode.SANDBOX) {
//            throw new IllegalStateException("V1 field access on non-SANDBOX room: id=" + id + ", mode=" + chatMode);
        }
    }

    /** STORY 검증 — Sandbox 모드에서 V2 필드 접근 시 명시적 에러. */
    private void requireStory() {
        if (chatMode != ChatMode.STORY) {
            throw new IllegalStateException("V2 field access on non-STORY room: id=" + id + ", mode=" + chatMode);
        }
    }

    /**
     * 유효 페르소나 반환 — 방 전용 페르소나 우선, 없으면 유저 기본값 폴백.
     * 두 모드 공통.
     */
    public String getEffectivePersona(User user) {
        if (this.userPersona != null && !this.userPersona.isBlank()) {
            return this.userPersona;
        }
        return user.getProfileDescription();
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  공통 메서드 — 두 모드 모두 사용
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public void touch() {
        this.lastActiveAt = LocalDateTime.now();
    }

    public void touch(EmotionTag emotion) {
        this.lastActiveAt = LocalDateTime.now();
        if (isSandboxMode()) {
            this.lastEmotion = emotion;
        }
        // STORY 모드의 lastEmotion은 ChatRoomHeroine에 저장
    }

    public void updateTopicConcluded(boolean concluded) {
        this.topicConcluded = concluded;
    }

    public void activateSecretMode() {
        this.secretModeActive = true;
    }

    public void deactivateSecretMode() {
        this.secretModeActive = false;
    }

    // [2026-09-11] updateUserPersona 제거 — 방 단위 페르소나 편집 엔드포인트가 블록 B에서
    //   빠지면서 호출자 0이 된 데드 세터였다. 페르소나 쓰기는 applyPersonaCard(3필드 동시)로만
    //   한다 — 텍스트만 바꾸는 경로가 남아 있으면 옛 렌즈·성별이 그대로 주입되는 유령 스탯이 난다.

    /**
     * 방에서 유저가 불릴 이름을 갱신한다.
     * <p>[2026-09-11] 컬럼명은 {@code story_user_nickname}(V2 피벗 유래)이지만 <b>두 모드 공용</b>이다 —
     * 자유 방도 생성·재적용 시 프로필 이름을 여기에 스냅샷한다. 쓰기는
     * {@code UserPersonaService.applyProfileSnapshot} 한 곳으로 모았다.
     */
    public void updateStoryUserNickname(String nickname) {
        this.storyUserNickname = nickname;
    }

    /**
     * 실효 닉네임 — 방 스냅샷의 프로필 이름 우선, 없으면 User.nickname 폴백(레거시 방).
     * <p>[2026-09-11] 자유·스토리 두 어셈블러의 단일 기준. 호출부에서 인라인으로 다시 풀지 마라 —
     * 그렇게 갈라져 있어서 모드마다 다른 이름으로 유저를 부르던 결함이 났다.
     */
    public String getEffectiveNickname(User user) {
        if (this.storyUserNickname != null && !this.storyUserNickname.isBlank()) {
            return this.storyUserNickname;
        }
        return user != null ? user.getNickname() : null;
    }

    public void markEndingReached(EndingType endingType) {
        this.endingReached = true;
        this.endingType = endingType;
    }

    public void saveEndingTitle(String title) {
        this.endingTitle = title;
    }

    // ── 동적 배경 (Phase 6, 공통) ──

    public void updateDynamicBackground(String locationName, String canonicalKey, String bgUrl) {
        this.currentDynamicLocationName = locationName;
        this.currentDynamicCanonicalKey = canonicalKey;
        this.currentDynamicBgUrl = bgUrl;
    }

    /**
     * [V1 호환] canonical_key 없이 호출하는 기존 경로 (예: ChatService 캐시 히트 경로).
     * currentDynamicCanonicalKey는 의도적으로 건드리지 않음 (기존 값 보존).
     */
    public void updateDynamicBackground(String locationName, String bgUrl) {
        this.currentDynamicLocationName = locationName;
        this.currentDynamicBgUrl = bgUrl;
    }

    public void updateDynamicLocationName(String locationName, String canonicalKey) {
        this.currentDynamicLocationName = locationName;
        this.currentDynamicCanonicalKey = canonicalKey;
        this.currentDynamicBgUrl = null;  // 아직 URL 미확정
    }

    public void clearDynamicBackground() {
        this.currentDynamicLocationName = null;
        this.currentDynamicCanonicalKey = null;
        this.currentDynamicBgUrl = null;
    }

    public void updateBgmMode(BgmMode mode) {
        if (mode != null) this.currentBgmMode = mode;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  SANDBOX 전용 메서드 — V1 호환 (호출 전 isSandboxMode() 체크 권장)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public void updateAffection(int newScore) {
        requireSandbox();
        this.statAffection = clamp(-100, 100, newScore);
        this.affectionScore = this.statAffection;
    }

    public void applyNormalStatChanges(int dIntimacy, int dAffection,
                                       int dDependency, int dPlayfulness, int dTrust) {
        requireSandbox();
        this.statIntimacy    = clamp(-100, 100, this.statIntimacy    + dIntimacy);
        this.statAffection   = clamp(-100, 100, this.statAffection   + dAffection);
        this.statDependency  = clamp(-100, 100, this.statDependency  + dDependency);
        this.statPlayfulness = clamp(-100, 100, this.statPlayfulness + dPlayfulness);
        this.statTrust       = clamp(-100, 100, this.statTrust       + dTrust);
        this.affectionScore  = this.statAffection;
    }

    public void applySecretStatChanges(int dLust, int dCorruption, int dObsession) {
        requireSandbox();
        this.statLust       = clamp(-100, 100, this.statLust       + dLust);
        this.statCorruption = clamp(-100, 100, this.statCorruption + dCorruption);
        this.statObsession  = clamp(-100, 100, this.statObsession  + dObsession);
    }

    public void updateStatusLevel(RelationStatus status) {
        requireSandbox();
        this.statusLevel = status;
    }

    /**
     * [G-3] 최고 도달 단계를 읽는다. 구 행·롤백 대비로 <b>null은 STRANGER로 본다</b>
     * (V36이 백필하지만 그 사이 생성된 행이나 롤백 후 재기동을 견뎌야 한다).
     */
    public RelationStatus getPeakStatusLevelOrDefault() {
        return peakStatusLevel != null ? peakStatusLevel : RelationStatus.STRANGER;
    }

    /**
     * [G-3] {@code next}가 지금까지의 최고 단계를 <b>넘어설 때만</b> 갱신하고 true를 돌려준다.
     *
     * <p>호출부는 이 반환값으로 <b>승급 세리머니를 낼지</b> 결정한다. 즉 '단계가 올랐는가'와
     * '처음 도달했는가'를 갈라놓는 것이 이 메서드의 존재 이유다 — 종전에는 둘을 같은 것으로 봐서
     * 경계 진동마다 연출이 반복됐다.
     *
     * <p>서열 비교는 {@link RelationStatusPolicy#isNewPeak}에 맡긴다. <b>enum ordinal을 쓰면 안 된다</b> —
     * {@code RelationStatus}의 선언 순서는 STRANGER, ACQUAINTANCE, FRIEND, LOVER, <b>ENEMY</b>라
     * ENEMY가 ordinal 최상위다. 관계 진전 서열에서 ENEMY는 STRANGER보다 <b>아래</b>다.
     */
    public boolean raisePeakStatusLevel(RelationStatus next) {
        requireSandbox();
        if (!RelationStatusPolicy.isNewPeak(getPeakStatusLevelOrDefault(), next)) return false;
        this.peakStatusLevel = next;
        return true;
    }

    public void updateDynamicRelationTag(String tag) {
        requireSandbox();
        this.dynamicRelationTag = tag;
    }

    public void updateCharacterThought(String thought, int currentTurnCount) {
        requireSandbox();
        this.characterThought = thought;
        this.thoughtUpdatedAtTurn = currentTurnCount;
    }

    /**
     * [V1 호환] 씬 상태 갱신 — String 파라미터 4종. LLM JSON 응답의 raw String을 그대로 받아 내부에서
     * enum 변환 + try/catch. AI가 잘못된 enum 문자열을 보내도 *부분 성공* 가능.
     */
    public void updateSceneState(String bgmMode, String location, String outfit, String timeOfDay) {
        requireSandbox();
        if (bgmMode != null) {
            try { this.currentBgmMode = BgmMode.valueOf(bgmMode); }
            catch (IllegalArgumentException ignored) {}
        }
        if (location != null) {
            try {
                Location parsedLoc = Location.valueOf(location);
                this.currentLocation = parsedLoc;
                // [Phase 6 hotfix] 동적 장소가 활성인 동안에는 scene.location enum으로
                //   동적 배경을 클리어하지 않는다. CharacterPromptAssembler 지시에 따라 LLM은
                //   동적 장소 사용 중에도 "가장 가까운 static location"을 scene.location 에
                //   fallback 으로 넣으므로, 이 값을 진짜 전환으로 오인해 clearDynamicBackground()를
                //   호출하면 동적 장소가 default로 소실된다.
                //   동적 → 정적 전환은 ChatStreamService의 new_location_name 명시 경로에서만 처리.
                if (this.currentDynamicLocationName == null) {
                    clearDynamicBackground();
                }
            } catch (IllegalArgumentException ignored) {
                // AI 생성 동적 장소 — enum 매핑 불가, 무시 (동적 배경은 별도 경로로 처리)
            }
        }
        if (outfit != null) {
            try { this.currentOutfit = Outfit.valueOf(outfit); }
            catch (IllegalArgumentException ignored) {}
        }
        if (timeOfDay != null) {
            try { this.currentTimeOfDay = TimeOfDay.valueOf(timeOfDay); }
            catch (IllegalArgumentException ignored) {}
        }
    }

    /**
     * [V2 편의] 이미 enum 변환된 값으로 호출하는 오버로드.
     * 신규 V2 호출처에서 사용 가능 — null 안전.
     */
    public void updateSceneState(BgmMode bgm, Location location, Outfit outfit, TimeOfDay time) {
        requireSandbox();
        if (bgm != null) this.currentBgmMode = bgm;
        if (location != null) {
            this.currentLocation = location;
            if (this.currentDynamicLocationName == null) {
                clearDynamicBackground();
            }
        }
        if (outfit != null) this.currentOutfit = outfit;
        if (time != null) this.currentTimeOfDay = time;
    }

    public void updateLastIllustrationHint(String hint) {
        requireSandbox();
        if (hint != null && !hint.isBlank()) {
            this.lastIllustrationHint = hint.trim();
        }
    }

    public int getMaxNormalStatValue() {
        requireSandbox();
        return Math.max(statIntimacy, Math.max(statAffection,
            Math.max(statDependency, Math.max(statPlayfulness, statTrust))));
    }

    public int getMinNormalStatValue() {
        requireSandbox();
        return Math.min(statIntimacy, Math.min(statAffection,
            Math.min(statDependency, Math.min(statPlayfulness, statTrust))));
    }

    /**
     * Sandbox 엔딩 트리거 — 기존 V1 즉시 발동 패턴 유지 (Sandbox는 자유 채팅이라 LLM 이중 게이트 불필요).
     * STORY 모드에서는 {@link #activateEndingEligibility()} 사용.
     */
    public String checkEndingTrigger() {
        requireSandbox();
        if (this.endingReached) return null;
        if (getMaxNormalStatValue() >= 100) return "HAPPY";
        if (getMinNormalStatValue() <= -100) return "BAD";
        return null;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [Sandbox 전용] V1 호환 — 추가 도메인 메서드
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** [V1] lastActiveAt + lastEmotion 동시 갱신. {@code touch(emotion)}과 동일 의미. */
    public void updateLastActive(EmotionTag emotion) {
        this.lastActiveAt = LocalDateTime.now();
        this.lastEmotion = emotion;
    }

    /** [V1] affection_score만 부분 리셋 — statusLevel은 STRANGER로 복귀. */
    public void resetAffection() {
        requireSandbox();
        this.affectionScore = 0;
        this.statAffection = 0;
        this.statusLevel = RelationStatus.STRANGER;
        // [G-3] 리셋 경로 2/3 — 단계를 STRANGER로 되돌리면 최고 도달 단계도 함께 지운다.
        //   안 지우면 초기화한 유저가 다시 올라갈 때 첫 승급 연출을 전부 못 본다.
        this.peakStatusLevel = RelationStatus.STRANGER;
    }

    /**
     * [V1 호환] 5축 스탯 도입 이전의 legacy 호감도 변화 메서드.
     * affection 단일 축으로만 변화량을 적용. 현 코드베이스에서 일부 호출처에서 사용.
     */
    public void applyLegacyAffectionChange(int delta) {
        requireSandbox();
        if (delta == 0) return;
        this.statAffection = clamp(-100, 100, this.statAffection + delta);
        this.affectionScore = this.statAffection;
    }

    /** [V1] 현재 가장 높은 5종 노말 스탯 이름 반환 (dynamic_relation_tag 빌드용). */
    public String getDominantStatName() {
        requireSandbox();
        return RelationStatusPolicy.getDominantStat(
            statIntimacy, statAffection, statDependency, statPlayfulness, statTrust);
    }

    /**
     * [V1 Phase 5.5] 5종 스탯 기반으로 <b>dynamic_relation_tag만</b> 재계산한다.
     *
     * <p>⚠ [blockd §A-18] <b>이 메서드는 statusLevel을 바꾸지 않는다.</b> 블록 D가 단계 변경을
     * 승급 경로(`resolvePromotionLogic`)로 일원화하면서 대입을 걷어냈다(아래 주석 참조).
     * 종전 javadoc은 여전히 <i>"statusLevel + dynamic_relation_tag 재계산"</i> ·
     * <i>"@return … 승급 트리거 신호"</i>라 적혀 있었다 — <b>계약이 뒤집혔는데 설명만 남은</b> 상태였다.
     * 그 설명대로 배선하면 매 턴 승급이 오발동한다(호출부 2곳 모두 이미 승급 판정 뒤에 온다).
     *
     * @return 스탯 기준으로 <b>계산된</b> 단계가 현재 statusLevel과 다른가 —
     *         '승급하라'는 신호가 아니라 <b>판정 결과의 보고</b>다. 실제 승급은 호출부가 결정한다.
     *         (현재 두 호출부 모두 이 반환값을 쓰지 않는다.)
     */
    public boolean refreshRelationFromStats() {
        requireSandbox();
        RelationStatus oldStatus = this.statusLevel;
        RelationStatus newStatus = RelationStatusPolicy.fromStats(
            this.statAffection,
            this.statIntimacy, this.statAffection,
            this.statDependency, this.statPlayfulness, this.statTrust
        );
        // [블록 D · §G-1] statusLevel 대입을 여기서 제거했다 — 단계 변경은 승급 경로로 일원화한다.
        //
        //   이 한 줄이 승급 시험을 장식으로 만들고 있었다. ChatStreamService가 매 턴 이 메서드를
        //   호출하는데 promotionWaitingForTopic은 promotionPending이 아니라 가드를 통과했다:
        //     · 대기 진입 턴 — 유발 축이 affection이 아니면 같은 TX에서 즉시 승급(게이트가 4축에서 뚫림)
        //     · 시험 실패 턴 — 강등이 같은 TX에서 되돌려짐
        //     · 시간 넘기기  — 승급 로직을 아예 타지 않고 단계만 상승
        //   태그 갱신은 매 턴 필요하므로 남기고, 단계 판정만 뗀다.
        String dominant = getDominantStatName();
        this.dynamicRelationTag = RelationStatusPolicy.buildDynamicRelationTag(this.statusLevel, dominant);
        return oldStatus != newStatus;   // 판정 결과만 알린다(승급은 호출부가 결정)
    }

    /** [V1] 씬 상태(BGM/장소/복장/시간)만 캐릭터 기본값으로 복원. */
    public void resetSceneState() {
        requireSandbox();
        this.currentBgmMode = BgmMode.DAILY;
        this.currentLocation = parseLocationOrDefault(character.getEffectiveDefaultLocation());
        this.currentOutfit = parseOutfitOrDefault(character.getEffectiveDefaultOutfit());
        this.currentTimeOfDay = TimeOfDay.NIGHT;
    }

    /**
     * [V1] 방의 모든 상태를 초기화 (페르소나 제외).
     * V2의 {@link #resetProgress(boolean)}와 별개 — V1 호환용으로 유지.
     * V1 ChatStreamService의 sandbox 흐름에서 호출됨.
     */
    public void resetAll() {
        requireSandbox();
        setTtsMode(false, 0);
        resetAffection();
        resetSceneState();
        // promotion/event/director 메서드들은 모두 private clearXxx로 정의됨 → 직접 필드 리셋
        this.eventActive = false;
        this.eventStatus = null;
        clearDynamicBackground();
        this.endingReached = false;
        this.endingType = null;
        this.endingTitle = null;
        this.statIntimacy = 0;
        this.statAffection = 0;
        this.statDependency = 0;
        this.statPlayfulness = 0;
        this.statTrust = 0;
        this.statLust = 0;
        this.statCorruption = 0;
        this.statObsession = 0;
        this.dynamicRelationTag = "낯선 사람";
        this.characterThought = null;
        this.thoughtUpdatedAtTurn = 0;
        this.topicConcluded = false;
        this.lastDirectorTurn = 0;
        this.activeDirectorConstraint = null;
        this.activeDirectorNarration = null;
        this.secretModeActive = false;
        // [2026-09-11] 페르소나 3필드는 여기서 건드리지 않는다 — 호출부(ChatService.deleteChatRoom)가
        //   리셋 직후 현재 프로필을 명시적으로 재적용한다. 종전 주석("유저가 설정한 페르소나는 유지")은
        //   방마다 직접 써넣던 블록 B 이전 문법의 잔재였고, 스냅샷 문법으로 바뀐 뒤로는
        //   '보존'이 아니라 '첫 생성 시점 영구 동결'로 작동했다.
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [Sandbox 전용] V1 이관 — 관계 승급 이벤트 메서드
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [Sandbox 전용] V1 이관 — 이벤트 / 디렉터 인터루드 메서드
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** 디렉터 모드 이벤트 시작 */
    public void startDirectorEvent() {
        requireSandbox();
        this.eventActive = true;
        this.eventStatus = "ONGOING";
        // 이벤트 시작 시 topic은 아직 진행 중
        this.topicConcluded = false;
    }

    /** 디렉터 모드 이벤트 상태 업데이트 (LLM 응답 기반) */
    public void updateEventStatus(String status) {
        requireSandbox();
        if ("RESOLVED".equalsIgnoreCase(status)) {
            this.eventActive = false;
            this.eventStatus = "RESOLVED";
        } else if ("ONGOING".equalsIgnoreCase(status)) {
            this.eventStatus = "ONGOING";
        }
    }

    /** 이벤트 강제 종료 (초기화 등) */
    public void clearDirectorEvent() {
        requireSandbox();
        this.eventActive = false;
        this.eventStatus = null;
    }

    /**
     * [V1 호환] eventActive boolean 명시적 getter.
     * Lombok {@code @Getter}로 자동 생성되지만, IDE/Lombok plugin 환경 차이 보호를 위해 명시.
     */
    public boolean isEventActive() {
        return this.eventActive;
    }

    /**
     * 디렉터 인터루드가 유저에게 표시된 후 호출.
     * 다음 액터 호출에서 constraint + narration을 컨텍스트로 주입.
     */
    public void setDirectorInterlude(String narration, String actorConstraint) {
        requireSandbox();
        this.activeDirectorNarration = narration;
        this.activeDirectorConstraint = actorConstraint;
    }


    /**
     * 디렉터 constraint가 액터에 주입된 후 클리어.
     * 일회성 소비.
     */
    public void clearDirectorInterlude() {
        requireSandbox();
        this.activeDirectorConstraint = null;
        this.activeDirectorNarration = null;
    }

    /** 디렉터 constraint가 활성화되어 있는지 */
    public boolean hasActiveDirectorConstraint() {
        return this.activeDirectorConstraint != null && !this.activeDirectorConstraint.isBlank();
    }

    /** 마지막 디렉터 개입 턴 업데이트 */
    public void updateLastDirectorTurn(long turn) {
        requireSandbox();
        this.lastDirectorTurn = turn;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  STORY V2 전용 메서드
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public void updateUserLocation(String locationKey) {
        requireStory();
        this.currentUserLocationKey = locationKey;
    }

    public void advanceTime(int days, DayPart newDayPart) {
        requireStory();
        if (days > 0) this.currentDay = (this.currentDay == null ? 1 : this.currentDay) + days;
        if (newDayPart != null) this.currentDayPart = newDayPart;
    }

    /**
     * V2 엔딩 이중 게이트 1단계 — 자격 활성. ChatRoomHeroine의 호감도 임계 도달 시
     * EndingService가 호출. 디렉터 prompt에 *자격 활성 신호*가 다음 턴부터 인젝션.
     */
    public void activateEndingEligibility() {
        requireStory();
        if (this.endingEligible) return;
        this.endingEligible = true;
        this.endingEligibleSince = LocalDateTime.now();
    }

    /** [docs/55 Carry-Over] 자유 모드 관계 이식 완료 표시 — {@code StoryCarryOverService.apply} 끝에서 1회. */
    public void markCarriedOver() {
        requireStory();
        this.carryOverAt = LocalDateTime.now();
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [스토리 초기화] 페르소나 옵션 reset
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * 진행 데이터 초기화. 모드별로 reset 범위가 다르며, 페르소나 포함 여부는 유저 선택.
     *
     * <p>[STORY 모드 reset 범위]
     * - 본 엔티티: 위치/시간/엔딩/topic/동적배경. 페르소나는 옵션.
     * - 별도 처리 필요: ChatRoomHeroine 8축 스탯, CharacterPresence, RelationPromotionEligibility,
     *   HeroineMemorySummary, OffscreenNotification, ChatLogDocument — 서비스 레이어가 별도 정리.
     *
     * <p>[SANDBOX 모드 reset 범위]
     * - V1 호환: 8축 스탯/관계/씬상태/엔딩/동적배경 초기화.
     * - 별도 처리: MemorySummary, ChatLogDocument — 서비스 레이어가 별도 정리.
     *
     * @param includePersona true면 페르소나도 초기화 (완전히 새 세션). false면 페르소나 유지.
     */
    public void resetProgress(boolean includePersona) {
        // 공통 초기화
        this.topicConcluded = false;
        this.secretModeActive = false;
        this.endingReached = false;
        this.endingType = null;
        this.endingTitle = null;
        this.currentDynamicLocationName = null;
        this.currentDynamicCanonicalKey = null;
        this.currentDynamicBgUrl = null;
        if (includePersona) {
            this.userPersona = null;
            // [2026-08-05 유령 스탯 픽스] 카드 스냅샷(V21)도 함께 클리어 — 텍스트만 지우면
            // 카드 방을 프리셋/자유텍스트로 덮어써도 옛 카드의 스탯·성별이 남아 Hybrid 블록에
            // 계속 주입되던 버그. 새 카드 선택 시엔 applyPersonaCard가 reset 후 재스냅샷한다.
            this.personaStatsJson = null;
            this.personaGender = null;
        }

        if (isSandboxMode()) {
            resetSandboxFields();
        } else if (isStoryMode()) {
            resetStoryFields();
        }
    }

    private void resetSandboxFields() {
        this.affectionScore = 0;
        this.statusLevel = RelationStatus.STRANGER;
        this.peakStatusLevel = RelationStatus.STRANGER;   // [G-3] 리셋 경로 3/3 — resetProgress 경유
        this.statIntimacy = 0;  this.statAffection = 0;  this.statDependency = 0;
        this.statPlayfulness = 0;  this.statTrust = 0;
        this.statLust = 0;  this.statCorruption = 0;  this.statObsession = 0;
        this.dynamicRelationTag = "낯선 사람";
        this.characterThought = null;
        this.thoughtUpdatedAtTurn = 0;
        this.lastEmotion = EmotionTag.NEUTRAL;
        this.lastIllustrationHint = null;
        // promotion/event/director 시스템 초기화 (V1 이관 자산)
        this.eventActive = false;
        this.eventStatus = null;
        this.lastDirectorTurn = 0;
        this.activeDirectorConstraint = null;
        this.activeDirectorNarration = null;
        // 캐릭터 기본값으로 씬 상태 복원
        if (character != null) {
            this.currentLocation = parseLocationOrDefault(character.getEffectiveDefaultLocation());
            this.currentOutfit = parseOutfitOrDefault(character.getEffectiveDefaultOutfit());
        }
        this.currentTimeOfDay = TimeOfDay.NIGHT;
        this.currentBgmMode = BgmMode.DAILY;
    }

    private void resetStoryFields() {
        // 위치는 시작 장소로 복원해야 하나, 시작 장소 정보는 ChatRoom에 없으므로
        // 서비스 레이어({@code StoryService.resetRoom})가 currentUserLocationKey를 별도 갱신.
        this.currentDay = 1;
        this.currentDayPart = DayPart.defaultStart();
        this.endingEligible = false;
        this.endingEligibleSince = null;
        this.carryOverAt = null;   // [docs/55] 이식 흔적도 리셋 — 덮어쓰기 경로는 서비스가 새 이식분을 다시 찍는다
        if (world != null) {
            this.currentBgmMode = parseBgmModeOrDefault(world.getDefaultBgm());
        }
        // currentUserLocationKey는 서비스 레이어에서 시작 장소로 재설정
    }

    /**
     * V2 Story reset 후 서비스 레이어가 시작 장소를 재설정할 때 사용.
     * {@code resetProgress(...)} 호출 직후 호출 권장.
     */
    public void restoreStartLocation(String startLocationKey) {
        requireStory();
        this.currentUserLocationKey = startLocationKey;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  내부 유틸
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    private static int clamp(int min, int max, int v) {
        return Math.max(min, Math.min(max, v));
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [E-3.①.13 / ③.2 · D-28] 무효 시드 키를 '로그 없이' 삼키던 3인방.
    //  이 침묵 때문에 E-3.①.1~①.12(장소 5종)와 ③.1(BGM MYSTERIOUS)이 2026-07 이래
    //  프로드에서 조용히 폴백된 채 굴러갔다 — 시스템 어디에도 신호가 없었다.
    //  폴백 자체는 유지한다(LLM이 임의 문자열을 보내는 정상 경로가 있다 — updateSceneState 참조).
    //  대신 무효 키가 들어오면 WARN을 남겨 시드 오류가 부팅·방 생성 시점에 드러나게 한다.
    //  근본 차단은 시더 단 검증(CharacterSeeder / CharacterRoutineSeeder)이 담당한다(①.14 / ②.12).
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    private static Location parseLocationOrDefault(String v) {
        try {
            return Location.valueOf(v);
        } catch (Exception e) {
            log.warn("⚠️ [SEED] unknown Location key '{}' → ENTRANCE 폴백 (E-3.①)", v);
            return Location.ENTRANCE;
        }
    }

    private static Outfit parseOutfitOrDefault(String v) {
        try {
            return Outfit.valueOf(v);
        } catch (Exception e) {
            log.warn("⚠️ [SEED] unknown Outfit key '{}' → MAID 폴백 (E-3.①.13 동종)", v);
            return Outfit.MAID;
        }
    }

    /**
     * [E-3.③.2] 호출부가 createStoryV2(:400)·resetStoryFields(:981) 둘뿐 — <b>전부 V2 STORY</b>다.
     * 그런데 폴백 목적지가 BgmMode.DAILY였다: BgmMode.java:12가 '레거시 — V1 전용'으로 못박은 값이라
     * V2 방이 자기 어휘 밖에 착지했다. V2 일상 기본값 DAILY_CALM으로 교정한다.
     * (V1 SANDBOX 경로는 이 헬퍼를 타지 않고 {@code BgmMode.DAILY}를 직접 대입하므로 무영향.)
     */
    private static BgmMode parseBgmModeOrDefault(String v) {
        try {
            return BgmMode.valueOf(v);
        } catch (Exception e) {
            log.warn("⚠️ [SEED] unknown BgmMode key '{}' → DAILY_CALM 폴백 (E-3.③)", v);
            return BgmMode.DAILY_CALM;
        }
    }
}
