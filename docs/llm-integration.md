# LLM Integration Guide

This guide covers the complete integration of Large Language Models into Agenor agents: provider setup, the core API, function calling, LLM-aware agents, memory management, error handling, and testing patterns.

The LLM subsystem spans three modules:

- **`agenor-core`** (`dev.agenor.core.llm`, `dev.agenor.core.memory.llm`) — provider-agnostic interfaces and records
- **`agenor-adapters`** (`dev.agenor.adapters.llm`) — concrete provider implementations
- **`agenor-runtime-llm`** (`dev.agenor.runtime.llm.LLMAgent`, `dev.agenor.runtime.memory.llm`) — LLM-aware base agent and memory management, split out of `agenor-runtime` per ADR-027

---

## Package Overview

```
agenor-core / dev.agenor.core.llm
├── LLMProvider.java             # Core interface
├── LLMRequest.java              # Immutable request (builder)
├── LLMResponse.java             # Response with content + usage
├── LLMMessage.java              # Single conversation message
├── StreamingChunk.java          # Chunk for streaming responses
├── FunctionDefinition.java      # Declare callable functions
├── FunctionCall.java            # LLM's function call request
├── LLMMemoryAware.java          # Injection marker interface (since 0.10.0)
└── LLMException.java            # Typed error hierarchy

agenor-core / dev.agenor.core.memory.llm
├── LLMMemoryManager.java        # Interface for memory management
├── ContextWindowStrategy.java   # Strategy interface
└── TokenEstimator.java          # Token counting interface

agenor-adapters / dev.agenor.adapters.llm
├── LLMProviderFactory.java      # Factory (recommended entry point)
├── openai/OpenAIProvider.java
├── anthropic/AnthropicProvider.java
├── ollama/OllamaProvider.java
└── ToolConversionUtils.java     # FunctionDefinition → vendor schema

agenor-runtime-llm / dev.agenor.runtime.llm
└── LLMAgent.java                # LLM-powered base agent

agenor-runtime-llm / dev.agenor.runtime.memory.llm
├── DefaultLLMMemoryManager.java
├── ContextWindowStrategies.java # FIXED, SLIDING, SUMMARIZED constants
├── FixedWindowStrategy.java
├── SlidingWindowStrategy.java
├── SummarizationStrategy.java
├── ModelTokenLimits.java        # Registered model context sizes
└── SimpleTokenEstimator.java
```

---

## Available Providers

### LLMProviderFactory (recommended)

`LLMProviderFactory` is the recommended entry point. It returns typed builders for each provider.
The model name is required: vendors retire hosted models, and a default built into a release would
stop answering with them.

```java
// OpenAI
LLMProvider openai = LLMProviderFactory.openai()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName(System.getenv("OPENAI_MODEL"))
    .maxTokens(2000)
    .timeout(Duration.ofSeconds(60))
    .build();

// Anthropic
LLMProvider anthropic = LLMProviderFactory.anthropic()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName(System.getenv("ANTHROPIC_MODEL"))
    .maxTokens(4096)
    .build();

// Ollama (no API key needed)
LLMProvider ollama = LLMProviderFactory.ollama()
    .baseUrl("http://localhost:11434")  // default
    .modelName("llama3.2")
    .temperature(0.8)
    .timeout(Duration.ofMinutes(2))
    .build();
```

### Environment variables

| Provider | Variable | Notes |
|----------|----------|-------|
| OpenAI | `OPENAI_API_KEY` | Required |
| Anthropic | `ANTHROPIC_API_KEY` | Required |
| Ollama | — | Local server, no key |

### Direct instantiation

The builders are also accessible directly via `new OpenAIProvider.Builder()`, `new AnthropicProvider.Builder()`, or `new OllamaProvider.Builder()` but `LLMProviderFactory` is preferred.

---

## LLMProvider API

```java
public interface LLMProvider {
    // Blocking async chat — returns a single response
    CompletableFuture<LLMResponse> chat(LLMRequest request);

    // Streaming — calls chunkHandler for each arriving token
    CompletableFuture<Void> chatStream(LLMRequest request, Consumer<StreamingChunk> chunkHandler);

    // List models this provider reports as available
    CompletableFuture<List<String>> getAvailableModels();

    String getProviderName();
    boolean supportsFunctionCalling();
    boolean supportsStreaming();
}
```

All methods return `CompletableFuture` for non-blocking execution. Providers are thread-safe and can be shared.

---

## Request and Response

### Building LLMRequest

Since 0.16.0 the `model` field is **optional**. When omitted, the provider uses its configured
model (set via `modelName(...)` at construction time). Supply an explicit model only when you
want to route a specific request to a different model than the provider default.

```java
// Common case — model inferred from provider configuration
LLMRequest request = LLMRequest.builder()
    .systemMessage("You are a helpful assistant.")
    .userMessage("What is the capital of France?")
    .maxTokens(200)
    .build();

// Explicit per-request override — routes this request to a different model
LLMRequest expensiveRequest = LLMRequest.builder()
    .model("o3")
    .userMessage("Prove the Riemann hypothesis.")
    .build();
```

For multi-turn conversations, pass the full message list:

```java
List<LLMMessage> history = new ArrayList<>();
history.add(LLMMessage.system("You are a helpful assistant."));
history.add(LLMMessage.user("What is photosynthesis?"));

LLMRequest request = LLMRequest.builder()
    .messages(history)
    .build();
```

### LLMMessage roles

```java
LLMMessage.system("You are an assistant.");   // SYSTEM
LLMMessage.user("Hello!");                    // USER
LLMMessage.assistant("Hi there!");            // ASSISTANT
LLMMessage.function(call, resultJson);        // FUNCTION (tool result), paired to its call
LLMMessage.functionError(call, reason);       // FUNCTION, for a call that failed: isError() is true
```

### Reading LLMResponse

```java
provider.chat(request).thenAccept(response -> {
    System.out.println(response.content());
    System.out.println("Model: " + response.model());
    System.out.println("Tokens: " + response.usage().totalTokens());
    System.out.println("Finish: " + response.finishReason());
});
```

`finishReason()` is one of `stop`, `length` (cut off by `maxTokens`; `wasTruncated()` checks it),
`tool_calls`, `content_filter` or `other`, spelled the same by every provider. A stream's final
chunk carries it too, and always carries one, so `isLast()` sees the stream end.

### Streaming with StreamingChunk

```java
provider.chatStream(request, chunk -> {
    if (chunk.hasContent()) {
        System.out.print(chunk.content());
    }
    if (chunk.isLast()) {
        System.out.println("\n[done]");
    }
}).join();
```

---

## Function Calling

OpenAI, Anthropic and Ollama support function/tool calling, through `chat()`.

With Ollama, whether the model uses the functions depends on the model: those tagged *tools* in
Ollama's library do (`llama3.2`, `qwen2.5`, ...). A request with functions to a model without
tool support fails with `LLMException` `INVALID_REQUEST`, and the message says the model "does
not support tools". Small models call tools less reliably than large ones. Ollama sends no id
with a call, so `OllamaProvider` gives each call one, and the result you send back with
`LLMMessage.function(call, result)` is paired to it.

`chatStream()` carries text only, so a streamed response cannot return a function call: use
`chat()` for a tool loop. Every provider still offers a streamed request's functions to the model,
and a reply in text streams as usual. A reply that is a function call fails the stream with an
`LLMException` of type `INVALID_REQUEST` that names the function, after any text already
delivered; the stream gets no final chunk.

### Define a function

```java
FunctionDefinition weather = FunctionDefinition.builder("get_weather")
    .description("Get current weather for a city")
    .stringParameter("location", "City name, e.g. Paris", true)
    .enumParameter("unit", "Temperature unit", false, "celsius", "fahrenheit")
    .build();
```

### Send a request with functions

```java
LLMRequest request = LLMRequest.builder()
    .userMessage("What's the weather in Paris?")
    .addFunction(weather)
    .build();
```

### Let ToolLoop run the calls

`ToolLoop`, in `agenor-runtime-llm`, sends the request, runs the calls the model asks for, sends
the results back, and repeats until the model answers:

```java
ToolLoop loop = new ToolLoop(provider, List.of(weather), call ->
    fetchWeather(call.getStringArgument("location"))          // CompletableFuture<String>
        .thenApply(result -> LLMMessage.function(call, result)));

ToolLoop.Turn turn = loop.run(LLMRequest.builder()
    .userMessage("What's the weather in Paris?")
    .build()).join();

turn.response().content();   // the answer
turn.messages();             // every call and result of the turn, then the answer
```

The functions go to the loop, not to the request: a request with its own is refused.

| Case | What happens |
|------|--------------|
| The model is still calling after 5 rounds | The future fails with `ToolLoop.RoundsExceededException`. A fourth constructor argument changes the limit |
| A tool throws, or its future fails | The model reads `Error: tool '…' failed: …` as the result, and the turn goes on |
| The model names a tool that was not offered | The executor is not called; the model reads which tools exist |
| One reply holds several calls | They run one after the other, in order |
| The provider fails | The future fails with the provider's exception |

The results the loop writes itself, for a tool that failed or was not offered, have
`LLMMessage.isError()` set. An executor marks its own with `LLMMessage.functionError(call, reason)`.
Every model reads the text; the flag is for your code, and only Anthropic's API is sent it too.

**It does not touch memory.** To keep the turn, add the user's message and `turn.messages()` to the
history in one `addConversationMessages` call.

**No guardrail sees a tool's result.** It goes to the model as the tool returned it. If results can
hold text you do not trust, check them in the executor.

### Handle function calls yourself

One round, without the loop:

```java
provider.chat(request).thenAccept(response -> {
    if (response.hasFunctionCalls()) {
        FunctionCall call = response.functionCalls().get(0);
        String location = call.getStringArgument("location");  // "Paris"
        String unit     = call.getStringArgument("unit");      // "celsius" or null

        // Execute the function
        String result = fetchWeather(location, unit);

        // Continue conversation with the function result, paired to the call it answers —
        // needed to disambiguate two parallel calls to the same function, and required
        // outright by Anthropic, which pairs tool_use to tool_result server-side.
        LLMRequest followUp = LLMRequest.builder()
            .messages(request.messages())
            .addMessage(response.toMessage())
            .addMessage(LLMMessage.function(call, result))
            .build();

        provider.chat(followUp).thenAccept(final_ ->
            System.out.println(final_.content())
        );
    } else {
        System.out.println(response.content());
    }
});
```

`ToolConversionUtils` handles the conversion from `FunctionDefinition` to each provider's specific JSON schema format automatically.

---

## LLMAgent — Agents Based on LLM

`LLMAgent` (in `agenor-runtime-llm`) extends `BaseAgent` with conversation history and context window management. **Extend `LLMAgent` instead of `BaseAgent`** whenever your agent needs to interact with an LLM.

If the agent already extends a domain superclass and cannot extend `LLMAgent`, implement `LLMMemoryAware` (in `dev.agenor.core.llm`) instead. The runtime detects this interface and injects a `LLMMemoryManager` automatically, exactly as it does for `LLMAgent`:

```java
@Agent("my-domain-agent")
public class MyDomainAgent extends DomainClass implements Agent, LLMMemoryAware {

    private LLMMemoryManager llmMemoryManager;

    public MyDomainAgent(AgentContext ctx) { ... }

    @Override
    public void setLLMMemoryManager(LLMMemoryManager manager) {
        this.llmMemoryManager = manager;
    }

    @AgenorMessageHandler("my.topic")
    public void handle(Message msg) {
        // llmMemoryManager is ready here
    }
}
```

`LLMAgent` itself implements `LLMMemoryAware` — no changes required for existing subclasses.

```java
@Agent("customer-support")
public class SupportAgent extends LLMAgent {

    private final LLMProvider provider;

    public SupportAgent() {
        this.provider = LLMProviderFactory.openai()
            .apiKey(System.getenv("OPENAI_API_KEY"))
            .modelName(System.getenv("OPENAI_MODEL"))
            .build();
    }

    @Override
    protected void onStart() {
        // Configure context window budget
        setDefaultStrategy(ContextWindowStrategies.SLIDING);
        setDefaultConversationBudget(3000);
        setDefaultContextBudget(800);

        // Seed with a system message
        if (hasLLMMemory()) {
            addConversationMessage(
                LLMMessage.system("You are a customer support agent.")
            ).join();
        }
    }

    @AgenorMessageHandler("support.query")
    public void handleQuery(Message msg) {
        String question = msg.getContent(String.class);

        // Build a prompt that fits the configured token budget. It appends the question
        // itself, so record the turn afterwards or the model reads it twice.
        List<LLMMessage> prompt = buildLLMPrompt(question, 2000).join();

        // Call the LLM
        String answer = provider.chat(
            LLMRequest.builder().messages(prompt).build()
        ).join().content();

        // Record both turns
        addConversationMessage(LLMMessage.user(question)).join();
        addConversationMessage(LLMMessage.assistant(answer)).join();

        // Store a key fact from the conversation
        storeFact("last-query", question).join();

        getMessageDispatcher().publish(Message.builder()
            .topic("support.response")
            .content(answer)
            .build());
    }
}
```

### Key LLMAgent methods

| Method | Description |
|--------|-------------|
| `addConversationMessage(LLMMessage)` | Append a message to conversation history |
| `addConversationMessages(List<LLMMessage>)` | Append multiple messages |
| `buildLLMPrompt(query, maxTokens)` | Build prompt list applying context window strategy, ending with `query` itself. `maxTokens` does not count `query` |
| `storeFact(key, content)` | Store a fact in long-term memory |
| `retrieveFacts(query, maxTokens)` | Retrieve relevant long-term facts |
| `clearConversationHistory()` | Clear short-term history (long-term facts preserved) |
| `getConversationMessageCount()` | Current number of messages in history |
| `getConversationTokens()` | Estimated token count of the history |
| `hasLLMMemory()` | Guard: true only if `LLMMemoryManager` is injected |
| `setDefaultStrategy(strategy)` | Override context window strategy |
| `setDefaultConversationBudget(tokens)` | Token budget for conversation history |
| `setDefaultContextBudget(tokens)` | Token budget for retrieved facts |
| `configureAutoSummarization(threshold, batchSize)` | Off by default. Past the threshold, deletes the oldest messages and leaves only a count of them: no LLM call, none of their content. System messages stay |

---

## LLM Memory Management

### DefaultLLMMemoryManager

`DefaultLLMMemoryManager` is the `LLMMemoryManager` implementation provided by `agenor-runtime-llm`. It wires together a `MemoryStore` (for persistence), a `TokenEstimator`, and an in-memory conversation list.

```java
MemoryStore store         = new InMemoryStore();
TokenEstimator estimator  = new SimpleTokenEstimator();
LLMMemoryManager memory   = new DefaultLLMMemoryManager(store, estimator, "my-agent");

// Add messages
memory.addMessage(LLMMessage.user("Hello!")).join();
memory.addMessage(LLMMessage.assistant("Hi! How can I help?")).join();

// Retrieve with token budget and strategy
List<LLMMessage> prompt = memory.getConversationHistory(
    2000, ContextWindowStrategies.SLIDING
).join();

// Store a long-term fact
memory.remember("user-name", "Alice", Map.of("category", "profile")).join();
// stored as agent:<agentId>:user-name, so another agent on the same store can use the same key

// Retrieve relevant context
List<MemoryEntry> facts = memory.retrieveRelevantContext("user preferences", 500).join();
```

### What this memory does not do

**There is one history per agent, not one per conversation.** `LLMMessage` has no conversation id,
and an agent runs up to 64 handlers at once, all appending to the same list. So an agent serving
several conversations mixes them in one history, and a window selects across all of them: the model
gets fragments of each, and turns from one conversation appear in the prompt for another. An agent
like that should not use this memory. Build the messages for each request and call the provider
directly, or keep a `DefaultLLMMemoryManager` per conversation in your own code.

**The default budget is small.** `LLMAgent` starts with `SLIDING` and 2000 tokens for the
conversation, about a dozen answers of a paragraph each, and 500 for retrieved facts. Everything
older still sits in the history, and the model does not see it. Raise them with
`setDefaultConversationBudget` and `setDefaultContextBudget`.

**The system prompt is not guaranteed a place in the window, when it is in the history.** It is a
message like the others:

| Strategy | When the history no longer fits the budget |
|---|---|
| `FIXED` | System messages go in first, then the newest others while they fit. The room for the prompt comes out of the recent messages |
| `SLIDING` | Up to the five most recent messages go in first, newest backwards, while they fit. The prompt goes in only if there is room after them |

Under either, a prompt larger than the budget stays out. If the prompt must always reach the model,
use `FIXED` with a budget that holds it, or keep it out of the history and put it first in the
messages of each request.

**The history lives in this process.** A restart loses it. `remember` and `storeFact` go to the
`MemoryStore`, and that is the only part that can outlive the process, depending on the store.

**A redelivered message appends again.** On a transport that redelivers, a handler that records a
turn and then fails records it again on the next attempt, as
[`messaging.md`](messaging.md) warns for handlers in general. Record turns last.

### Context Window Strategies

`ContextWindowStrategies` (in `agenor-runtime-llm`) exposes three pre-built strategy constants:

| Constant | Algorithm | Requires LLM | Best For |
|----------|-----------|--------------|---------|
| `ContextWindowStrategies.FIXED` | System messages + last N messages that fit in budget | No | Short conversations |
| `ContextWindowStrategies.SLIDING` | Recent + important older messages (scored) | No | Long conversations |
| `ContextWindowStrategies.SUMMARIZED` | System messages + a count of older messages + recent. Calls no model | No | When a count is enough |
| `new SummarizationStrategy(provider, model)` | System messages + LLM-generated summary of older messages + recent | Yes | Very long conversations |

**SLIDING scoring** prioritises: system messages, messages with function calls, longer messages, user messages over assistant messages.

**A function call and its results stay together.** Anthropic and OpenAI refuse a request that holds
one without the other, so every strategy keeps an exchange whole or leaves it out, and so does
auto-summarization. Record the exchange in one `addConversationMessages` call: a window selected
between the call and its results would hold the call alone. A strategy of your own has to do the
same.

**Only a strategy built with a provider summarizes.** `SUMMARIZED` has none, so past ten messages the
model reads a count where the older ones were, and none of their content. Built with a provider, the
strategy calls it each time a window is selected, sending every older message, because nothing is
cached: with `LLMAgent` that is one more blocking, paid call for each prompt past ten messages. If the
call fails, the prompt holds the count and a WARN says why. Either way system messages stay verbatim,
and a tight budget drops the oldest of the last ten first.

Lookup by name at runtime:

```java
ContextWindowStrategy strategy = ContextWindowStrategies.forName("sliding");
```

### Custom strategy

Implement the `ContextWindowStrategy` interface:

```java
public class ImportanceStrategy implements ContextWindowStrategy {
    @Override
    public List<LLMMessage> selectMessages(List<LLMMessage> all, int maxTokens, TokenEstimator est) {
        // custom selection logic
    }

    @Override
    public String getName() { return "importance"; }
}
```

### ModelTokenLimits

`ModelTokenLimits` is the registry the memory manager reads a model's context window from. It
starts empty: the application registers the model it uses.

```java
ModelTokenLimits.getLimit("qwen3:14b");          // DEFAULT_LIMIT (4096) until registered
ModelTokenLimits.register("qwen3:14b", 40_960);  // the context length `ollama show` reports
ModelTokenLimits.getLimit("qwen3:14b");          // 40_960
```

A name resolves by prefix as well, so `"qwen3"` covers every `qwen3:` tag. That is also why no
catalogue ships with the adapters: up to 0.42.0 they registered 77 model ids, and an old
entry such as `"gemma"` gave `gemma4:31b` 8,192 tokens without a warning.

A model not registered here does not fail — it silently gets `DEFAULT_LIMIT` (4,096 tokens),
which can be far smaller than the model's real window and trims conversation history much
earlier than necessary. `SimpleTokenEstimator` logs one warning per unrecognised model name the
first time it is asked for that model's context window, naming the `register` call that fixes
it; register the real limit once and the warning does not repeat.

A model is named by its string id (`LLMRequest.builder().model("qwen3:14b")`), and each provider's
`getDefaultModel()` names the one used when none is given: the provider's `modelName`. Up to 0.42.0 each provider also had a `Models`
enum; it was removed in 0.43.0, because a public enum of model constants goes stale the day the
vendor ships a model it does not list, and removing a retired constant breaks the API.
`getAvailableModels()` is not a live query against the provider's API: since 0.43.0 it returns
only that model, and any other model can still be requested by name.

### Injecting LLMMemoryManager into the runtime

Register it via `AgenorRuntime.builder()` so that it is automatically injected into `LLMAgent` instances:

```java
var memory = new DefaultLLMMemoryManager(
    new InMemoryStore(),
    new SimpleTokenEstimator(),
    "shared-memory"
);

var runtime = AgenorRuntime.builder()
    .scanPackage("com.example.agents")
    .llmMemoryManager(memory)
    .build();
```

Alternatively, set it directly on a specific agent:

```java
mySupportAgent.setLLMMemoryManager(memory);
```

---

## Error Handling (LLMException)

`LLMException` carries an `ErrorType` a caller can branch on, and every bundled adapter —
OpenAI, Anthropic and Ollama — now populates it: `chat()` and `chatStream()` both classify
whatever the underlying client threw before the caller ever sees it, walking the whole cause
chain rather than only the outermost frame. `getStatusCode()` and `isRetryable()` are populated
too, from the same classification.

Two values cannot come from classification and stay `UNKNOWN` on every adapter:
`QUOTA_EXCEEDED` has no distinct signal from `RATE_LIMIT` in the client libraries these adapters
build on, and `CONTEXT_LENGTH_EXCEEDED` has no matching exception type at all — both would need
guessing from a provider's message text, which is not done here. A caller that distinguishes
quota exhaustion from ordinary rate limiting still has to read the message.

```java
provider.chat(request).exceptionally(ex -> {
    Throwable cause = ex instanceof CompletionException ? ex.getCause() : ex;

    if (cause instanceof LLMException llmEx) {
        switch (llmEx.getErrorType()) {
            case RATE_LIMIT -> {
                log.warn("Rate limit hit on {}", llmEx.getProvider());
                // Schedule retry with exponential backoff
            }
            case AUTHENTICATION -> {
                log.error("Invalid API key for provider: {}", llmEx.getProvider());
            }
            case MODEL_NOT_FOUND -> {
                log.error("Model {} not found on {}", llmEx.getModel(), llmEx.getProvider());
                // Ollama: run `ollama pull <model>` first
            }
            case NETWORK -> {
                log.warn("Network error, retrying...");
                // Retry around the call
            }
            default -> log.error("LLM error [{}]: {}", llmEx.getErrorType(), llmEx.getMessage());
        }
    }
    return null;
});
```

### Full ErrorType enum

`INVALID_REQUEST`, `AUTHENTICATION`, `RATE_LIMIT`, `QUOTA_EXCEEDED`, `MODEL_NOT_FOUND`, `NETWORK`, `PARSE_ERROR`, `SERVER_ERROR`, `CONTEXT_LENGTH_EXCEEDED`, `CONTENT_FILTERED`, `UNSUPPORTED_OPERATION`, `UNKNOWN`.

### Retry pattern

`isRetryable()` is the retry decision already made — it comes from the same classification as
`ErrorType`, not from re-deriving it per type: a `RATE_LIMIT`, a 5xx `SERVER_ERROR` or a
`NETWORK` failure is retryable, an `AUTHENTICATION` failure or a plain 4xx is not. A daemon
that is not running, such as a stopped Ollama, is `NETWORK` and retryable. One `NETWORK` case is
not: a host that does not resolve, which LangChain4j reports as a configuration error.

The exception reaches you after the LangChain4j client has made its own attempts. Agenor does
not set `maxRetries`, so the client's default applies, and they show only as `WARN` lines in
the log. Your retry is a second layer on top: space it in seconds or minutes, not milliseconds.
Wrap the provider call in a
resilience library — Resilience4j and Failsafe both take a predicate over the thrown exception —
and let it own the back-off:

```java
boolean worthRetrying(Throwable t) {
    return t instanceof LLMException llmEx && llmEx.isRetryable();
}
```

---

## Provider Configuration Reference

### OpenAI builder options

| Method | Default | Description |
|--------|---------|-------------|
| `apiKey(String)` | — | Required. `OPENAI_API_KEY` |
| `modelName(String)` | — | Required. Model identifier |
| `baseUrl(String)` | OpenAI default | Custom endpoint |
| `temperature(Double)` | unset | 0.0–2.0. Left unset, none is sent and the model's own default applies. Some models refuse the parameter with HTTP 400, among them Claude 4.7 and later |
| `maxTokens(Integer)` | `2000` | Max output tokens |
| `timeout(Duration)` | `60s` | Request timeout |
| `logRequests(boolean)` | `false` | Log request payload |
| `logResponses(boolean)` | `false` | Log response payload |

Name a model by its string id; see [ModelTokenLimits](#modeltokenlimits) for what `getAvailableModels()` does and does not return.

### Anthropic builder options

Same fields, except that `maxTokens` defaults to `4096`.

Name a model by its string id; see [ModelTokenLimits](#modeltokenlimits) for what `getAvailableModels()` does and does not return.

### Ollama builder options

| Method | Default | Description |
|--------|---------|-------------|
| `baseUrl(String)` | `http://localhost:11434` | Ollama server URL |
| `modelName(String)` | — | Required. Local model name, as `ollama list` shows it |
| `temperature(Double)` | unset | Left unset, the model's own default applies, which differs from model to model. Set it when results must be compared |
| `timeout(Duration)` | `5m` | Longer for large local models |
| `logRequests/logResponses` | `false` | |

No API key required. Streaming is supported.

#### Ollama options through `additionalParameters`

The options the common request shape does not name travel in `LLMRequest.additionalParameters`,
under Ollama's own key names, so a value read in Ollama's documentation is written unchanged:

```java
LLMRequest request = LLMRequest.builder()
    .userMessage(prompt)
    .temperature(0.0)
    .additionalParameters(Map.of(
        "num_ctx", 16_384,   // context window for this request
        "seed", 42,          // repeatable sampling
        "think", false))     // a thinking model answers without reasoning first
    .build();
```

| Key | Type | What it does |
|-----|------|--------------|
| `num_ctx` | integer | The context window Ollama allocates for the request |
| `seed` | integer | Sampling seed |
| `think` | boolean | Turns a thinking model's reasoning on or off |
| `keep_alive` | integer, seconds | How long the model stays loaded afterwards |
| `top_k`, `repeat_last_n` | integer | Sampling options |
| `repeat_penalty`, `min_p` | number | Sampling options |

A value of the wrong type fails the request with an `LLMException` naming the key. Any other key
is left out, with one warning per key: LangChain4j's Ollama client takes each option through a
typed setter and has no pass-through map, so only these keys can reach Ollama. Up to 0.42.0 the
whole map was dropped without a warning.

**`num_ctx` is not `ModelTokenLimits`.** Registering a window in
[ModelTokenLimits](#modeltokenlimits) sizes Agenor's memory budget; it does not tell Ollama to
allocate that window. Without `num_ctx`, Ollama uses its server default, and a prompt longer than
that is truncated from the start with no error returned to the client. When a prompt can grow, as
a conversation history does, set `num_ctx` to at least the limit registered for the model, and
compare `LLMResponse.usage().promptTokens()` with it: a count stuck at the window is the sign of
truncation.

---

## Testing

`ScriptedLLMProvider`, in `agenor-runtime-llm`, answers from a script instead of a model. It is
held to the same contract test as the three shipped providers: it answers with the model the
request names, streams, and estimates token usage. Replies come from a queue in order, then from
a function of the request once the queue is empty, and every request is recorded:

```java
ScriptedLLMProvider llm = ScriptedLLMProvider.create()
        .replyCalls(FunctionCall.of("get_weather", "{\"location\": \"London\"}"))
        .reply("It is 17°C in London.");

// ... the agent under test asks, runs get_weather, and asks again with the result ...

assertThat(llm.requests()).hasSize(2);
assertThat(llm.requests().get(1).messages()).anyMatch(LLMMessage::isFunction);
```

A reply can depend on what the agent sent, and a failure can be one-off or last:

```java
llm.orElse(req -> req.messages().get(0).content().startsWith("Classify") ? "technical" : "draft");

llm.fail(LLMException.rateLimit("OpenAI", "slow down"));                           // the next call only
llm.orElse(req -> { throw LLMException.networkError("Ollama", "down", null); });   // every call from now on
```

With nothing queued and no `orElse`, a call fails and names the request that had no reply. When
one provider is shared by the agents of a running system, `reset()` clears the queue, the
recorded requests and the `orElse` between tests.

`chatStream()` takes from the same queue and delivers the text word by word. A queued function
call fails the stream instead, with the same `LLMException` the real providers give.

**Mockito or this.** For a unit test of one class that calls `chat()` once, a Mockito mock is
fine. `ScriptedLLMProvider` is for the case Mockito writes badly: a real agent, on a real
transport, whose next request depends on what the last reply made it do. A tool loop is that
case.

---

## See Also

- [Agent Development Guide](agent-development.md) — LLMAgent lifecycle and behaviors
- [Architecture Guide](architecture.md) — module overview and concurrency model
- [Dialogue Protocol](dialog-protocol.md) — A2A and structured agent communication
- `agenor-examples/README.md` — runnable LLM examples
