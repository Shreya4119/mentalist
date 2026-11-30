package com.hrragassistant.backend.reports.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.hrragassistant.backend.reports.analysis.BalanceSheetExtraction;
import com.hrragassistant.backend.reports.prep.ReportDigest;

/**
 * Groq (free tier, no card): fast open models such as OpenAI's gpt-oss-120b through
 * an OpenAI-compatible API. Groq reads text only, so it analyses reports
 * from their text (RedFlag Radar's text-first reading), not from page images;
 * scans and photos still need Gemini or Claude.
 *
 * The free tier allows only about 8,000 tokens per minute per request, so
 * reports are condensed to their figure lines (ReportDigest) within
 * {@code max-input-chars}, and the answer's shape is sent as a compact example
 * instead of the full JSON Schema. Pointing base-url and model at
 * another OpenAI-compatible service (e.g. OpenRouter) works the same way.
 */
@Component
public class GroqReportAnalyzer implements ReportAnalyzer {

    private final String apiKey;
    private final String model;
    private final int maxInputChars;
    private final RestClient http;

    public GroqReportAnalyzer(
            @Value("${app.reports.groq.api-key:}") String apiKey,
            @Value("${app.reports.groq.model:openai/gpt-oss-120b}") String model,
            @Value("${app.reports.groq.base-url:https://api.groq.com/openai}") String baseUrl,
            @Value("${app.reports.groq.max-input-chars:10000}") int maxInputChars) {
        this.apiKey = apiKey;
        this.model = model;
        this.maxInputChars = Math.max(3000, maxInputChars);
        this.http = AnalyzerSupport.restClient(baseUrl);
    }

    @Override
    public String id() {
        return "groq";
    }

    @Override
    public String label() {
        return "Groq (free)";
    }

    @Override
    public String model() {
        return model;
    }

    @Override
    public boolean configured() {
        return apiKey != null && !apiKey.isBlank();
    }

    @Override
    public Result analyze(Source source) throws Exception {
        if (!configured()) {
            throw new IllegalStateException("Groq is not configured: set GROQ_API_KEY in backend/.env");
        }
        if (source.isImage()) {
            throw new IllegalStateException("Groq reads text only, and this report is a photo or scan. Analyse it with Gemini instead.");
        }
        List<String> notes = new ArrayList<>();
        try {
            String text = AnalyzerSupport.extractText(source, notes);
            if (source.isPdf()) {
                notes.add("Groq read the PDF's extracted text; charts and images weren't looked at.");
            }
            // Free tier: ~8,000 tokens a minute for the whole request. Condense, and if Groq
            // still says it's too large, condense harder once.
            int budget = maxInputChars;
            for (int round = 1; ; round++) {
                List<String> digestNotes = new ArrayList<>();
                String digest = text.length() <= budget ? text : ReportDigest.digest(text, budget, digestNotes);
                try {
                    String response = send(source.filename(), digest);
                    notes.addAll(digestNotes);
                    return new Result(AnalyzerSupport.parseExtraction(readContent(response)), notes);
                } catch (RestClientResponseException e) {
                    if (e.getStatusCode().value() != 413 || round >= 2) {
                        throw e;
                    }
                    budget = Math.max(3000, budget / 2);
                }
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw AnalyzerSupport.providerError("Groq", e);
        }
    }

    private String send(String filename, String reportText) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", 0);
        // Counts against the per-minute token limit too, so keep it to what the JSON needs.
        body.put("max_tokens", 3500);
        if (model.startsWith("openai/gpt-oss")) {
            body.put("reasoning_effort", "low"); // reasoning models: think briefly, the answer is extraction
        }
        body.put("response_format", Map.of("type", "json_object"));
        body.put("messages", List.of(
                Map.of("role", "system", "content", ExtractionPrompts.SYSTEM
                        + "\nAnswer with ONE JSON object with exactly these keys (figures as numbers in the stated unit, null when the report doesn't show them):\n"
                        + SKELETON),
                Map.of("role", "user", "content", "Report: " + filename + "\n\n" + reportText
                        + "\n\n" + ExtractionPrompts.INSTRUCTION)));
        return http.post()
                .uri("/v1/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(AnalyzerSupport.JSON.writeValueAsString(body))
                .retrieve()
                .body(String.class);
    }

    /** The answer's shape as a compact example: a tenth of the size of the full JSON Schema. */
    static final String SKELETON = skeleton();

    private static String skeleton() {
        StringBuilder f = new StringBuilder();
        for (String[] kl : BalanceSheetExtraction.FIGURE_LABELS) {
            f.append(f.isEmpty() ? "" : ",").append("\"").append(kl[0]).append("\":{\"current\":null,\"prior\":null,\"source\":\"\"}");
        }
        return "{\"companyName\":\"\",\"reportingPeriod\":\"\",\"priorPeriod\":\"\",\"currency\":\"ISO code\","
                + "\"unit\":\"e.g. USD millions\",\"industry\":\"\",\"financialInstitution\":false,"
                + "\"statementBasis\":\"Consolidated|Standalone|Unknown\",\"figures\":{" + f + "},"
                + "\"summary\":\"\",\"highlights\":[\"\"],\"strengths\":[{\"point\":\"\",\"evidence\":\"\"}],"
                + "\"redFlags\":[{\"point\":\"\",\"evidence\":\"\"}],\"visualInsights\":[],\"outlook\":\"\",\"dataQualityNotes\":[\"\"]}";
    }

    static String readContent(String response) throws Exception {
        JsonNode choice = AnalyzerSupport.JSON.readTree(response).path("choices").path(0);
        if ("length".equals(choice.path("finish_reason").asText())) {
            throw new IllegalStateException("Groq's answer was cut off (output limit reached). Try again or use Gemini.");
        }
        String content = choice.path("message").path("content").asText("");
        if (content.isBlank()) {
            throw new IllegalStateException("Groq returned no content");
        }
        return content;
    }
}
