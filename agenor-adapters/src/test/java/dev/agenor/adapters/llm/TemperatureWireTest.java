package dev.agenor.adapters.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.agenor.adapters.llm.anthropic.AnthropicProvider;
import dev.agenor.adapters.llm.openai.OpenAIProvider;
import dev.agenor.core.llm.LLMProvider;
import dev.agenor.core.llm.LLMRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code temperature} in the body a hosted provider would receive. A real client talks to a
 * local HTTP server that records the body: what the builder holds does not say what is sent, and a
 * model that refuses the parameter answers 400 to what is sent.
 */
@DisplayName("Hosted providers: temperature on the wire")
class TemperatureWireTest {

    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // Refusing is enough: the body is what is under test, and a refusal is not retried
        server.createContext("/", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"no\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, reply.length);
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
    void anthropicSendsNoTemperatureUnlessOneIsSet() throws Exception {
        assertNoneSent(url -> anthropic(url).build());
    }

    @Test
    void openAiSendsNoTemperatureUnlessOneIsSet() throws Exception {
        assertNoneSent(url -> openAi(url).build());
    }

    @Test
    void anthropicSendsTheTemperatureItWasBuiltWith() throws Exception {
        send(anthropic(url()).temperature(0.2).build(), LLMRequest.builder().userMessage("hi").build());

        assertThat(temperatures()).containsExactly(0.2, 0.2);
    }

    @Test
    void openAiSendsTheTemperatureItWasBuiltWith() throws Exception {
        send(openAi(url()).temperature(0.2).build(), LLMRequest.builder().userMessage("hi").build());

        assertThat(temperatures()).containsExactly(0.2, 0.2);
    }

    private void assertNoneSent(Function<String, LLMProvider> provider) throws Exception {
        send(provider.apply(url()), LLMRequest.builder().userMessage("hi").build());

        assertThat(bodies).hasSize(2).noneMatch(body -> body.contains("temperature"));
    }

    /** One plain request and one streamed: each has its own client. */
    private void send(LLMProvider provider, LLMRequest request) throws Exception {
        try {
            provider.chat(request).get(10, TimeUnit.SECONDS);
        } catch (ExecutionException refused) {
            // the server refuses everything
        }
        try {
            provider.chatStream(request, chunk -> { }).get(10, TimeUnit.SECONDS);
        } catch (ExecutionException refused) {
            // the server refuses everything
        }
    }

    private List<Double> temperatures() throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        List<Double> sent = new ArrayList<>();
        for (String body : bodies) {
            JsonNode temperature = mapper.readTree(body).path("temperature");
            sent.add(temperature.isMissingNode() ? null : temperature.asDouble());
        }
        return sent;
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/";
    }

    private static AnthropicProvider.Builder anthropic(String url) {
        return LLMProviderFactory.anthropic().baseUrl(url).apiKey("test-key").modelName("m");
    }

    private static OpenAIProvider.Builder openAi(String url) {
        return LLMProviderFactory.openai().baseUrl(url).apiKey("test-key").modelName("m");
    }
}
