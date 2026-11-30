package com.hrragassistant.backend.chat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ChatFallbackTest {

    @Test
    void busyAndQuotaErrorsSwitchToTheOtherProvider() {
        assertThat(ChatFallback.isBusy(new RuntimeException("HTTP 503 - {\"error\":{\"status\":\"UNAVAILABLE\",\"message\":\"high demand\"}}"))).isTrue();
        assertThat(ChatFallback.isBusy(new RuntimeException("wrapped", new IllegalStateException("429 RESOURCE_EXHAUSTED")))).isTrue();
        assertThat(ChatFallback.isBusy(new RuntimeException("HTTP 400 - invalid argument"))).isFalse();
        assertThat(ChatFallback.isBusy(new RuntimeException("HTTP 401 - API key not valid"))).isFalse();
    }

    @Test
    void groqIsNotItsOwnFallback() {
        ChatFallback whenGemini = new ChatFallback(null, "gsk_test", "openai/gpt-oss-120b", "https://api.groq.com/openai",
                "https://generativelanguage.googleapis.com/v1beta/openai", "openai");
        assertThat(whenGemini.available()).isTrue();
        ChatFallback whenGroq = new ChatFallback(null, "gsk_test", "openai/gpt-oss-120b", "https://api.groq.com/openai",
                "https://api.groq.com/openai/v1", "openai");
        assertThat(whenGroq.available()).isFalse();
        ChatFallback noKey = new ChatFallback(null, "", "openai/gpt-oss-120b", "https://api.groq.com/openai", "", "ollama");
        assertThat(noKey.available()).isFalse();
    }
}
