package com.spring.aichat.service.story.sim;

import com.spring.aichat.dto.story.StorySimDtos.StartRequest;
import com.spring.aichat.exception.BadRequestException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * [docs/73] 시뮬레이터의 <b>결정적 규칙</b> — LLM이 판정하지 않는 것만 모았다(단위 테스트 대상).
 *
 * <ul>
 *   <li>시작 요청 검증(종류 값·길이)</li>
 *   <li>"있었던 일로" 자격(§B-2 원문: "판정은 카드에 붙은 표지로 하는 <b>결정적 규칙</b>이고 LLM이 판정하지 않는다")</li>
 *   <li>편입 수치 차이의 축별 ±5 상한(§B-5 원문: "가정 중 움직인 수치의 차이만, 축마다 ±5 상한")</li>
 *   <li>마음 다이얼 축 ↔ 히로인 행 필드(시크릿 축 없음 — E-6)</li>
 * </ul>
 */
public final class SimulationPolicy {

    private SimulationPolicy() {}

    public static final int CUSTOM_TEXT_MAX = 40;
    public static final int FREE_TEXT_MAX = 300;
    public static final int FREE_QUESTION_MAX = 80;
    /** 카드 문구(서버가 준 카드라도 클라이언트가 보내는 값이라 상한을 둔다). */
    public static final int CARD_TEXT_MAX = 60;
    public static final int QUESTION_MAX = 120;
    public static final int ANSWER_MAX = 20;
    public static final int ANSWERS_MAX_ITEMS = 4;
    public static final int PLACE_NAME_MAX = 20;
    public static final int BET_MAX = 30;
    public static final int CANON_STAT_CAP = 5;

    public static final Set<String> INPUT_MODES = Set.of("CARD", "FREE");
    public static final Set<String> WHERE_KINDS = Set.of("HERE", "STORY_PLACE", "SPECIAL", "CUSTOM");
    public static final Set<String> TWIST_KINDS = Set.of("NONE", "DIAL", "RELATION", "CUSTOM");
    public static final Set<String> FREE_ANCHORS = Set.of("HERE", "ELSEWHERE");
    public static final Set<String> RELATIONS = Set.of("LOVERS", "STRANGERS");
    public static final Set<String> PLAY_MODES = Set.of("DIRECT", "WATCH");
    public static final Set<String> TONES = Set.of("USUAL", "BOLD", "CAREFUL");

    /** 다이얼 축(계약 문자열) → 화면 이름. 순서 = 화면 순서(친밀·호감·의존·장난기·신뢰). */
    public static final Map<String, String> DIAL_LABELS;
    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("INTIMACY", "친밀");
        m.put("AFFECTION", "호감");
        m.put("DEPENDENCE", "의존");
        m.put("PLAYFULNESS", "장난기");
        m.put("TRUST", "신뢰");
        DIAL_LABELS = java.util.Collections.unmodifiableMap(m);
    }

    /** {@code ChatRoomHeroine} 노말 5축 범위(clamp −100~100, ChatRoomHeroine.clamp). */
    public static final int STAT_MIN = -100;
    public static final int STAT_MAX = 100;

    // ━━━━━━━━━━━━━━━━ 시작 요청 검증 ━━━━━━━━━━━━━━━━

    /** 검증된 요청의 요지 — 이후 단계가 다시 분기하지 않게 한 번에 판정한다. */
    public record Shape(String inputMode, boolean hereStart, String whereKind, String twistKind,
                        String dialAxis, Integer dialValue, String relation,
                        String playMode, String tone) {}

    public static Shape validate(StartRequest r) {
        if (r == null) throw new BadRequestException("요청 본문이 없어요.");
        String inputMode = upper(r.inputMode());
        if (!INPUT_MODES.contains(inputMode)) throw new BadRequestException("inputMode는 CARD 또는 FREE예요.");
        String playMode = r.playMode() == null ? "DIRECT" : upper(r.playMode());
        if (!PLAY_MODES.contains(playMode)) throw new BadRequestException("playMode는 DIRECT 또는 WATCH예요.");
        String tone = r.standInTone() == null ? "USUAL" : upper(r.standInTone());
        if (!TONES.contains(tone)) throw new BadRequestException("standInTone은 USUAL·BOLD·CAREFUL 중 하나예요.");
        if (r.bet() != null && r.bet().length() > BET_MAX) throw new BadRequestException("답 걸기가 너무 길어요.");

        if ("CARD".equals(inputMode)) {
            if (r.where() == null || r.twist() == null) throw new BadRequestException("어디서·다른 점을 골라 주세요.");
            String wk = upper(r.where().kind());
            if (!WHERE_KINDS.contains(wk)) throw new BadRequestException("where.kind 값이 올바르지 않아요.");
            String tk = upper(r.twist().kind());
            if (!TWIST_KINDS.contains(tk)) throw new BadRequestException("twist.kind 값이 올바르지 않아요.");
            if ("CUSTOM".equals(wk)) requireText(r.where().text(), CUSTOM_TEXT_MAX, "직접 쓴 장소");
            else if ("STORY_PLACE".equals(wk)) requireText(r.where().text(), CARD_TEXT_MAX, "어디서");
            // SPECIAL은 서버 카드 문구를 쓴다(클라이언트 text는 쓰지 않는다) — id만 요구
            else if ("SPECIAL".equals(wk) && (r.where().specialId() == null || r.where().specialId().isBlank())) {
                throw new BadRequestException("무대를 골라 주세요.");
            }
            if (r.where().placeName() != null && r.where().placeName().length() > PLACE_NAME_MAX) {
                throw new BadRequestException("장소 이름이 너무 길어요.");
            }
            if ("CUSTOM".equals(tk)) requireText(r.twist().text(), CUSTOM_TEXT_MAX, "직접 쓴 다른 점");
            String axis = null;
            Integer value = null;
            String relation = null;
            if ("DIAL".equals(tk)) {
                axis = upper(r.twist().axis());
                if (!DIAL_LABELS.containsKey(axis)) throw new BadRequestException("다이얼 축이 올바르지 않아요.");
                if (r.twist().value() == null) throw new BadRequestException("다이얼 값이 없어요.");
                value = clampStat(r.twist().value());
            } else if ("RELATION".equals(tk)) {
                relation = upper(r.twist().relation());
                if (!RELATIONS.contains(relation)) throw new BadRequestException("relation은 LOVERS 또는 STRANGERS예요.");
            }
            if (r.where().text() != null && r.where().text().length() > CARD_TEXT_MAX) {
                throw new BadRequestException("어디서 문구가 너무 길어요.");
            }
            if (r.twist().text() != null && r.twist().text().length() > CARD_TEXT_MAX) {
                throw new BadRequestException("다른 점 문구가 너무 길어요.");
            }
            if (r.question() != null) {
                if (r.question().text() != null && r.question().text().length() > QUESTION_MAX) {
                    throw new BadRequestException("물음이 너무 길어요.");
                }
                List<String> ans = r.question().answers();
                if (ans != null && (ans.size() > ANSWERS_MAX_ITEMS || ans.stream().anyMatch(a -> a != null && a.length() > ANSWER_MAX))) {
                    throw new BadRequestException("답 후보가 올바르지 않아요.");
                }
            }
            return new Shape(inputMode, "HERE".equals(wk), wk, tk, axis, value, relation, playMode, tone);
        }

        // FREE
        requireText(r.freeText(), FREE_TEXT_MAX, "상황");
        String anchor = upper(r.freeAnchor());
        if (!FREE_ANCHORS.contains(anchor)) throw new BadRequestException("freeAnchor는 HERE 또는 ELSEWHERE예요.");
        if (r.freeQuestion() != null && r.freeQuestion().length() > FREE_QUESTION_MAX) {
            throw new BadRequestException("궁금한 것은 " + FREE_QUESTION_MAX + "자까지예요.");
        }
        String axis = null;
        Integer value = null;
        if (r.dial() != null) {
            // §H-1 원문: "마음 다이얼 … 다른 상황일 때만 상황 칸 아래에 '마음도 돌려 놓기'로 접혀 있다."
            if (!"ELSEWHERE".equals(anchor)) throw new BadRequestException("마음 다이얼은 '전혀 다른 상황'에서만 쓸 수 있어요.");
            axis = upper(r.dial().axis());
            if (!DIAL_LABELS.containsKey(axis)) throw new BadRequestException("다이얼 축이 올바르지 않아요.");
            if (r.dial().value() == null) throw new BadRequestException("다이얼 값이 없어요.");
            value = clampStat(r.dial().value());
        }
        return new Shape(inputMode, "HERE".equals(anchor), anchor, axis != null ? "DIAL" : "NONE",
            axis, value, null, playMode, tone);
    }

    // ━━━━━━━━━━━━━━━━ 물음 · 클라이언트 문자열 ━━━━━━━━━━━━━━━━

    /**
     * 저장할 물음 — 카드는 {@code question.text}, 자유 입력은 {@code freeQuestion}. 없으면 null.
     * [0단계 실험 E] 자유 입력 물음이 끝 정리에 '물음 없음' 형식으로 나온 사례가 있어 경로를 한 곳으로 모았다.
     */
    public static String questionOf(StartRequest r) {
        String raw = "FREE".equals(upper(r.inputMode())) ? r.freeQuestion()
            : (r.question() != null ? r.question().text() : null);
        if (raw == null || raw.isBlank()) return null;
        int max = "FREE".equals(upper(r.inputMode())) ? FREE_QUESTION_MAX : QUESTION_MAX;
        String q = SimulationPrompt.normalize(raw, max);
        return q.isEmpty() ? null : q;
    }

    /**
     * 프롬프트에 닿을 수 있는 <b>클라이언트 문자열 전부</b> — 모더레이션·인젝션 검사 대상.
     * 서버가 자기 문구로 갈아 끼우는 것(SPECIAL 무대 문구·RELATION 문구)은 뺀다 — 쓰지 않으므로 검사할 필요도 없다.
     */
    public static List<String> clientTexts(StartRequest r, Shape s) {
        List<String> out = new java.util.ArrayList<>();
        java.util.function.Consumer<String> add = v -> { if (v != null && !v.isBlank()) out.add(v); };
        if ("FREE".equals(s.inputMode())) {
            add.accept(r.freeText());
            add.accept(r.freeQuestion());
        } else {
            if (r.where() != null) {
                if (!"SPECIAL".equals(s.whereKind()) && !"HERE".equals(s.whereKind())) add.accept(r.where().text());
                if (!"SPECIAL".equals(s.whereKind())) add.accept(r.where().placeName());
            }
            if (r.twist() != null && !"RELATION".equals(s.twistKind()) && !"NONE".equals(s.twistKind())) {
                add.accept(r.twist().text());
            }
            if (r.question() != null) {
                add.accept(r.question().text());
                if (r.question().answers() != null) r.question().answers().forEach(add);
            }
        }
        add.accept(r.bet());
        return out;
    }

    // ━━━━━━━━━━━━━━━━ 있었던 일로 자격 ━━━━━━━━━━━━━━━━

    public static final String BLOCK_ELSEWHERE = "다른 무대에서 시작한 이야기예요";
    public static final String BLOCK_TWIST = "마음이나 관계를 바꿔 놓은 이야기예요";
    public static final String BLOCK_CUSTOM_TWIST = "직접 쓴 비틀기가 들어간 이야기예요";
    public static final String BLOCK_DAILY = "오늘은 이미 있었던 일로 남긴 이야기가 있어요";
    public static final String BLOCK_PARENT_MOVED = "본편이 그 뒤로 진행됐어요";

    /**
     * 갈라 낸 뒤 본편이 진행됐는가 — 날짜가 바뀌었거나 본편 로그가 늘었다.
     * 지문이 없는 행(필드 추가 전 생성)은 진행된 것으로 본다(안전한 쪽).
     */
    public static boolean parentMoved(Integer dayAtFork, Long logCountAtFork, Integer dayNow, long logCountNow) {
        if (logCountAtFork == null) return true;
        int a = dayAtFork == null ? 1 : dayAtFork;
        int b = dayNow == null ? 1 : dayNow;
        return a != b || logCountNow > logCountAtFork;
    }

    /** @return null이면 자격 있음, 아니면 화면에 그대로 쓰는 짧은 사유 */
    public static String canonBlockedReason(Shape s, boolean canonUsedToday) {
        if (!s.hereStart()) return BLOCK_ELSEWHERE;
        if ("CUSTOM".equals(s.twistKind())) return BLOCK_CUSTOM_TWIST;
        if (!"NONE".equals(s.twistKind())) return BLOCK_TWIST;
        if (canonUsedToday) return BLOCK_DAILY;
        return null;
    }

    // ━━━━━━━━━━━━━━━━ 편입 차이 ━━━━━━━━━━━━━━━━

    /** 축마다 (지금 − 기준)을 ±{@value #CANON_STAT_CAP}로 자른다. 순서는 {@link #DIAL_LABELS}. */
    public static int[] cappedDiff(int[] baseline, int[] now) {
        int[] out = new int[baseline.length];
        for (int i = 0; i < baseline.length; i++) {
            int d = now[i] - baseline[i];
            out[i] = Math.max(-CANON_STAT_CAP, Math.min(CANON_STAT_CAP, d));
        }
        return out;
    }

    public static int clampStat(int v) {
        return Math.max(STAT_MIN, Math.min(STAT_MAX, v));
    }

    // ━━━━━━━━━━━━━━━━ util ━━━━━━━━━━━━━━━━

    private static void requireText(String s, int max, String label) {
        if (s == null || s.isBlank()) throw new BadRequestException(label + "을(를) 써 주세요.");
        if (s.length() > max) throw new BadRequestException(label + "은(는) " + max + "자까지예요.");
    }

    static String upper(String s) {
        return s == null ? "" : s.trim().toUpperCase(java.util.Locale.ROOT);
    }
}
