package com.hrragassistant.backend.chat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

@Service
public class ChatService {

    private static final int MEMORY_WINDOW_MESSAGES = 10;
    private static final Duration ANSWER_CACHE_TTL = Duration.ofHours(6);
    private static final String ANSWER_CACHE_PREFIX = "chat-answer:";

    private final ChatClient chatClient;
    private final ConversationRepository conversationRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final ChatCitationRepository chatCitationRepository;
    private final FeedbackRepository feedbackRepository;
    private final RedisTemplate<String, CachedAnswer> answerCacheTemplate;
    private final MeterRegistry meterRegistry;
    private final double costPer1kTokensUsd;
    private final String chatProvider;
    private final ChatFallback fallback;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ChatService.class);

    public ChatService(
            ChatClient chatClient,
            ConversationRepository conversationRepository,
            ChatMessageRepository chatMessageRepository,
            ChatCitationRepository chatCitationRepository,
            FeedbackRepository feedbackRepository,
            RedisTemplate<String, CachedAnswer> answerCacheTemplate,
            MeterRegistry meterRegistry,
            @Value("${app.observability.cost-per-1k-tokens-usd}") double costPer1kTokensUsd,
            @Value("${spring.ai.model.chat:ollama}") String chatProvider,
            @org.springframework.beans.factory.annotation.Autowired(required = false) ChatFallback fallback) {
        this.chatClient = chatClient;
        this.conversationRepository = conversationRepository;
        this.chatMessageRepository = chatMessageRepository;
        this.chatCitationRepository = chatCitationRepository;
        this.feedbackRepository = feedbackRepository;
        this.answerCacheTemplate = answerCacheTemplate;
        this.meterRegistry = meterRegistry;
        this.costPer1kTokensUsd = costPer1kTokensUsd;
        this.chatProvider = chatProvider;
        this.fallback = fallback;
    }

    /**
     * Stateless (no conversationId) questions are cache-eligible and don't need
     * prior turns. Continuing an existing conversation always bypasses the cache
     * and loads prior messages as context -- an identical question can
     * legitimately have a different answer depending on what was asked before it.
     *
     * A non-null documentId restricts retrieval to that document's chunks.
     */
    public AskResult ask(UUID conversationId, String question, UUID documentId) {
        Timer.Sample sample = Timer.start(meterRegistry);
        boolean cacheHit = false;

        try {
            boolean isNewConversation = conversationId == null;
            UUID resolvedConversationId = resolveConversation(conversationId);

            List<Message> priorMessages = isNewConversation ? List.of() : loadPriorMessages(resolvedConversationId);

            chatMessageRepository.save(new ChatMessage(resolvedConversationId, MessageRole.USER, question));

            CachedAnswer cachedAnswer = isNewConversation ? answerCacheTemplate.opsForValue().get(answerCacheKey(question, documentId)) : null;

            String answer;
            List<ChatCitation> citations;
            ChatMessage assistantMessage;

            if (cachedAnswer != null) {
                cacheHit = true;
                answer = cachedAnswer.answer();
                assistantMessage = new ChatMessage(resolvedConversationId, MessageRole.ASSISTANT, answer);
                chatMessageRepository.save(assistantMessage);

                citations = cachedAnswer.citations().stream()
                        .map(c -> new ChatCitation(assistantMessage.getId(), c.documentId(), c.filename(), c.chunkIndex(), c.chunkText()))
                        .toList();
            } else {
                ChatResponse chatResponse = null;
                ChatFallback.Answer fallbackAnswer = null;
                try {
                    chatResponse = chatClient.prompt()
                            .messages(priorMessages)
                            .user(question)
                            .system(RagPrompts.REPORT_SYSTEM_PROMPT)
                            .advisors(a -> {
                                if (documentId != null) {
                                    a.param(QuestionAnswerAdvisor.FILTER_EXPRESSION, "document_id == '" + documentId + "'");
                                }
                            })
                            .call()
                            .chatResponse();
                } catch (RuntimeException e) {
                    // Main model overloaded or out of quota: the other provider answers from the same passages.
                    if (fallback == null || !fallback.available() || !ChatFallback.isBusy(e)) {
                        throw e;
                    }
                    log.warn("Chat model busy ({}); answering with {}", e.getMessage(), fallback.label());
                    try {
                        fallbackAnswer = fallback.ask(RagPrompts.REPORT_SYSTEM_PROMPT, priorMessages, question, documentId);
                    } catch (Exception fe) {
                        e.addSuppressed(fe);
                        throw e;
                    }
                }

                answer = chatResponse != null ? chatResponse.getResult().getOutput().getText() : fallbackAnswer.text();
                assistantMessage = new ChatMessage(resolvedConversationId, MessageRole.ASSISTANT, answer);
                chatMessageRepository.save(assistantMessage);

                if (chatResponse != null) {
                    citations = extractCitations(chatResponse, assistantMessage.getId());
                    recordTokenUsage(chatResponse);
                } else {
                    citations = citationsFrom(fallbackAnswer.passages(), assistantMessage.getId());
                }

                if (isNewConversation) {
                    cacheAnswer(question, documentId, answer, citations);
                }
            }

            if (!citations.isEmpty()) {
                chatCitationRepository.saveAll(citations);
            }

            return new AskResult(resolvedConversationId, assistantMessage.getId(), answer, citations);
        } finally {
            sample.stop(Timer.builder("chat.request.latency")
                    .tag("cache", cacheHit ? "hit" : "miss")
                    .register(meterRegistry));
        }
    }

    /**
     * Ollama is free, so the cost figure here is illustrative -- the point is
     * proving the instrumentation exists for when a paid provider (e.g.
     * Bedrock) is swapped back in. Cache hits cost zero real tokens, so
     * nothing is recorded for that path.
     */
    private void recordTokenUsage(ChatResponse chatResponse) {
        Usage usage = chatResponse.getMetadata().getUsage();
        if (usage == null) {
            return;
        }

        int promptTokens = usage.getPromptTokens() != null ? usage.getPromptTokens() : 0;
        int completionTokens = usage.getCompletionTokens() != null ? usage.getCompletionTokens() : 0;

        meterRegistry.counter("chat.tokens", "type", "prompt").increment(promptTokens);
        meterRegistry.counter("chat.tokens", "type", "completion").increment(completionTokens);

        double costUsd = (promptTokens + completionTokens) / 1000.0 * costPer1kTokensUsd;
        meterRegistry.counter("chat.cost.usd").increment(costUsd);
    }

    public ConversationHistory getHistory(UUID conversationId) {
        if (!conversationRepository.existsById(conversationId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversation not found: " + conversationId);
        }

        List<ChatMessage> messages = chatMessageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId);

        List<UUID> assistantMessageIds = messages.stream()
                .filter(m -> m.getRole() == MessageRole.ASSISTANT)
                .map(ChatMessage::getId)
                .toList();

        Map<UUID, List<ChatCitation>> citationsByMessageId = new HashMap<>();
        for (ChatCitation citation : chatCitationRepository.findByMessageIdIn(assistantMessageIds)) {
            citationsByMessageId
                    .computeIfAbsent(citation.getMessageId(), id -> new ArrayList<>())
                    .add(citation);
        }

        List<TranscriptMessage> transcript = messages.stream()
                .map(m -> new TranscriptMessage(
                        m.getId(),
                        m.getRole(),
                        m.getContent(),
                        m.getCreatedAt(),
                        citationsByMessageId.getOrDefault(m.getId(), List.of())))
                .toList();

        return new ConversationHistory(conversationId, transcript);
    }

    public void submitFeedback(UUID messageId, FeedbackRating rating) {
        ChatMessage message = chatMessageRepository.findById(messageId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Message not found: " + messageId));

        if (message.getRole() != MessageRole.ASSISTANT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Feedback can only be left on assistant messages");
        }

        feedbackRepository.save(new Feedback(messageId, rating));
    }

    private UUID resolveConversation(UUID conversationId) {
        if (conversationId == null) {
            return conversationRepository.save(new Conversation()).getId();
        }

        if (!conversationRepository.existsById(conversationId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversation not found: " + conversationId);
        }
        return conversationId;
    }

    private List<Message> loadPriorMessages(UUID conversationId) {
        List<ChatMessage> history = chatMessageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId);

        int fromIndex = Math.max(0, history.size() - MEMORY_WINDOW_MESSAGES);
        return history.subList(fromIndex, history.size()).stream()
                .<Message>map(m -> m.getRole() == MessageRole.USER
                        ? new UserMessage(m.getContent())
                        : new AssistantMessage(m.getContent()))
                .toList();
    }

    private void cacheAnswer(String question, UUID documentId, String answer, List<ChatCitation> citations) {
        List<CachedCitation> cachedCitations = citations.stream()
                .map(c -> new CachedCitation(c.getDocumentId(), c.getFilename(), c.getChunkIndex(), c.getChunkText()))
                .toList();

        answerCacheTemplate.opsForValue().set(
                answerCacheKey(question, documentId), new CachedAnswer(answer, cachedCitations), ANSWER_CACHE_TTL);
    }

    /**
     * Keyed by chat provider and retrieval scope too, so switching profiles
     * (ollama -> gemini, say) never serves another model's answer, and a
     * document-scoped answer is never reused for an all-documents question.
     */
    private String answerCacheKey(String question, UUID documentId) {
        String scope = documentId != null ? documentId.toString() : "all";
        return ANSWER_CACHE_PREFIX + chatProvider + ":" + scope + ":" + question.trim().toLowerCase(Locale.ROOT);
    }

    @SuppressWarnings("unchecked")
    private List<ChatCitation> extractCitations(ChatResponse chatResponse, UUID assistantMessageId) {
        List<Document> retrieved = chatResponse.getMetadata().get(QuestionAnswerAdvisor.RETRIEVED_DOCUMENTS);
        return citationsFrom(retrieved, assistantMessageId);
    }

    private static List<ChatCitation> citationsFrom(List<Document> retrieved, UUID assistantMessageId) {
        if (retrieved == null) {
            return List.of();
        }

        List<ChatCitation> citations = new ArrayList<>(retrieved.size());
        for (Document doc : retrieved) {
            Map<String, Object> metadata = doc.getMetadata();
            citations.add(new ChatCitation(
                    assistantMessageId,
                    UUID.fromString((String) metadata.get("document_id")),
                    (String) metadata.get("filename"),
                    (Integer) metadata.get("chunk_index"),
                    doc.getText()));
        }
        return citations;
    }

    public record AskResult(UUID conversationId, UUID messageId, String answer, List<ChatCitation> citations) {
    }

    public record TranscriptMessage(
            UUID id,
            MessageRole role,
            String content,
            java.time.Instant createdAt,
            List<ChatCitation> citations) {
    }

    public record ConversationHistory(UUID conversationId, List<TranscriptMessage> messages) {
    }

    public record CachedAnswer(String answer, List<CachedCitation> citations) {
    }

    public record CachedCitation(UUID documentId, String filename, Integer chunkIndex, String chunkText) {
    }
}
