package dev.agenor.adapters.llm.ollama;

import dev.agenor.core.llm.*;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for OllamaProvider using Testcontainers.
 *
 * These tests require Docker to be running and will pull the Ollama image.
 * They are disabled by default and can be enabled with:
 * -Dintegration.tests.enabled=true
 *
 * Note: These tests use small, widely available model:
 * - qwen2.5:0.5b (0.5B parameters, ~397MB)
 *
 * Named {@code *IT} since 0.29.0. As {@code OllamaProviderIntegrationTest} it matched
 * surefire's default includes, so the suite's heaviest Docker test - it pulls the ollama
 * image and a 397MB model - ran in the unit-test phase, discovered by a different
 * convention from the nine tests it belongs with. The root pom says {@code *IT.java} means
 * an integration test needing Docker; this one now says so in its name.
 *
 * <p>Tagged {@code ollama} so CI can run it nightly and leave it out of the per-push
 * integration job: {@code -DexcludedGroups=ollama} on the push run, {@code -Dit.test='Ollama*IT'}
 * nightly. The tag exists because the obvious alternative does not work — a negated
 * {@code -Dit.test='!Ollama*IT'} *replaces* failsafe's {@code *IT} includes and makes it re-run
 * the entire unit suite.
 */
@Testcontainers
@EnabledIfSystemProperty(named = "integration.tests.enabled", matches = "true")
@EnabledIfDockerAvailable
@Tag("ollama")
class OllamaProviderIT {

    @Container
    static GenericContainer<?> ollama = new GenericContainer<>("ollama/ollama:latest")
            .withExposedPorts(11434)
            .withStartupTimeout(Duration.ofMinutes(5));

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Test
    void shouldCommunicateWithRealOllamaInstance() throws Exception {
        // Wait for Ollama to be ready
        String ollamaUrl = "http://localhost:" + ollama.getMappedPort(11434);

        // Pull a very small model for testing
        pullModel(ollamaUrl, "qwen2.5:0.5b");

        OllamaProvider provider = OllamaProvider.builder()
                .baseUrl(ollamaUrl)
                .modelName("qwen2.5:0.5b")
                .timeout(Duration.ofMinutes(3))
                .build();

        LLMRequest request = LLMRequest.builder()
                .addMessage(LLMMessage.user("Say hello in exactly 2 words"))
                .temperature(0.0)
                .maxTokens(10)
                .build();

        // Test regular chat
        CompletableFuture<LLMResponse> chatFuture = provider.chat(request);
        LLMResponse response = chatFuture.get(120, TimeUnit.SECONDS);

        assertNotNull(response);
        assertNotNull(response.content());
        assertTrue(response.content().length() > 0);
        assertNotNull(response.model());

        System.out.println("Chat Response: " + response.content());
    }

    @Test
    void shouldHandleStreamingWithRealOllama() throws Exception {
        String ollamaUrl = "http://localhost:" + ollama.getMappedPort(11434);

        // Pull a small model for testing
        pullModel(ollamaUrl, "qwen2.5:0.5b");

        OllamaProvider provider = OllamaProvider.builder()
                .baseUrl(ollamaUrl)
                .modelName("qwen2.5:0.5b")
                .timeout(Duration.ofMinutes(3))
                .build();

        LLMRequest request = LLMRequest.builder()
                .addMessage(LLMMessage.user("Count from 1 to 20, separated by commas."))
                .temperature(0.0)
                .maxTokens(80)
                .build();

        List<StreamingChunk> chunks = new ArrayList<>();

        CompletableFuture<Void> streamFuture = provider.chatStream(request, chunk -> {
            chunks.add(chunk);
            if (chunk.hasContent()) {
                System.out.print(chunk.content());
            }
            if (chunk.isLast()) {
                System.out.println("\n[Stream completed: " + chunk.finishReason() + "]");
            }
        });

        streamFuture.get(120, TimeUnit.SECONDS);

        assertFalse(chunks.isEmpty());

        // The assertion that was missing, and the reason a non-streaming provider passed for
        // months: a handler called once with the whole text, then once to close, produces exactly
        // two chunks and satisfies "not empty". Incremental delivery means more than that.
        long contentChunks = chunks.stream().filter(StreamingChunk::hasContent).count();
        assertTrue(contentChunks > 1,
                "expected the response to arrive in several chunks, got " + contentChunks);

        // Verify stream structure
        String streamId = chunks.get(0).id();
        for (StreamingChunk chunk : chunks) {
            assertEquals(streamId, chunk.id());
            assertEquals("qwen2.5:0.5b", chunk.model());
            assertTrue(chunk.index() >= 0);
        }

        // Check that we have a final chunk
        StreamingChunk lastChunk = chunks.get(chunks.size() - 1);
        assertTrue(lastChunk.isLast());
        assertNotNull(lastChunk.finishReason());
    }

    /**
     * A function round trip against a real model: the model asks for the function, gets its
     * result back paired to the call, and answers from it. Until 0.39.0 the provider never passed
     * the functions on, so no local model could use a tool (found by agenor-research, D2).
     */
    @Test
    void shouldCallAFunctionWithRealOllama() throws Exception {
        String ollamaUrl = "http://localhost:" + ollama.getMappedPort(11434);
        pullModel(ollamaUrl, "qwen2.5:0.5b");

        OllamaProvider provider = OllamaProvider.builder()
                .baseUrl(ollamaUrl)
                .modelName("qwen2.5:0.5b")
                .timeout(Duration.ofMinutes(3))
                .build();
        FunctionDefinition weather = FunctionDefinition.builder("get_weather")
                .description("Current weather for a city")
                .stringParameter("city", "The city name", true)
                .build();
        LLMMessage question = LLMMessage.user("What is the weather in Paris? Use the tool.");

        LLMResponse asked = provider.chat(LLMRequest.builder()
                .addMessage(question).addFunction(weather).temperature(0.0).build())
                .get(120, TimeUnit.SECONDS);

        assertEquals(1, asked.functionCalls().size(), "expected one call, got " + asked);
        FunctionCall call = asked.functionCalls().get(0);
        assertEquals("get_weather", call.name());
        assertTrue(call.arguments().contains("Paris"), call.arguments());

        LLMResponse answered = provider.chat(LLMRequest.builder()
                .addMessage(question)
                .addMessage(LLMMessage.assistant(asked.content(), asked.functionCalls()))
                .addMessage(LLMMessage.function(call, "{\"temperature_c\": 17}"))
                .addFunction(weather)
                .temperature(0.0)
                .build())
                .get(120, TimeUnit.SECONDS);

        assertTrue(answered.content().contains("17"), answered.content());
    }

    @Test
    void shouldGetAvailableModelsFromRealOllama() throws Exception {
        String ollamaUrl = "http://localhost:" + ollama.getMappedPort(11434);

        // Pull a model to ensure at least one is available
        pullModel(ollamaUrl, "qwen2.5:0.5b");

        OllamaProvider provider = OllamaProvider.builder()
                .modelName("qwen2.5:0.5b")
                .baseUrl(ollamaUrl)
                .timeout(Duration.ofMinutes(2))
                .build();

        CompletableFuture<List<String>> modelsFuture = provider.getAvailableModels();
        List<String> models = modelsFuture.get(30, TimeUnit.SECONDS);

        assertNotNull(models);
        // Note: getAvailableModels() returns the configured model, not the actual Ollama models
        // This is by design in the current implementation
        assertFalse(models.isEmpty());

        System.out.println("Provider reported models: " + models);
    }

    @Test
    void shouldHandleMultipleSequentialRequests() throws Exception {
        String ollamaUrl = "http://localhost:" + ollama.getMappedPort(11434);

        pullModel(ollamaUrl, "qwen2.5:0.5b");

        OllamaProvider provider = OllamaProvider.builder()
                .baseUrl(ollamaUrl)
                .modelName("qwen2.5:0.5b")
                .timeout(Duration.ofMinutes(2))
                .build();

        // Send multiple requests
        for (int i = 1; i <= 3; i++) {
            LLMRequest request = LLMRequest.builder()
                    .addMessage(LLMMessage.user("Reply with number: " + i))
                    .temperature(0.0)
                    .maxTokens(10)
                    .build();

            CompletableFuture<LLMResponse> future = provider.chat(request);
            LLMResponse response = future.get(60, TimeUnit.SECONDS);

            assertNotNull(response);
            assertNotNull(response.content());

            System.out.println("Request " + i + " response: " + response.content());
        }
    }

    @Test
    void shouldHandleMultiTurnConversationRequest() throws Exception {
        String ollamaUrl = "http://localhost:" + ollama.getMappedPort(11434);

        pullModel(ollamaUrl, "qwen2.5:0.5b");

        OllamaProvider provider = OllamaProvider.builder()
                .baseUrl(ollamaUrl)
                .modelName("qwen2.5:0.5b")
                .timeout(Duration.ofMinutes(2))
                .build();

        // Build a multi-turn conversation
        LLMRequest conversationRequest = LLMRequest.builder()
                .addMessage(LLMMessage.system("You are a helpful assistant. Be concise."))
                .addMessage(LLMMessage.user("My favorite color is blue"))
                .addMessage(LLMMessage.assistant("I understand your favorite color is blue."))
                .addMessage(LLMMessage.user("What color do I like?"))
                .temperature(0.0)
                .maxTokens(15)
                .build();

        CompletableFuture<LLMResponse> future = provider.chat(conversationRequest);
        LLMResponse response = future.get(90, TimeUnit.SECONDS);

        // Verifica solo che il flusso multi-turn funzioni e produca una risposta non banale
        assertNotNull(response);
        assertNotNull(response.content());

        System.out.println("Conversation response: " + response.content());

        String responseText = response.content().trim();
        assertFalse(responseText.isEmpty());
        // risposta minimamente significativa (più di poche lettere)
        assertTrue(responseText.length() > 10);
    }

    @Test
    void shouldHandleErrorScenarios() throws Exception {
        String ollamaUrl = "http://localhost:" + ollama.getMappedPort(11434);

        // Test with non-existent model
        OllamaProvider provider = OllamaProvider.builder()
                .baseUrl(ollamaUrl)
                .modelName("nonexistent-model")
                .timeout(Duration.ofSeconds(30))
                .build();

        LLMRequest request = LLMRequest.builder()
                .addMessage(LLMMessage.user("Test"))
                .build();

        CompletableFuture<LLMResponse> future = provider.chat(request);

        // Should throw an exception for non-existent model
        assertThrows(Exception.class, () -> {
            future.get(45, TimeUnit.SECONDS);
        });
    }

    /**
     * Ensures {@code modelName} is present on the Ollama instance, pulling it if it is not.
     *
     * <p>Ollama answers {@code POST /api/pull} with HTTP 200 even when the pull fails — the
     * failure arrives in the body — so the status code on its own proves nothing. Asking for
     * {@code stream=false} makes the response arrive when the pull has <em>finished</em>
     * rather than when it has started, which is what removes the need to sleep and hope. The
     * model is confirmed present before returning, so a test that gets past this point cannot
     * fail with "model not found".
     */
    @Test
    void chat_withPerRequestModel_shouldReachTheServer() throws Exception {
        String ollamaUrl = "http://localhost:" + ollama.getMappedPort(11434);
        pullModel(ollamaUrl, "qwen2.5:0.5b");

        // Built with a model that was never pulled. If request.model() only labelled the response
        // - which is all it did before 0.35.0 - the call goes out asking for "not-a-real-model"
        // and Ollama refuses it. Reaching a reply at all is the proof, on a real server rather
        // than against a mock that cannot tell the two apart.
        OllamaProvider provider = OllamaProvider.builder()
                .baseUrl(ollamaUrl)
                .modelName("not-a-real-model")
                .timeout(Duration.ofMinutes(3))
                .build();

        LLMRequest request = LLMRequest.builder()
                .addMessage(LLMMessage.user("Reply with the single word: ok"))
                .model("qwen2.5:0.5b")
                .temperature(0.0)
                .maxTokens(10)
                .build();

        LLMResponse response = provider.chat(request).get(120, TimeUnit.SECONDS);

        assertNotNull(response.content());
        assertEquals("qwen2.5:0.5b", response.model());
    }

    private void pullModel(String ollamaUrl, String modelName) {
        if (modelIsPresent(ollamaUrl, modelName)) {
            return;
        }

        System.out.println("Pulling model: " + modelName + " from " + ollamaUrl);

        HttpResponse<String> response = send(HttpRequest.newBuilder()
                .uri(URI.create(ollamaUrl + "/api/pull"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        String.format("{\"model\":\"%s\",\"stream\":false}", modelName)))
                .timeout(Duration.ofMinutes(10))
                .build());

        if (response.statusCode() != 200 || response.body().contains("\"error\"")) {
            throw new IllegalStateException("Failed to pull " + modelName + ": HTTP "
                    + response.statusCode() + " " + response.body());
        }
        if (!modelIsPresent(ollamaUrl, modelName)) {
            throw new IllegalStateException(
                    "Ollama reported a successful pull but does not list " + modelName);
        }

        System.out.println("Model pulled: " + modelName);
    }

    /** Answers whether {@code /api/tags} lists the model, which is what "pulled" means here. */
    private boolean modelIsPresent(String ollamaUrl, String modelName) {
        HttpResponse<String> response = send(HttpRequest.newBuilder()
                .uri(URI.create(ollamaUrl + "/api/tags"))
                .GET()
                .timeout(Duration.ofSeconds(30))
                .build());

        return response.statusCode() == 200 && response.body().contains("\"" + modelName + "\"");
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted calling " + request.uri(), e);
        } catch (Exception e) {
            throw new IllegalStateException("Failed calling " + request.uri(), e);
        }
    }
}
