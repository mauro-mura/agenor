package dev.agenor.runtime.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import dev.agenor.core.llm.FunctionCall;
import dev.agenor.core.llm.FunctionDefinition;
import dev.agenor.core.llm.LLMException;
import dev.agenor.core.llm.LLMMessage;
import dev.agenor.core.llm.LLMProvider;
import dev.agenor.core.llm.LLMRequest;
import dev.agenor.core.llm.LLMResponse;

class ToolLoopTest {

    private static final List<FunctionDefinition> FUNCTIONS = List.of(
            FunctionDefinition.builder("read").description("Reads a file").build(),
            FunctionDefinition.builder("list").description("Lists a folder").build());

    private static final LLMRequest QUESTION = LLMRequest.builder()
            .systemMessage("Use the tools.").userMessage("When?").build();

    private final ScriptedLLMProvider llm = ScriptedLLMProvider.create();
    private final List<String> executed = new ArrayList<>();

    private static FunctionCall call(String id, String name) {
        return new FunctionCall(id, name, "{}");
    }

    private CompletableFuture<LLMMessage> execute(FunctionCall call) {
        executed.add(call.id());
        return CompletableFuture.completedFuture(
                LLMMessage.function(call, "result of " + call.id()));
    }

    private ToolLoop.Turn run(Function<FunctionCall, CompletableFuture<LLMMessage>> executor)
            throws Exception {
        return new ToolLoop(llm, FUNCTIONS, executor).run(QUESTION).get(5, TimeUnit.SECONDS);
    }

    private LLMMessage lastMessageOfRequest(int index) {
        List<LLMMessage> messages = llm.requests().get(index).messages();
        return messages.get(messages.size() - 1);
    }

    @Test
    void shouldReturnAnAnswerThatNeedsNoTool() throws Exception {
        llm.reply("February.");

        ToolLoop.Turn turn = run(this::execute);

        assertThat(turn.response().content()).isEqualTo("February.");
        assertThat(turn.messages()).containsExactly(LLMMessage.assistant("February."));
        assertThat(executed).isEmpty();
    }

    @Test
    void shouldRunChainedCallsAndReturnWhatTheTurnProduced() throws Exception {
        FunctionCall list = call("1", "list");
        FunctionCall read = call("2", "read");
        llm.replyCalls(list).replyCalls(read).reply("February.");

        ToolLoop.Turn turn = run(this::execute);

        assertThat(turn.messages()).containsExactly(
                LLMMessage.assistant("", List.of(list)), LLMMessage.function(list, "result of 1"),
                LLMMessage.assistant("", List.of(read)), LLMMessage.function(read, "result of 2"),
                LLMMessage.assistant("February."));
        assertThat(llm.requests()).hasSize(3)
                .allSatisfy(request -> assertThat(request.functions()).isEqualTo(FUNCTIONS));
        List<LLMMessage> lastSent = new ArrayList<>(QUESTION.messages());
        lastSent.addAll(turn.messages().subList(0, 4));
        assertThat(llm.requests().get(2).messages()).isEqualTo(lastSent);
    }

    @Test
    void shouldRunTheCallsOfOneReplyOneAfterTheOther() throws Exception {
        llm.replyCalls(call("1", "read"), call("2", "read")).reply("done");
        CompletableFuture<LLMMessage> first = new CompletableFuture<>();
        Function<FunctionCall, CompletableFuture<LLMMessage>> firstWaits = c -> {
            CompletableFuture<LLMMessage> result = execute(c);
            return c.id().equals("1") ? first : result;
        };

        CompletableFuture<ToolLoop.Turn> turn =
                new ToolLoop(llm, FUNCTIONS, firstWaits).run(QUESTION);

        assertThat(executed).containsExactly("1");
        first.complete(LLMMessage.function(call("1", "read"), "late"));
        assertThat(turn.get(5, TimeUnit.SECONDS).messages())
                .extracting(LLMMessage::functionCallId).containsExactly(null, "1", "2", null);
        assertThat(executed).containsExactly("1", "2");
    }

    @Test
    void shouldFailWhenTheModelNeverStopsCalling() {
        for (int i = 0; i <= ToolLoop.DEFAULT_MAX_ROUNDS; i++) {
            llm.replyCalls(call("c" + i, "read"));
        }

        assertThatThrownBy(() -> run(this::execute))
                .hasCauseInstanceOf(ToolLoop.RoundsExceededException.class)
                .hasMessageContaining("5 tool rounds").hasMessageContaining("read");
        assertThat(executed).hasSize(5);
        assertThat(llm.requests()).hasSize(6);
    }

    @Test
    void shouldHonourItsOwnLimit() throws Exception {
        llm.replyCalls(call("1", "read")).reply("in time").replyCalls(call("2", "read"))
                .replyCalls(call("3", "read"));
        ToolLoop loop = new ToolLoop(llm, FUNCTIONS, this::execute, 1);

        assertThat(loop.run(QUESTION).get(5, TimeUnit.SECONDS).response().content())
                .isEqualTo("in time");
        assertThatThrownBy(() -> loop.run(QUESTION).get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(ToolLoop.RoundsExceededException.class);
        assertThat(executed).containsExactly("1", "2");
    }

    @Test
    void shouldGiveTheModelAFailedFutureAsAResult() throws Exception {
        llm.replyCalls(call("1", "read")).reply("sorry");

        ToolLoop.Turn turn = run(c -> CompletableFuture.supplyAsync(() -> {
            throw new IllegalStateException("disk full");
        }));

        assertThat(turn.response().content()).isEqualTo("sorry");
        assertThat(lastMessageOfRequest(1)).isEqualTo(
                LLMMessage.functionError(call("1", "read"), "Error: tool 'read' failed: disk full"));
    }

    @Test
    void shouldGiveTheModelAnExecutorThatThrowsOrReturnsNothingAsAResult() throws Exception {
        llm.replyCalls(call("1", "read")).reply("a")
                .replyCalls(call("2", "read")).reply("b")
                .replyCalls(call("3", "read")).reply("c");

        run(c -> {
            throw new IllegalArgumentException();
        });
        run(c -> null);
        run(c -> CompletableFuture.completedFuture(null));

        assertThat(lastMessageOfRequest(1).content())
                .isEqualTo("Error: tool 'read' failed: IllegalArgumentException");
        assertThat(lastMessageOfRequest(3).content()).startsWith("Error: tool 'read' failed");
        assertThat(lastMessageOfRequest(5).content()).contains("returned no result");
        assertThat(List.of(lastMessageOfRequest(1), lastMessageOfRequest(3), lastMessageOfRequest(5)))
                .allMatch(LLMMessage::isError);
    }

    @Test
    void shouldEndTheTurnOnAnError() {
        llm.replyCalls(call("1", "read")).reply("unreachable");

        assertThatThrownBy(() -> run(c -> CompletableFuture.failedFuture(new StackOverflowError())))
                .hasCauseInstanceOf(StackOverflowError.class);
        assertThat(llm.requests()).hasSize(1);
    }

    @Test
    void shouldRefuseAToolThatWasNotOffered() throws Exception {
        llm.replyCalls(call("1", "delete"), call("2", "read")).reply("ok");

        ToolLoop.Turn turn = run(this::execute);

        assertThat(executed).containsExactly("2");
        assertThat(turn.messages().get(1)).isEqualTo(LLMMessage.functionError(call("1", "delete"),
                "Error: there is no tool 'delete'. Available tools: read, list"));
    }

    @Test
    void shouldEndTheTurnWhenTheProviderFails() {
        llm.replyCalls(call("1", "read")).fail(LLMException.rateLimit("OpenAI", "slow down"));

        assertThatThrownBy(() -> run(this::execute)).hasCauseInstanceOf(LLMException.class);
    }

    @Test
    void shouldKeepTheParametersAndRequireACallOnlyOnce() throws Exception {
        llm.replyCalls(call("1", "read")).reply("ok");
        LLMRequest request = LLMRequest.builder().model("m").userMessage("q").temperature(0.1)
                .maxTokens(9).topP(0.5).n(1).stop(List.of("x")).presencePenalty(0.2)
                .frequencyPenalty(0.3).additionalParameters(Map.of("seed", 1))
                .functionCall("required").build();

        new ToolLoop(llm, FUNCTIONS, this::execute).run(request).get(5, TimeUnit.SECONDS);

        assertThat(llm.requests()).extracting(LLMRequest::functionCall)
                .containsExactly("required", "auto");
        assertThat(llm.requests()).allSatisfy(sent -> assertThat(sent).usingRecursiveComparison()
                .ignoringFields("messages", "functions", "functionCall").isEqualTo(request));
    }

    @Test
    void shouldAcceptAnAnswerWithoutText() throws Exception {
        var silent = mock(LLMProvider.class);
        when(silent.chat(any())).thenReturn(
                CompletableFuture.completedFuture(LLMResponse.builder("1", "m").build()));

        ToolLoop.Turn turn = new ToolLoop(silent, FUNCTIONS, this::execute).run(QUESTION)
                .get(5, TimeUnit.SECONDS);

        assertThat(turn.messages()).containsExactly(LLMMessage.assistant(""));
    }

    @Test
    void shouldRejectALimitBelowOneAndARequestWithItsOwnFunctions() {
        assertThatThrownBy(() -> new ToolLoop(llm, FUNCTIONS, this::execute, 0))
                .isInstanceOf(IllegalArgumentException.class);
        LLMRequest withFunctions = LLMRequest.builder()
                .userMessage("q").functions(FUNCTIONS).build();
        assertThatThrownBy(() -> new ToolLoop(llm, FUNCTIONS, this::execute).run(withFunctions))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
