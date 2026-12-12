package com.spring.aichat.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 페르소나 본문 상한 — 저장 검증이 받아 준 길이가 프롬프트 주입 때 잘리지 않아야 한다.
 * (예전에는 저장 1000자·극장 3000자 / 주입 500자로 어긋나 뒷부분이 조용히 사라졌다.)
 */
class PromptInjectionGuardPersonaLengthTest {

    private final PromptInjectionGuard guard = new PromptInjectionGuard();

    @Test
    void keepsPersonaUpToTheLimitIntact() {
        String persona = "가".repeat(PromptInjectionGuard.PERSONA_MAX_LENGTH);

        assertThat(guard.sanitizePersona(persona)).isEqualTo(persona);
    }

    @Test
    void cutsOnlyWhatExceedsTheLimit() {
        String persona = "가".repeat(PromptInjectionGuard.PERSONA_MAX_LENGTH) + "나다라";

        assertThat(guard.sanitizePersona(persona))
            .hasSize(PromptInjectionGuard.PERSONA_MAX_LENGTH)
            .doesNotContain("나");
    }

    @Test
    void limitIsThreeThousand() {
        // 프런트 PersonaManager·TheaterCreateFlow의 maxLength와 짝 — 바꿀 때 양쪽을 같이 바꾼다.
        assertThat(PromptInjectionGuard.PERSONA_MAX_LENGTH).isEqualTo(3000);
    }
}
