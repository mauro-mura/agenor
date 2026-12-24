# ADR-007: LLMProvider as Core Interface

## Status
Accepted

## Context
Integration of Agentic AI capabilities requires LLM provider abstraction.

## Decision
LLMProvider will be a core interface in agenor-core with implementations
in agenor-adapters, following the same pattern as MessageService and
AgentDirectory.

> **Scoped note, 2026-11-17.** Both names in the sentence above have since changed. ADR-020 split
> `MessageService` into the capabilities `MessageDispatcher` composes, and removed it in 0.22.0;
> the `AgentDirectory` meant here is `dev.agenor.core.directory.AgentDirectory`, the old
> `dev.agenor.core.AgentDirectory` facade having been removed in 0.28.0. The pattern the
> sentence describes, a contract in `agenor-core` with implementations elsewhere, is unchanged.

## Consequences
- Positive: Clean separation, user choice, no vendor lock-in
- Positive: Follows established framework patterns
- Negative: Slightly more complex module structure (mitigated by consistency)

---

## Amendment — 2026-09-27: function calling is a round trip, not a one-way message

**Status**: Accepted. Amends the Decision section.

### What this fills

The original decision said nothing about the shape of function calling beyond `LLMMessage`'s
`FUNCTION` role and the `chat`/`chatStream` contract on `LLMProvider`. In practice only the
outbound half worked: `FunctionCall` has carried an `id` since this ADR shipped, but
`LLMMessage`'s `FUNCTION`-role factory never captured it, so a result could never be paired back
to the call it answered. OpenAI and Anthropic degraded a tool result to an ordinary user message
with no `tool_call_id`; Anthropic's server-side pairing requirement turned that into a hard
failure, not a degraded one.

### D-1 — `LLMMessage` carries the id of the call it answers

`LLMMessage` gains a fifth record component, `functionCallId`, populated by a new
`LLMMessage.function(FunctionCall, String)` factory. The existing two-argument
`function(String, String)` is deprecated for removal at `0.43.0`, since it has no way to carry an
id. This is `BREAKING` on `agenor-core`: the canonical constructor's arity changes.

OpenAI and Anthropic map a `FUNCTION`-role message to LangChain4j's
`ToolExecutionResultMessage(id, name, content)`, and an `ASSISTANT` message's function calls to
its `AiMessage`'s tool execution requests. A `FUNCTION`-role message with no id is rejected with
`LLMException` `INVALID_REQUEST` before it reaches the client, rather than silently degraded.

### What this does not decide

No tool loop. Nothing in the runtime executes a function call and feeds the result back to the
model automatically — that is a different, larger decision this amendment does not make.

Ollama's message conversion now rejects a `FUNCTION`-role message with
`LLMException.unsupportedOperation` instead of a generic `IllegalArgumentException`;
`supportsFunctionCalling()` already reported `false` there, so this is a clearer failure at an
existing boundary, not a new one.

**Superseded for Ollama on 2026-10-23 (0.39.0).** `OllamaProvider` takes part in the round trip
like the other two: it passes the functions, returns the calls, and pairs a result to its call
by id, giving a call one when Ollama sends none. `supportsFunctionCalling()` is `true`; whether
the model uses the functions depends on the model, and one without tool support fails with
`INVALID_REQUEST`. The `UNSUPPORTED_OPERATION` above no longer happens. Found by
agenor-research, which wrote 139 lines of its own provider to give a local model its MCP tools.

---

## Amendment — 2026-12-21: a tool loop, as a component beside `LLMAgent`

**Status**: Accepted. Decides what the 2026-09-27 amendment left open under "No tool loop".

### What this fills

Three loops had been written by hand outside the framework: `AIAssistantAgent` and `McpExample` in
`agenor-examples`, and the researcher agent of agenor-research. All three had to bound the rounds,
and they differed on the rest: what a failed tool does to the turn, whether a tool that was not
offered can run, whether two calls run together. That is the workaround CONTRIBUTING § When new
surface opens describes.

### D-2 — `ToolLoop` in `agenor-runtime-llm`

A final class that takes an `LLMProvider`, the functions, and an executor
`Function<FunctionCall, CompletableFuture<LLMMessage>>`. `McpFunctionAdapter::execute` already has
that shape. It is not an interface in `agenor-core`: nothing needs a second implementation.

It is not a method of `LLMAgent` either. Two of the three loops live outside one, and ADR-014 would
have to change; a method there can still be added later, on top of this class.

1. The rounds are limited, 5 by default. Past the limit the turn fails with
   `RoundsExceededException`, not with a sentence that reads like an answer.
2. A tool that fails becomes a result the model reads; the turn goes on.
3. Several calls in one reply run one after the other, so that a tool with side effects sees the
   order the model gave.
4. A tool that was not offered is refused without calling the executor.
5. It writes to no memory. It returns the answer and the messages the turn produced, and the caller
   decides whether to keep them.

### What this does not decide

Guardrails do not see a tool's result. `LLMMessage` still has no error flag, so a failed tool and an
MCP result marked `isError` reach the provider as ordinary results (decided on 2026-12-24, below). A
streamed loop is not possible
while a `StreamingChunk` carries text only.

---

## Amendment — 2026-12-24: a tool result says when it is an error

**Status**: Accepted. Decides the error flag the 2026-12-21 amendment left open.

### What this fills

`McpFunctionAdapter.execute` kept the text of a result and dropped the server's `isError`. The model
could still read what went wrong; the application could not tell. `agenor-example-research` lists
the documents behind an answer, and counted a read the server had refused as one of them.

### D-3 — `LLMMessage` gains a sixth component, `isError`

1. `LLMMessage.functionError(FunctionCall, String)` builds a `FUNCTION` message with the flag set;
   `function(FunctionCall, String)` leaves it `false`. This is `BREAKING` on `agenor-core`, as the
   fifth component was: the canonical constructor's arity changes.
2. `McpFunctionAdapter` sets it for a result the server marks `isError` and for malformed arguments;
   `ToolLoop` for a tool that failed and for one that was not offered.
3. It reaches LangChain4j's `ToolExecutionResultMessage` for every provider. In 1.20.0 only the
   Anthropic client sends it, as `is_error`: the other two APIs get the text, as before.

A prefix in the text was the alternative. The model would read it, but an application would have to
parse it, and a document can start with the same words.

### What this does not decide

A failure that the server reports in the text alone is still an ordinary result. Whether the flag
changes what a model does with an error was not measured.
