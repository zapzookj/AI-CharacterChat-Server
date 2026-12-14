package com.spring.aichat.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * [docs/73 §H-4] 스토리 시뮬레이터 「만약에…」 노브.
 *
 * <p>기본값이 켜짐인 것은 의도다(docs/73 §H-4 원문: "서버 노브 {@code story.sim.enabled=${STORY_SIM_ENABLED:true}} —
 * 끄면 새 가정을 열 수 없다(이미 만든 가정 방의 가드는 그대로 돈다)"). 프런트 입구가 숨은 입구라 노브가 켜져 있어도
 * 유저에게 보이지 않는다.
 *
 * <p>보조 호출(전제 읽기·재료·대역·답 판정·끝 정리)은 Claude Haiku 직결이다(§H-2 원문: "보조 호출 … 은
 * <b>Claude Haiku 5.5 직결</b>로 한다(도우미 노아와 같은 방식, 키 공유·클라이언트 분리)"). 키는
 * {@code claude-console.api-key}(= CLAUDE_API_KEY)를 같이 쓴다 — 비어 있으면 보조 호출은 전부 정적 폴백으로 간다.
 * ⚠ 프리픽스를 {@code anthropic}으로 두지 않는다(ClaudeConsoleProperties 주석 — OS 환경변수 납치).
 *
 * @param enabled       새 가정 열기 스위치. false면 materials는 {@code {enabled:false}}, 나머지 가정 엔드포인트는 404.
 * @param maxTurns      가정 한 편의 유저 턴 상한(§B-3: 8).
 * @param model         보조 호출 모델 ID.
 * @param callTimeoutMs 보조 호출 1회 상한.
 * @param maxTokens     보조 호출 max_tokens.
 * @param dailyStartLimit 유저 1인당 하루(서버 자정 기준) 가정 시작 상한 — 남용 방지. 넘으면 429 SIM_DAILY_LIMIT.
 */
@ConfigurationProperties(prefix = "story.sim")
public record StorySimProperties(
    Boolean enabled,
    Integer maxTurns,
    String model,
    Long callTimeoutMs,
    Integer maxTokens,
    Integer dailyStartLimit
) {
    public StorySimProperties {
        if (dailyStartLimit == null || dailyStartLimit <= 0) dailyStartLimit = 30;
        if (enabled == null) enabled = true;
        if (maxTurns == null || maxTurns <= 0) maxTurns = 8;
        if (model == null || model.isBlank()) model = "claude-haiku-5-5";
        if (callTimeoutMs == null || callTimeoutMs <= 0) callTimeoutMs = 20_000L;
        if (maxTokens == null || maxTokens <= 0) maxTokens = 1024;
    }
}
