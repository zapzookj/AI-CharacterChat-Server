package com.spring.aichat.domain.heroine;

import com.spring.aichat.domain.character.Character;
import com.spring.aichat.domain.chat.ChatRoom;
import com.spring.aichat.domain.enums.EmotionTag;
import com.spring.aichat.domain.enums.RelationStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * [V2 Story] 채팅방-히로인 다대다 + 캐릭터별 모든 상태 저장
 *
 * <p>V2 Story의 ChatRoom은 *World 단위*이고 1방에 히로인 3명까지 참여 가능.
 * 각 히로인별로 *독립된 관계 상태*를 가져야 한다. 이 엔티티가 그 컨테이너.
 *
 * <p>[저장 정보]
 * - 8축 스탯 (V1 ChatRoom에서 이전): normal 5축 + secret 3축
 * - 관계 단계, 동적 관계 태그
 * - 속마음 (innerThought), 해금 여부
 * - 마지막 화자였을 때의 감정 태그
 * - 마지막 일러스트 hint (캐릭터 일러스트 생성 시 사용)
 * - 입장 시점
 *
 * <p>[Theater 결함 A 통합]
 * 캐릭터별 누적 메모리는 별도 테이블({@link com.spring.aichat.domain.memory.HeroineMemorySummary})로
 * 분리. Theater도 같은 테이블 사용 → 결함 A 자연 해결. 본 엔티티는 *세션 단위 상태*만.
 *
 * <p>[관계 단계 LLM 자율 발동 패턴]
 * - {@code statusLevel} 갱신은 {@link com.spring.aichat.domain.chat.RelationPromotionEligibility}
 *   triggered 시점에만 발생.
 * - 호감도 임계값 도달은 *자격 활성*일 뿐, statusLevel 즉시 갱신 안 함 (Q-9 이중 게이트 패턴).
 */
@Getter
@NoArgsConstructor
@Entity
@Table(name = "chat_room_heroines",
    uniqueConstraints = {
        @UniqueConstraint(name = "uk_room_heroine",
            columnNames = {"chat_room_id", "character_id"})
    },
    indexes = {
        @Index(name = "idx_heroine_room", columnList = "chat_room_id"),
        @Index(name = "idx_heroine_char", columnList = "character_id")
    })
public class ChatRoomHeroine {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /**
     * 동시 stat 갱신 lost update 차단.
     * 멀티 히로인 동시 응답 처리 시(LLM이 한 응답에서 여러 캐릭터 stat 변경) lock contention 회피.
     */
    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "chat_room_id", nullable = false)
    private ChatRoom chatRoom;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "character_id", nullable = false)
    private Character character;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  8축 스탯 (normal 5축 + secret 3축)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    @Column(name = "stat_intimacy",    nullable = false)  private int statIntimacy    = 0;
    @Column(name = "stat_affection",   nullable = false)  private int statAffection   = 0;
    @Column(name = "stat_dependency",  nullable = false)  private int statDependency  = 0;
    @Column(name = "stat_playfulness", nullable = false)  private int statPlayfulness = 0;
    @Column(name = "stat_trust",       nullable = false)  private int statTrust       = 0;

    @Column(name = "stat_lust",        nullable = false)  private int statLust        = 0;
    @Column(name = "stat_corruption",  nullable = false)  private int statCorruption  = 0;
    @Column(name = "stat_obsession",   nullable = false)  private int statObsession   = 0;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  관계 / 동적 태그
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    @Enumerated(EnumType.STRING)
    @Column(name = "status_level", nullable = false, length = 30)
    private RelationStatus statusLevel = RelationStatus.STRANGER;

    @Column(name = "dynamic_relation_tag", length = 50)
    private String dynamicRelationTag;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  속마음 / 감정 / 일러스트 hint
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** 가장 최근 이 히로인의 속마음 텍스트 (LLM이 출력 시 갱신). nullable. */
    @Column(name = "character_thought", columnDefinition = "TEXT")
    private String characterThought;

    /** 속마음 갱신 시점의 턴 카운트 (해금 만료 판단용). */
    @Column(name = "thought_updated_at_turn", nullable = false)
    private int thoughtUpdatedAtTurn = 0;

    /** 가장 최근 이 히로인이 화자였을 때의 감정 태그. */
    @Enumerated(EnumType.STRING)
    @Column(name = "last_emotion", length = 30)
    private EmotionTag lastEmotion;

    /** 가장 최근 이 히로인의 일러스트 hint (Phase 6, 캐릭터 일러스트 생성 시). */
    @Column(name = "last_illustration_hint", columnDefinition = "TEXT")
    private String lastIllustrationHint;

    /**
     * [docs/55 Carry-Over] 이 관계를 이식해 온 자유 모드(SANDBOX) 방 id. null이면 스토리에서 새로 시작한 관계.
     * 오프닝 [OPENING-REUNION] 지시(첫 만남이 아니라 재회로 열기) 판정에 쓴다.
     */
    @Column(name = "carried_from_room_id")
    private Long carriedFromRoomId;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  메타
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** 이 히로인이 방에 합류한 시점 (StoryCreateFlow에서 선택된 시점). */
    @Column(name = "selected_at", nullable = false, updatable = false)
    private LocalDateTime selectedAt;

    /** 이 히로인이 마지막으로 화자였던 시점. 라우팅 디폴트(최근 화자) 결정용. */
    @Column(name = "last_spoken_at")
    private LocalDateTime lastSpokenAt;

    @PrePersist
    void prePersist() {
        if (this.selectedAt == null) {
            this.selectedAt = LocalDateTime.now();
        }
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  Factory
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public static ChatRoomHeroine create(ChatRoom chatRoom, Character character) {
        ChatRoomHeroine h = new ChatRoomHeroine();
        h.chatRoom = chatRoom;
        h.character = character;
        h.dynamicRelationTag = "낯선 사람";
        return h;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  스탯 변경
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public void applyNormalStatChanges(int dIntimacy, int dAffection,
                                       int dDependency, int dPlayfulness, int dTrust) {
        this.statIntimacy    = clamp(this.statIntimacy    + dIntimacy);
        this.statAffection   = clamp(this.statAffection   + dAffection);
        this.statDependency  = clamp(this.statDependency  + dDependency);
        this.statPlayfulness = clamp(this.statPlayfulness + dPlayfulness);
        this.statTrust       = clamp(this.statTrust       + dTrust);
    }

    public void applySecretStatChanges(int dLust, int dCorruption, int dObsession) {
        this.statLust       = clamp(this.statLust       + dLust);
        this.statCorruption = clamp(this.statCorruption + dCorruption);
        this.statObsession  = clamp(this.statObsession  + dObsession);
    }

    public int getMaxNormalStat() {
        return Math.max(statIntimacy, Math.max(statAffection,
            Math.max(statDependency, Math.max(statPlayfulness, statTrust))));
    }

    public int getMinNormalStat() {
        return Math.min(statIntimacy, Math.min(statAffection,
            Math.min(statDependency, Math.min(statPlayfulness, statTrust))));
    }

    /**
     * 호감도(=statAffection) 게터. 관계 승급 자격 판정의 기준 스탯.
     * V1 {@code ChatRoom.affectionScore}와 의미 동일.
     */
    public int getAffectionScore() {
        return this.statAffection;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  관계 단계 / 태그 갱신 — LLM 자율 발동(RelationPromotionEligibility.triggered)에서만 호출
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public void promoteStatusLevel(RelationStatus newLevel) {
        this.statusLevel = newLevel;
    }

    public void updateDynamicRelationTag(String tag) {
        this.dynamicRelationTag = tag;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  속마음 / 감정 / 일러스트 hint
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public void updateCharacterThought(String thought, int currentTurnCount) {
        this.characterThought = thought;
        this.thoughtUpdatedAtTurn = currentTurnCount;
    }

    public void updateLastEmotion(EmotionTag emotion) {
        if (emotion != null) this.lastEmotion = emotion;
    }

    public void updateLastIllustrationHint(String hint) {
        if (hint != null && !hint.isBlank()) {
            this.lastIllustrationHint = hint.trim();
        }
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  화자 마킹 (라우팅 결정용)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public void markSpoken() {
        this.lastSpokenAt = LocalDateTime.now();
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  reset (스토리 초기화 시 호출)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public void resetProgress() {
        this.statIntimacy = 0;  this.statAffection = 0;  this.statDependency = 0;
        this.statPlayfulness = 0;  this.statTrust = 0;
        this.statLust = 0;  this.statCorruption = 0;  this.statObsession = 0;
        this.statusLevel = RelationStatus.STRANGER;
        this.dynamicRelationTag = "낯선 사람";
        this.characterThought = null;
        this.thoughtUpdatedAtTurn = 0;
        this.lastEmotion = null;
        this.lastIllustrationHint = null;
        this.lastSpokenAt = null;
        this.carriedFromRoomId = null;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [docs/55 Carry-Over] 자유 모드 관계 스냅샷 이식
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * 자유 모드(SANDBOX) 방의 관계 상태를 이 히로인 행에 <b>절대값으로</b> 복사한다(결정 ③: 100% 승계).
     * 8축 스탯·관계 단계·동적 관계 태그·속마음·마지막 감정을 가져오고, 세션 메타(마지막 발화 시각·일러 hint)는 비운다.
     * 호출 전제: 이 행이 방금 {@link #create}로 만들어진 직후(기존 진행 위에 덮지 않는다).
     *
     * @param sandbox chatMode=SANDBOX이고 {@code character}가 이 행의 캐릭터와 같은 방 — 검증은 서비스가 선행
     */
    public void seedFromSandbox(ChatRoom sandbox) {
        if (sandbox == null || !sandbox.isSandboxMode()) {
            throw new IllegalArgumentException("seedFromSandbox: SANDBOX 방만 이식할 수 있다");
        }
        this.statIntimacy    = clamp(nz(sandbox.getStatIntimacy()));
        this.statAffection   = clamp(nz(sandbox.getStatAffection()));
        this.statDependency  = clamp(nz(sandbox.getStatDependency()));
        this.statPlayfulness = clamp(nz(sandbox.getStatPlayfulness()));
        this.statTrust       = clamp(nz(sandbox.getStatTrust()));
        this.statLust        = clamp(nz(sandbox.getStatLust()));
        this.statCorruption  = clamp(nz(sandbox.getStatCorruption()));
        this.statObsession   = clamp(nz(sandbox.getStatObsession()));
        this.statusLevel = sandbox.getStatusLevel() != null ? sandbox.getStatusLevel() : RelationStatus.STRANGER;
        String tag = sandbox.getDynamicRelationTag();
        this.dynamicRelationTag = (tag != null && !tag.isBlank()) ? tag : "낯선 사람";
        this.characterThought = sandbox.getCharacterThought();
        this.thoughtUpdatedAtTurn = 0;
        this.lastEmotion = sandbox.getLastEmotion();
        this.lastIllustrationHint = null;
        this.lastSpokenAt = null;
        this.carriedFromRoomId = sandbox.getId();
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [docs/73 스토리 시뮬레이터] 스토리 → 스토리(가정 방) 복사
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * 본편 히로인 행의 관계 상태를 가정 방의 이 행에 <b>절대값으로</b> 복사한다(docs/73 §B-3).
     * 8축 스탯·관계 단계·관계 태그·속마음·마지막 감정을 가져오고, 세션 메타(발화 시각·일러 hint)와
     * 이식 흔적({@code carriedFromRoomId})은 비운다 — 채우면 오프닝 재회 문구가 따라온다(B-8).
     * 호출 전제: 이 행이 방금 {@link #create}로 만들어진 직후. {@link #seedFromSandbox}는 자유 방만 받아서 별도로 둔다.
     */
    public void seedFromStoryHeroine(ChatRoomHeroine src) {
        if (src == null) throw new IllegalArgumentException("seedFromStoryHeroine: 원본 없음");
        this.statIntimacy    = clamp(src.statIntimacy);
        this.statAffection   = clamp(src.statAffection);
        this.statDependency  = clamp(src.statDependency);
        this.statPlayfulness = clamp(src.statPlayfulness);
        this.statTrust       = clamp(src.statTrust);
        this.statLust        = clamp(src.statLust);
        this.statCorruption  = clamp(src.statCorruption);
        this.statObsession   = clamp(src.statObsession);
        this.statusLevel = src.statusLevel != null ? src.statusLevel : RelationStatus.STRANGER;
        this.dynamicRelationTag = src.dynamicRelationTag;
        this.characterThought = src.characterThought;
        this.thoughtUpdatedAtTurn = 0;
        this.lastEmotion = src.lastEmotion;
        this.lastIllustrationHint = null;
        this.lastSpokenAt = null;
        this.carriedFromRoomId = null;
    }

    /**
     * [docs/73 마음 다이얼] 노말 5축 중 하나를 덮어쓴다(가정 방 전용). 축 이름은 서비스의 다이얼 축 키
     * (INTIMACY·AFFECTION·DEPENDENCE·PLAYFULNESS·TRUST). 시크릿 축은 받지 않는다(E-6).
     * @return 덮어쓰기 전 값
     */
    public int overrideNormalStat(String axis, int value) {
        int v = clamp(value);
        int before;
        switch (axis) {
            case "INTIMACY"    -> { before = statIntimacy;    statIntimacy = v; }
            case "AFFECTION"   -> { before = statAffection;   statAffection = v; }
            case "DEPENDENCE"  -> { before = statDependency;  statDependency = v; }
            case "PLAYFULNESS" -> { before = statPlayfulness; statPlayfulness = v; }
            case "TRUST"       -> { before = statTrust;       statTrust = v; }
            default -> throw new IllegalArgumentException("unknown dial axis: " + axis);
        }
        return before;
    }

    /** [docs/73 관계 건너뛰기] 가정 방의 관계 단계·태그 덮어쓰기. "처음 만난 사이"는 노말·시크릿 수치도 0으로. */
    public void applyRelationSkip(RelationStatus status, String tag, boolean resetStats) {
        this.statusLevel = status;
        this.dynamicRelationTag = tag;
        if (resetStats) {
            this.statIntimacy = 0;  this.statAffection = 0;  this.statDependency = 0;
            this.statPlayfulness = 0;  this.statTrust = 0;
            this.statLust = 0;  this.statCorruption = 0;  this.statObsession = 0;
            this.characterThought = null;
        }
    }

    /** 자유 모드에서 이식된 관계인지. */
    public boolean isCarriedOver() {
        return this.carriedFromRoomId != null;
    }

    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    private static int clamp(int v) {
        return Math.max(-100, Math.min(100, v));
    }
}