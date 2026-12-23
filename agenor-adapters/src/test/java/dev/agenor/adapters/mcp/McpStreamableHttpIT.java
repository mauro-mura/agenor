package dev.agenor.adapters.mcp;

import dev.agenor.core.llm.FunctionCall;
import dev.agenor.core.llm.FunctionDefinition;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link McpClientFactory#fromStreamableHttp} against the reference MCP server,
 * {@code @modelcontextprotocol/server-everything} 2.0.0 on Streamable HTTP, in a container.
 *
 * <p>Needs Docker and the npm registry reachable from a container. Enable via:
 * {@code mvn verify -Dintegration.tests.enabled=true -pl agenor-adapters}
 */
@EnabledIfSystemProperty(named = "integration.tests.enabled", matches = "true")
@Testcontainers
@DisplayName("McpClientFactory.fromStreamableHttp — against server-everything 2.0.0")
class McpStreamableHttpIT {

    private static final int PORT = 3001;

    @Container
    private static final GenericContainer<?> SERVER = new GenericContainer<>("node:24.22.1-alpine")
            .withCommand("npx", "-y", "@modelcontextprotocol/server-everything@2.0.0", "streamableHttp")
            .withEnv("PORT", String.valueOf(PORT))
            .withExposedPorts(PORT)
            .waitingFor(Wait.forLogMessage(".*listening on port.*", 1).withStartupTimeout(Duration.ofMinutes(2)));

    private static AgenorMcpClientAdapter client;
    private static McpFunctionAdapter adapter;

    @BeforeAll
    static void connect() {
        client = McpClientFactory.fromStreamableHttp(url("/mcp"));
        adapter = new McpFunctionAdapter(new McpToolRegistry(client));
    }

    @AfterAll
    static void close() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    void theToolsAreListed() throws Exception {
        assertThat(adapter.buildFunctionDefinitions().get(30, TimeUnit.SECONDS))
                .extracting(FunctionDefinition::name).contains("echo", "get-sum");
    }

    @Test
    void aToolCanBeCalled() throws Exception {
        assertThat(adapter.execute(FunctionCall.of("get-sum", "{\"a\": 2, \"b\": 3}"))
                .get(30, TimeUnit.SECONDS).content()).isEqualTo("The sum of 2 and 3 is 5.");
    }

    /** With fromSse a wrong URL cost 20 seconds and a message that did not name the cause. */
    @Test
    void aWrongPathFailsWithTheStatusOfTheServer() {
        assertThatThrownBy(() -> McpClientFactory.fromStreamableHttp(url("/nope")))
                .rootCause().hasMessageContaining("404");
    }

    private static String url(String path) {
        return "http://" + SERVER.getHost() + ":" + SERVER.getMappedPort(PORT) + path;
    }
}
