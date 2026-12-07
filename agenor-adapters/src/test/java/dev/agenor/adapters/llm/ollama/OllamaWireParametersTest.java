package dev.agenor.adapters.llm.ollama;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.agenor.core.llm.LLMException;
import dev.agenor.core.llm.LLMMessage;
import dev.agenor.core.llm.LLMRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What {@link OllamaProvider} puts on the wire, read from the body Ollama would receive.
 *
 * <p>The other Ollama tests mock the LangChain4j client and assert on the {@code ChatRequest}
 * handed to it, which cannot show whether a parameter survives the client's own translation into
 * Ollama's JSON. Here a real client talks to a local HTTP server that records each body: until
 * 0.43.0 {@code additionalParameters} never reached it, so {@code num_ctx} stayed at the server's
 * default and a prompt longer than that was truncated by Ollama without the caller knowing.
 */
@DisplayName("OllamaProvider: parameters on the wire")
class OllamaWireParametersTest {

    private static final String CHAT_REPLY = """
            {"model":"m","created_at":"2026-01-01T00:00:00Z",
             "message":{"role":"assistant","content":"ok"},
             "done":true,"done_reason":"stop","prompt_eval_count":3,"eval_count":1}
            """;

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/chat", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = CHAT_REPLY.replace("\n", "").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, reply.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(reply);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private OllamaProvider provider() {
        return OllamaProvider.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .modelName("m")
                .temperature(0.2)
                .build();
    }

    private static LLMRequest.Builder request() {
        return LLMRequest.builder().addMessage(LLMMessage.user("hello"));
    }

    private JsonNode lastBody() throws IOException {
        assertThat(bodies).isNotEmpty();
        return JSON.readTree(bodies.get(bodies.size() - 1));
    }

    @Test
    @DisplayName("num_ctx, seed, think and keep_alive reach Ollama, next to the common fields")
    void additionalParametersReachTheWire() throws Exception {
        provider().chat(request()
                .topP(0.9)
                .additionalParameters(Map.of(
                        "num_ctx", 16_384,
                        "seed", 42,
                        "think", false,
                        "keep_alive", 600))
                .build()).get(5, TimeUnit.SECONDS);

        JsonNode body = lastBody();
        assertThat(body.path("options").path("num_ctx").asInt()).isEqualTo(16_384);
        assertThat(body.path("options").path("seed").asInt()).isEqualTo(42);
        assertThat(body.path("think").isBoolean()).isTrue();
        assertThat(body.path("think").asBoolean()).isFalse();
        assertThat(body.path("keep_alive").asInt()).isEqualTo(600);
        // The common path and the provider-specific one must not clobber each other.
        assertThat(body.path("options").path("top_p").asDouble()).isEqualTo(0.9);
        assertThat(body.path("options").path("temperature").asDouble()).isEqualTo(0.2);
    }

    @Test
    @DisplayName("top_k, repeat_penalty, repeat_last_n and min_p reach Ollama's options")
    void samplingOptionsReachTheWire() throws Exception {
        provider().chat(request()
                .additionalParameters(Map.of(
                        "top_k", 20,
                        "repeat_penalty", 1.1,
                        "repeat_last_n", 64,
                        "min_p", 0.05))
                .build()).get(5, TimeUnit.SECONDS);

        JsonNode options = lastBody().path("options");
        assertThat(options.path("top_k").asInt()).isEqualTo(20);
        assertThat(options.path("repeat_penalty").asDouble()).isEqualTo(1.1);
        assertThat(options.path("repeat_last_n").asInt()).isEqualTo(64);
        assertThat(options.path("min_p").asDouble()).isEqualTo(0.05);
    }

    @Test
    @DisplayName("the streaming path sends the same parameters")
    void streamingSendsTheSameParameters() throws Exception {
        try {
            provider().chatStream(request()
                    .additionalParameters(Map.of("num_ctx", 8_192, "seed", 7))
                    .build(), chunk -> { }).get(5, TimeUnit.SECONDS);
        } catch (ExecutionException ignored) {
            // The stub answers with one non-streamed object; only the request body matters here.
        }

        JsonNode options = lastBody().path("options");
        assertThat(options.path("num_ctx").asInt()).isEqualTo(8_192);
        assertThat(options.path("seed").asInt()).isEqualTo(7);
    }

    @Test
    @DisplayName("without additionalParameters the body carries no num_ctx or seed")
    void nothingExtraWhenUnset() throws Exception {
        provider().chat(request().build()).get(5, TimeUnit.SECONDS);

        JsonNode body = lastBody();
        assertThat(body.path("options").has("num_ctx")).isFalse();
        assertThat(body.path("options").has("seed")).isFalse();
        assertThat(body.has("think")).isFalse();
    }

    @Test
    @DisplayName("a value of the wrong type fails the call instead of being dropped")
    void wrongTypeFailsTheCall() {
        var call = provider().chat(request()
                .additionalParameters(Map.of("num_ctx", "16384"))
                .build());

        assertThatThrownBy(() -> call.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(LLMException.class)
                .hasMessageContaining("num_ctx");
        assertThat(bodies).isEmpty();
    }

    @Test
    @DisplayName("an unknown key is left out, and the call still goes through")
    void unknownKeyIsLeftOut() throws Exception {
        provider().chat(request()
                .additionalParameters(Map.of("numctx", 16_384, "seed", 3))
                .build()).get(5, TimeUnit.SECONDS);

        JsonNode body = lastBody();
        assertThat(body.path("options").has("numctx")).isFalse();
        assertThat(body.path("options").path("seed").asInt()).isEqualTo(3);
    }
}
