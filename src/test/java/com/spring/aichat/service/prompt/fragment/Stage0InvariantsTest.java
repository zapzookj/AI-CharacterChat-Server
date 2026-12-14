package com.spring.aichat.service.prompt.fragment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.spring.aichat.external.LlmCircuitBreaker;
import com.spring.aichat.service.ugc.ExpressionCatalog;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * [프롬프트 실험실 0a·0b] 불변식 — 0a 키 순서 고정, 0b 오라클 동결(본문 해시).
 * 오라클 파일을 고치면 이 테스트가 깨진다 — 오라클은 "0a 직후 원문"이어야 섀도 대조가 의미 있다.
 */
class Stage0InvariantsTest {

    @Test
    void providerRoutingKeyOrderIsFixed() throws Exception {
        String json = new ObjectMapper().writeValueAsString(LlmCircuitBreaker.providerRouting("google-ai-studio"));
        assertEquals("{\"order\":[\"google-ai-studio\"],\"allow_fallbacks\":false}", json);
    }

    @Test
    void expressionCatalogKeyOrderIsFixed() {
        // 검증 규칙: NEUTRAL 1개 + EX_nn 8~12개, NEUTRAL이 맨 앞
        var entries = new java.util.ArrayList<com.spring.aichat.dto.ugc.CharacterExpression>();
        entries.add(com.spring.aichat.dto.ugc.CharacterExpression.neutral());
        for (int i = 1; i <= ExpressionCatalog.MIN_DERIVED; i++) {
            entries.add(new com.spring.aichat.dto.ugc.CharacterExpression(String.format("EX_%02d", i), "표정" + i,
                "조건" + i, com.spring.aichat.domain.enums.EmotionTag.NEUTRAL, "expr", "pose"));
        }
        String prompt = ExpressionCatalog.prompt(ExpressionCatalog.write(entries));
        int id = prompt.indexOf("\"id\""), label = prompt.indexOf("\"label\""),
            emotion = prompt.indexOf("\"emotion\""), cond = prompt.indexOf("\"condition\"");
        assertTrue(id < label && label < emotion && emotion < cond, prompt);
    }

    /**
     * 0b 동결 시점 오라클 본문의 SHA-256(CR 제거 기준). 의도적으로 바꿀 때만 갱신한다.
     * 2026-12-14 갱신(V1 한 줄): 공식 세계관 설정 본문 도입 — world.getDescription() → world.getPromptSetting().
     *   입력 출처만 바꾼 것으로, 본문(lore)이 비면 출력은 바이트 동일하다. 현행 조립기도 같은 값을 읽는다.
     */
    private static final Map<String, String> ORACLE_HASHES = Map.of(
        "LegacyCharacterPromptAssembler.java", "13cf8918c35c836b640e31a4bd2cd3c5107d08ae8a60afce16eb32d567d9ea7a",
        "LegacyStoryDirectorPromptAssemblerV2.java", "fc629c0e39feeece16e4367dc61778773c7769ec972303ab576a99878a6fd7b6",
        "LegacyTheaterPromptAssembler.java", "98f9835511bba6419814051069c5124c2e3ca8f3ee59ebaf57f79165341ab098");

    @Test
    void oraclesAreFrozen() throws Exception {
        Path dir = Path.of("src/main/java/com/spring/aichat/service/prompt/legacy");
        for (var e : ORACLE_HASHES.entrySet()) {
            String body = Files.readString(dir.resolve(e.getKey()), StandardCharsets.UTF_8).replace("\r", "");
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8)));
            assertEquals(e.getValue(), hash, "오라클이 바뀌었다: " + e.getKey() + " — 0b 동결본은 수정 금지");
        }
    }

    @Test
    void oracleListIsComplete() throws Exception {
        try (var s = Files.list(Path.of("src/main/java/com/spring/aichat/service/prompt/legacy"))) {
            List<String> names = s.map(p -> p.getFileName().toString()).sorted().toList();
            assertEquals(ORACLE_HASHES.keySet().stream().sorted().toList(), names);
        }
    }
}
