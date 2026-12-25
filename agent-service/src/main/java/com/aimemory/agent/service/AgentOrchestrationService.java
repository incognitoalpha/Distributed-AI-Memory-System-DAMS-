package com.aimemory.agent.service;

import com.aimemory.agent.client.RetrievalServiceGrpcClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Orchestrates the agent conversation flow.
 * Receives user message -> retrieves memories -> builds context -> calls LLM -> returns response.
 *
 * <p>Response provider selection via {@code llm.provider} ({@code auto}, {@code local},
 * {@code openai}, {@code ollama}, {@code groq}, {@code gemini}):</p>
 * <ul>
 *   <li>{@code openai}: OpenAI-compatible chat completions when {@code openai.api.enabled=true}
 *       (or explicitly selected) and an API key is configured.</li>
 *   <li>{@code ollama}: local Ollama chat model when {@code ollama.enabled=true}.</li>
 *   <li>{@code groq}: Groq OpenAI-compatible chat completions when {@code GROQ_API_KEY}
 *       is configured.</li>
 *   <li>{@code gemini}: Google Gemini {@code generateContent} when {@code GEMINI_API_KEY}
 *       is configured.</li>
 *   <li>{@code local} (default in {@code auto} mode without keys/flags): deterministic answer
 *       grounded in the retrieved memories with numbered citations and matched snippets.</li>
 * </ul>
 * <p>Remote provider failures automatically fall back to the deterministic grounded response.</p>
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class AgentOrchestrationService {

    private static final Logger log = LoggerFactory.getLogger(AgentOrchestrationService.class);

    private static final int DEFAULT_TOKEN_BUDGET = 4000;
    private static final int MAX_EXTRACTED_MEMORIES = 5;
    private static final int MAX_MEMORY_LENGTH = 2000;
    private static final int SNIPPET_LENGTH = 240;

    @Value("${llm.provider:auto}")
    private String llmProvider;

    @Value("${openai.api.enabled:${LLM_ENABLED:false}}")
    private boolean llmEnabled;

    @Value("${openai.api.key:${OPENAI_API_KEY:}}")
    private String openaiApiKey;

    @Value("${openai.api.url:https://api.openai.com/v1/chat/completions}")
    private String openaiApiUrl;

    @Value("${llm.model:gpt-4o-mini}")
    private String llmModel;

    @Value("${llm.temperature:0.7}")
    private double llmTemperature;

    @Value("${llm.timeout-seconds:30}")
    private int llmTimeoutSeconds;

    @Value("${ollama.enabled:false}")
    private boolean ollamaEnabled;

    @Value("${ollama.base-url:http://localhost:11434}")
    private String ollamaBaseUrl;

    @Value("${ollama.chat-model:llama3.2}")
    private String ollamaChatModel;

    @Value("${groq.api-key:${GROQ_API_KEY:}}")
    private String groqApiKey;

    @Value("${groq.chat-url:https://api.groq.com/openai/v1/chat/completions}")
    private String groqChatUrl;

    @Value("${groq.chat-model:openai/gpt-oss-20b}")
    private String groqChatModel;

    @Value("${gemini.api-key:${GEMINI_API_KEY:}}")
    private String geminiApiKey;

    @Value("${gemini.base-url:https://generativelanguage.googleapis.com/v1beta}")
    private String geminiBaseUrl;

    @Value("${gemini.chat-model:gemini-2.5-flash}")
    private String geminiChatModel;

    private final RetrievalServiceGrpcClient retrievalClient;
    private final ContextBuilderService contextBuilder;
    private final KafkaTemplate<String, Map<String, Object>> kafkaTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public AgentOrchestrationService(
            RetrievalServiceGrpcClient retrievalClient,
            ContextBuilderService contextBuilder,
            KafkaTemplate<String, Map<String, Object>> kafkaTemplate) {
        this.retrievalClient = retrievalClient;
        this.contextBuilder = contextBuilder;
        this.kafkaTemplate = kafkaTemplate;
        // Unit tests construct the service directly; default to the deterministic local provider.
        this.llmProvider = "local";
        this.llmEnabled = false;
        this.ollamaEnabled = false;
        this.llmModel = "gpt-4o-mini";
        this.llmTemperature = 0.7;
        this.llmTimeoutSeconds = 30;
        this.ollamaChatModel = "llama3.2";
        this.ollamaBaseUrl = "http://localhost:11434";
        this.groqApiKey = "";
        this.groqChatUrl = "https://api.groq.com/openai/v1/chat/completions";
        this.groqChatModel = "openai/gpt-oss-20b";
        this.geminiApiKey = "";
        this.geminiBaseUrl = "https://generativelanguage.googleapis.com/v1beta";
        this.geminiChatModel = "gemini-2.5-flash";
    }

    /**
     * Processes a user conversation message.
     *
     * @param message the user message
     * @param tenantId the tenant ID
     * @param userId the user ID
     * @param conversationId the conversation ID
     * @return agent response
     */
    public AgentResponse processMessage(
            String message,
            UUID tenantId,
            UUID userId,
            UUID conversationId) {

        log.info("Processing message: tenantId={}, userId={}, conversationId={}",
                tenantId, userId, conversationId);

        try {
            // Step 1: Retrieve relevant memories
            var memories = retrievalClient.retrieveMemories(message, tenantId, userId, DEFAULT_TOKEN_BUDGET);
            log.debug("Retrieved {} memories", memories.size());

            // Step 2: Build context prompt
            String prompt = contextBuilder.buildPrompt(message, memories);

            // Step 3: Call LLM when configured, grounded deterministic fallback otherwise
            String response = callLlm(prompt, message, memories);

            // Step 4: Publish conversation event to Kafka
            publishConversationEvent(tenantId, userId, conversationId, message, response);

            // Step 5: Extract new memories from the conversation (async via Kafka)
            extractAndIngestMemories(tenantId, userId, conversationId, message);

            return new AgentResponse(response, memories.size(), false);

        } catch (Exception e) {
            log.error("Failed to process message: {}", e.getMessage(), e);
            return new AgentResponse("I encountered an error processing your request.", 0, true);
        }
    }

    private String callLlm(
            String prompt,
            String message,
            List<RetrievalServiceGrpcClient.RetrievedMemory> memories) {
        String provider = resolveProvider();
        if ("openai".equals(provider)) {
            try {
                return callOpenAi(prompt);
            } catch (Exception e) {
                log.error("OpenAI call failed, falling back to local grounded response: {}", e.getMessage());
            }
        } else if ("ollama".equals(provider)) {
            try {
                return callOllama(prompt);
            } catch (Exception e) {
                log.error("Ollama call failed, falling back to local grounded response: {}", e.getMessage());
            }
        } else if ("groq".equals(provider)) {
            try {
                return callGroq(prompt);
            } catch (Exception e) {
                log.error("Groq call failed, falling back to local grounded response: {}", e.getMessage());
            }
        } else if ("gemini".equals(provider)) {
            try {
                return callGemini(prompt);
            } catch (Exception e) {
                log.error("Gemini call failed, falling back to local grounded response: {}", e.getMessage());
            }
        }
        return buildLocalResponse(message, memories);
    }

    private String resolveProvider() {
        String configured = llmProvider != null ? llmProvider.trim().toLowerCase(Locale.ROOT) : "auto";
        if ("local".equals(configured)) {
            return "local";
        }
        if ("openai".equals(configured)) {
            return hasText(openaiApiKey) ? "openai" : "local";
        }
        if ("ollama".equals(configured)) {
            return ollamaEnabled ? "ollama" : "local";
        }
        if ("groq".equals(configured)) {
            return hasText(groqApiKey) ? "groq" : "local";
        }
        if ("gemini".equals(configured)) {
            return hasText(geminiApiKey) ? "gemini" : "local";
        }
        // auto: opt-in by setting keys/flags, otherwise deterministic local mode.
        if (llmEnabled && hasText(openaiApiKey)) {
            return "openai";
        }
        if (hasText(groqApiKey)) {
            return "groq";
        }
        if (hasText(geminiApiKey)) {
            return "gemini";
        }
        if (ollamaEnabled) {
            return "ollama";
        }
        return "local";
    }

    private String callOpenAi(String prompt) throws Exception {
        return callOpenAiCompatibleChat(
                openaiApiUrl, openaiApiKey,
                llmModel != null ? llmModel : "gpt-4o-mini",
                prompt, "OpenAI");
    }

    private String callGroq(String prompt) throws Exception {
        return callOpenAiCompatibleChat(
                groqChatUrl, groqApiKey,
                groqChatModel != null && !groqChatModel.isBlank() ? groqChatModel : "openai/gpt-oss-20b",
                prompt, "Groq");
    }

    private String callOpenAiCompatibleChat(
            String url, String apiKey, String model, String prompt, String providerName) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "model", model,
                "temperature", llmTemperature,
                "messages", List.of(Map.of("role", "user", "content", prompt))
        ));
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(llmTimeoutSeconds > 0 ? llmTimeoutSeconds : 30))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException(providerName + " chat request failed with status "
                    + response.statusCode() + ": " + response.body());
        }
        JsonNode root = objectMapper.readTree(response.body());
        JsonNode content = root.path("choices").path(0).path("message").path("content");
        if (content.isMissingNode() || content.asText().isBlank()) {
            throw new IllegalStateException(providerName + " response did not contain a message");
        }
        log.debug("{} chat completion succeeded with model {}", providerName, model);
        return content.asText();
    }

    private String callGemini(String prompt) throws Exception {
        String model = normalizeModelName(geminiChatModel != null && !geminiChatModel.isBlank()
                ? geminiChatModel : "gemini-2.5-flash");
        String baseUrl = trimTrailingSlash(geminiBaseUrl != null && !geminiBaseUrl.isBlank()
                ? geminiBaseUrl : "https://generativelanguage.googleapis.com/v1beta");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("contents", List.of(Map.of(
                "role", "user",
                "parts", List.of(Map.of("text", prompt)))));
        payload.put("generationConfig", Map.of("temperature", llmTemperature));

        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/models/" + model + ":generateContent"))
                .timeout(Duration.ofSeconds(llmTimeoutSeconds > 0 ? llmTimeoutSeconds : 30))
                .header("x-goog-api-key", geminiApiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Gemini chat request failed with status "
                    + response.statusCode() + ": " + response.body());
        }
        JsonNode root = objectMapper.readTree(response.body());
        JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
        StringBuilder text = new StringBuilder();
        for (JsonNode part : parts) {
            if (part.path("thought").asBoolean(false)) {
                continue;
            }
            String piece = part.path("text").asText("");
            if (!piece.isBlank()) {
                if (text.length() > 0) {
                    text.append('\n');
                }
                text.append(piece);
            }
        }
        if (text.length() == 0) {
            throw new IllegalStateException("Gemini response did not contain a message");
        }
        log.debug("Gemini chat completion succeeded with model {}", model);
        return text.toString().trim();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String normalizeModelName(String model) {
        String normalized = model.trim();
        while (normalized.startsWith("models/")) {
            normalized = normalized.substring("models/".length());
        }
        return normalized;
    }

    private static String trimTrailingSlash(String value) {
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private String callOllama(String prompt) throws Exception {
        String baseUrl = ollamaBaseUrl != null && ollamaBaseUrl.endsWith("/")
                ? ollamaBaseUrl.substring(0, ollamaBaseUrl.length() - 1)
                : (ollamaBaseUrl != null ? ollamaBaseUrl : "http://localhost:11434");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", ollamaChatModel != null && !ollamaChatModel.isBlank()
                ? ollamaChatModel : "llama3.2");
        payload.put("stream", false);
        payload.put("messages", List.of(Map.of("role", "user", "content", prompt)));
        payload.put("options", Map.of("temperature", llmTemperature));

        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/chat"))
                .timeout(Duration.ofSeconds(llmTimeoutSeconds > 0 ? llmTimeoutSeconds : 30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Ollama chat request failed with status "
                    + response.statusCode() + ": " + response.body());
        }
        JsonNode root = objectMapper.readTree(response.body());
        String content = root.path("message").path("content").asText("");
        if (content.isBlank()) {
            throw new IllegalStateException("Ollama response did not contain a message");
        }
        return content;
    }

    /**
     * Deterministic response used when no LLM provider is configured.
     * Grounded in retrieved memories with numbered citations so the agent remains useful locally.
     */
    private String buildLocalResponse(
            String message,
            List<RetrievalServiceGrpcClient.RetrievedMemory> memories) {
        if (memories == null || memories.isEmpty()) {
            return "I don't have any saved memories relevant to \"" + message + "\" yet.\n\n"
                    + "(Local grounded mode: no matching memories were retrieved.)";
        }
        StringBuilder response = new StringBuilder();
        response.append("Here is what I found in your saved memories related to \"").append(message).append("\":\n\n");
        int count = Math.min(3, memories.size());
        for (int i = 0; i < count; i++) {
            RetrievalServiceGrpcClient.RetrievedMemory memory = memories.get(i);
            String snippet = snippet(memory.content());
            response.append("[").append(i + 1).append("] ").append(snippet);
            if (memory.score() > 0.0) {
                response.append(String.format(Locale.ROOT, " (relevance: %.2f)", memory.score()));
            }
            response.append(" [memoryId: ").append(memory.memoryId()).append("]\n");
        }
        response.append("\nSources: ");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                response.append(", ");
            }
            response.append("[").append(i + 1).append("] ").append(memories.get(i).memoryId());
        }
        response.append("\n\n(Local grounded mode: answers are composed directly from retrieved memories. "
                + "Set LLM_PROVIDER=groq with GROQ_API_KEY, LLM_PROVIDER=gemini with GEMINI_API_KEY, "
                + "LLM_PROVIDER=ollama with OLLAMA_ENABLED=true, or OPENAI_API_ENABLED=true and "
                + "OPENAI_API_KEY, for generative answers.)");
        return response.toString();
    }

    private static String snippet(String content) {
        if (content == null) {
            return "";
        }
        String trimmed = content.trim().replaceAll("\\s+", " ");
        if (trimmed.length() <= SNIPPET_LENGTH) {
            return trimmed;
        }
        return trimmed.substring(0, SNIPPET_LENGTH) + "...";
    }

    private void publishConversationEvent(UUID tenantId, UUID userId, UUID conversationId,
                                         String userMessage, String agentResponse) {
        Map<String, Object> event = new HashMap<>();
        event.put("eventType", "AGENT_CONVERSATION");
        event.put("tenantId", tenantId.toString());
        event.put("userId", userId.toString());
        event.put("conversationId", conversationId.toString());
        event.put("userMessage", userMessage);
        event.put("agentResponse", agentResponse);
        event.put("timestamp", Instant.now().toString());

        try {
            kafkaTemplate.send("agent.conversation", conversationId.toString(), event)
                    .whenComplete((result, ex) -> {
                        if (ex != null) {
                            log.error("Failed to publish conversation event", ex);
                        }
                    });
        } catch (Exception e) {
            log.error("Failed to enqueue conversation event", e);
        }
    }

    private void extractAndIngestMemories(
            UUID tenantId,
            UUID userId,
            UUID conversationId,
            String userMessage) {
        List<String> memories = extractMemoryCandidates(userMessage);
        log.debug("Memory extraction produced {} candidates for conversationId={}",
                memories.size(), conversationId);

        for (String content : memories) {
            Map<String, Object> event = new HashMap<>();
            event.put("eventType", "MEMORY_CREATE_REQUESTED");
            event.put("tenantId", tenantId.toString());
            event.put("userId", userId.toString());
            event.put("content", content);
            event.put("memoryType", "EPISODIC");
            event.put("sourceConversationId", conversationId.toString());
            event.put("sourceSessionId", conversationId.toString());
            event.put("timestamp", Instant.now().toString());

            try {
                kafkaTemplate.send("memory.create.requested", conversationId.toString(), event)
                        .whenComplete((result, ex) -> {
                            if (ex != null) {
                                log.error("Failed to publish memory.create.requested event for conversationId={}",
                                        conversationId, ex);
                            }
                        });
            } catch (Exception e) {
                log.error("Failed to enqueue memory extraction event for conversationId={}",
                        conversationId, e);
            }
        }
    }

    /**
     * Extracts candidate long-term memories from a user message.
     * Keeps sentences that look like personal facts or preferences; falls back to
     * storing the whole message when no cue sentence is present.
     */
    List<String> extractMemoryCandidates(String message) {
        if (message == null || message.isBlank()) {
            return List.of();
        }
        String trimmed = message.trim();
        Set<String> candidates = new LinkedHashSet<>();
        String[] sentences = trimmed.split("(?<=[.!?])\\s+|\\r?\\n+");
        for (String sentence : sentences) {
            String cleaned = sentence.trim();
            if (cleaned.length() < 5) {
                continue;
            }
            if (looksLikeMemory(cleaned)) {
                candidates.add(truncate(cleaned));
                if (candidates.size() >= MAX_EXTRACTED_MEMORIES) {
                    break;
                }
            }
        }
        if (candidates.isEmpty()) {
            candidates.add(truncate(trimmed));
        }
        return new ArrayList<>(candidates);
    }

    private static boolean looksLikeMemory(String sentence) {
        String lower = sentence.toLowerCase(Locale.ROOT);
        String padded = " " + lower + " ";
        String[] cues = {
            " i ", " i'm ", " i've ", " i'd ", " i'll ",
            " my ", " me ", " remember", " prefer", " favorite", " favourite",
            " like ", " love ", " hate ", " dislike", " always ", " never ",
            " live ", " work ", " name is", " birthday", " allergic",
            " goal", " plan", " want ", " need ", " email", " phone", " address",
            " am ", " was ", " have ", " had "
        };
        for (String cue : cues) {
            if (padded.contains(cue) || lower.startsWith(cue.trim() + " ")) {
                return true;
            }
        }
        return false;
    }

    private static String truncate(String value) {
        if (value.length() <= MAX_MEMORY_LENGTH) {
            return value;
        }
        return value.substring(0, MAX_MEMORY_LENGTH);
    }

    public record AgentResponse(String response, int memoriesUsed, boolean error) {}
}
