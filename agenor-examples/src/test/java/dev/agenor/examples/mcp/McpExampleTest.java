package dev.agenor.examples.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import dev.agenor.core.llm.FunctionCall;
import dev.agenor.core.llm.LLMMessage;
import dev.agenor.runtime.llm.ScriptedLLMProvider;

/**
 * Pins the tool loop of {@link McpExample}'s LLM round-trip against a scripted provider, with
 * the MCP server replaced by a function that answers every call.
 *
 * <p>The loop used to be a {@code while (response.hasFunctionCalls())} with no bound: a model that
 * kept calling tools kept it running.
 */
class McpExampleTest {

    private static FunctionCall listDirectory(String id) {
        return new FunctionCall(id, "list_directory", "{\"path\":\"/tmp\"}");
    }

    private final AtomicInteger executed = new AtomicInteger();

    private CompletableFuture<LLMMessage> execute(FunctionCall call) {
        executed.incrementAndGet();
        return CompletableFuture.completedFuture(LLMMessage.function(call, "[FILE] a.txt"));
    }

    @Test
    void shouldRunTheCallsAndReturnTheAnswer() throws Exception {
        ScriptedLLMProvider provider = ScriptedLLMProvider.create()
            .replyCalls(listDirectory("call-1"))
            .reply("/tmp holds a.txt.");
        List<LLMMessage> history = new ArrayList<>(List.of(LLMMessage.user("List /tmp.")));

        String answer = McpExample.runToolLoop(provider, "scripted", List.of(), history, this::execute);

        assertThat(answer).isEqualTo("/tmp holds a.txt.");
        assertThat(executed).hasValue(1);
        assertThat(provider.requests()).hasSize(2);
    }

    @Test
    void shouldStopAfterTheToolBudgetInsteadOfLoopingForever() throws Exception {
        ScriptedLLMProvider provider = ScriptedLLMProvider.create();
        for (int call = 0; call <= McpExample.MAX_TOOL_ROUNDS; call++) {
            provider.replyCalls(listDirectory("call-" + call));
        }
        // Were the loop unbounded, it would go on to ask for this reply
        provider.reply("unreachable");
        List<LLMMessage> history = new ArrayList<>(List.of(LLMMessage.user("Never stop.")));

        String answer = McpExample.runToolLoop(provider, "scripted", List.of(), history, this::execute);

        assertThat(answer).contains(McpExample.MAX_TOOL_ROUNDS + " tool rounds");
        assertThat(executed).hasValue(McpExample.MAX_TOOL_ROUNDS);
        assertThat(provider.requests()).hasSize(McpExample.MAX_TOOL_ROUNDS + 1);
    }
}
