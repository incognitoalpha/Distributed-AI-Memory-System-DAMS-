package com.aimemory.retrieval.pipeline;

import com.aimemory.shared.nlp.TextAnalysis;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Service for query rewriting using HyDE (Hypothetical Document Embeddings).
 * Generates a hypothetical memory document to improve embedding quality.
 *
 * <p>Provider selection via {@code hyde.provider} ({@code auto}, {@code local},
 * {@code openai}, {@code ollama}, {@code groq}, {@code gemini}): when a configured chat
 * provider is available the hypothetical document is written by the LLM; otherwise (the
 * default) a deterministic local document is expanded with query normalization, related
 * terms and concept aliases from {@link TextAnalysis} so offline retrieval still benefits
 * from synonym and concept matching.</p>
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class QueryRewriterService {

    private static final Logger log = LoggerFactory.getLogger(QueryRewriterService.class);

    private static final Map<String, String> ABBREVIATIONS = Map.ofEntries(
            Map.entry("bday", "birthday"),
            Map.entry("fav", "favorite"),
            Map.entry("fave", "favorite"),
            Map.entry("addr", "address"),
            Map.entry("apt", "apartment"),
            Map.entry("prefs", "preferences"),
            Map.entry("pref", "preference"),
            Map.entry("meds", "medication"),
            Map.entry("doc", "doctor"),
            Map.entry("wfh", "work from home"),
            Map.entry("tel", "phone"),
            Map.entry("dept", "department"),
            Map.entry("mgr", "manager")
    );

    private static final String HYDE_PROMPT_TEMPLATE = """
            Write a concise, factual hypothetical memory note (2-4 sentences) that would answer
            the user's question if it were stored in a personal memory system.
            Write in the third person about the user ("The user ...") and do not ask questions.
            Include plausible specifics such as places, dates, names, preferences or facts implied
            by the question so semantic search can match related stored memories.

            Question: %s
            Hypothetical memory note:""";

    private final String provider;
    private final boolean openaiEnabled;
    private final String openaiApiKey;
    private final String openaiApiUrl;
    private final boolean ollamaEnabled;
    private final String ollamaBaseUrl;
    private final String ollamaChatModel;
    private final String llmModel;
    private final String groqApiKey;
    private final String groqChatUrl;
    private final String groqChatModel;
    private final String geminiApiKey;
    private final String geminiBaseUrl;
    private final String geminiChatModel;
    private final double temperature;
    private final int timeoutSeconds;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    /**
     * Unit-test constructor: deterministic local HyDE with no remote providers.
     */
    public QueryRewriterService() {
        this("local", false, "", "https://api.openai.com/v1/chat/completions",
                false, "http://localhost:11434", "llama3.2", "gpt-4o-mini", 0.2, 20,
                "", "https://api.groq.com/openai/v1/chat/completions", "openai/gpt-oss-20b",
                "", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash");
    }

    @Autowired
    public QueryRewriterService(
            @Value("${hyde.provider:auto}") String provider,
            @Value("${openai.api.enabled:false}") boolean openaiEnabled,
            @Value("${openai.api.key:${OPENAI_API_KEY:}}") String openaiApiKey,
            @Value("${openai.api.url:https://api.openai.com/v1/chat/completions}") String openaiApiUrl,
            @Value("${ollama.enabled:false}") boolean ollamaEnabled,
            @Value("${ollama.base-url:http://localhost:11434}") String ollamaBaseUrl,
            @Value("${ollama.chat-model:llama3.2}") String ollamaChatModel,
            @Value("${llm.model:gpt-4o-mini}") String llmModel,
            @Value("${hyde.temperature:0.2}") double temperature,
            @Value("${hyde.timeout-seconds:20}") int timeoutSeconds,
            @Value("${groq.api-key:${GROQ_API_KEY:}}") String groqApiKey,
            @Value("${groq.chat-url:https://api.groq.com/openai/v1/chat/completions}") String groqChatUrl,
            @Value("${groq.chat-model:openai/gpt-oss-20b}") String groqChatModel,
            @Value("${gemini.api-key:${GEMINI_API_KEY:}}") String geminiApiKey,
            @Value("${gemini.base-url:https://generativelanguage.googleapis.com/v1beta}") String geminiBaseUrl,
            @Value("${gemini.chat-model:gemini-2.5-flash}") String geminiChatModel) {
        this.provider = provider != null ? provider.trim().toLowerCase(Locale.ROOT) : "auto";
        this.openaiEnabled = openaiEnabled;
        this.openaiApiKey = openaiApiKey != null ? openaiApiKey.trim() : "";
        this.openaiApiUrl = openaiApiUrl;
        this.ollamaEnabled = ollamaEnabled;
        this.ollamaBaseUrl = ollamaBaseUrl != null ? ollamaBaseUrl.trim() : "http://localhost:11434";
        this.ollamaChatModel = ollamaChatModel != null && !ollamaChatModel.isBlank()
                ? ollamaChatModel.trim() : "llama3.2";
        this.llmModel = llmModel != null && !llmModel.isBlank() ? llmModel.trim() : "gpt-4o-mini";
        this.groqApiKey = groqApiKey != null ? groqApiKey.trim() : "";
        this.groqChatUrl = groqChatUrl != null && !groqChatUrl.isBlank()
                ? groqChatUrl.trim() : "https://api.groq.com/openai/v1/chat/completions";
        this.groqChatModel = groqChatModel != null && !groqChatModel.isBlank()
                ? groqChatModel.trim() : "openai/gpt-oss-20b";
        this.geminiApiKey = geminiApiKey != null ? geminiApiKey.trim() : "";
        this.geminiBaseUrl = geminiBaseUrl != null && !geminiBaseUrl.isBlank()
                ? geminiBaseUrl.trim() : "https://generativelanguage.googleapis.com/v1beta";
        this.geminiChatModel = geminiChatModel != null && !geminiChatModel.isBlank()
                ? geminiChatModel.trim() : "gemini-2.5-flash";
        this.temperature = temperature;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
    }

    /**
     * Generates a hypothetical document for the given query.
     * The HyDE technique improves retrieval by embedding a generated document
     * rather than the raw query.
     *
     * @param query the raw user query
     * @return hypothetical document for embedding
     */
    public String generateHypotheticalDocument(String query) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("Query must not be null or blank");
        }
        log.debug("Generating HyDE document for query: {}", query.substring(0, Math.min(50, query.length())));

        String remote = tryLlmHyde(query);
        String hydeDocument = (remote != null && remote.length() >= 30) ? remote : generateLocalHyde(query);

        log.debug("HyDE document generated (length={}, remote={})", hydeDocument.length(), remote != null);
        return hydeDocument;
    }

    /**
     * Rewrites a query with light normalization: trims whitespace, expands contractions,
     * strips conversational fillers and expands common abbreviations while preserving the
     * meaning of the original question.
     */
    public String rewriteQuery(String query) {
        if (query == null) {
            throw new IllegalArgumentException("Query must not be null");
        }
        String cleaned = TextAnalysis.cleanQuery(query);
        if (cleaned.isBlank()) {
            return query.trim();
        }
        // Preserve question words that make intent explicit for sparse/LLM search.
        String normalized = cleaned.replaceAll("\\b(what|where|when|who|why|how|which|do|does|did|is|are|was|were|can|could|would|should|have|has|had|will)\\b", " $1 ")
                .replaceAll("\\s+", " ")
                .trim();
        String[] tokens = normalized.split(" ");
        StringBuilder rewritten = new StringBuilder();
        for (String token : tokens) {
            if (token.isBlank()) {
                continue;
            }
            String lower = token.toLowerCase(Locale.ROOT);
            String expanded = ABBREVIATIONS.get(lower);
            String output = expanded != null ? expanded : token;
            if (!rewritten.isEmpty()) {
                rewritten.append(' ');
            }
            rewritten.append(output);
        }
        return rewritten.toString().trim();
    }

    private String tryLlmHyde(String query) {
        String resolved = resolveProvider();
        if ("openai".equals(resolved)) {
            try {
                return callOpenAi(query);
            } catch (Exception e) {
                log.warn("OpenAI HyDE generation failed, using deterministic local HyDE: {}", e.getMessage());
                return null;
            }
        }
        if ("ollama".equals(resolved)) {
            try {
                return callOllama(query);
            } catch (Exception e) {
                log.warn("Ollama HyDE generation failed, using deterministic local HyDE: {}", e.getMessage());
                return null;
            }
        }
        if ("groq".equals(resolved)) {
            try {
                return callGroq(query);
            } catch (Exception e) {
                log.warn("Groq HyDE generation failed, using deterministic local HyDE: {}", e.getMessage());
                return null;
            }
        }
        if ("gemini".equals(resolved)) {
            try {
                return callGemini(query);
            } catch (Exception e) {
                log.warn("Gemini HyDE generation failed, using deterministic local HyDE: {}", e.getMessage());
                return null;
            }
        }
        return null;
    }

    private String resolveProvider() {
        if ("local".equals(provider)) {
            return "local";
        }
        if ("openai".equals(provider)) {
            return openaiApiKey.isBlank() ? "local" : "openai";
        }
        if ("ollama".equals(provider)) {
            return ollamaEnabled ? "ollama" : "local";
        }
        if ("groq".equals(provider)) {
            return groqApiKey.isBlank() ? "local" : "groq";
        }
        if ("gemini".equals(provider)) {
            return geminiApiKey.isBlank() ? "local" : "gemini";
        }
        // auto: opt-in by setting keys/flags, otherwise deterministic local HyDE.
        if (openaiEnabled && !openaiApiKey.isBlank()) {
            return "openai";
        }
        if (!groqApiKey.isBlank()) {
            return "groq";
        }
        if (!geminiApiKey.isBlank()) {
            return "gemini";
        }
        if (ollamaEnabled) {
            return "ollama";
        }
        return "local";
    }

    private String callOpenAi(String query) throws Exception {
        return callOpenAiCompatibleChat(
                openaiApiUrl, openaiApiKey, llmModel, query, "OpenAI");
    }

    private String callGroq(String query) throws Exception {
        return callOpenAiCompatibleChat(
                groqChatUrl, groqApiKey, groqChatModel, query, "Groq");
    }

    private String callOpenAiCompatibleChat(
            String url, String apiKey, String model, String query, String providerName) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "model", model,
                "temperature", temperature,
                "messages", List.of(
                        Map.of("role", "system", "content",
                                "You write concise hypothetical personal memory notes for semantic retrieval."),
                        Map.of("role", "user", "content", String.format(HYDE_PROMPT_TEMPLATE, query)))
        ));
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException(providerName + " HyDE request failed with status "
                    + response.statusCode());
        }
        JsonNode root = objectMapper.readTree(response.body());
        String content = root.path("choices").path(0).path("message").path("content").asText("");
        String trimmed = content.trim();
        if (!trimmed.isEmpty()) {
            log.debug("{} HyDE generation succeeded with model {}", providerName, model);
        }
        return trimmed;
    }

    private String callGemini(String query) throws Exception {
        String model = normalizeModelName(geminiChatModel);
        String baseUrl = trimTrailingSlash(geminiBaseUrl);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("systemInstruction", Map.of(
                "parts", List.of(Map.of("text",
                        "You write concise hypothetical personal memory notes for semantic retrieval."))));
        payload.put("contents", List.of(Map.of(
                "role", "user",
                "parts", List.of(Map.of("text", String.format(HYDE_PROMPT_TEMPLATE, query))))));
        payload.put("generationConfig", Map.of("temperature", temperature));

        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/models/" + model + ":generateContent"))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("x-goog-api-key", geminiApiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Gemini HyDE request failed with status "
                    + response.statusCode());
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
        String trimmed = text.toString().trim();
        if (!trimmed.isEmpty()) {
            log.debug("Gemini HyDE generation succeeded with model {}", model);
        }
        return trimmed;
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

    private String callOllama(String query) throws Exception {
        String baseUrl = ollamaBaseUrl.endsWith("/")
                ? ollamaBaseUrl.substring(0, ollamaBaseUrl.length() - 1)
                : ollamaBaseUrl;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", ollamaChatModel);
        payload.put("stream", false);
        payload.put("messages", List.of(
                Map.of("role", "system", "content",
                        "You write concise hypothetical personal memory notes for semantic retrieval."),
                Map.of("role", "user", "content", String.format(HYDE_PROMPT_TEMPLATE, query))));
        payload.put("options", Map.of("temperature", temperature));

        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/chat"))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Ollama HyDE request failed with status "
                    + response.statusCode());
        }
        JsonNode root = objectMapper.readTree(response.body());
        return root.path("message").path("content").asText("").trim();
    }

    /**
     * Deterministic HyDE document built entirely offline from the query, its normalized
     * form, related vocabulary and concept aliases. It always includes the original query
     * so lexical matching still sees the user's exact wording.
     */
    private String generateLocalHyde(String query) {
        String cleaned = TextAnalysis.cleanQuery(query);
        List<String> related = TextAnalysis.relatedTerms(query);
        List<String> rewrittenAlternatives = new java.util.ArrayList<>();
        if (!cleaned.isBlank() && !cleaned.equalsIgnoreCase(query.trim())) {
            rewrittenAlternatives.add(cleaned);
        }
        String rewritten = rewriteQuery(query);
        if (!rewritten.isBlank() && !rewritten.toLowerCase(Locale.ROOT).equals(query.trim().toLowerCase(Locale.ROOT))) {
            rewrittenAlternatives.add(rewritten);
        }

        StringBuilder doc = new StringBuilder();
        doc.append("Question: ").append(query.trim()).append('\n');
        doc.append("Hypothetical memory note: The user has stored personal memories relevant to this question. ");
        doc.append("A matching memory likely records concrete facts, preferences, plans, names, places, dates and prior experiences about ")
                .append(cleaned.isBlank() ? query.trim() : cleaned).append(". ");
        if (!related.isEmpty()) {
            doc.append("Related terms and likely vocabulary that may appear in the stored memory: ")
                    .append(String.join(", ", related)).append(". ");
        }
        if (!rewrittenAlternatives.isEmpty()) {
            doc.append("Possible phrasings of the query: ")
                    .append(String.join("; ", rewrittenAlternatives)).append(". ");
        }
        doc.append("The memory would answer the question directly in complete, natural sentences with specific details so that semantic similarity finds it even when the wording differs from the original question.");
        return doc.toString();
    }
}
