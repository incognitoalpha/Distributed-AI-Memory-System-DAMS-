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
 * <p>When {@code openai.api.enabled=true} and an API key are configured, responses are
 * generated through the OpenAI chat completions API. Otherwise a deterministic local
 * response grounded in the retrieved memories is returned.</p>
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

    @Value("${openai.api.enabled:false}")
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

            // Step 3: Call LLM (OpenAI when configured, grounded local fallback otherwise)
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
        if (llmEnabled && openaiApiKey != null && !openaiApiKey.isBlank()) {
            try {
                return callOpenAi(prompt);
            } catch (Exception e) {
                log.error("LLM call failed, falling back to local grounded response: {}", e.getMessage());
            }
        }
        return buildLocalResponse(message, memories);
    }

    private String callOpenAi(String prompt) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "model", llmModel != null ? llmModel : "gpt-4o-mini",
                "temperature", llmTemperature,
                "messages", List.of(Map.of("role", "user", "content", prompt))
        ));
        HttpRequest request = HttpRequest.newBuilder(URI.create(openaiApiUrl))
                .timeout(Duration.ofSeconds(llmTimeoutSeconds > 0 ? llmTimeoutSeconds : 30))
                .header("Authorization", "Bearer " + openaiApiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("OpenAI chat request failed with status "
                    + response.statusCode() + ": " + response.body());
        }
        JsonNode root = objectMapper.readTree(response.body());
        JsonNode content = root.path("choices").path(0).path("message").path("content");
        if (content.isMissingNode() || content.asText().isBlank()) {
            throw new IllegalStateException("OpenAI response did not contain a message");
        }
        return content.asText();
    }

    /**
     * Deterministic response used when no LLM provider is configured.
     * Grounded in retrieved memories so the agent remains useful locally.
     */
    private String buildLocalResponse(
            String message,
            List<RetrievalServiceGrpcClient.RetrievedMemory> memories) {
        if (memories == null || memories.isEmpty()) {
            return "I don't have any saved memories relevant to \"" + message + "\" yet.";
        }
        StringBuilder response = new StringBuilder("Based on your saved memories:\n");
        int count = Math.min(3, memories.size());
        for (int i = 0; i < count; i++) {
            response.append("- ").append(memories.get(i).content()).append("\n");
        }
        response.append("(Local grounded response; configure OPENAI_API_KEY and LLM_ENABLED=true for generative answers.)");
        return response.toString();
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
