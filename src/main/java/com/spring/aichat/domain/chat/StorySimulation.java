package com.spring.aichat.domain.chat;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * [docs/73 스토리 시뮬레이터 「만약에…」] 가정 1편.
 *
 * <p>가정은 본편 방({@code parentRoomId})에서 갈라 낸 진짜 STORY 방({@code simRoomId}, {@code chat_rooms.sim_parent_room_id})
 * 위에서 본편과 같은 엔진으로 흐른다. 이 행은 그 방에 딸린 메타 — 전제·물음·턴·결과·남긴 방법 — 를 들고 있다.
 *
 * <p>⚠ 상태·모드 값은 <b>일반 문자열 컬럼</b>이다({@code @Enumerated} 미사용). Hibernate 6.6은 enum 컬럼에
 * 값 목록 CHECK를 자동 생성하고 ddl-auto는 그걸 갱신하지 않는다 — 값을 하나 늘리는 순간 런타임에만 죽는다(CLAUDE.md §2-7).
 * 허용 값은 아래 상수와 {@code StorySimulationService}의 검증이 정한다.
 */
@Getter
@NoArgsConstructor
@Entity
@Table(name = "story_simulations",
    indexes = {
        @Index(name = "idx_sim_parent_created", columnList = "parent_room_id, created_at"),
        @Index(name = "idx_sim_room", columnList = "sim_room_id"),
        @Index(name = "idx_sim_user", columnList = "user_id")
    })
public class StorySimulation {

    // ── status ──
    public static final String ACTIVE = "ACTIVE";
    public static final String ENDED = "ENDED";
    public static final String CANON = "CANON";
    public static final String DREAM = "DREAM";
    public static final String DISCARDED = "DISCARDED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** 남기기(resolve) 중복 적용을 낙관적 락으로 막는다 — 두 요청이 겹치면 늦은 쪽이 실패한다. */
    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "parent_room_id", nullable = false)
    private Long parentRoomId;

    @Column(name = "sim_room_id", nullable = false)
    private Long simRoomId;

    @Column(name = "heroine_character_id")
    private Long heroineCharacterId;

    @Column(name = "heroine_name", length = 100)
    private String heroineName;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    /** CARD | FREE */
    @Column(name = "input_mode", nullable = false, length = 10)
    private String inputMode;

    /** DIRECT | WATCH */
    @Column(name = "play_mode", nullable = false, length = 10)
    private String playMode;

    /** USUAL | BOLD | CAREFUL */
    @Column(name = "stand_in_tone", nullable = false, length = 10)
    private String standInTone;

    /** CARD: HERE|STORY_PLACE|SPECIAL|CUSTOM · FREE: HERE|ELSEWHERE */
    @Column(name = "where_kind", length = 20)
    private String whereKind;

    /** CARD: NONE|DIAL|RELATION|CUSTOM · FREE: NONE|DIAL */
    @Column(name = "twist_kind", length = 20)
    private String twistKind;

    /** 화면 문장 — "만약에, …". */
    @Column(name = "premise_text", nullable = false, length = 600)
    private String premiseText;

    /** [SIMULATION] 주입용 한 줄 전제(개행·대괄호 정규화 완료). */
    @Column(name = "premise_for_prompt", nullable = false, columnDefinition = "TEXT")
    private String premiseForPrompt;

    @Column(name = "question", length = 200)
    private String question;

    /** 답 후보 JSON 배열(카드 물음만). */
    @Column(name = "answers_json", columnDefinition = "TEXT")
    private String answersJson;

    @Column(name = "bet", length = 100)
    private String bet;

    /** 소비한(과금된) 유저 턴 수. 오프닝은 세지 않는다. */
    @Column(name = "turn", nullable = false)
    private int turn = 0;

    @Column(name = "max_turns", nullable = false)
    private int maxTurns = 8;

    /** 다음 턴을 결말 턴으로 — 답 판정이 답을 찾았을 때. */
    @Column(name = "closing", nullable = false)
    private boolean closing = false;

    /** 첫 장면을 서버가 열어야 하는가(본편 밖에서 시작한 가정 — 로그 0건). */
    @Column(name = "needs_opening", nullable = false)
    private boolean needsOpening = false;

    @Column(name = "canon_eligible", nullable = false)
    private boolean canonEligible = false;

    @Column(name = "canon_blocked_reason", length = 100)
    private String canonBlockedReason;

    @Column(name = "place_name", length = 50)
    private String placeName;

    @Column(name = "special_id", length = 30)
    private String specialId;

    /** 무대 그림이 없는 '상상 배경'인가(프런트 표시용). */
    @Column(name = "imagined", nullable = false)
    private boolean imagined = false;

    @Column(name = "dial_axis", length = 20)
    private String dialAxis;

    @Column(name = "dial_from")
    private Integer dialFrom;

    @Column(name = "dial_to")
    private Integer dialTo;

    // ── 결과(끝 정리) ──

    @Column(name = "result_title", length = 100)
    private String resultTitle;

    @Column(name = "result_answer", length = 300)
    private String resultAnswer;

    @Column(name = "result_evidence", length = 500)
    private String resultEvidence;

    @Column(name = "result_bet_hit")
    private Boolean resultBetHit;

    @Column(name = "result_dream_line", length = 500)
    private String resultDreamLine;

    /** [{"axis","label","from","to"}] — 노말 5축 중 움직인 것만. */
    @Column(name = "stat_moves_json", columnDefinition = "TEXT")
    private String statMovesJson;

    /** 갈라 낸 직후(덮어쓰기 적용 뒤) 가정 방 히로인의 노말 5축 — 움직임·편입 차이 계산 기준. */
    @Column(name = "baseline_stats_json", columnDefinition = "TEXT")
    private String baselineStatsJson;

    /** 갈라 낸 시점의 본편 날짜(일차) — '있었던 일로'의 본편 하루 1회 판정 기준. */
    @Column(name = "parent_day")
    private Integer parentDay;

    /** 갈라 낸 시점 본편의 로그 수 — 본편이 그 뒤 진행됐는지 가르는 지문(진행됐으면 '있었던 일로' 불가). */
    @Column(name = "parent_log_count")
    private Long parentLogCount;

    /** '있었던 일로'를 고른 시점의 본편 날짜 — 하루 1회 판정은 이 값으로 센다(시작 날짜가 아니다). */
    @Column(name = "canon_day")
    private Integer canonDay;

    /** '있었던 일로'의 로그를 본편에 다 붙였는가. CANON인데 false면 다음 조회 때 다시 붙인다. */
    @Column(name = "canon_logs_appended", nullable = false)
    private boolean canonLogsAppended = false;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "ended_at")
    private LocalDateTime endedAt;

    @Column(name = "resolved_at")
    private LocalDateTime resolvedAt;

    @PrePersist
    void prePersist() {
        if (this.createdAt == null) this.createdAt = LocalDateTime.now();
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** 갈라 내기 결과를 담는 생성 인자 묶음 — 서비스가 검증·정규화를 끝낸 값만 넘긴다. */
    public record Spec(
        Long userId, Long parentRoomId, Long simRoomId, Long heroineCharacterId, String heroineName,
        String inputMode, String playMode, String standInTone, String whereKind, String twistKind,
        String premiseText, String premiseForPrompt, String question, String answersJson, String bet,
        int maxTurns, boolean needsOpening, boolean canonEligible, String canonBlockedReason,
        String placeName, String specialId, boolean imagined,
        String dialAxis, Integer dialFrom, Integer dialTo, String baselineStatsJson, Integer parentDay,
        Long parentLogCount
    ) {}

    public static StorySimulation create(Spec s) {
        StorySimulation m = new StorySimulation();
        m.userId = s.userId();
        m.parentRoomId = s.parentRoomId();
        m.simRoomId = s.simRoomId();
        m.heroineCharacterId = s.heroineCharacterId();
        m.heroineName = s.heroineName();
        m.status = ACTIVE;
        m.inputMode = s.inputMode();
        m.playMode = s.playMode();
        m.standInTone = s.standInTone();
        m.whereKind = s.whereKind();
        m.twistKind = s.twistKind();
        m.premiseText = s.premiseText();
        m.premiseForPrompt = s.premiseForPrompt();
        m.question = s.question();
        m.answersJson = s.answersJson();
        m.bet = s.bet();
        m.turn = 0;
        m.maxTurns = s.maxTurns();
        m.closing = false;
        m.needsOpening = s.needsOpening();
        m.canonEligible = s.canonEligible();
        m.canonBlockedReason = s.canonBlockedReason();
        m.placeName = s.placeName();
        m.specialId = s.specialId();
        m.imagined = s.imagined();
        m.dialAxis = s.dialAxis();
        m.dialFrom = s.dialFrom();
        m.dialTo = s.dialTo();
        m.baselineStatsJson = s.baselineStatsJson();
        m.parentDay = s.parentDay();
        m.parentLogCount = s.parentLogCount();
        return m;
    }

    // ── 상태 판정 ──

    public boolean isActive() { return ACTIVE.equals(status); }
    public boolean isEnded() { return ENDED.equals(status); }
    /** 아직 남기는 방법을 고르지 않았다(진행 중이거나 끝났지만 미결) — 본편당 하나만 허용. */
    public boolean isOpen() { return isActive() || isEnded(); }
    public boolean hasQuestion() { return question != null && !question.isBlank(); }
    /** 턴을 더 받을 수 있는가 — 진행 중이고 상한 미만. */
    public boolean acceptsTurn() { return isActive() && turn < maxTurns; }

    // ── 변경 ──

    /** 과금된 유저 턴 1회를 센다(턴 TX-2 안에서). */
    public void countTurn() {
        if (!isActive()) throw new IllegalStateException("countTurn: ACTIVE 아님 — " + status);
        this.turn++;
    }

    public void markOpened() { this.needsOpening = false; }

    /** 답 판정이 답을 찾았다 — 다음 턴을 결말 턴으로. 판정이 낸 한 줄 답은 끝 정리 전까지 임시로 둔다. */
    public void markClosing(String provisionalAnswer) {
        this.closing = true;
        if (provisionalAnswer != null && !provisionalAnswer.isBlank()) this.resultAnswer = cut(provisionalAnswer, 300);
    }

    public void end(String title, String answer, String evidence, Boolean betHit, String dreamLine, String statMovesJson) {
        if (!isActive()) throw new IllegalStateException("end: ACTIVE 아님 — " + status);
        this.status = ENDED;
        this.resultTitle = cut(title, 100);
        this.resultAnswer = cut(answer, 300);
        this.resultEvidence = cut(evidence, 500);
        this.resultBetHit = betHit;
        this.resultDreamLine = cut(dreamLine, 500);
        this.statMovesJson = statMovesJson;
        this.endedAt = LocalDateTime.now();
    }

    /** 남기는 시점에 실제로 쓴 수치로 움직임을 다시 적는다(끝 정리 뒤 늦게 커밋된 턴이 있을 수 있다). */
    public void updateStatMoves(String statMovesJson) {
        this.statMovesJson = statMovesJson;
    }

    /** '있었던 일로' — 남기는 시점의 본편 날짜를 적는다(하루 1회 판정 기준). */
    public void markCanonDay(Integer day) {
        this.canonDay = day;
    }

    public void markCanonLogsAppended() {
        this.canonLogsAppended = true;
    }

    /** ENDED에서만 — CANON | DREAM | DISCARDED. */
    public void resolve(String how) {
        if (!isEnded()) throw new IllegalStateException("resolve: ENDED 아님 — " + status);
        if (!CANON.equals(how) && !DREAM.equals(how) && !DISCARDED.equals(how)) {
            throw new IllegalArgumentException("resolve: 알 수 없는 값 " + how);
        }
        this.status = how;
        this.resolvedAt = LocalDateTime.now();
    }

    private static String cut(String s, int max) {
        if (s == null) return null;
        String t = s.trim();
        if (t.length() <= max) return t;
        int end = max;
        if (Character.isHighSurrogate(t.charAt(end - 1))) end--;
        return t.substring(0, end);
    }
}
