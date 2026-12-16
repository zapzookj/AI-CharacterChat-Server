package com.spring.aichat.service.story.sim;

/**
 * [docs/73 §B-7 · §H-1] 「만약에」 가정 방의 매 턴 끝 system 메시지 — {@code [SIMULATION]} 블록.
 *
 * <p>조립기·동결 오라클은 손대지 않는다. 이 문자열은 {@code ChatStreamServiceV2.buildMessageHistoryV2}의
 * {@code actionInjection} 자리(히스토리 맨 끝 system 한 건)로만 들어간다 — 섀도 대조는 조립기 출력만 보므로 영향이 없다
 * (docs/73 A-4 원문: "섀도 대조는 조립기 출력(staticPart/dynamicPart)만 본다. 히스토리·액션 주입은 그 뒤
 * buildMessageHistoryV2가 따로 붙인다").
 *
 * <p>순수 함수만 둔다(단위 테스트 대상). 유저가 쓴 글은 여기 들어오기 전에 {@link #normalize}를 거친 값이어야 하고,
 * 이 클래스도 한 번 더 정규화한다 — 개행·대괄호가 남으면 새 지시문 줄처럼 보일 수 있다(A-3의 sanitizeActionValue와 같은 이유).
 */
public final class SimulationPrompt {

    private SimulationPrompt() {}

    public static final String HEADER =
        "[SIMULATION] 이 방은 본편에서 갈라져 나온 '만약에' 가정 장면이다. 본편의 사실이 아니다.";
    public static final String RULES =
        "규칙: 캐릭터의 성격·말투·기억은 위 프롬프트 그대로. 엔딩·관계 승급을 발동하지 않는다. 전제의 무대를 벗어나지 않는다. "
            + "전제가 말한 인물과 사건은 미루지 말고 이 장면에서 일어나게 한다. 전제와 어긋나면 본편의 흐름보다 전제가 우선이다. "
            + "전제에 적힌 인물의 감정·태도·모르는 것(예: 화가 나 있다, 상대가 누군지 모른다)은 적힌 그대로 지킨다 — "
            + "평소 성격과 달라 보이면 누그러뜨리지 말고 그 인물다운 방식으로 그 상태를 드러낸다. "
            + "'이 장면에 나오는 인물'이 적혀 있으면 그 밖의 인물은 전제가 부르지 않는 한 장면에서 빠진다.";
    public static final String CLOSING = "결말: 이 턴에서 장면을 매듭지어라.";
    public static final String OPENING = "시작: 전제의 첫 장면을 열어라. 직전 대화가 전제와 다른 때·다른 자리의 일이면 그 장면을 이어 쓰지 말고 전제의 자리로 장면을 바꿔서 연다. "
            + "전제가 다른 인물의 행동으로 시작하면 그 인물이 지금 등장해 그 행동을 한다. "
            + "전제가 유저의 행동이면 그 직전의 순간까지만 연다. 유저의 대사를 지어내지 않는다.";
    public static final String NO_QUESTION =
        "물음: 따로 없다 — 이 가정 속에서 두 사람에 대해 무언가가 자연스럽게 드러나게 한다.";

    /**
     * @param premise   전제 한 줄(서버가 조립했거나 유저가 쓴 글)
     * @param freeInput 유저가 직접 쓴 전제인가(§H-1 원문: "[SIMULATION] 문장에 넣을 때 `전제(유저가 쓴 글):` 뒤에 한 줄로")
     * @param question  물음(없으면 null/blank)
     * @param turn      이번에 진행할 유저 턴(1부터). 오프닝이면 0
     * @param maxTurns  상한
     * @param closing   답 판정이 결말 턴을 걸었는가
     * @param opening   첫 장면 열기인가
     * @param userName  유저 호칭(방의 실효 닉네임). 비면 "유저"
     */
    public static String build(String premise, boolean freeInput, String question,
                               int turn, int maxTurns, boolean closing, boolean opening, String userName) {
        String user = normalize(userName, 30);
        if (user.isEmpty()) user = "유저";
        StringBuilder b = new StringBuilder(HEADER).append('\n');
        b.append(freeInput ? "전제(유저가 쓴 글): " : "전제: ").append(normalize(premise)).append('\n');
        // [0단계 실험] 자유 입력 "지금 로제타에게 좋아한다고 말해 버린다면"을 히로인의 고백으로 읽은 사례 — 시점을 못 박는다.
        b.append(povLine(user)).append('\n');
        String q = normalize(question);
        if (q.isEmpty()) {
            b.append(NO_QUESTION).append('\n');
        } else {
            b.append("물음: ").append(q).append(" — 이 물음의 답이 장면 안에서 자연스럽게 드러나게 한다.").append('\n');
        }
        if (opening) {
            b.append("진행: 3막 중 1막(발단), 첫 장면.").append('\n');
        } else {
            int act = actOf(turn, maxTurns);
            b.append("진행: 3막 중 ").append(act).append("막(").append(actName(act)).append("), 유저 턴 ")
                .append(turn).append('/').append(maxTurns).append('.').append('\n');
        }
        if (!opening && (closing || turn >= maxTurns)) {
            b.append(CLOSING).append('\n');
        }
        b.append(RULES);
        if (opening) b.append('\n').append(OPENING);
        return b.toString();
    }

    /** 전제의 시점 — 대역 프롬프트도 같은 문장을 쓴다. */
    public static String povLine(String userName) {
        return "시점: 전제는 " + userName + "의 시점에서 쓴 글이다. 주어가 없는 행동은 " + userName + "이(가) 하는 일이다.";
    }

    /**
     * 3막 — 발단 · 고비 · 결말. 8턴이면 1-2 / 3-6 / 7-8(§B-3 원문: "3막(발단 2 · 고비 4 · 결말 2)").
     * 상한이 달라져도 앞뒤 1/4씩을 발단·결말로 둔다.
     */
    public static int actOf(int turn, int maxTurns) {
        int max = Math.max(1, maxTurns);
        int t = Math.max(1, Math.min(turn, max));
        int edge = Math.max(1, max / 4);
        if (t <= edge) return 1;
        if (t > max - edge) return 3;
        return 2;
    }

    public static String actName(int act) {
        return switch (act) {
            case 1 -> "발단";
            case 3 -> "결말";
            default -> "고비";
        };
    }

    /** 개행·대괄호 제거, 공백 접기, 앞뒤 공백 제거. null → "". */
    public static String normalize(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[\\r\\n\\[\\]]", " ").replaceAll("\\s{2,}", " ").trim();
    }

    /** 정규화 + 길이 절단(서로게이트 보호). */
    public static String normalize(String raw, int max) {
        String s = normalize(raw);
        if (s.length() <= max) return s;
        int end = max;
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end);
    }

    /** 받침 유무로 '와/과'. 한글이 아니면 '와'. */
    public static String withWa(String name) {
        if (name == null || name.isBlank()) return "";
        char last = name.charAt(name.length() - 1);
        if (last >= 0xAC00 && last <= 0xD7A3) {
            return name + (((last - 0xAC00) % 28) != 0 ? "과" : "와");
        }
        return name + "와";
    }
}
