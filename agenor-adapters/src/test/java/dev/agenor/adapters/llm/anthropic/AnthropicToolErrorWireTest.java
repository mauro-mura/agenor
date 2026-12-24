package dev.agenor.adapters.llm.anthropic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.agenor.core.llm.FunctionCall;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link LLMMessage#isError()} in the body Anthropic would receive, as {@code is_error} on the
 * {@code tool_result}. A real client talks to a local HTTP server that records the body: a mocked
 * client would show the flag handed to LangChain4j, not whether LangChain4j sends it.
 */
@DisplayName("AnthropicProvider: a tool error on the wire")
class AnthropicToolErrorWireTest {

    private static final String REPLY = """
            {"id":"msg_1","type":"message","role":"assistant","model":"m",
             "content":[{"type":"text","text":"ok"}],
             "stop_reason":"end_turn","usage":{"input_tokens":3,"output_tokens":1}}
            """;

    private final AtomicReference<String> body = new AtomicReference<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = REPLY.getBytes(StandardCharsets.UTF_8);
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

    @Test
    void onlyTheResultMarkedAsAnErrorCarriesIsError() throws Exception {
        FunctionCall refused = new FunctionCall("call_1", "read_file", "{\"path\":\"gone.md\"}");
        FunctionCall read = new FunctionCall("call_2", "read_file", "{\"path\":\"here.md\"}");

        provider().chat(LLMRequest.builder()
                .addMessage(LLMMessage.user("Read both files"))
                .addMessage(LLMMessage.assistant(null, List.of(refused, read)))
                .addMessage(LLMMessage.functionError(refused, "ENOENT: no such file"))
                .addMessage(LLMMessage.function(read, "the content"))
                .build()).get(10, TimeUnit.SECONDS);

        JsonNode error = toolResult("call_1");
        assertThat(error.path("is_error").asBoolean()).isTrue();
        assertThat(error.path("content").toString()).contains("ENOENT: no such file");
        assertThat(toolResult("call_2").path("is_error").asBoolean()).isFalse();
    }

    private AnthropicProvider provider() {
        return AnthropicProvider.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/")
                .apiKey("test-key")
                .modelName("m")
                .build();
    }

    private JsonNode toolResult(String callId) throws IOException {
        for (JsonNode message : new ObjectMapper().readTree(body.get()).path("messages")) {
            for (JsonNode block : message.path("content")) {
                if (callId.equals(block.path("tool_use_id").asText())) {
                    return block;
                }
            }
        }
        throw new AssertionError("no tool_result for " + callId + " in " + body.get());
    }
}
