package com.hrragassistant.backend.chat;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * A second chat provider for "Ask about this report": when the main chat
 * model (e.g. Gemini) is overloaded or out of quota, the same question is
 * answered by Groq (free, OpenAI-compatible) from the same report passages.
 * Only active when GROQ_API_KEY is set and Groq isn't already the main model.
 */
@Component
public class ChatFallback {

    private static final Logger log = LoggerFactory.getLogger(ChatFallback.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int TOP_K = 5;

    private final VectorStore vectorStore;
    private final String apiKey;
    private final String model;
    private final boolean mainIsGroq;
    private final RestClient http;

    public ChatFallback(VectorStore vectorStore,
                        @Value("${app.reports.groq.api-key:}") String apiKey,
                        @Value("${app.chat.fallback.model:openai/gpt-oss-120b}") String model,
                        @Value("${app.reports.groq.base-url:https://api.groq.com/openai}") String baseUrl,
                        @Value("${spring.ai.openai.base-url:}") String mainOpenAiBaseUrl,
                        @Value("${spring.ai.model.chat:ollama}") String mainChat) {
        this.vectorStore = vectorStore;
        this.apiKey = apiKey;
        this.model = model;
        this.mainIsGroq = "openai".equals(mainChat) && mainOpenAiBaseUrl.contains("groq.com");
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build());
        factory.setReadTimeout(Duration.ofSeconds(90));
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    public boolean available() {
        return apiKey != null && !apiKey.isBlank() && !mainIsGroq;
    }

    public String label() {
        return "Groq";
    }

    /** The answer plus the passages it was based on (for citations). */
    public record Answer(String text, List<Document> passages) {
    }

    public Answer ask(String systemPrompt, List<Message> prior, String question, UUID documentId) throws Exception {
        SearchRequest.Builder search = SearchRequest.builder().query(question).topK(TOP_K);
        if (documentId != null) {
            search.filterExpression("document_id == '" + documentId + "'");
        }
        List<Document> passages = vectorStore.similaritySearch(search.build());
        if (passages == null) {
            passages = List.of();
        }

        StringBuilder context = new StringBuilder();
        for (Document d : passages) {
            context.append("---\n").append(d.getText()).append('\n');
        }
        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        for (Message m : prior) {
            if (m instanceof UserMessage u) {
                messages.add(Map.of("role", "user", "content", u.getText()));
            } else if (m instanceof AssistantMessage a && a.getText() != null) {
                messages.add(Map.of("role", "assistant", "content", a.getText()));
            }
        }
        messages.add(Map.of("role", "user", "content",
                "Report context:\n" + context + "---\n\nQuestion: " + question));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", 0.2);
        body.put("max_tokens", 1500);
        if (model.startsWith("openai/gpt-oss")) {
            body.put("reasoning_effort", "low");
        }
        body.put("messages", messages);
        String response = http.post().uri("/v1/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(JSON.writeValueAsString(body))
                .retrieve()
                .body(String.class);
        JsonNode root = JSON.readTree(response);
        String text = root.path("choices").path(0).path("message").path("content").asText("");
        if (text.isBlank()) {
            throw new IllegalStateException("Groq returned no answer");
        }
        log.info("Answered a question with the chat fallback ({})", model);
        return new Answer(text.strip(), passages);
    }

    /** Overloaded, rate-limited or briefly down: worth asking the other provider. */
    public static boolean isBusy(Throwable e) {
        for (Throwable c = e; c != null; c = c.getCause() == c ? null : c.getCause()) {
            String n = c.getClass().getSimpleName();
            String m = c.getMessage() == null ? "" : c.getMessage().toLowerCase(Locale.ROOT);
            if (n.contains("TransientAiException") || n.contains("ServiceUnavailable") || n.contains("TooManyRequests")
                    || m.contains("503") || m.contains("429") || m.contains("unavailable") || m.contains("resource_exhausted")
                    || m.contains("high demand") || m.contains("overloaded") || m.contains("rate limit") || m.contains("quota")) {
                return true;
            }
        }
        return false;
    }
}
