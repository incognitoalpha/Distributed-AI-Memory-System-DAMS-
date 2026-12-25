package com.aimemory.embedding.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class EmbeddingGenerationServiceTest {

    @Mock
    private ModelVersionRegistry modelRegistry;

    private EmbeddingGenerationService embeddingService;

    @BeforeEach
    void setUp() {
        embeddingService = new EmbeddingGenerationService(modelRegistry);
        ReflectionTestUtils.setField(embeddingService, "openaiApiKey", "test-key");
        ReflectionTestUtils.setField(embeddingService, "modelName", "text-embedding-3-small");

        // Mock active model - use lenient for tests that don't need it
        ModelVersionRegistry.ModelInfo modelInfo = new ModelVersionRegistry.ModelInfo(
                "text-embedding-3-small", "v1", 1536
        );
        lenient().when(modelRegistry.getActiveModel()).thenReturn(modelInfo);
    }

    @Test
    void generateEmbedding_returnsValidResult() {
        // Act
        EmbeddingGenerationService.EmbeddingResult result = embeddingService.generateEmbedding("Test text");

        // Assert
        assertNotNull(result);
        assertNotNull(result.requestId());
        assertEquals(1536, result.vector().size());
        assertEquals("text-embedding-3-small", result.modelName());
        assertEquals("v1", result.modelVersion());
        assertTrue(result.success());
    }

    @Test
    void generateEmbedding_differentTextsProduceDifferentVectors() {
        // Act
        EmbeddingGenerationService.EmbeddingResult result1 = embeddingService.generateEmbedding("Hello world");
        EmbeddingGenerationService.EmbeddingResult result2 = embeddingService.generateEmbedding("Different text");

        // Assert
        assertNotEquals(result1.vector(), result2.vector());
    }

    @Test
    void generateEmbeddingFallback_returnsEmptyVector() {
        // Act
        EmbeddingGenerationService.EmbeddingResult result = embeddingService.generateEmbeddingFallback("Test text", new RuntimeException("OpenAI API failed"));

        // Assert
        assertNotNull(result);
        assertTrue(result.vector().isEmpty());
        assertFalse(result.success());
        assertEquals("text-embedding-3-small", result.modelName());
    }

    @Test
    void generateEmbeddings_batchProcessing() {
        // Arrange
        List<String> texts = List.of("Text 1", "Text 2", "Text 3");

        // Act
        List<EmbeddingGenerationService.EmbeddingResult> results = embeddingService.generateEmbeddings(texts);

        // Assert
        assertEquals(3, results.size());
        results.forEach(result -> {
            assertNotNull(result);
            assertEquals(1536, result.vector().size());
            assertTrue(result.success());
        });
    }

    @Test
    void generateEmbedding_geminiProvider_callsEmbedContentApi() throws Exception {
        AtomicReference<String> capturedKey = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/models/gemini-embedding-001:embedContent", exchange -> {
            capturedKey.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"embedding\":{\"values\":[0.1,0.2,0.3]}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ReflectionTestUtils.setField(embeddingService, "embeddingProvider", "gemini");
            ReflectionTestUtils.setField(embeddingService, "geminiApiKey", "test-gemini-key");
            ReflectionTestUtils.setField(embeddingService, "geminiBaseUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta");
            ReflectionTestUtils.setField(embeddingService, "geminiEmbeddingModel",
                    "models/gemini-embedding-001");
            ReflectionTestUtils.setField(embeddingService, "geminiTimeoutSeconds", 5);

            EmbeddingGenerationService.EmbeddingResult result =
                    embeddingService.generateEmbedding("Test text");

            assertEquals(List.of(0.1, 0.2, 0.3), result.vector());
            assertTrue(result.success());
            assertEquals("test-gemini-key", capturedKey.get());
            assertTrue(capturedBody.get().contains("\"model\":\"models/gemini-embedding-001\""));
            assertTrue(capturedBody.get().contains("\"outputDimensionality\":1536"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void generateEmbedding_geminiProviderWithoutKey_usesLocalEmbedding() {
        ReflectionTestUtils.setField(embeddingService, "embeddingProvider", "gemini");
        ReflectionTestUtils.setField(embeddingService, "geminiApiKey", "");

        EmbeddingGenerationService.EmbeddingResult result = embeddingService.generateEmbedding("Test text");

        assertEquals(1536, result.vector().size());
        assertTrue(result.success());
    }

    @Test
    void generateEmbedding_autoProvider_doesNotSelectGeminiWhenKeyIsSet() {
        ReflectionTestUtils.setField(embeddingService, "embeddingProvider", "auto");
        ReflectionTestUtils.setField(embeddingService, "geminiApiKey", "test-gemini-key");

        EmbeddingGenerationService.EmbeddingResult first = embeddingService.generateEmbedding("Same text");
        EmbeddingGenerationService.EmbeddingResult second = embeddingService.generateEmbedding("Same text");

        assertEquals(1536, first.vector().size());
        assertEquals(first.vector(), second.vector());
    }

    @Test
    void embeddingResult_getVectorSize() {
        // This test doesn't need mocks - just verify the record method works
        var result = new EmbeddingGenerationService.EmbeddingResult(
                java.util.UUID.randomUUID(),
                List.of(0.1, 0.2, 0.3, 0.4, 0.5),
                "text-embedding-3-small",
                "v1",
                1536,
                true
        );

        // Assert
        assertEquals(5, result.getVectorSize());
    }
}