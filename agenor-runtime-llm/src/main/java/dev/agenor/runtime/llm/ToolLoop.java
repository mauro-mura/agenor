package dev.agenor.runtime.llm;

import dev.agenor.core.exceptions.AgenorException;
import dev.agenor.core.llm.FunctionCall;
import dev.agenor.core.llm.FunctionDefinition;
import dev.agenor.core.llm.LLMMessage;
import dev.agenor.core.llm.LLMProvider;
import dev.agenor.core.llm.LLMRequest;
import dev.agenor.core.llm.LLMResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Runs the function calls a model asks for and sends the results back, until the model answers.
 *
 * <p>One <em>round</em> is one reply that asks for calls, plus the execution of those calls:
 * <pre>{@code
 * var loop = new ToolLoop(provider, functions, mcpAdapter::execute);
 *
 * loop.run(LLMRequest.builder().userMessage("List /tmp").build())
 *     .thenAccept(turn -> System.out.println(turn.response().content()));
 * }</pre>
 *
 * <p>What it does with the cases a hand-written loop tends to miss:
 * <ul>
 *   <li><b>A model that never stops calling.</b> After {@code maxRounds} rounds the turn fails with
 *       {@link RoundsExceededException}, so that no caller mistakes giving up for an answer.</li>
 *   <li><b>A tool that fails.</b> The failure becomes the call's result, which the model reads and
 *       can react to. An {@link Error} is not a tool failure, and ends the turn.</li>
 *   <li><b>A tool that was not offered.</b> The executor is not called: the result says which
 *       tools exist.</li>
 *   <li><b>Several calls in one reply.</b> They run one after the other, in the order given.</li>
 * </ul>
 *
 * <p>A result the loop writes itself, for the second and third case, has
 * {@link LLMMessage#isError()} set.
 *
 * <p>A failure of the provider ends the turn with that failure.
 *
 * <p>It keeps no state between turns and writes to no memory: {@link Turn#messages()} is what a
 * caller that keeps a history adds to it. It applies no guardrail to a tool's result.
 *
 * @since 0.44.0
 */
public final class ToolLoop {

    /** How many rounds a turn may take when the constructor is given no limit. */
    public static final int DEFAULT_MAX_ROUNDS = 5;

    private static final Logger log = LoggerFactory.getLogger(ToolLoop.class);

    private final LLMProvider provider;
    private final List<FunctionDefinition> functions;
    private final Set<String> offered;
    private final Function<FunctionCall, CompletableFuture<LLMMessage>> executor;
    private final int maxRounds;

    /**
     * A finished turn.
     *
     * @param response the model's answer. Its usage counts the last request only
     * @param messages what the turn added to the conversation, in order: each reply that asked for
     *        calls, followed by its results, then the answer. The messages of the request are not
     *        repeated
     */
    public record Turn(LLMResponse response, List<LLMMessage> messages) {

        /** Copies the messages. */
        public Turn {
            Objects.requireNonNull(response, "response");
            messages = List.copyOf(messages);
        }
    }

    /** The model was still asking for function calls when the limit was reached. */
    public static final class RoundsExceededException extends AgenorException {

        private static final long serialVersionUID = 1L;

        private RoundsExceededException(int maxRounds, List<FunctionCall> pending) {
            super("No answer after " + maxRounds + " tool rounds; the model was still asking for: "
                    + pending.stream().map(FunctionCall::name).collect(Collectors.joining(", ")));
        }
    }

    /**
     * A loop limited to {@value #DEFAULT_MAX_ROUNDS} rounds.
     *
     * @param provider the model to ask
     * @param functions the functions offered to the model, on every request
     * @param executor runs one call and returns its result, built with
     *        {@link LLMMessage#function(FunctionCall, String)}, or with
     *        {@link LLMMessage#functionError(FunctionCall, String)} for a call that failed
     */
    public ToolLoop(LLMProvider provider, List<FunctionDefinition> functions,
                    Function<FunctionCall, CompletableFuture<LLMMessage>> executor) {
        this(provider, functions, executor, DEFAULT_MAX_ROUNDS);
    }

    /**
     * A loop with its own limit.
     *
     * @param provider the model to ask
     * @param functions the functions offered to the model, on every request
     * @param executor runs one call and returns its result, built with
     *        {@link LLMMessage#function(FunctionCall, String)}, or with
     *        {@link LLMMessage#functionError(FunctionCall, String)} for a call that failed
     * @param maxRounds how many rounds a turn may take, at least 1
     */
    public ToolLoop(LLMProvider provider, List<FunctionDefinition> functions,
                    Function<FunctionCall, CompletableFuture<LLMMessage>> executor, int maxRounds) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.functions = List.copyOf(functions);
        this.offered = this.functions.stream().map(FunctionDefinition::name)
                .collect(Collectors.toUnmodifiableSet());
        this.executor = Objects.requireNonNull(executor, "executor");
        if (maxRounds < 1) {
            throw new IllegalArgumentException("maxRounds must be at least 1, was " + maxRounds);
        }
        this.maxRounds = maxRounds;
    }

    /**
     * Runs one turn.
     *
     * <p>Model, temperature and the other parameters of {@code request} hold for every request of
     * the turn, with one exception: a {@code functionCall} of {@code "required"} holds for the
     * first only, then becomes {@code "auto"}. Repeated, it would forbid the model to answer.
     *
     * @param request the conversation so far, without functions: the loop adds its own
     * @return the finished turn; or a failure, {@link RoundsExceededException} when the limit is
     *         reached
     * @throws IllegalArgumentException if {@code request} has functions of its own
     */
    public CompletableFuture<Turn> run(LLMRequest request) {
        if (request.hasFunctions()) {
            throw new IllegalArgumentException(
                    "The request has functions of its own; give them to the ToolLoop constructor");
        }
        return ask(request, List.of(), 0);
    }

    private CompletableFuture<Turn> ask(LLMRequest request, List<LLMMessage> produced, int round) {
        return provider.chat(nextRequest(request, produced)).thenCompose(response -> {
            List<LLMMessage> messages = new ArrayList<>(produced);
            if (!response.hasFunctionCalls()) {
                String answer = Objects.requireNonNullElse(response.content(), "");
                messages.add(LLMMessage.assistant(answer));
                return CompletableFuture.completedFuture(new Turn(response, messages));
            }
            if (round >= maxRounds) {
                return CompletableFuture.failedFuture(
                        new RoundsExceededException(maxRounds, response.functionCalls()));
            }
            messages.add(response.toMessage());
            CompletableFuture<Void> calls = CompletableFuture.completedFuture(null);
            for (FunctionCall call : response.functionCalls()) {
                calls = calls.thenCompose(done -> execute(call)).thenAccept(messages::add);
            }
            return calls.thenCompose(done -> ask(request, messages, round + 1));
        });
    }

    /** The caller's request, with the functions and what the turn has produced so far. */
    private LLMRequest nextRequest(LLMRequest request, List<LLMMessage> produced) {
        List<LLMMessage> messages = new ArrayList<>(request.messages());
        messages.addAll(produced);
        boolean first = produced.isEmpty();
        String functionCall = !first && "required".equals(request.functionCall())
                ? "auto" : request.functionCall();
        return new LLMRequest(request.model(), messages, request.temperature(),
                request.maxTokens(), functions, functionCall, request.topP(), request.n(),
                request.stop(), request.presencePenalty(), request.frequencyPenalty(),
                request.additionalParameters());
    }

    private CompletableFuture<LLMMessage> execute(FunctionCall call) {
        if (!offered.contains(call.name())) {
            log.warn("The model called '{}', which it was not offered", call.name());
            return CompletableFuture.completedFuture(LLMMessage.functionError(call,
                    "Error: there is no tool '" + call.name() + "'. Available tools: "
                            + functions.stream().map(FunctionDefinition::name)
                                    .collect(Collectors.joining(", "))));
        }
        // Inside thenCompose, an executor that throws fails the future, as a failed call does
        return CompletableFuture.completedFuture(call)
                .thenCompose(executor)
                .thenApply(result -> Objects.requireNonNull(result, "the tool returned no result"))
                .exceptionally(failure -> failed(call, failure));
    }

    private static LLMMessage failed(FunctionCall call, Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof Error error) {
            throw error;
        }
        log.warn("Tool '{}' failed", call.name(), cause);
        String reason = cause.getMessage() != null
                ? cause.getMessage() : cause.getClass().getSimpleName();
        return LLMMessage.functionError(call,
                "Error: tool '" + call.name() + "' failed: " + reason);
    }
}
