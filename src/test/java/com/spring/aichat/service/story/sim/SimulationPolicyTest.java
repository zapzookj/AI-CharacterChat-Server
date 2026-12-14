package com.spring.aichat.service.story.sim;

import com.spring.aichat.domain.chat.StorySimulation;
import com.spring.aichat.dto.story.StorySimDtos.*;
import com.spring.aichat.exception.BadRequestException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** [docs/73] 결정적 규칙 — 시작 요청 검증 · '있었던 일로' 자격 · ±5 상한 · 상태 전이. */
class SimulationPolicyTest {

    private static StartRequest card(Where w, Twist t) {
        return new StartRequest("CARD", w, t, null, null, null, null, null, "DIRECT", "USUAL", null);
    }

    private static StartRequest free(String text, String anchor, String q, DialIn dial) {
        return new StartRequest("FREE", null, null, null, text, anchor, q, dial, "WATCH", "BOLD", null);
    }

    private static final Where HERE = new Where("HERE", null, null, null);
    private static final Twist NONE = new Twist("NONE", null, null, null, null);

    // ── 검증 ──

    @Test
    void cardHereNoneIsHereStart() {
        SimulationPolicy.Shape s = SimulationPolicy.validate(card(HERE, NONE));
        assertThat(s.hereStart()).isTrue();
        assertThat(s.twistKind()).isEqualTo("NONE");
        assertThat(s.playMode()).isEqualTo("DIRECT");
    }

    @Test
    void customTextLimitIs40() {
        String ok = "가".repeat(40);
        String bad = "가".repeat(41);
        SimulationPolicy.validate(card(new Where("CUSTOM", ok, null, null), NONE));
        assertThatThrownBy(() -> SimulationPolicy.validate(card(new Where("CUSTOM", bad, null, null), NONE)))
            .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SimulationPolicy.validate(card(HERE, new Twist("CUSTOM", bad, null, null, null))))
            .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SimulationPolicy.validate(card(new Where("CUSTOM", " ", null, null), NONE)))
            .isInstanceOf(BadRequestException.class);
    }

    @Test
    void freeTextLimitIs300AndQuestion80() {
        SimulationPolicy.validate(free("가".repeat(300), "HERE", "나".repeat(80), null));
        assertThatThrownBy(() -> SimulationPolicy.validate(free("가".repeat(301), "HERE", null, null)))
            .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SimulationPolicy.validate(free("상황", "HERE", "나".repeat(81), null)))
            .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SimulationPolicy.validate(free("", "HERE", null, null)))
            .isInstanceOf(BadRequestException.class);
    }

    @Test
    void freeDialOnlyElsewhereAndClamped() {
        assertThatThrownBy(() -> SimulationPolicy.validate(free("상황", "HERE", null, new DialIn("TRUST", 50))))
            .isInstanceOf(BadRequestException.class);
        SimulationPolicy.Shape s = SimulationPolicy.validate(free("상황", "ELSEWHERE", null, new DialIn("trust", 500)));
        assertThat(s.hereStart()).isFalse();
        assertThat(s.dialAxis()).isEqualTo("TRUST");
        assertThat(s.dialValue()).isEqualTo(100);
        assertThat(s.twistKind()).isEqualTo("DIAL");
    }

    @Test
    void rejectsUnknownEnumsAndSecretAxes() {
        assertThatThrownBy(() -> SimulationPolicy.validate(new StartRequest("X", HERE, NONE, null, null, null, null, null, null, null, null)))
            .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SimulationPolicy.validate(card(new Where("MOON", "달", null, null), NONE)))
            .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SimulationPolicy.validate(card(HERE, new Twist("DIAL", null, "LUST", 10, null))))
            .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SimulationPolicy.validate(card(HERE, new Twist("RELATION", null, null, null, "ENEMY"))))
            .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SimulationPolicy.validate(free("상황", "SOMEWHERE", null, null)))
            .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SimulationPolicy.validate(
            new StartRequest("CARD", HERE, NONE, null, null, null, null, null, "AUTO", null, null)))
            .isInstanceOf(BadRequestException.class);
    }

    @Test
    void questionAnswersBounded() {
        StartRequest r = new StartRequest("CARD", HERE, NONE,
            new QuestionIn("물음", List.of("a", "b", "c", "d", "e")), null, null, null, null, null, null, null);
        assertThatThrownBy(() -> SimulationPolicy.validate(r)).isInstanceOf(BadRequestException.class);
    }

    // ── 있었던 일로 자격 ──

    @Test
    void canonOnlyForHereWithoutTwistOncePerDay() {
        SimulationPolicy.Shape hereNone = SimulationPolicy.validate(card(HERE, NONE));
        assertThat(SimulationPolicy.canonBlockedReason(hereNone, false)).isNull();
        assertThat(SimulationPolicy.canonBlockedReason(hereNone, true)).isEqualTo(SimulationPolicy.BLOCK_DAILY);

        SimulationPolicy.Shape elsewhere = SimulationPolicy.validate(card(new Where("SPECIAL", "무인도", null, "ISLAND"), NONE));
        assertThat(SimulationPolicy.canonBlockedReason(elsewhere, false)).isEqualTo(SimulationPolicy.BLOCK_ELSEWHERE);

        SimulationPolicy.Shape dial = SimulationPolicy.validate(card(HERE, new Twist("DIAL", null, "AFFECTION", 80, null)));
        assertThat(SimulationPolicy.canonBlockedReason(dial, false)).isEqualTo(SimulationPolicy.BLOCK_TWIST);

        SimulationPolicy.Shape rel = SimulationPolicy.validate(card(HERE, new Twist("RELATION", null, null, null, "LOVERS")));
        assertThat(SimulationPolicy.canonBlockedReason(rel, false)).isEqualTo(SimulationPolicy.BLOCK_TWIST);

        SimulationPolicy.Shape custom = SimulationPolicy.validate(card(HERE, new Twist("CUSTOM", "비가 온다면", null, null, null)));
        assertThat(SimulationPolicy.canonBlockedReason(custom, false)).isEqualTo(SimulationPolicy.BLOCK_CUSTOM_TWIST);

        SimulationPolicy.Shape freeHere = SimulationPolicy.validate(free("같은 자리에서 고백한다면", "HERE", null, null));
        assertThat(SimulationPolicy.canonBlockedReason(freeHere, false)).isNull();
        SimulationPolicy.Shape freeElse = SimulationPolicy.validate(free("바다에서", "ELSEWHERE", null, null));
        assertThat(SimulationPolicy.canonBlockedReason(freeElse, false)).isEqualTo(SimulationPolicy.BLOCK_ELSEWHERE);
    }

    // ── ±5 상한 ──

    @Test
    void canonDiffIsCappedPerAxis() {
        int[] base = {10, 10, 10, 10, 10};
        int[] now = {30, 7, 10, -20, 14};
        assertThat(SimulationPolicy.cappedDiff(base, now)).containsExactly(5, -3, 0, -5, 4);
    }

    // ── 상태 전이 ──

    private static StorySimulation sim(int maxTurns) {
        return StorySimulation.create(new StorySimulation.Spec(1L, 10L, 11L, 5L, "리나",
            "CARD", "DIRECT", "USUAL", "HERE", "NONE", "만약에", "만약에", "물음", "[]", null,
            maxTurns, false, true, null, "교실", null, false, null, null, null, "{}", 1, 0L));
    }

    // ── 물음 경로 · 클라이언트 문자열 · 본편 진행 지문 ──

    @Test
    void freeQuestionBecomesTheStoredQuestionAndReachesTheSimBlock() {
        StartRequest r = free("지금 좋아한다고 말해 버린다면", "HERE", "  리나는 받아 줄까?\n", null);
        String q = SimulationPolicy.questionOf(r);
        assertThat(q).isEqualTo("리나는 받아 줄까?");
        assertThat(SimulationPrompt.build(r.freeText(), true, q, 1, 8, false, false, "민준"))
            .contains("물음: 리나는 받아 줄까?").doesNotContain(SimulationPrompt.NO_QUESTION);
        // 물음 없는 자유 입력 · 카드 물음
        assertThat(SimulationPolicy.questionOf(free("상황", "HERE", "  ", null))).isNull();
        StartRequest card = new StartRequest("CARD", HERE, NONE, new QuestionIn("누가 먼저?", List.of("리나", "나")),
            null, null, null, null, "DIRECT", "USUAL", null);
        assertThat(SimulationPolicy.questionOf(card)).isEqualTo("누가 먼저?");
    }

    @Test
    void everyClientStringThatCanReachAPromptIsScreened() {
        StartRequest r = new StartRequest("CARD", new Where("STORY_PLACE", "옥상에서", "옥상", null),
            new Twist("DIAL", "더 다정하다면", "AFFECTION", 80, null),
            new QuestionIn("누가 먼저?", List.of("리나", "나")), null, null, null, null, "DIRECT", "USUAL", "나");
        SimulationPolicy.Shape s = SimulationPolicy.validate(r);
        assertThat(SimulationPolicy.clientTexts(r, s))
            .containsExactly("옥상에서", "옥상", "더 다정하다면", "누가 먼저?", "리나", "나", "나");
        // SPECIAL·RELATION은 서버 문구를 쓰므로 클라이언트 text를 프롬프트에 쓰지 않는다(검사 대상도 아님)
        StartRequest sp = card(new Where("SPECIAL", "아무 말", "아무 데", "ISLAND"),
            new Twist("RELATION", "아무 말", null, null, "LOVERS"));
        assertThat(SimulationPolicy.clientTexts(sp, SimulationPolicy.validate(sp))).isEmpty();
    }

    @Test
    void answersAreCappedAt20CharsAnd4Items() {
        StartRequest ok = new StartRequest("CARD", HERE, NONE, new QuestionIn("물음", List.of("가".repeat(20), "b", "c", "d")),
            null, null, null, null, "DIRECT", "USUAL", null);
        SimulationPolicy.validate(ok);
        StartRequest longAns = new StartRequest("CARD", HERE, NONE, new QuestionIn("물음", List.of("가".repeat(21), "b")),
            null, null, null, null, "DIRECT", "USUAL", null);
        assertThatThrownBy(() -> SimulationPolicy.validate(longAns)).isInstanceOf(BadRequestException.class);
        StartRequest five = new StartRequest("CARD", HERE, NONE, new QuestionIn("물음", List.of("a", "b", "c", "d", "e")),
            null, null, null, null, "DIRECT", "USUAL", null);
        assertThatThrownBy(() -> SimulationPolicy.validate(five)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void parentMovedWhenDayChangesOrLogsGrow() {
        assertThat(SimulationPolicy.parentMoved(3, 40L, 3, 40)).isFalse();
        assertThat(SimulationPolicy.parentMoved(3, 40L, 3, 41)).isTrue();
        assertThat(SimulationPolicy.parentMoved(3, 40L, 4, 40)).isTrue();
        assertThat(SimulationPolicy.parentMoved(null, 40L, null, 40)).isFalse();
        // 지문 없는 옛 행은 안전한 쪽(진행된 것으로)
        assertThat(SimulationPolicy.parentMoved(3, null, 3, 40)).isTrue();
    }

    @Test
    void turnLimitAndLifecycle() {
        StorySimulation s = sim(2);
        assertThat(s.acceptsTurn()).isTrue();
        s.countTurn();
        s.countTurn();
        assertThat(s.acceptsTurn()).isFalse();
        assertThat(s.isOpen()).isTrue();
        assertThatThrownBy(() -> s.resolve(StorySimulation.CANON)).isInstanceOf(IllegalStateException.class);
        s.end("제목", "답", "근거", true, "꿈에서 …", "[]");
        assertThat(s.isEnded()).isTrue();
        assertThatThrownBy(s::countTurn).isInstanceOf(IllegalStateException.class);
        s.resolve(StorySimulation.DREAM);
        assertThat(s.isOpen()).isFalse();
        assertThatThrownBy(() -> s.resolve(StorySimulation.CANON)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void betMatching() {
        assertThat(StorySimulationService.sameAnswer("리나", "리나")).isTrue();
        assertThat(StorySimulationService.sameAnswer("리나", "리나가 먼저")).isTrue();
        assertThat(StorySimulationService.sameAnswer("나", "둘 다 아니다")).isFalse();
        assertThat(StorySimulationService.sameAnswer("나", "리나")).isFalse();   // 기본 후보 [이름, "나"] 오적중 방지
        assertThat(StorySimulationService.sameAnswer("나", "나")).isTrue();
    }

    @Test
    void standInLineIsCleaned() {
        assertThat(StorySimulationService.cleanLine("\"같이 가자\"\n'응'")).isEqualTo("같이 가자 응");
        assertThat(StorySimulationService.cleanLine("가".repeat(200))).hasSize(120);
        // *행동* 표기는 남긴다 · 화자 접두는 걷는다
        assertThat(StorySimulationService.cleanLine("유저: *손을 내민다* 같이 가자")).isEqualTo("*손을 내민다* 같이 가자");
    }

    // ── 끝 정리 후처리 ──

    @Test
    void answerLabelIsStrippedAndLongAnswersAreDroppedNotCut() {
        assertThat(StorySimulationService.cleanAnswer("이 가정에서 드러난 것: 리나는 먼저 손을 잡는다."))
            .isEqualTo("리나는 먼저 손을 잡는다.");
        assertThat(StorySimulationService.cleanAnswer("가".repeat(61))).isNull();
        assertThat(StorySimulationService.cleanAnswer("  ")).isNull();
    }

    @Test
    void evidenceMustBeAVerbatimDialogueLine() {
        List<String> dialogue = List.of("\"바보, 그걸 이제야 말해?\"", "어디 가는 거야?");
        assertThat(StorySimulationService.verbatimDialogue("리나: \"바보, 그걸 이제야 말해?\"", dialogue))
            .isEqualTo("바보, 그걸 이제야 말해?");
        assertThat(StorySimulationService.verbatimDialogue("바보 그걸 이제야 말해", dialogue)).isNull(); // 고쳐 쓴 것
        assertThat(StorySimulationService.verbatimDialogue("리나는 수줍게 웃었다", dialogue)).isNull();   // 지문
        assertThat(StorySimulationService.lastFitting(dialogue, 80)).isEqualTo("어디 가는 거야?");
        assertThat(StorySimulationService.lastFitting(List.of("가".repeat(81)), 80)).isNull();
    }

    @Test
    void placeFallbackCutsAtWordBoundary() {
        assertThat(StorySimulationService.cutAtWord("눈보라 치는 산장 다락방에서", 12)).isEqualTo("눈보라 치는 산장");
        assertThat(StorySimulationService.cutAtWord("옥상", 12)).isEqualTo("옥상");
    }

    @Test
    void staticQuestionsHaveShortAnswers() {
        for (Question q : StorySimulationService.staticQuestions("엘리시아로제타벨")) {
            assertThat(q.answers()).allSatisfy(a -> assertThat(a.length()).isLessThanOrEqualTo(8));
            assertThat(q.answers()).hasSizeBetween(2, 3);
        }
    }
}
