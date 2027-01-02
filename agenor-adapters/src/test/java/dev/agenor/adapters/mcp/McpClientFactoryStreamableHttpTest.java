package dev.agenor.adapters.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agenor.core.mcp.McpTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link McpClientFactory#fromStreamableHttp} against a server in this JVM that answers just enough
 * of the protocol. {@link McpStreamableHttpIT} runs it against the reference server.
 */
@DisplayName("McpClientFactory.fromStreamableHttp")
@Timeout(60)
class McpClientFactoryStreamableHttpTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Set<String> sessions = ConcurrentHashMap.newKeySet();
    private final Set<String> requestedUris = ConcurrentHashMap.newKeySet();
    private final AtomicInteger sessionCount = new AtomicInteger();
    private final Semaphore silentCalls = new Semaphore(0);
    private final CountDownLatch answerSilentCalls = new CountDownLatch(1);
    private ExecutorService threads;
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        threads = Executors.newVirtualThreadPerTaskExecutor();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/", this::answer);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        threads.shutdownNow();
    }

    /** The SDK's own default path is /mcp, and would replace the caller's. */
    @Test
    void theWholePathAndTheQueryAreUsed() throws Exception {
        try (var client = McpClientFactory.fromStreamableHttp(url("/tools/v1/mcp?team=a%20b"))) {
            assertThat(client.listTools().get(10, TimeUnit.SECONDS)).extracting(McpTool::name).containsExactly("echo");
        }

        assertThat(requestedUris).containsExactly("/tools/v1/mcp?team=a%20b");
    }

    /** A call blocks its thread until the server answers, and the common pool belongs to everyone. */
    @Test
    void callsWaitingForASilentServerLeaveTheCommonPoolFree() throws Exception {
        int calls = ForkJoinPool.getCommonPoolParallelism();
        try (var client = McpClientFactory.fromStreamableHttp(url("/mcp"))) {
            for (int i = 0; i < calls; i++) {
                client.callTool("silent", Map.of());
            }
            assertThat(silentCalls.tryAcquire(calls, 10, TimeUnit.SECONDS)).as("every call is waiting").isTrue();

            var other = new CountDownLatch(1);
            ForkJoinPool.commonPool().execute(other::countDown);
            assertThat(other.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            answerSilentCalls.countDown();
        }
    }

    /** A server that restarts forgets its sessions: one call fails, the next opens a new session. */
    @Test
    void afterTheServerLosesTheSessionOneCallFailsAndTheNextSucceeds() throws Exception {
        try (var client = McpClientFactory.fromStreamableHttp(url("/mcp"))) {
            client.listTools().get(10, TimeUnit.SECONDS);
            sessions.clear();

            assertThatThrownBy(() -> client.listTools().get(10, TimeUnit.SECONDS))
                    .hasMessageContaining("session");
            assertThat(client.listTools().get(10, TimeUnit.SECONDS)).hasSize(1);
        }

        assertThat(sessionCount).hasValue(2);
    }

    /** The result as a server sends it, not one built with the SDK's own types. */
    @Test
    void aResultWithOnlyStructuredContentReachesTheCaller() throws Exception {
        try (var client = McpClientFactory.fromStreamableHttp(url("/mcp"))) {
            var result = client.callTool("echo", Map.of()).get(10, TimeUnit.SECONDS);

            assertThat(result.content()).isEqualTo("{\"temperature\":21,\"unit\":\"C\"}");
            assertThat(result.isError()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost:3001/mcp", "/mcp", "ftp://localhost/mcp", "http:/mcp"})
    void aUrlThatIsNotAbsoluteHttpIsRefused(String url) {
        assertThatThrownBy(() -> McpClientFactory.fromStreamableHttp(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(url);
    }

    private void awaitTheEndOfTheTest() {
        try {
            answerSilentCalls.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String url(String pathAndQuery) {
        return "http://localhost:" + server.getAddress().getPort() + pathAndQuery;
    }

    private void answer(HttpExchange exchange) throws IOException {
        try (exchange) {
            requestedUris.add(exchange.getRequestURI().toString());
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            String method = request.path("method").asText();
            if ("initialize".equals(method)) {
                String session = "session-" + sessionCount.incrementAndGet();
                sessions.add(session);
                exchange.getResponseHeaders().add("Mcp-Session-Id", session);
                reply(exchange, request, """
                        {"protocolVersion": "2025-11-25", "capabilities": {"tools": {}},
                         "serverInfo": {"name": "test", "version": "1"}}""");
            } else if (!sessions.contains(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"))) {
                exchange.sendResponseHeaders(404, -1);
            } else if ("tools/list".equals(method)) {
                reply(exchange, request, """
                        {"tools": [{"name": "echo", "inputSchema": {"type": "object"}}]}""");
            } else if ("tools/call".equals(method)) {
                if ("silent".equals(request.path("params").path("name").asText())) {
                    silentCalls.release();
                    awaitTheEndOfTheTest();
                }
                reply(exchange, request, """
                        {"content": [], "structuredContent": {"temperature": 21, "unit": "C"}}""");
            } else {
                exchange.sendResponseHeaders(202, -1);
            }
        }
    }

    private static void reply(HttpExchange exchange, JsonNode request, String result) throws IOException {
        byte[] body = "{\"jsonrpc\": \"2.0\", \"id\": %s, \"result\": %s}"
                .formatted(request.get("id"), result).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().put("Content-Type", List.of("application/json"));
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }
}
