package dev.agenor.examples.mcp;

import dev.agenor.examples.llm.ExampleLLMProvider;
import dev.agenor.adapters.mcp.McpClientFactory;
import dev.agenor.adapters.mcp.McpFunctionAdapter;
import dev.agenor.adapters.mcp.McpToolRegistry;
import dev.agenor.core.llm.FunctionCall;
import dev.agenor.core.llm.FunctionDefinition;
import dev.agenor.core.llm.LLMMessage;
import dev.agenor.core.llm.LLMProvider;
import dev.agenor.core.llm.LLMRequest;
import dev.agenor.core.llm.LLMResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * MCP Adapter example — connects to a filesystem MCP server via Docker.
 *
 * <p>Requires Docker installed and running. The MCP server runs in a container:
 * no local Node.js installation needed.
 *
 * <p><b>Run (tool listing + direct call + LLM round-trip):</b>
 * <pre>
 *   mvn exec:java -pl agenor-examples \
 *       -Dexec.mainClass=dev.agenor.examples.McpExample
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

    /** Upper bound on consecutive tool-calling rounds in the LLM round-trip. */
    static final int MAX_TOOL_ROUNDS = 5;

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
                System.out.println("\n(LLM round-trip skipped: " + e.getMessage() + ")");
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

        List<LLMMessage> history = new ArrayList<>();
        history.add(LLMMessage.system(
                "You have filesystem access via tools. Use them to answer the user."));
        history.add(LLMMessage.user("List the contents of " + ROOT + "."));

        String answer = runToolLoop(provider, model, functions, history, adapter::execute);

        System.out.println("\nLLM response:");
        System.out.println(answer);
    }

    /**
     * Sends the request, runs every tool call the model asks for, sends the results back, and
     * repeats until the model answers in text or {@link #MAX_TOOL_ROUNDS} rounds have run.
     *
     * <p>The bound is what keeps a model that never stops calling tools, which small local models
     * sometimes do, from keeping the loop running forever.
     *
     * @return the model's answer, or a sentence saying the budget ran out
     */
    static String runToolLoop(LLMProvider provider, String model, List<FunctionDefinition> functions,
                              List<LLMMessage> history,
                              Function<FunctionCall, CompletableFuture<LLMMessage>> execute)
            throws Exception {
        LLMResponse response = provider.chat(request(model, functions, history)).get();

        for (int round = 0; response.hasFunctionCalls(); round++) {
            if (round >= MAX_TOOL_ROUNDS) {
                return "I could not finish: the request needed more than " + MAX_TOOL_ROUNDS
                        + " tool rounds.";
            }
            history.add(LLMMessage.assistant(response.content(), response.functionCalls()));

            for (FunctionCall call : response.functionCalls()) {
                System.out.printf("  → calling %s%n", call.name());
                history.add(execute.apply(call).get());
            }

            // Every request carries the functions: the model may ask for another tool
            response = provider.chat(request(model, functions, history)).get();
        }

        return response.content();
    }

    private static LLMRequest request(String model, List<FunctionDefinition> functions,
                                      List<LLMMessage> history) {
        LLMRequest.Builder builder = LLMRequest.builder().model(model).maxTokens(512);
        functions.forEach(builder::addFunction);
        return builder.messages(history).build();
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
