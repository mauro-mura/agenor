package dev.agenor.runtime.memory.llm;

import dev.agenor.core.llm.FunctionCall;
import dev.agenor.core.llm.LLMMessage;
import dev.agenor.core.memory.llm.ContextWindowStrategy;
import dev.agenor.core.memory.llm.TokenEstimator;
import dev.agenor.runtime.memory.InMemoryStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A tool call and its results leave the history together or not at all: Anthropic and OpenAI
 * refuse a request that holds one without the other.
 */
@DisplayName("Tool calls and their results in a trimmed history")
class ToolExchangeWindowTest {

    private final TokenEstimator estimator = new SimpleTokenEstimator();

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"fixed", "sliding", "summarized"})
    @DisplayName("no budget separates a call from its results")
    void selectMessages_shouldNeverSeparateACallFromItsResults(String name) {
        ContextWindowStrategy strategy = ContextWindowStrategies.forName(name);
        List<LLMMessage> history = conversationWithTools(4);
        int total = estimator.estimateTokens(history);

        for (int budget = 1; budget <= total; budget++) {
            List<LLMMessage> window = strategy.selectMessages(history, budget, estimator);

            assertPaired(window, name + " with a budget of " + budget);
            assertThat(estimator.estimateTokens(window)).isLessThanOrEqualTo(budget);
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"fixed", "sliding", "summarized"})
    @DisplayName("an exchange that fits is still selected")
    void selectMessages_shouldKeepTheLatestExchangeWhenItFits(String name) {
        List<LLMMessage> history = conversationWithTools(4);
        List<LLMMessage> lastExchange = history.subList(history.size() - 4, history.size() - 1);

        List<LLMMessage> window = ContextWindowStrategies.forName(name)
                .selectMessages(history, estimator.estimateTokens(history) / 2, estimator);

        assertThat(window).containsSubsequence(lastExchange);
    }

    @Test
    @DisplayName("SLIDING keeps two equal messages where they were")
    void sliding_shouldKeepEqualMessagesInTheirPlaces() {
        List<LLMMessage> history = List.of(
                LLMMessage.user("yes"), LLMMessage.assistant("first"),
                LLMMessage.user("yes"), LLMMessage.assistant("second"),
                LLMMessage.user("yes"), LLMMessage.assistant("third"),
                LLMMessage.user("yes"), LLMMessage.assistant("fourth"));

        assertThat(ContextWindowStrategies.SLIDING.selectMessages(history, 1000, estimator))
                .containsExactlyElementsOf(history);
    }

    @ParameterizedTest(name = "{0} messages")
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8, 9})
    @DisplayName("summarizing the oldest messages leaves no result without its call")
    void summarizeOldMessages_shouldNotLeaveAResultWithoutItsCall(int count) {
        var memory = new DefaultLLMMemoryManager(new InMemoryStore(), estimator, "agent");
        memory.addMessages(conversationWithTools(4)).join();

        memory.summarizeOldMessages(count).join();

        assertPaired(memory.getAllMessages().join(), "after summarizing " + count);
    }

    /** Each turn: a question, two calls in one message, their two results, an answer. */
    private static List<LLMMessage> conversationWithTools(int turns) {
        List<LLMMessage> history = new ArrayList<>();
        for (int turn = 0; turn < turns; turn++) {
            var first = new FunctionCall("a" + turn, "read_file", "{\"path\":\"/a" + turn + "\"}");
            var second = new FunctionCall("b" + turn, "read_file", "{\"path\":\"/b" + turn + "\"}");
            history.add(LLMMessage.user("What do the two files of turn " + turn + " say?"));
            history.add(LLMMessage.assistant(null, List.of(first, second)));
            history.add(LLMMessage.function(first, "content of the first file ".repeat(5)));
            history.add(LLMMessage.function(second, "content of the second file ".repeat(5)));
            history.add(LLMMessage.assistant("They say the same thing, in turn " + turn + "."));
        }
        return history;
    }

    private static void assertPaired(List<LLMMessage> messages, String when) {
        Set<String> calls = new HashSet<>();
        Set<String> results = new HashSet<>();
        for (LLMMessage message : messages) {
            if (message.hasFunctionCalls()) {
                message.functionCalls().forEach(call -> calls.add(call.id()));
            }
            if (message.isFunction()) {
                results.add(message.functionCallId());
            }
        }
        assertThat(results).as("results and calls, %s", when).isEqualTo(calls);
    }
}
