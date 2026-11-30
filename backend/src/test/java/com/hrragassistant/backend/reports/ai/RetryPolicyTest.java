package com.hrragassistant.backend.reports.ai;

import java.net.SocketTimeoutException;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RetryPolicyTest {

    @Test
    void retriesRateLimitsOverloadsAndTimeoutsOnly() {
        assertThat(RetryPolicy.isTransientStatus(429)).isTrue();
        assertThat(RetryPolicy.isTransientStatus(503)).isTrue();
        assertThat(RetryPolicy.isTransientStatus(529)).isTrue();
        assertThat(RetryPolicy.isTransientStatus(400)).isFalse();
        assertThat(RetryPolicy.isTransientStatus(401)).isFalse();
        assertThat(RetryPolicy.isTransientStatus(404)).isFalse();
    }

    @Test
    void looksThroughWrappedCauses() {
        Exception timeout = new IllegalStateException("Gemini: timed out", new SocketTimeoutException("read timed out"));
        assertThat(RetryPolicy.isTransient(timeout, t -> -1)).isTrue();
        assertThat(RetryPolicy.isTransient(new IllegalStateException("Gemini returned no content"), t -> -1)).isTrue();
        assertThat(RetryPolicy.isTransient(new IllegalStateException("The API key was rejected"), t -> -1)).isFalse();
        assertThat(RetryPolicy.isTransient(new RuntimeException("x"), t -> 429)).isTrue();
        assertThat(RetryPolicy.isTransient(new RuntimeException("x"), t -> 400)).isFalse();
    }

    @Test
    void waitsLongerBeforeEachRetry() {
        assertThat(RetryPolicy.MAX_ATTEMPTS).isEqualTo(4);
        assertThat(RetryPolicy.backoffSeconds(2)).isEqualTo(15);
        assertThat(RetryPolicy.backoffSeconds(3)).isEqualTo(45);
        assertThat(RetryPolicy.backoffSeconds(4)).isEqualTo(90);
    }

    @Test
    void geminiAsksTheFallbackModelsAfterTheMainOne() {
        GeminiReportAnalyzer gemini = new GeminiReportAnalyzer("key", "gemini-main", "https://example.invalid", " gemini-lite, gemini-main ,, other ");
        assertThat(gemini.modelsToTry()).containsExactly("gemini-main", "gemini-lite", "other");
        GeminiReportAnalyzer plain = new GeminiReportAnalyzer("key", "gemini-main", "https://example.invalid", "");
        assertThat(plain.modelsToTry()).containsExactly("gemini-main");
    }

    @Test
    void overloadedProvidersGetAPlainMessageWithoutTheRawJson() {
        var e = org.springframework.web.client.HttpServerErrorException.create(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                org.springframework.http.HttpHeaders.EMPTY, "{\"error\":{\"code\":503}}".getBytes(), null);
        IllegalStateException out = AnalyzerSupport.providerError("Gemini", e);
        assertThat(out.getMessage()).contains("Gemini is very busy right now (HTTP 503)").contains("Try again").doesNotContain("{");
        assertThat(RetryPolicy.isTransient(out, c -> c instanceof org.springframework.web.client.RestClientResponseException r ? r.getStatusCode().value() : -1)).isTrue();
    }
}
