package dev.agenor.examples.mcp;

import dev.agenor.examples.llm.ExampleLLMProvider;
import dev.agenor.adapters.mcp.McpClientFactory;
import dev.agenor.adapters.mcp.McpFunctionAdapter;
import dev.agenor.adapters.mcp.McpToolRegistry;
import dev.agenor.core.llm.LLMRequest;
import dev.agenor.runtime.llm.ToolLoop;

import java.util.Map;

/**
 * MCP Adapter example — connects to a filesystem MCP server via Docker.
 *
 * <p>Requires Docker installed and running. The MCP server runs in a container:
 * no local Node.js installation needed.
 *
 * <p><b>Run (tool listing + direct call + LLM round-trip):</b>
 * <pre>
 *   mvn exec:java -pl agenor-examples \
 *       -Dexec.mainClass=dev.agenor.examples.mcp.McpExample
 * </pre>
 *
 * <p>The LLM round-trip runs against a free local Ollama instance by default
 * (no key needed). Set LLM_BACKEND=groq (+ GROQ_API_KEY) for a free cloud
 * alternative, or LLM_BACKEND=openai/anthropic
 * (+ the matching *_API_KEY) if you have paid credits — see {@link ExampleLLMProvider}.
 * The default Ollama model, llama3.2, calls the MCP tools.
 *
 * <p>The example mounts {@code /tmp} into the container. Override with:
 * <pre>
 *   -Dmcp.root=/path/to/dir
 * </pre>
 */
public class McpExample {

    private static final String ROOT    = System.getProperty("mcp.root", "/tmp");
    private static final String IMAGE   = "node:22-alpine";
    private static final String PACKAGE = "@modelcontextprotocol/server-filesystem";

    public static void main(String[] args) throws Exception {
        System.out.println("=== Agenor MCP Adapter Example ===");
        System.out.println("Root: " + ROOT);
        System.out.println("Transport: Docker STDIO (" + IMAGE + " / " + PACKAGE + ")\n");

        checkDockerAvailable();

        // Start the MCP filesystem server in Docker via STDIO (no local Node.js required)
        var mcpClient = McpClientFactory.fromStdio(
                "docker", "run", "--rm", "-i",
                "-v", ROOT + ":" + ROOT,
                IMAGE,
                "npx", "-y", PACKAGE, ROOT
        );

        var registry = new McpToolRegistry(mcpClient);
        var adapter  = new McpFunctionAdapter(registry);

        try {
            // 1 — list tools
            System.out.println("--- Available tools ---");
            registry.getTools().get()
                    .forEach(t -> System.out.printf("  %-25s %s%n", t.name(), t.description()));

            // 2 — direct tool call (no LLM)
            System.out.println("\n--- list_directory(" + ROOT + ") ---");
            var result = registry.callTool("list_directory", Map.of("path", ROOT)).get();
            if (result.isError()) {
                System.out.println("  Error: " + result.content());
            } else {
                System.out.println(result.content());
            }

            // 3 — optional LLM round-trip (local Ollama by default; see ExampleLLMProvider)
            try {
                llmRoundTrip(adapter);
            } catch (Exception e) {
                System.out.println("\n(LLM round-trip did not finish: " + e.getMessage() + ")");
            }

        } finally {
            mcpClient.close();
        }
    }

    // -------------------------------------------------------------------------
    // LLM round-trip
    // -------------------------------------------------------------------------

    private static void llmRoundTrip(McpFunctionAdapter adapter) throws Exception {
        var provider = ExampleLLMProvider.builder().maxTokens(512).build();
        String model = provider.getDefaultModel();

        System.out.println("\n--- LLM round-trip (" + model + ") ---");
        if (!provider.supportsFunctionCalling()) {
            System.out.println("(" + provider.getProviderName() + " doesn't support function calling in this "
                + "adapter — MCP tools won't be invoked. Set LLM_BACKEND=groq or LLM_BACKEND=openai for the "
                + "full demo.)");
        }

        var functions = adapter.buildFunctionDefinitions().get();

        // The loop asks, runs the tools the model calls, and asks again with their results. A model
        // that never stops calling, as small local ones sometimes do, fails the turn after 5 rounds
        var loop = new ToolLoop(provider, functions, call -> {
            System.out.printf("  → calling %s%n", call.name());
            return adapter.execute(call);
        });

        var turn = loop.run(LLMRequest.builder()
                .model(model)
                .maxTokens(512)
                .systemMessage("You have filesystem access via tools. Use them to answer the user.")
                .userMessage("List the contents of " + ROOT + ".")
                .build()).get();

        System.out.println("\nLLM response:");
        System.out.println(turn.response().content());
    }

    // -------------------------------------------------------------------------
    // Preflight check
    // -------------------------------------------------------------------------

    private static void checkDockerAvailable() throws Exception {
        try {
            int exit = new ProcessBuilder("docker", "info")
                    .redirectErrorStream(true)
                    .start()
                    .waitFor();
            if (exit != 0) {
                abort("Docker is not running. Please start Docker and retry.");
            }
        } catch (Exception e) {
            abort("Docker not found on PATH. Install Docker: https://docs.docker.com/get-docker/");
        }
    }

    private static void abort(String message) {
        System.err.println("ERROR: " + message);
        System.exit(1);
    }
}
