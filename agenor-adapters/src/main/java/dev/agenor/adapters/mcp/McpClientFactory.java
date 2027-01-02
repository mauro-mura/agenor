package dev.agenor.adapters.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agenor.core.telemetry.AgenorTelemetry;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpClientTransport;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Factory for {@link AgenorMcpClientAdapter}.
 *
 * <p>Supported transports:
 * <ul>
 *   <li><b>Streamable HTTP</b>, for a remote server: {@link #fromStreamableHttp(String)}</li>
 *   <li><b>STDIO</b>, for a local subprocess: {@link #fromStdio(String, String...)}</li>
 *   <li><b>HTTP+SSE</b>, the legacy remote transport, deprecated: {@link #fromSse(String)}</li>
 * </ul>
 *
 * <p>Every factory method performs the MCP {@code initialize()} handshake synchronously
 * before returning. Callers should invoke these methods outside of hot paths.
 *
 * <p>Note: {@code io.modelcontextprotocol.client.McpClient} is the SDK builder entry point,
 * distinct from {@code dev.agenor.core.mcp.McpClient} (Agenor interface).
 */
public final class McpClientFactory {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    /**
     * For the factory methods that take no executor. A call blocks its thread until the server
     * answers: on the common pool, a few calls to a silent one held every thread of it.
     *
     * <p>Over HTTP a call still passes through the common pool for an instant when the answer
     * arrives, because the JDK's {@code HttpClient} completes {@code sendAsync} there.
     */
    private static final Executor VIRTUAL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private static final JacksonMcpJsonMapper DEFAULT_JSON_MAPPER =
            new JacksonMcpJsonMapper(new ObjectMapper());

    private McpClientFactory() {
        throw new UnsupportedOperationException("utility class");
    }

    // -------------------------------------------------------------------------
    // Streamable HTTP transport
    // -------------------------------------------------------------------------

    /**
     * Connects to a remote MCP server via Streamable HTTP, running its calls on virtual threads.
     *
     * @param endpointUrl full URL of the MCP endpoint, path included
     *                    (e.g. {@code http://localhost:3001/mcp})
     * @throws IllegalArgumentException if {@code endpointUrl} is not an absolute http or https URL
     * @since 0.44.0
     */
    public static AgenorMcpClientAdapter fromStreamableHttp(String endpointUrl) {
        return fromStreamableHttp(endpointUrl, VIRTUAL_EXECUTOR, AgenorTelemetry.noop());
    }

    /**
     * Connects to a remote MCP server via Streamable HTTP using a custom executor and telemetry.
     *
     * @param endpointUrl full URL of the MCP endpoint, path included
     * @param executor    executor used for {@code supplyAsync()} calls
     * @param telemetry   telemetry instance for emitting {@code mcp.tool.call} spans
     * @throws IllegalArgumentException if {@code endpointUrl} is not an absolute http or https URL
     * @since 0.44.0
     */
    public static AgenorMcpClientAdapter fromStreamableHttp(String endpointUrl, Executor executor,
                                                            AgenorTelemetry telemetry) {
        URI url = URI.create(endpointUrl);
        boolean http = "http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme());
        if (!http || url.getRawAuthority() == null) {
            throw new IllegalArgumentException("Not an absolute http or https URL: " + endpointUrl);
        }
        // The SDK resolves its own default path, /mcp, against the base URL and would discard the
        // caller's: the two parts are passed separately.
        String path = url.getRawPath().isEmpty() ? "/" : url.getRawPath();
        String endpoint = url.getRawQuery() == null ? path : path + "?" + url.getRawQuery();
        var transport = HttpClientStreamableHttpTransport.builder(url.getScheme() + "://" + url.getRawAuthority())
                .endpoint(endpoint)
                .jsonMapper(DEFAULT_JSON_MAPPER)
                .build();
        return connect(transport, executor, telemetry, "streamable-http");
    }

    // -------------------------------------------------------------------------
    // SSE transport (legacy)
    // -------------------------------------------------------------------------

    /**
     * Connects to an MCP server via SSE, running its calls on virtual threads.
     *
     * @param serverUrl base URL of the MCP server (e.g. {@code http://localhost:3000})
     * @deprecated since 0.44.0, for removal in 0.46.0. HTTP+SSE was deprecated by the MCP protocol
     *             revision 2025-03-26, and by the MCP Java SDK in 2.0. Use {@link #fromStreamableHttp(String)}
     *             with the server's Streamable HTTP endpoint. This method also ignores the path of
     *             {@code serverUrl}: it always connects to {@code /sse}.
     */
    @Deprecated(since = "0.44.0", forRemoval = true)
    public static AgenorMcpClientAdapter fromSse(String serverUrl) {
        return fromSse(serverUrl, VIRTUAL_EXECUTOR);
    }

    /**
     * Connects to an MCP server via SSE using a custom executor.
     *
     * @param serverUrl base URL of the MCP server
     * @param executor  executor used for {@code supplyAsync()} calls
     * @deprecated since 0.44.0, for removal in 0.46.0. HTTP+SSE was deprecated by the MCP protocol
     *             revision 2025-03-26, and by the MCP Java SDK in 2.0. Use {@link #fromStreamableHttp(String, Executor, AgenorTelemetry)}
     *             with the server's Streamable HTTP endpoint. This method also ignores the path of
     *             {@code serverUrl}: it always connects to {@code /sse}.
     */
    @Deprecated(since = "0.44.0", forRemoval = true)
    public static AgenorMcpClientAdapter fromSse(String serverUrl, Executor executor) {
        return fromSse(serverUrl, executor, AgenorTelemetry.noop());
    }

    /**
     * Connects to an MCP server via SSE with telemetry support.
     *
     * @param serverUrl base URL of the MCP server
     * @param telemetry telemetry instance for emitting {@code mcp.tool.call} spans
     * @since 0.19.0
     * @deprecated since 0.44.0, for removal in 0.46.0. HTTP+SSE was deprecated by the MCP protocol
     *             revision 2025-03-26, and by the MCP Java SDK in 2.0. Use {@link #fromStreamableHttp(String, Executor, AgenorTelemetry)}
     *             with the server's Streamable HTTP endpoint. This method also ignores the path of
     *             {@code serverUrl}: it always connects to {@code /sse}.
     */
    @Deprecated(since = "0.44.0", forRemoval = true)
    public static AgenorMcpClientAdapter fromSse(String serverUrl, AgenorTelemetry telemetry) {
        return fromSse(serverUrl, VIRTUAL_EXECUTOR, telemetry);
    }

    /**
     * Connects to an MCP server via SSE using a custom executor and telemetry.
     *
     * @param serverUrl base URL of the MCP server
     * @param executor  executor used for {@code supplyAsync()} calls
     * @param telemetry telemetry instance for emitting {@code mcp.tool.call} spans
     * @since 0.19.0
     * @deprecated since 0.44.0, for removal in 0.46.0. HTTP+SSE was deprecated by the MCP protocol
     *             revision 2025-03-26, and by the MCP Java SDK in 2.0. Use {@link #fromStreamableHttp(String, Executor, AgenorTelemetry)}
     *             with the server's Streamable HTTP endpoint. This method also ignores the path of
     *             {@code serverUrl}: it always connects to {@code /sse}.
     */
    @Deprecated(since = "0.44.0", forRemoval = true)
    public static AgenorMcpClientAdapter fromSse(String serverUrl, Executor executor, AgenorTelemetry telemetry) {
        var transport = HttpClientSseClientTransport.builder(serverUrl)
                .jsonMapper(DEFAULT_JSON_MAPPER)
                .build();
        return connect(transport, executor, telemetry, "sse");
    }

    // -------------------------------------------------------------------------
    // STDIO transport (external subprocess)
    // -------------------------------------------------------------------------

    /**
     * Launches a local MCP server subprocess and connects via STDIO.
     *
     * <pre>
     *   McpClientFactory.fromStdio("npx", "-y", "@modelcontextprotocol/server-filesystem", "/tmp")
     * </pre>
     *
     * @param command first element of the command line (e.g. {@code "npx"})
     * @param args    remaining arguments
     */
    public static AgenorMcpClientAdapter fromStdio(String command, String... args) {
        return fromStdio(VIRTUAL_EXECUTOR, command, args);
    }

    /**
     * Launches a local MCP server subprocess and connects via STDIO using a custom executor.
     *
     * @param executor executor used for {@code supplyAsync()} calls
     * @param command  first element of the command line
     * @param args     remaining arguments
     */
    public static AgenorMcpClientAdapter fromStdio(Executor executor, String command, String... args) {
        return fromStdio(executor, AgenorTelemetry.noop(), command, args);
    }

    /**
     * Launches a local MCP server subprocess with telemetry support.
     *
     * @param telemetry telemetry instance for emitting {@code mcp.tool.call} spans
     * @param command   first element of the command line
     * @param args      remaining arguments
     * @since 0.19.0
     */
    public static AgenorMcpClientAdapter fromStdio(AgenorTelemetry telemetry, String command, String... args) {
        return fromStdio(VIRTUAL_EXECUTOR, telemetry, command, args);
    }

    /**
     * Launches a local MCP server subprocess using a custom executor and telemetry.
     *
     * @param executor  executor used for {@code supplyAsync()} calls
     * @param telemetry telemetry instance for emitting {@code mcp.tool.call} spans
     * @param command   first element of the command line
     * @param args      remaining arguments
     * @since 0.19.0
     */
    public static AgenorMcpClientAdapter fromStdio(Executor executor, AgenorTelemetry telemetry,
                                                   String command, String... args) {
        var fullCommand = new ArrayList<String>();
        fullCommand.add(command);
        fullCommand.addAll(List.of(args));

        var params = ServerParameters.builder(fullCommand.getFirst())
                .args(fullCommand.subList(1, fullCommand.size()))
                .build();
        var transport = new StdioClientTransport(params, DEFAULT_JSON_MAPPER);
        return connect(transport, executor, telemetry, "stdio");
    }

    private static AgenorMcpClientAdapter connect(McpClientTransport transport, Executor executor,
                                                  AgenorTelemetry telemetry, String name) {
        var sdkClient = McpClient.sync(transport)
                .requestTimeout(DEFAULT_TIMEOUT)
                .build();
        sdkClient.initialize();
        return new AgenorMcpClientAdapter(sdkClient, executor, telemetry, name);
    }
}
