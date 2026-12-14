package com.spring.aichat.service.story.sim;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.ThinkingConfigDisabled;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolChoiceTool;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.spring.aichat.config.ClaudeConsoleProperties;
import com.spring.aichat.config.StorySimProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * [docs/73 §H-2] 시뮬레이터 보조 호출 전용 Claude 클라이언트 — 도우미({@code HelperLlmClient})와 같은 방식, 인스턴스 분리.
 * 채팅 경로·도우미와 쿨다운·서킷을 공유하지 않는다(보조 호출 실패가 본편 턴의 Claude 경로를 끄면 안 된다).
 *
 * <p>출력은 <b>강제 도구 호출 한 번</b>으로 받는다 — 도구 입력 스키마가 곧 JSON 형식이라 자유 텍스트에서 JSON을
 * 긁어내는 파싱 실패가 없다. 사고(thinking)는 끈다(강제 도구 선택과 함께 쓸 수 없다 — HelperChatService 주석).
 *
 * <p><b>예외를 밖으로 던지지 않는다.</b> 키 미설정·타임아웃·거절·형식 오류는 전부 {@link Optional#empty()} —
 * 호출부가 정적 폴백으로 간다(시작·끝은 이 호출 실패로 실패하지 않는다).
 */
@Slf4j
@Component
public class StorySimLlmClient {

    private final AnthropicClient client;
    private final StorySimProperties props;
    private final ObjectMapper objectMapper;

    public StorySimLlmClient(ClaudeConsoleProperties claudeProps, StorySimProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
        if (claudeProps.enabled()) {
            this.client = AnthropicOkHttpClient.builder()
                .apiKey(claudeProps.apiKey().trim())
                .maxRetries(1)
                .timeout(Duration.ofMillis(props.callTimeoutMs()))
                .build();
        } else {
            this.client = null;
        }
        log.info("🔮 [STORY-SIM] 보조 LLM 클라이언트 {} | model={} enabled={}",
            client != null ? "준비" : "없음(CLAUDE_API_KEY 미설정 — 보조 호출은 정적 폴백)",
            props.model(), props.enabled());
    }

    public boolean available() {
        return client != null;
    }

    /**
     * 도구 하나를 강제해 그 입력(JSON 객체)을 Map으로 돌려준다.
     *
     * @param purpose    로그 라벨(재료/전제/대역/판정/끝)
     * @param system     시스템 지시
     * @param user       유저 턴 본문(데이터)
     * @param toolName   도구 이름
     * @param properties JSON 스키마 properties
     * @param required   필수 키
     */
    public Optional<Map<String, Object>> callJson(String purpose, String system, String user, String toolName,
                                                  Map<String, Object> properties, List<String> required) {
        if (client == null) return Optional.empty();
        long start = System.currentTimeMillis();
        try {
            Tool.InputSchema.Properties.Builder pb = Tool.InputSchema.Properties.builder();
            properties.forEach((k, v) -> pb.putAdditionalProperty(k, JsonValue.from(v)));
            Tool.InputSchema.Builder sb = Tool.InputSchema.builder().properties(pb.build());
            if (required != null && !required.isEmpty()) sb.required(required);
            Tool tool = Tool.builder().name(toolName).description("결과를 이 형식으로 낸다.")
                .inputSchema(sb.build()).build();

            MessageCreateParams params = MessageCreateParams.builder()
                .model(props.model())
                .maxTokens(props.maxTokens())
                .system(system)
                .addUserMessage(user)
                .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.of("low")).build())
                .thinking(ThinkingConfigDisabled.builder().build())
                .addTool(tool)
                .toolChoice(ToolChoiceTool.builder().name(toolName).build())
                .build();

            Message resp = client.messages().create(params);
            for (ContentBlock b : resp.content()) {
                if (b.isToolUse() && toolName.equals(b.asToolUse().name())) {
                    Object raw = b.asToolUse()._input().convert(Object.class);
                    Map<String, Object> out = objectMapper.convertValue(raw, new TypeReference<Map<String, Object>>() {});
                    log.info("🔮 [STORY-SIM] {} ok | {}ms | in={} out={}", purpose, System.currentTimeMillis() - start,
                        resp.usage().inputTokens(), resp.usage().outputTokens());
                    return Optional.ofNullable(out);
                }
            }
            log.warn("🔮 [STORY-SIM] {} — 도구 출력 없음 | stop={}", purpose, resp.stopReason().orElse(null));
            return Optional.empty();
        } catch (Exception e) {
            log.warn("🔮 [STORY-SIM] {} 실패(폴백) | {}ms | {}", purpose, System.currentTimeMillis() - start, e.toString());
            return Optional.empty();
        }
    }
}
