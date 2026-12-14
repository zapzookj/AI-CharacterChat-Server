package com.spring.aichat.dto.story;

import java.time.LocalDateTime;
import java.util.List;

/**
 * [docs/73 §H-3] 스토리 시뮬레이터 「만약에…」 API 계약 — 서버·프런트가 이 표에 맞춘다.
 * 필드 이름·enum 문자열을 바꾸면 프런트가 깨진다. 추가는 가능(프런트는 모르는 필드를 무시한다).
 */
public final class StorySimDtos {

    private StorySimDtos() {}

    // ━━━━━━━━━━━━━━━━ Materials ━━━━━━━━━━━━━━━━

    /** 스위치 꺼짐 — 본문은 {@code {"enabled": false}} 하나뿐. */
    public record MaterialsDisabled(boolean enabled) {}

    public record Materials(
        boolean enabled,
        SimView activeSim,              // 진행 중(또는 끝났지만 남기지 않은) 가정이 있으면 그것, 없으면 null
        boolean canonAvailableToday,
        HeroineRef heroine,
        String hereLabel,
        List<Dial> dials,
        List<StoryPlace> storyPlaces,
        List<SpecialStage> specialStages,
        List<RelationSkip> relationSkips,
        List<Question> questions,
        boolean llmMaterials
    ) {}

    public record HeroineRef(Long id, String name) {}

    /** axis: INTIMACY | AFFECTION | DEPENDENCE | PLAYFULNESS | TRUST. current = 본편 히로인 행의 실제 값(−100~100). */
    public record Dial(String axis, String label, int current) {}

    public record StoryPlace(String text, String placeName, String caption) {}

    public record SpecialStage(String id, String text, String placeName, boolean hasArt) {}

    /** id: LOVERS | STRANGERS */
    public record RelationSkip(String id, String text) {}

    public record Question(String text, List<String> answers) {}

    // ━━━━━━━━━━━━━━━━ StartRequest ━━━━━━━━━━━━━━━━

    public record StartRequest(
        String inputMode,          // "CARD" | "FREE"
        Where where,               // CARD
        Twist twist,               // CARD
        QuestionIn question,       // CARD, null 가능
        String freeText,           // FREE: 300자
        String freeAnchor,         // FREE: "HERE" | "ELSEWHERE"
        String freeQuestion,       // FREE: 80자, 선택
        DialIn dial,               // FREE + ELSEWHERE에서만
        String playMode,           // "DIRECT" | "WATCH"
        String standInTone,        // "USUAL" | "BOLD" | "CAREFUL"
        String bet                 // null 가능
    ) {}

    /** kind: HERE | STORY_PLACE | SPECIAL | CUSTOM(text 40자) */
    public record Where(String kind, String text, String placeName, String specialId) {}

    /** kind: NONE | DIAL | RELATION(relation: LOVERS|STRANGERS) | CUSTOM(text 40자) */
    public record Twist(String kind, String text, String axis, Integer value, String relation) {}

    public record QuestionIn(String text, List<String> answers) {}

    public record DialIn(String axis, Integer value) {}

    public record StandInRequest(String tone) {}

    public record StandInResponse(String line) {}

    /** how: "CANON" | "DREAM" | "DISCARD" */
    public record ResolveRequest(String how) {}

    // ━━━━━━━━━━━━━━━━ SimView ━━━━━━━━━━━━━━━━

    public record SimView(
        Long simId,
        Long parentRoomId,
        Long simRoomId,
        String status,             // ACTIVE | ENDED | CANON | DREAM | DISCARDED
        String inputMode,
        String playMode,
        String standInTone,
        String premiseText,
        String question,
        List<String> answers,      // [추가 필드] 답 걸기 후보(카드 물음만) — 계약 표에 없던 것, 없으면 빈 배열
        String bet,
        int turn,
        int maxTurns,
        int act,
        boolean closing,
        boolean needsOpening,
        boolean canonEligible,
        String canonBlockedReason,
        String placeName,
        String specialId,
        boolean imagined,
        DialView dial,
        ResultView result,
        LocalDateTime createdAt,
        LocalDateTime endedAt
    ) {}

    public record DialView(String label, Integer from, Integer to) {}

    public record ResultView(
        String title,
        String answer,
        String evidence,
        Boolean betHit,
        String dreamLine,
        List<StatMove> statMoves
    ) {}

    public record StatMove(String label, int from, int to) {}
}
