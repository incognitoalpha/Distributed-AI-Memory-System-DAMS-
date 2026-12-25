package com.aimemory.retrieval.pipeline;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(MockitoExtension.class)
class QueryRewriterServiceTest {

    private QueryRewriterService queryRewriterService;

    @BeforeEach
    void setUp() {
        queryRewriterService = new QueryRewriterService();
    }

    @Test
    void generateHypotheticalDocument_returnsNonEmptyString() {
        // Act
        String hydeDocument = queryRewriterService.generateHypotheticalDocument("What is machine learning?");

        // Assert
        assertNotNull(hydeDocument);
        assertFalse(hydeDocument.isEmpty());
        assertTrue(hydeDocument.length() > 50);
    }

    @Test
    void generateHypotheticalDocument_containsQueryTerms() {
        // Arrange
        String query = "artificial intelligence";

        // Act
        String hydeDocument = queryRewriterService.generateHypotheticalDocument(query);

        // Assert
        assertTrue(hydeDocument.contains(query));
    }

    @Test
    void generateHypotheticalDocument_handlesShortQuery() {
        // Act
        String hydeDocument = queryRewriterService.generateHypotheticalDocument("AI");

        // Assert
        assertNotNull(hydeDocument);
        assertFalse(hydeDocument.isEmpty());
    }

    @Test
    void generateHypotheticalDocument_handlesLongQuery() {
        // Arrange
        String longQuery = "What are the best practices for implementing a distributed system with microservices architecture and how does it compare to monolithic architecture?";

        // Act
        String hydeDocument = queryRewriterService.generateHypotheticalDocument(longQuery);

        // Assert
        assertNotNull(hydeDocument);
        assertTrue(hydeDocument.contains("distributed system"));
    }

    @Test
    void rewriteQuery_trimsWhitespace() {
        // Act
        String result = queryRewriterService.rewriteQuery("  test query  ");

        // Assert
        assertEquals("test query", result);
    }

    @Test
    void rewriteQuery_returnsUnmodifiedCleanInput() {
        // Act
        String result = queryRewriterService.rewriteQuery("clean query");

        // Assert
        assertEquals("clean query", result);
    }

    @Test
    void rewriteQuery_strips_fillers_and_expands_abbreviations() {
        assertEquals("what is my birthday", queryRewriterService
                .rewriteQuery("  Can you tell me what's my bday  ").replaceAll("\\s+", " ").trim());

        String expanded = queryRewriterService.rewriteQuery("my fav meds");
        assertTrue(expanded.contains("favorite"));
        assertTrue(expanded.contains("medication"));
    }

    @Test
    void generateHypotheticalDocument_localHyde_expands_related_concepts() {
        String hyde = queryRewriterService.generateHypotheticalDocument("Where do I live?");

        assertTrue(hyde.contains("Where do I live?"));
        assertTrue(hyde.toLowerCase().contains("related terms"));
        // Curated residence concept aliases should enrich the hypothetical document.
        assertTrue(hyde.contains("reside") || hyde.contains("home") || hyde.contains("residence"));
        assertTrue(hyde.length() > 150);
    }

    @Test
    void generateHypotheticalDocument_rejects_blank_query() {
        assertThrows(IllegalArgumentException.class,
                () -> queryRewriterService.generateHypotheticalDocument("   "));
    }

    @Test
    void generateHypotheticalDocument_groqProvider_usesOpenAiCompatibleApi() throws Exception {
        AtomicReference<String> capturedAuth = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/openai/v1/chat/completions", exchange -> {
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = ("{\"choices\":[{\"message\":{\"content\":"
                    + "\"The user lives in Seattle and prefers tea over coffee.\"}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            QueryRewriterService groqService = new QueryRewriterService(
                    "groq", false, "", "https://api.openai.com/v1/chat/completions",
                    false, "http://localhost:11434", "llama3.2", "gpt-4o-mini", 0.2, 5,
                    "test-groq-key",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/openai/v1/chat/completions",
                    "openai/gpt-oss-20b",
                    "", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash");

            String hyde = groqService.generateHypotheticalDocument("Where do I live?");

            assertEquals("The user lives in Seattle and prefers tea over coffee.", hyde);
            assertEquals("Bearer test-groq-key", capturedAuth.get());
            assertTrue(capturedBody.get().contains("\"model\":\"openai/gpt-oss-20b\""));
            assertTrue(capturedBody.get().contains("Where do I live?"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void generateHypotheticalDocument_geminiProvider_usesGenerateContentAndSkipsThoughtParts()
            throws Exception {
        AtomicReference<String> capturedKey = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/models/gemini-2.5-flash:generateContent", exchange -> {
            capturedKey.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            byte[] response = ("{\"candidates\":[{\"content\":{\"parts\":["
                    + "{\"thought\":true,\"text\":\"private reasoning\"},"
                    + "{\"text\":\"The user lives in Seattle and prefers tea.\"}]}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            QueryRewriterService geminiService = new QueryRewriterService(
                    "gemini", false, "", "https://api.openai.com/v1/chat/completions",
                    false, "http://localhost:11434", "llama3.2", "gpt-4o-mini", 0.2, 5,
                    "", "https://api.groq.com/openai/v1/chat/completions", "openai/gpt-oss-20b",
                    "test-gemini-key",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta",
                    "models/gemini-2.5-flash");

            String hyde = geminiService.generateHypotheticalDocument("Where do I live?");

            assertEquals("The user lives in Seattle and prefers tea.", hyde);
            assertEquals("test-gemini-key", capturedKey.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void generateHypotheticalDocument_groqFailure_fallsBackToLocalHyde() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            byte[] response = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            QueryRewriterService groqService = new QueryRewriterService(
                    "groq", false, "", "https://api.openai.com/v1/chat/completions",
                    false, "http://localhost:11434", "llama3.2", "gpt-4o-mini", 0.2, 5,
                    "bad-key",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions",
                    "openai/gpt-oss-20b",
                    "", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash");

            String hyde = groqService.generateHypotheticalDocument("Where do I live?");

            assertTrue(hyde.contains("Where do I live?"));
            assertTrue(hyde.toLowerCase().contains("related terms"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void generateHypotheticalDocument_geminiWithoutKey_fallsBackToLocalHyde() {
        QueryRewriterService geminiService = new QueryRewriterService(
                "gemini", false, "", "https://api.openai.com/v1/chat/completions",
                false, "http://localhost:11434", "llama3.2", "gpt-4o-mini", 0.2, 5,
                "", "https://api.groq.com/openai/v1/chat/completions", "openai/gpt-oss-20b",
                "", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash");

        String hyde = geminiService.generateHypotheticalDocument("Where do I live?");

        assertTrue(hyde.contains("Where do I live?"));
        assertTrue(hyde.toLowerCase().contains("related terms"));
    }
}