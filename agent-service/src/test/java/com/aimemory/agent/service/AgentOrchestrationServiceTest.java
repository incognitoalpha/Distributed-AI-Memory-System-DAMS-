package com.aimemory.agent.service;

import com.aimemory.agent.client.RetrievalServiceGrpcClient;
import com.aimemory.agent.client.RetrievalServiceGrpcClient.RetrievedMemory;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class AgentOrchestrationServiceTest {

    @Mock
    private RetrievalServiceGrpcClient retrievalClient;

    @Mock
    private ContextBuilderService contextBuilder;

    @Mock
    private KafkaTemplate<String, Map<String, Object>> kafkaTemplate;

    private AgentOrchestrationService orchestrationService;

    @BeforeEach
    void setUp() {
        orchestrationService = new AgentOrchestrationService(
                retrievalClient, contextBuilder, kafkaTemplate
        );

        // Default: Kafka send succeeds (use lenient for tests that don't call this)
        lenient().when(kafkaTemplate.send(anyString(), anyString(), anyMap()))
                .thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    void processMessage_retrievesMemoriesAndBuildsPrompt() {
        // Arrange
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        String message = "Hello, what can you tell me?";

        List<RetrievedMemory> memories = List.of(
                new RetrievedMemory(UUID.randomUUID(), "Test memory", 0.9, "EPISODIC", 0.7)
        );

        when(retrievalClient.retrieveMemories(anyString(), any(), any(), anyInt()))
                .thenReturn(memories);
        when(contextBuilder.buildPrompt(anyString(), any())).thenReturn("Test prompt");

        // Act
        AgentOrchestrationService.AgentResponse response = orchestrationService.processMessage(
                message, tenantId, userId, conversationId
        );

        // Assert
        assertNotNull(response);
        assertFalse(response.error());
        assertEquals(1, response.memoriesUsed());
        verify(retrievalClient).retrieveMemories(message, tenantId, userId, 4000);
        verify(contextBuilder).buildPrompt(message, memories);
    }

    @Test
    void processMessage_returnsErrorResponseOnFailure() {
        // Arrange
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        String message = "Test message";

        when(retrievalClient.retrieveMemories(anyString(), any(), any(), anyInt()))
                .thenThrow(new RuntimeException("Service unavailable"));

        // Act
        AgentOrchestrationService.AgentResponse response = orchestrationService.processMessage(
                message, tenantId, userId, conversationId
        );

        // Assert
        assertNotNull(response);
        assertTrue(response.error());
        assertEquals(0, response.memoriesUsed());
    }

    @Test
    void processMessage_publishesConversationEvent() {
        // Arrange
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        String message = "Test message";

        when(retrievalClient.retrieveMemories(anyString(), any(), any(), anyInt()))
                .thenReturn(List.of());
        when(contextBuilder.buildPrompt(anyString(), any())).thenReturn("prompt");

        // Act
        orchestrationService.processMessage(message, tenantId, userId, conversationId);

        // Assert - verify at least one Kafka event is published to conversation topic
        verify(kafkaTemplate, atLeast(1)).send(eq("agent.conversation"), eq(conversationId.toString()), anyMap());
    }

    @Test
    void processMessage_extractsMemoriesFromResponse() {
        // Arrange
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        String message = "Test message";

        when(retrievalClient.retrieveMemories(anyString(), any(), any(), anyInt()))
                .thenReturn(List.of());
        when(contextBuilder.buildPrompt(anyString(), any())).thenReturn("prompt");

        // Act
        orchestrationService.processMessage(message, tenantId, userId, conversationId);

        // Assert - verify memory extraction event is published
        verify(kafkaTemplate, atLeast(2)).send(anyString(), anyString(), anyMap());
    }

    @Test
    void processMessage_localProvider_returns_grounded_response_with_citations() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        UUID memoryId = UUID.randomUUID();
        List<RetrievedMemory> memories = List.of(
                new RetrievedMemory(memoryId,
                        "The user lives in Seattle and prefers tea over coffee.", 0.91, "EPISODIC", 0.8),
                new RetrievedMemory(UUID.randomUUID(),
                        "The user is allergic to peanuts.", 0.72, "EPISODIC", 0.7),
                new RetrievedMemory(UUID.randomUUID(),
                        "The user's favorite cafe is near Pike Place.", 0.60, "EPISODIC", 0.6),
                new RetrievedMemory(UUID.randomUUID(),
                        "Unused fourth memory.", 0.40, "EPISODIC", 0.4)
        );
        when(retrievalClient.retrieveMemories(anyString(), any(), any(), anyInt()))
                .thenReturn(memories);
        when(contextBuilder.buildPrompt(anyString(), any())).thenReturn("prompt");

        AgentOrchestrationService.AgentResponse response = orchestrationService.processMessage(
                "What do I like to drink?", tenantId, userId, conversationId);

        assertFalse(response.error());
        assertEquals(4, response.memoriesUsed());
        String answer = response.response();
        assertTrue(answer.contains("[1]"));
        assertTrue(answer.contains("[2]"));
        assertTrue(answer.contains("[3]"));
        assertFalse(answer.contains("Unused fourth memory"),
                "Local grounded answer should cite at most the top three memories");
        assertTrue(answer.contains(memoryId.toString()));
        assertTrue(answer.contains("relevance: 0.91"));
        assertTrue(answer.contains("Sources:"));
        assertTrue(answer.contains("Local grounded mode"));
    }

    @Test
    void processMessage_localProvider_with_no_memories_explains_absence() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        when(retrievalClient.retrieveMemories(anyString(), any(), any(), anyInt()))
                .thenReturn(List.of());
        when(contextBuilder.buildPrompt(anyString(), any())).thenReturn("prompt");

        AgentOrchestrationService.AgentResponse response = orchestrationService.processMessage(
                "What is my favorite color?", tenantId, userId, conversationId);

        assertFalse(response.error());
        assertEquals(0, response.memoriesUsed());
        assertTrue(response.response().contains("don't have any saved memories"));
        assertTrue(response.response().contains("What is my favorite color?"));
    }

    @Test
    void extractMemoryCandidates_keeps_personal_sentences_and_falls_back() {
        List<String> extracted = orchestrationService.extractMemoryCandidates(
                "My name is Ada Lovelace. I live in Seattle and prefer tea. What is the weather today?");
        assertTrue(extracted.stream().anyMatch(s -> s.contains("My name is Ada Lovelace")));
        assertTrue(extracted.stream().anyMatch(s -> s.contains("I live in Seattle")));

        List<String> fallback = orchestrationService.extractMemoryCandidates("Just checking in on you");
        assertEquals(List.of("Just checking in on you"), fallback);
        assertTrue(orchestrationService.extractMemoryCandidates("   ").isEmpty());
    }

    @Test
    void processMessage_groqProvider_returnsGeneratedAnswer() throws Exception {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        List<RetrievedMemory> memories = List.of(
                new RetrievedMemory(UUID.randomUUID(),
                        "The user lives in Seattle and prefers tea.", 0.9, "EPISODIC", 0.8));
        when(retrievalClient.retrieveMemories(anyString(), any(), any(), anyInt()))
                .thenReturn(memories);
        when(contextBuilder.buildPrompt(anyString(), any())).thenReturn("grounded prompt");

        AtomicReference<String> capturedAuth = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/openai/v1/chat/completions", exchange -> {
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = ("{\"choices\":[{\"message\":{\"content\":"
                    + "\"Groq answer citing [1].\"}}]}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ReflectionTestUtils.setField(orchestrationService, "llmProvider", "auto");
            ReflectionTestUtils.setField(orchestrationService, "groqApiKey", "test-groq-key");
            ReflectionTestUtils.setField(orchestrationService, "groqChatUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/openai/v1/chat/completions");
            ReflectionTestUtils.setField(orchestrationService, "groqChatModel", "openai/gpt-oss-20b");
            ReflectionTestUtils.setField(orchestrationService, "llmTemperature", 0.2);

            AgentOrchestrationService.AgentResponse response = orchestrationService.processMessage(
                    "What do I like to drink?", tenantId, userId, conversationId);

            assertFalse(response.error());
            assertEquals("Groq answer citing [1].", response.response());
            assertEquals("Bearer test-groq-key", capturedAuth.get());
            assertTrue(capturedBody.get().contains("\"model\":\"openai/gpt-oss-20b\""));
            assertTrue(capturedBody.get().contains("grounded prompt"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void processMessage_geminiProvider_usesGenerateContentAndSkipsThoughtParts() throws Exception {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        List<RetrievedMemory> memories = List.of(
                new RetrievedMemory(UUID.randomUUID(), "The user prefers tea.", 0.8, "EPISODIC", 0.7));
        when(retrievalClient.retrieveMemories(anyString(), any(), any(), anyInt()))
                .thenReturn(memories);
        when(contextBuilder.buildPrompt(anyString(), any())).thenReturn("grounded prompt");

        AtomicReference<String> capturedKey = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/models/gemini-2.5-flash:generateContent", exchange -> {
            capturedKey.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            byte[] response = ("{\"candidates\":[{\"content\":{\"parts\":["
                    + "{\"thought\":true,\"text\":\"private reasoning\"},"
                    + "{\"text\":\"Gemini answer citing [1].\"}]}}]}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ReflectionTestUtils.setField(orchestrationService, "llmProvider", "gemini");
            ReflectionTestUtils.setField(orchestrationService, "geminiApiKey", "test-gemini-key");
            ReflectionTestUtils.setField(orchestrationService, "geminiBaseUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta");
            ReflectionTestUtils.setField(orchestrationService, "geminiChatModel", "models/gemini-2.5-flash");
            ReflectionTestUtils.setField(orchestrationService, "llmTemperature", 0.2);

            AgentOrchestrationService.AgentResponse response = orchestrationService.processMessage(
                    "What do I like to drink?", tenantId, userId, conversationId);

            assertFalse(response.error());
            assertEquals("Gemini answer citing [1].", response.response());
            assertEquals("test-gemini-key", capturedKey.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void processMessage_groqFailure_fallsBackToLocalGroundedResponse() throws Exception {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        UUID memoryId = UUID.randomUUID();
        List<RetrievedMemory> memories = List.of(
                new RetrievedMemory(memoryId, "The user lives in Seattle.", 0.9, "EPISODIC", 0.8));
        when(retrievalClient.retrieveMemories(anyString(), any(), any(), anyInt()))
                .thenReturn(memories);
        when(contextBuilder.buildPrompt(anyString(), any())).thenReturn("grounded prompt");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            byte[] response = "{\"error\":\"rate limited\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(429, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ReflectionTestUtils.setField(orchestrationService, "llmProvider", "groq");
            ReflectionTestUtils.setField(orchestrationService, "groqApiKey", "test-groq-key");
            ReflectionTestUtils.setField(orchestrationService, "groqChatUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions");

            AgentOrchestrationService.AgentResponse response = orchestrationService.processMessage(
                    "Where do I live?", tenantId, userId, conversationId);

            assertFalse(response.error());
            assertTrue(response.response().contains("Local grounded mode"));
            assertTrue(response.response().contains("[1]"));
            assertTrue(response.response().contains(memoryId.toString()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void agentResponse_record() {
        // Arrange & Act
        AgentOrchestrationService.AgentResponse response = new AgentOrchestrationService.AgentResponse(
                "Test response", 5, false
        );

        // Assert
        assertEquals("Test response", response.response());
        assertEquals(5, response.memoriesUsed());
        assertFalse(response.error());
    }

    @Test
    void agentResponse_errorFlag() {
        // Arrange & Act
        AgentOrchestrationService.AgentResponse response = new AgentOrchestrationService.AgentResponse(
                "Error occurred", 0, true
        );

        // Assert
        assertTrue(response.error());
    }
}