# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Fixed

- **BREAKING: the future a `@DialogueHandler` returns is waited for.** It was ignored: the message
  counted as handled when the method returned, and a later failure was not redelivered, dead-lettered
  or logged, on any transport. It is now treated as an `@AgenorMessageHandler`'s is. The work also
  counts against `maxConcurrentHandlers`, and an orderly stop waits for it, up to five seconds. See
  ADR-033, amendment 2027-01-01.
  Migration: a handler that returns `void` is unaffected. On Redis, one that returns a chain waiting
  for a reply from an agent on another node now times out: make it `void` and answer from the chain,
  as `docs/adapters/redis.md` § One loop per node shows.

- **A handler that throws an `Error` no longer stops its Redis node.** The mailbox and both
  dispatchers caught `Exception` only. After an `Error`, such as a class missing at runtime, in a
  `@DialogueHandler` or `onDirectMessage()`, the loop that reads for the node waited for good, and no
  agent there received another message. In a handler subscribed on the dispatcher it ended the loop.
  In memory the message was lost. It is now a failed handler like any other: redelivered where the
  transport does that, then dead-lettered.

- **A behavior no longer waits for the common `ForkJoinPool`.** Its action ran there, whatever the
  size of the scheduler, so anything else blocking that pool kept behaviors from starting. It now has
  platform threads of its own, and a behavior is registered on the caller's thread. An MCP client
  built without an executor waits for the server on virtual threads, and no longer holds that pool.
  Over HTTP the answer still passes through it, inside the JDK's `HttpClient`. The children of a
  `ParallelBehavior` all run at once: a hundred that block take a hundred threads.

- **`agenor.scheduler.threadPoolSize` has an effect.** The runtime ignored it and always used four
  threads. It now uses the configured number, 10 by default as documented, so an application that does
  not set it runs up to ten behaviors at once instead of four. A negative value is refused at
  startup.

## [0.44.0] - 2026-12-27

### Removed

- **BREAKING: the LLM providers and the Spring Boot starter have no default model.** A vendor retires
  a hosted model, and the default of a published version stops answering with it: OpenAI shuts down
  `gpt-4o` and `gpt-4o-mini`, the two defaults here, on 2027-01-14. Building a provider without a
  model name now fails at once, and so does starting an application without `agenor.llm.model`. No
  context window is registered either: a model you do not register gets a budget of 4,096 tokens,
  with a warning. The examples keep a default for local Ollama only.
  Migration: call `modelName(...)` on the builder or set `agenor.llm.model`, and register the window
  with `ModelTokenLimits.register(model, tokens)` if an agent uses LLM memory. Version 0.43.0 accepts
  all three already.

### Added

- **`LLMMessage.functionError(call, reason)` builds the result of a call that failed.** `isError()`
  tells it from an ordinary result. `ToolLoop` uses it for a tool that fails and for one that was not
  offered.

- **`McpClientFactory.fromStreamableHttp(url)` reaches a current remote MCP server.** Streamable HTTP
  is the remote transport of the MCP protocol since revision 2025-03-26, and Agenor offered only the
  one it replaced. A variant takes an executor and telemetry. After a server restarts, the next call
  fails and the one after it succeeds. See `docs/adapters/mcp.md` and ADR-013, amendment 2026-12-23.

- **`ToolLoop` runs the function calls a model asks for, until it answers.** It takes the provider,
  the functions and an executor such as `McpFunctionAdapter::execute`. Past 5 rounds, a limit you can
  change, the turn fails with `RoundsExceededException`; a tool that fails becomes a result the model
  reads; a tool that was not offered is refused. It writes to no memory and returns the messages of
  the turn. Three hand-written loops had met the need; `AIAssistantAgent` and `McpExample` now use it.
  See ADR-007, amendment 2026-12-21, and `docs/llm-integration.md`.

### Deprecated

- **`McpClientFactory.fromSse`, for removal in 0.46.0.** The MCP protocol and its Java SDK have both
  deprecated the HTTP+SSE transport. Use `fromStreamableHttp` with the server's Streamable HTTP
  endpoint. `fromSse` also ignores the path of its URL and always connects to `/sse`.

### Changed

- **BREAKING: `LLMMessage` has a sixth record component, `isError`.** It changes the canonical
  constructor and every record pattern over `LLMMessage`; the factory methods keep their signatures.
  See ADR-007, amendment 2026-12-24.
  Migration: a direct `new LLMMessage(...)` passes `false` as the sixth argument, and a record
  pattern takes one more component.

- **The MCP adapter is built on the MCP Java SDK 2.2.1.** It was on 1.0.0. An application that pins
  SDK 1.x, or uses its types directly, has to move to 2.x too. The SDK asks for `reactor-core` 3.9.0:
  with Lettuce on the classpath, pin it as `docs/adapters/redis.md` shows.

- **The web console runs on Jetty 12.1.** Jetty 11 reached end of life in January 2025. Events now go
  to each browser without waiting for it to read them, up to 1024 frames waiting; past that, further
  events for that browser are dropped and logged. An application that puts `agenor-tools` beside its
  own Jetty 11 has to move too: the servlet classes are now in `org.eclipse.jetty.ee10`. `slf4j` goes
  to 2.0.20, which Jetty asks for.

- **The Spring Boot starter is built on Spring Boot 4.2.1.** Free support for 4.0 ends on
  2026-12-31. Your application keeps the Boot version it declares. Under
  `spring-boot-starter-parent` 4.2 you still set Jackson back to 2.22, and no longer Lettuce; with
  JDBC persistence, Boot now manages Flyway 12.

### Fixed

- **The OpenAI and Anthropic providers send no temperature unless you set one.** Both sent 0.7 in
  every request, and Claude 4.7 and later models answer HTTP 400 to it, so no call to them went
  through. `SummarizationStrategy` no longer asks for 0.3, and the examples set none. A model now
  applies its own default: call `temperature(0.7)` on the builder to keep the old value, on a model
  that accepts it.

- **An MCP tool result the server marks `isError` is no longer an ordinary result.**
  `McpFunctionAdapter` dropped the flag, so an application could not tell a refused call from a good
  one. `LLMMessage.isError()` now carries it, also for malformed arguments, and the Anthropic adapter
  sends it as `is_error`. OpenAI and Ollama have no field for it: there the model reads the text, as
  before. See `docs/adapters/mcp.md`.

- **An MCP tool result with only `structuredContent` reaches the model.** It arrived as an empty
  string, with no warning. The model now reads it as JSON when the rest of the result is empty.

- **An MCP tool result says when it held something that is not text.** Images, audio, links and
  embedded resources were dropped without a trace, so the model read "Here are 2 resource links" and
  no link. The text of an embedded resource now reaches the model; anything else becomes one line
  with its type and its name, URI or media type, and a WARN names the tool. The content itself is
  still not carried. See `docs/adapters/mcp.md`.

- **`AIAssistantAgent` drops whole turns from its history.** It removed messages one at a time, so
  past 20 it could keep a function's result without its call, which OpenAI and Anthropic refuse. A
  turn that fails now leaves nothing in the history. This is a change to an example.

- **A trimmed conversation history keeps a function call and its results together.** The three
  context window strategies chose message by message, and `SLIDING`, the default, scores a call
  above its result, so a tight budget kept the call and dropped the result; `FIXED` and
  `SUMMARIZED` could do the reverse, as could `summarizeOldMessages`. Anthropic and OpenAI refuse
  such a request. An exchange is now kept or dropped whole, so `summarizeOldMessages(n)` may take
  a few more than `n`. `SLIDING` also put two equal messages next to each other, out of their
  place. `ToolExchangeWindowTest` is red on the old code for each.

- **`SimpleTokenEstimator` counts every function call of a message.** It counted the first one only,
  so a message asking for several tools looked smaller than it was, and a trimmed history could
  exceed its token budget. Each call now adds its name, its arguments and the overhead of 10 tokens.

- **Auto-summarization waits for enough messages instead of logging an error.** `LLMAgent` asked for
  a summary whenever the threshold was passed. With fewer messages than
  `configureAutoSummarization` asks for, as right after a summary, each new message logged
  `Failed to auto-summarize conversation` at ERROR. It is now one DEBUG line; any other failure is
  still an ERROR. The line that announced each attempt moves from INFO to DEBUG too.

## [0.43.0] - 2026-12-17

### Changed

- **ADR-024 no longer names polling as a way to propagate a decision.** It said that without
  Postgres, polling `getPendingRequests()` carries decisions across nodes. Nothing polls, and it
  could not: the method returns only pending requests, so a decided one is never in it. A dated
  amendment corrects both sentences and records why, with `NOTIFY`, a decision no node waits for
  is logged only at DEBUG. No decision changed.

- **BREAKING: the adapters no longer ship a catalogue of model context windows.** Each registered
  77 model ids in `ModelTokenLimits`, last refreshed months ago, and a name resolves by prefix, so
  an old entry gave a newer model the wrong window without a warning: `gemma4:31b` got 8,192
  tokens from `"gemma"`. Each adapter now registers its default model only, and the Spring Boot
  starter its three defaults; `getAvailableModels()` returns the default model. Any other model
  gets 4,096 tokens and the warning that names the fix.
  Migration: register each model you use, once at startup:
  `ModelTokenLimits.register("gpt-4.1", 1_000_000)`.

- **BREAKING: `LLMMemoryManager.remember` stores under `agent:<agentId>:<key>`, not under the key as
  given.** The runtime gives one `MemoryStore` to every agent, so two agents that remembered
  `"user-name"` wrote one entry: the second replaced the first and became its `ownerId`, and the
  first agent's `retrieveRelevantContext`, which searches by `ownerId`, no longer found it. Nothing
  logged it. `BaseAgent`'s helpers already used that namespace; the LLM path skipped it.
  Migration: code that reads a remembered entry straight from the store asks for
  `"agent:" + agentId + ":user-name"`. `retrieveRelevantContext` needs no change.

- **BREAKING: `BaseAgent.shareMemory` refuses to replace a shared entry another agent owns.**
  It wrote `shared:<key>` without reading it, so any agent using the same key replaced the
  entry, became its owner and set its own `sharedWith`: the owner could no longer read its own
  entry and the reader silently got the other agent's value. The call now fails with
  `MemoryException` `ACCESS_DENIED`, which no code threw until now. The read and the write run
  under one lock per key, so two agents sharing a new key at once cannot both win. The lock is
  per process: a store shared by several processes would need a conditional write, which
  `MemoryStore` does not offer.
  Migration: give each writer its own key, such as `"<agentId>:plan"`.

### Removed

- **BREAKING: the ten deprecations scheduled for 0.43.0 are removed.** Each line names what
  replaces it:
  - `OpenAIProvider.Models`, `AnthropicProvider.Models`, `OllamaProvider.Models`, and the
    builders' `modelName(Models)`: the model's string id, `modelName("gpt-4.1")`.
  - `LLMMessage.function(String, String)`: `LLMMessage.function(FunctionCall, String)`.
  - `LLMResponse.isComplete()` and `StreamingChunk.isComplete()`: `"stop".equals(finishReason())`.
  - `DialogueA2AConverter.mapPerformativeToTaskState`: nothing; an `AgentExecutor` ends a task
    through `TaskUpdater`, as `AgenorAgentExecutor` does.
  - `AgentFactory.scanForAgents`: `AgentScanner.scanForAgents`.
  - Both `BaseAgent.requestFrom`: `DialogueCapability.request(target, content, timeout)`, answered
    from a `@DialogueHandler`. It runs on Redis, where `requestFrom` failed at once.

  Migration: replace each with what its line names, as each deprecation note in 0.42.0 said.

- **BREAKING: a Flyway location from 0.37.0 or earlier is refused.** Since 0.38.0,
  `classpath:db/migration/agenor-directory` and `classpath:db/migration/agenor-hitl` were moved
  to `db/agenor/` with a warning. They now throw `IllegalArgumentException` naming the new
  location, rather than migrating from a path Flyway would resolve to nothing, creating no tables.
  Migration: pass `classpath:db/agenor/directory` and `classpath:db/agenor/hitl`.

- **BREAKING: `agenor config` and `agenor stop --force` are removed.** `config` validated an
  `agenor.yaml` that nothing in the framework reads, by checking that it contained `agenor:`;
  `--force` sent a parameter the console never read. picocli now rejects both with exit code 2.
  Migration: drop them from scripts; configure the runtime in code or through the Spring Boot
  starter.

### Fixed

- **`getDefaultModel()` returns the model the provider was built with.** The OpenAI, Anthropic and
  Ollama adapters returned their class default whatever `modelName` said, so code that copied it
  into a request, as `McpExample` and `CustomerSupportExample` do, called that model instead: with
  `OLLAMA_MODEL` set, the example still asked for `llama3.2`. `getAvailableModels()` returns the
  same configured model. A provider built without `modelName` reports what it did before.

- **A custom critique prompt is followed by the task and the output.** `DefaultReflectionStrategy`
  sent `ReflectionConfig.critiquePrompt` alone, so the model never saw what it was asked to
  critique, and the score it returned still decided `shouldRevise`. The task and the output now
  follow the custom text, in the form the default prompt uses; the text is not a template, so a
  `%` in it is sent as written. A prompt that already carried the output now sends it twice:
  keep only the instructions in it. `ReflectionConfig`'s Javadoc also says that nothing in the
  framework reads `maxIterations`: `critique` makes one critique, and the value bounds the
  caller's loop, as its example now shows.

- **`docs/memory.md` says that `MemoryStore` applies no access control.** The page said access
  "is controlled by the `sharedWith` set", and a reader could take `ownerId` and `sharedWith` for
  permissions. The store keeps both and checks neither; `recallShared` and `shareMemory` are the
  only checks, and since every agent gets the same store, a subclass using `memoryStore` reaches
  any agent's entries. A new section says so, as do the Javadoc of `MemoryStore` and
  `MemoryEntry`.

- **The memory API documents its validation rules.** Blank content is refused with
  `IllegalArgumentException` when the entry is built, which neither `MemoryEntry` nor
  `rememberShort`, `rememberLong` and `shareMemory` said. `MemoryStore` promised
  `IllegalArgumentException` for an invalid key; `InMemoryStore` throws nothing and fails the
  future with `MemoryException` `VALIDATION_ERROR`, also for a key over 255 characters, a limit
  no page named. The Javadoc and `docs/memory.md` now say so, and the page's `validationError`
  example no longer suggests it is the error for blank content. No behaviour changed.

- **`LLMMemoryManager` names the exceptions its implementation throws.** Its Javadoc promised
  `IllegalArgumentException` for a null argument to `addMessage`, `addMessages`,
  `getConversationHistory`, `remember` and `retrieveRelevantContext`; `DefaultLLMMemoryManager`
  throws `NullPointerException`, and refuses a blank key, content or query with
  `IllegalArgumentException`, which no page said. `summarizeOldMessages` listed
  `IllegalStateException` as thrown: it fails the future. No behaviour changed.

- **BREAKING: `BaseAgent`'s memory methods refuse a null or blank key.** They prefix the key with
  `agent:<agentId>:` or `shared:`, so the store never saw a blank one: `rememberShort("", …)`
  stored under `agent:<agentId>:`, and a null key under `agent:<agentId>:null`, without a
  warning. `rememberShort`, `rememberLong`, `shareMemory`, `recall`, `recallShared` and `forget`
  now throw `NullPointerException` for a null key and `IllegalArgumentException` for a blank one,
  from the call, before the store is called.
  Migration: give each entry a non-blank key; one stored under a blank or null key is still in
  the store, under the full prefixed key.

- **Ollama receives `num_ctx`, `seed`, `think` and the other options it takes.** The adapter
  dropped `LLMRequest.additionalParameters` without a warning, so a request could not set the
  context window, and Ollama truncated a longer prompt from the start, returning no error. It
  now maps `num_ctx`, `seed`, `think`, `keep_alive`, `top_k`, `repeat_last_n`, `repeat_penalty`
  and `min_p`, under Ollama's own names, on `chat` and `chatStream`. A wrong type fails the
  request naming the key; another key is left out with one warning. `ModelTokenLimits` still
  sizes only Agenor's budget, as `docs/llm-integration.md` now says. That page also gave `0.7`
  as Ollama's default temperature: the adapter leaves it unset.

- **BREAKING: a CLI command that fails exits 1.** Every command but `watch` printed `Error:` and
  exited 0, so a script could not tell a failure from a success, and `watch` called
  `System.exit(1)` from inside the command. `agenor health` also exits 1 when the runtime is not
  `UP`. `BaseCommand` is a `Callable<Integer>` instead of a `Runnable`.
  Migration: a command built on `BaseCommand` implements `call()` and returns its exit code.

- **`autoDiscovery: false` turns package scanning off, as documented.** The runtime scanned
  whenever packages were listed and never read the flag, which only fed a startup warning:
  `autoDiscovery is enabled but no scanPackages configured`. That warning went to every
  application that registers its agents itself, the Spring Boot starter's included, since the
  flag defaults to `true`. The scan now runs when the flag is on and packages are listed; the
  warning is gone. A configuration that sets the flag to `false` and lists packages stops
  discovering agents in them: remove the flag, or set it to `true`, to keep them.

- **A dialogue request whose sender has stopped waiting is dead-lettered, not handled.** On Redis
  a `request`, `query` or call for proposals that waited while its node was down ran when the
  node came back, after its sender's `TimeoutException`; an A2A task ran after the client was
  told `failed`, twice if the client retried. Each now carries its deadline,
  `DialogueMessage.DEADLINE_HEADER`, written through `toMessage(Instant)`; the receiving
  `DialogueCapability` records one past it in the agent's dead-letter queue, which
  `BaseAgent.setDeadLetterQueue` receives from the runtime. Two clocks are compared, so node
  skew moves the deadline. `RequestDeadlineRedisIT` restarts a node between the timeout and the
  delivery.

- **With Redis, the Spring Boot starter hands the runtime its dead-letter stream.** Only the
  dispatcher was handed over, so `runtime.getDeadLetterQueue()` and the console's
  `/api/deadletters` read an empty in-memory buffer while the Redis stream filled.

- **A registered `MessageSnifferAgent` starts with the runtime, so the console shows traffic.**
  It was annotated `autoStart = false`: a sniffer registered through `SnifferSupport.register`,
  or as `CLIExample` registers it, stayed stopped, and `/api/messages`, `/api/conversations` and
  the live stream showed nothing on any transport. Its tests started it by hand. The live stream
  also dropped every dialogue message, because `WebSocketHandler` built the event with `Map.of`,
  which rejects the null topic.

- **On Redis the console captures from telemetry, without payload.** The sniffer and
  `ScenarioRunner` subscribe through `FilterableSubscriber`, which only the in-memory dispatcher
  implements. Given a `MessageCaptureTelemetry` (new, `agenor-tools`) as the telemetry of the
  runtime and of the Redis factory, both fall back to the `message.receive` and `agent.receive`
  spans, which now also carry `message.receiver` and `conversation.id`. Partial by nature: no
  payload, this node only, once per message. A topic message never reaches the mailbox, which
  `docs/observability.md` claimed it did. `ConsoleCaptureRedisIT` is red without the fallback.

- **Invalid input to `embedAll` fails the future as every other embedding failure does.** An
  empty list, `null` or a blank text completed it with the bare `EmbeddingException`, while a
  provider error arrived as the cause of a `CompletionException`. The check that
  `docs/knowledge.md` and the `EmbeddingException` Javadoc show, `ex.getCause() instanceof
  EmbeddingException` inside `exceptionally`, missed the first kind. The provider tests call
  `join()`, which wraps both alike; `EmbeddingFailureShapeTest` reads the future as a caller does.

- **Processes that start together on an empty PostgreSQL or MySQL database all come up.** One
  created Agenor's history table; another, which had found none a moment before, then saw a
  schema no longer empty and tried to baseline that table, and failed with `Unable to baseline
  schema history table ... as it already exists, and is empty`. Without an orchestrator to restart
  it, that process stayed down. A migration that fails after the history table has appeared now
  runs once more, and waits on Flyway's lock. H2 has no lock that holds on an empty database, and
  the docs say so. `SharedDatabaseMigrationIT` and its MySQL twin start four processes together,
  twenty times; both are red without the change.

- **The starter page no longer says `spring.flyway.*` needs no setting when processes share a
  database.** It holds for one process, where Agenor migrates after Boot's Flyway. When another
  process has created Agenor's tables first, Boot's Flyway refuses the schema with `Found
  non-empty schema(s) "public" but no schema history table`, and the application does not start.
  The starter and JDBC directory pages now give `spring.flyway.baseline-on-migrate: true` and
  `spring.flyway.baseline-version: 0`. `AgenorBootFlywayCoexistenceTest` and
  `StarterBootFlywayPostgresIT` start an application after another process, with and without them.

- **`McpExample`'s LLM round-trip stops after five tool rounds.** Its loop ran while the model
  asked for tools, with no bound, so a model that kept calling `list_directory` kept it running.
  It now stops at five rounds and says so, as `AIAssistantAgent` does. Like that one, this is a
  loop in the example, not a tool loop in the framework: issue #7 records the two.
  `McpExampleTest` is red on the unbounded loop.


## [0.42.0] - 2026-11-23

### Added

- **The runtime logs its version at startup, and warns when Agenor modules come from different
  releases.** Every Agenor jar now declares `Implementation-Title` and `Implementation-Version`,
  and `AgenorRuntime` reads them: `Starting Agenor Runtime 0.42.0...`. A resolved optional module
  whose jar declares another version, or none (any release before this one), gets one WARN naming
  it; importing `agenor-bom` keeps them aligned. Run from compiled classes rather than a jar, the
  version is reported as unknown.

### Changed

- **`1.0.0` is no longer a goal, and the version stays `0.x`.** Agenor is now a learning lab
  rather than a library looking for production users, and ADR-025 §D3 is amended a third time:
  the promotion criteria are retired with nothing in their place. A minor release may still break
  a public type, and `CHANGELOG.md` still marks every break `BREAKING` with a `Migration:` line.
  `SECURITY.md` listed only `1.0.x` as supported; it now names the latest `0.x` minor.

- **The README says what Agenor is now: a lab for learning how multi-agent systems work, and how
  they break.** It opens with the learning path, then where the articles are and three
  applications in their own repositories. A new section says what Agenor is not. The features
  list, which still named behavior types removed in 0.30.0, is gone, and a table replaces nine
  per-module snippets. The documentation home says the same, and CONTRIBUTING says which
  contributions fit a lab.

- **The examples README lists every runnable example**, nine of which were missing, among them
  guardrails, MCP, observability and both HITL examples. A new Level 7 holds the ones that run
  across processes, over Redis or a database, and each level names the guide to read. It is now
  the only list of the path: the main README points to it instead of repeating it.

- **Six ADRs stop describing what the tree does not have.** ADR-006 promised YAML overrides of
  annotation values that were never built; ADR-012 placed a removed `ReflectionBehavior` in the
  wrong module; ADR-016 still described Spring Boot 3.5.x in places; ADR-007 and ADR-017 named
  `MessageService` and a `Models` snippet that no longer compiles; ADR-013 deferred Streamable
  HTTP until servers adopted it, which they have. Each carries a dated amendment or scoped note;
  no decision changed.

### Fixed

- **`docs/message-filtering.md` says that `subscribeFiltered` works in memory only.** Every
  example cast `getMessageDispatcher()` to `FilterableSubscriber`, which on Redis throws
  `ClassCastException` when the agent starts, and nothing on the page said so. It now opens with
  the limit and shows a filter applied in a handler subscribed by exact topic, which runs on both
  transports; topic patterns remain in memory only.

- **The MCP page and `McpClientFactory` say that `fromSse` is the legacy transport.** A current
  remote MCP server speaks Streamable HTTP, which Agenor does not offer; pointed at one, `fromSse`
  fails after about 20 seconds without naming the transport. Both now say so.

- **A Redis node runs one consumer loop again when its agents start together.** While the node's
  subscribe waited on the broker, the `ForkJoinPool` worker running it could start another agent
  on the same thread, which re-entered the lock and opened a second loop on the node stream. Two
  loops broke ADR-033: a handler holding the loop no longer held back its neighbours, and messages
  to one node were handled in parallel and out of order. The second call now leaves the first to
  finish.

- **`PersistenceManager.stop()` no longer lets a periodic save overwrite the final one.** A
  scheduled save handed its write to another thread and returned, so a write captured earlier
  could finish after `stop()` or `unregisterAgent()` had saved the final state, replacing it with
  an older one, and `stop()` returned while files were still being written. Each scheduled write
  now completes under a per-agent lock that the final save takes too.

- **`agenor --version` prints the version of the installed CLI.** It had printed `0.4.0`, written
  into the source, since that release; it now reads the jar's manifest.

### Deprecated

- **`BaseAgent.requestFrom`, both overloads, for removal in 0.43.0.** It needs a dispatcher that
  is a `FilterableSubscriber`, so on Redis it fails at once with `UnsupportedOperationException`,
  and nothing outside its own test called it. Use `DialogueCapability.request`, which runs on every
  transport; the target answers from a `@DialogueHandler`. `forRemoval` goes from 8 to 10.

- **Every removal dated `1.0.0` now names `0.43.0`.** A release that will not come would never
  make them due, so `api-census.sh --check` could not flag them. The ten deprecations are the
  `Models` enums of the three LLM providers, `LLMMessage.function(String, String)`,
  `DialogueA2AConverter.mapPerformativeToTaskState`, `AgentFactory.scanForAgents`,
  `LLMResponse.isComplete()`, `StreamingChunk.isComplete()` and both `BaseAgent.requestFrom`; the
  fallback for the Flyway locations used up to 0.37.0 moves with them. Nothing is removed in this
  release.

## [0.41.0] - 2026-11-13

### Changed

- **BREAKING: An agent handles nothing addressed to it until `onStart()` and its start hooks have
  returned.** The mailbox routed from the moment it subscribed, before `DialogueCapability` attached
  from a start hook, so a dialogue message arriving meanwhile went to `onDirectMessage`, was
  ignored, and on Redis acknowledged: with a JDBC directory, on every start. It now reaches its
  `@DialogueHandler`, and an agent that fails to start releases its subscription.
  Migration: a request arriving during a slow `onStart()` is answered after it, and may time out;
  move long work into a `ONE_SHOT` behavior. Neither may wait for one of the agent's own messages:
  on Redis, a `sendTo` to itself blocks the start.

- **BREAKING: `OllamaProvider.chatStream` offers a request's functions to the model.** It left them
  off with a WARN, so the model could answer without a tool it needed, in text that read as an
  answer. It now offers them as OpenAI and Anthropic do, and a reply that calls one fails the
  stream (see Fixed).
  Migration: a streamed request with functions to a model without tool support now fails with
  `INVALID_REQUEST`, as `chat()` already did; drop the functions from a request you stream.

- **BREAKING: OpenAI and Anthropic spell a finish reason as the other providers do.** They passed
  LangChain4j's enum name through (`STOP`, `LENGTH`, `TOOL_EXECUTION`), so `wasTruncated()` and
  `wasFiltered()` were always false on them, and code comparing the string worked on Ollama and
  under `ScriptedLLMProvider` but not in production. Every provider now reports `stop`, `length`,
  `tool_calls`, `content_filter` or `other`, and a stream's final chunk always carries one: on
  Ollama a response naming none left it without, so `isLast()` never saw the stream end.
  Migration: compare with the lower-case spelling.

### Added

- **`agenor.messaging.redis.node-id` fixes a starter-built node's id across restarts.** The
  starter took a new UUID at every start, so what a node left in its stream was never read again
  and its requesters timed out: the fix that returns pending entries on restart could not reach a
  Spring Boot application. Unset, nothing changes. The id must be unique per running instance.

### Fixed

- **A function call in a streamed response fails the stream instead of vanishing.** A
  `StreamingChunk` carries text only, yet `OpenAIProvider` and `AnthropicProvider` offered a
  streamed request's functions to the model and, when it answered with a call, completed the
  stream with one empty chunk: the call was lost without an error. Now the future fails with an
  `LLMException` of type `INVALID_REQUEST`, not retryable, naming the function and saying to use
  `chat()`; text streamed before the call stays delivered, and a reply in text is unchanged.
  `ScriptedLLMProvider` already failed such a stream, with an `IllegalStateException`; it now
  throws the same `LLMException`, so a test written against it predicts production.

- **On Redis, a handler that succeeded is not run again because its `XACK` was lost.** The ack
  shared the handler's `try`, so an unreachable broker read as a failed handler: the entry was
  reclaimed, handled twice, and past `maxDeliveryAttempts` dead-lettered. Now the loop remembers
  it and acknowledges it on reclaim. A crash before the ack still redelivers.

- **On Redis, a node restarted under the same `nodeId` gets its pending entries back at once.**
  What it had read and not acknowledged before stopping came back only after
  `pendingEntriesTimeoutMs`, 30 s by default, so an application had to guess how long to wait.
  Each consumer loop now reads its own pending entries on start.

- **A dialogue handler still running at an orderly stop sends its reply.** The stop hooks ran
  before the mailbox waited for running handlers, so `DialogueCapability` had shut down and the
  reply was refused; on Redis the entry stayed pending on a departing node. The agent now stops
  taking messages and waits for its handlers first, up to 5 s, and a persistence hook saves what
  they left. Not marked BREAKING: a message arriving during a stop was never promised a handler.

- **A conversation whose participant went silent after `AGREE` no longer stays open forever.** It
  stayed `AGREED`, which the retention sweep never collects: one per participant that died holding
  work. Once its commitment is `VIOLATED`, the next sweep ends it in `TIMEOUT`, unless a
  `request()` still awaits it. A late result is still recorded and delivered.

- **A reply to a conversation the agent no longer holds opens none.** After a restart or a sweep,
  it opened one in the protocol's initial state, which no reply leaves. It still reaches the
  `@DialogueHandler`.

### Deprecated

- **`LLMResponse.isComplete()` and `StreamingChunk.isComplete()`, for removal in 1.0.0.** Nothing
  called them, and the name says more than they check: a response asking for function calls ends
  normally with `tool_calls`, and they return `false`; beside `isLast()`, the chunk's reads as "the
  stream is over". Compare `finishReason()` with `"stop"`. `forRemoval` goes from 6 to 8.

## [0.40.0] - 2026-11-06

### Changed

- **BREAKING: Health answers `DOWN` when a node cannot reach its Redis broker.** It looked only at
  the agents, which stay `RUNNING`, so a node delivering nothing read `UP` for as long as the outage
  lasted. The check is `RedisMessagingFactory.isBrokerReachable()`.
  Migration: whatever reads `/actuator/health` now sees a broker outage as a 503. A load balancer
  takes the whole application out of traffic, HTTP routes included, and a liveness probe on it
  restarts the process; the `liveness` and `readiness` groups leave it out unless told otherwise.
  `spring-boot-starter.md` § Actuator Health has how to keep either of them out of it.

- **`LLMAgent` no longer deletes messages unless asked to.** Past 5000 tokens it replaced the oldest
  messages with a sentence counting them, with no LLM call and none of their content.
  `autoSummarizeThreshold` now defaults to `0`. Migration: a long conversation now keeps every
  message, so the history grows with it, while a window still bounds what reaches the model.
  `configureAutoSummarization(5000, 10)` restores the old behaviour, ADR-010's amendment has why.
  Not marked BREAKING: deleting content nobody asked to delete was the defect.

### Fixed

- **`SummarizationStrategy` keeps system messages and the newest messages.** Past ten messages it
  summarized a system prompt with the rest, or in `SUMMARIZED` replaced it with a count, so the model
  lost it. It also filled the window from its oldest message, so a tight budget dropped what had just
  been asked. And the text of a provider failure went into the prompt. System messages now stay
  verbatim above the summary, a tight budget drops the oldest first, and a failure goes to a WARN.
  `SUMMARIZED.requiresLLM()` now answers `false`, as it has never called a model. Migration: a window
  with a system prompt holds fewer recent messages, and code branching on `requiresLLM()` sees the
  constant differently.

- **`FixedWindowStrategy` keeps system messages, as ADR-010 says it does.** It took the newest
  messages until the budget ran out, so a system prompt was the first thing a long conversation
  lost. System messages now go in first, oldest first, each in its place. Migration: a window with
  a system prompt holds fewer recent messages. `SlidingWindowStrategy` takes this path for up to five
  messages, and `SummarizationStrategy` where it falls back.

- **`SlidingWindowStrategy` stays within its token budget.** It always took the five most recent
  messages, so when those alone exceeded the budget it returned them anyway, with no room for a
  system prompt. It now takes the newest that fit, then adds older ones that fit beside them.
  Migration: under a tight budget a prompt holds fewer recent messages, and a newest message larger
  than the budget is left out, as `FixedWindowStrategy` does.

- **`summarizeOldMessages` keeps system messages, and survives concurrent writers.** It deleted the
  oldest messages whatever they were, so the first pass took a seeded system prompt with it, and no
  window could bring it back. It also threw `ConcurrentModificationException` when a handler wrote to
  the history meanwhile, despite the documented thread-safety. Migration: system messages no longer
  count towards N, so a call can now fail with "Not enough messages" where it succeeded. One summary
  now stands for all passes, counting them all.

- **A CFP participant that never answers no longer leaves a conversation open forever.**
  `callForProposals` dropped the pending reply at the deadline but left the conversation in
  `AWAITING_RESPONSE`, which the retention sweep never collects, so a manager grew by one per silent
  participant per call. It now ends in `TIMEOUT`, as `request` does. Migration: a proposal arriving
  after the deadline logs a protocol-violation WARN, and that conversation leaves
  `getActiveConversations()`; its handler still receives the proposal. One arriving after the
  retention sweep has collected it opens a new conversation that never closes.

- **With telemetry on, every call through the starter's `LLMProvider` emits an `llm.chat` span,
  whoever makes it.** Telemetry was attached at registration, to the provider an `LLMAgent` got
  through `setLLMProvider`, so an agent calling a provider it holds, or a `BaseAgent`, produced no
  span (#5). When the exporter is not `none`, the starter wraps the provider it creates from
  `agenor.llm.*` in `InstrumentedLLMProvider`. A provider you declare is yours to wrap, as
  `observability.md` § Which LLM calls produce `llm.chat` describes. Not marked BREAKING: the bean
  was always declared as `LLMProvider`, and `spring-boot-starter.md` says to inject it so; one
  injected as `OllamaProvider` or another concrete class now fails at startup.

- **`llm.model` on `llm.chat` and `llm.chat.stream` names the model that answered.** For a request
  naming no model, `InstrumentedLLMProvider` reported `getDefaultModel()`, which is each provider
  class's own default and not the model it was built with: with the starter's defaults, OpenAI
  spans said `gpt-4o` for calls to `gpt-4o-mini`, Anthropic spans `claude-sonnet-4-6` for
  `claude-haiku-4-5-20251001`. The attribute now comes from the response, or from the last chunk
  that names a model; a failed call keeps the label it had.

- **Package scanning finds agents in a Spring Boot executable jar.** Under `java -jar`,
  `AgentScanner` tried to open a `jar:nested:` URL as a file, logged one ERROR, and the runtime
  started with no agent while health answered `UP`. It now reads the jar through the URL's own
  connection and loads classes with the loader that found them.

- **A package that cannot be scanned now fails `start()` instead of finding no agent.** A package
  that does not exist still yields none, and a scan that finds nothing now logs a WARN naming the
  packages rather than an INFO. Not marked BREAKING: what fails now used to start without the
  agents it declared, with health `UP`. A resource protocol the scanner cannot read, as in a
  native image, fails the same way.

- **A Redis consumer loop recreates a consumer group the broker has lost.** A broker restarted
  without persistence left every loop failing with `NOGROUP` once a second, for good, at WARN,
  with the agents `RUNNING`, health `UP`, and sends still succeeding. The loop now recreates its
  group, logs one ERROR and reads again: a node's stream from `0`, a topic from `$`.
  `adapters/redis.md` § A broker that comes back without its data has what is lost.

- **A Redis client follows a broker recreated at a new address.** Lettuce's default resolver cached
  the address, so a reconnect went on trying the old one, past eight minutes on podman, after the
  name resolved to the new one. The client now uses the JDK's resolver, and sees the new address
  once `networkaddress.cache.ttl` (30 s by default) has passed.

- **A `HealthIndicator` of your own no longer removes Agenor's.** The starter's backed off for any
  bean of that type, so an application with one had no `Agenor` component and nothing reporting the
  runtime, its agents or the broker. It now backs off only for a bean named `AgenorHealthIndicator`
  or of that class. An indicator meant to replace it under another name now sits beside it: rename it.

### Deprecated

- **`AgentFactory.scanForAgents`, for removal in 1.0.0.** Nothing called it, and it was a copy of
  `AgentScanner` carrying the same defect. It now delegates. Use `AgentScanner.scanForAgents`.

## [0.39.0] - 2026-10-28

### Added

- **A local model can call functions: `OllamaProvider` passes them on.** It reported
  `supportsFunctionCalling()` as `false` and dropped a request's functions in silence, so no
  local model could use a tool, MCP ones included; agenor-research wrote 139 lines of its own
  provider to get there. It now does the round trip as OpenAI and Anthropic do, and gives each
  call an id, since Ollama sends none. Whether the model uses the functions depends on the model:
  one without tool support fails with `INVALID_REQUEST`. A streamed request leaves them off with
  a WARN, because a chunk cannot carry a call.
- **`ScriptedLLMProvider` in `agenor-runtime-llm`: an `LLMProvider` for tests and offline
  examples.** `llm-integration.md` § Testing showed a provider to copy that gave one fixed answer,
  and the two projects that tested real agents wrote their own instead: agenor-support (61 lines)
  and agenor-research (45). Agenor's own tests had three more. It answers from a queue of replies,
  function calls and failures, then from a function of the request, and records every request.
  It passes `LLMProviderContractTest` like the shipped providers. It lives beside `LLMAgent`, not
  in a test module, for the reason `InMemoryMessageDispatcher` lives in `agenor-runtime`:
  `ObservabilityExample` uses it in place of its own mock.
- **`AgenorA2AServer`: an Agenor agent served over A2A from any HTTP server.**
  `AgenorAgentExecutor` was the only piece Agenor gave; the request handler, task store, JSON-RPC
  handler, call context and a `TransportMetadata` service file were the application's to find in
  the SDK, with a trap: `new DefaultRequestHandler(...)` leaves the blocking timeouts at 0.
  agenor-research wrote 60 lines for it, and Agenor's tests 170. It serves the card and
  JSON-RPC, streaming included; the application mounts two endpoints. A blocking `message/send`
  waits past the 5 s after which the SDK alone loses the task. Its signature names no SDK type.
  `a2a-java-sdk-transport-jsonrpc` is now a compile dependency of `agenor-adapters`.
  `SupportChatbotExample --a2a` uses it, in place of a hand-written JSON-RPC that bypassed the SDK.

### Fixed

- **BREAKING: An agent exposed over A2A is answered by its final reply, not its `AGREE`.**
  `AgenorAgentExecutor` completed the task on the first reply, so an agent following ADR-026
  returned `completed` with empty text, a `FAILURE` after the `AGREE` became a success, and the
  real `INFORM` was lost. The task stays `working` until `INFORM` (`completed`), `FAILURE`
  (`failed`) or `REFUSE` (`rejected`); any other reply, a timeout, or an unsendable request fails
  it with a message saying why. `tasks/cancel` reaches the agent from the requester's id and
  ends the wait. See the ADR-026 amendment.

  Migration: a client that read `failed` as a refusal receives `rejected`; the
  refusal text is in the status message, no longer in an artifact. `AgenorA2AClient` reads
  `rejected` as `REFUSE`.

- **An agent on another node can answer an A2A request.** `AgenorAgentExecutor` waited on a
  recipient no directory knew, so on Redis an agent on another node failed every reply with
  `AgentNotFoundException`. A new constructor takes the `AgentRegistry` (the runtime's
  `AgentDirectory`) and registers that recipient for the life of the task; the old one logs a
  WARN on a distributed dispatcher. `AgenorA2AAdapter.sendInternal` had the same defect and now
  registers an unknown sender the same way, and fails at once when the message cannot be sent.

- **An external A2A agent's answer arrives, and on time.** Against an agent whose card declares
  streaming, every `AgenorA2AClient` call failed with `Request cancelled`: the SDK reports
  closing its own stream as an error, and the client never read streamed events. Without
  streaming, every call waited out its whole timeout, because the answer arrived before the wait
  began. The client now completes on the answer (a final task, `input-required`, or a message),
  sends non-blocking and reads the task until it ends, since an SDK server drops what arrives
  after 5 s of a blocking call. `sendWithStreaming` falls back when the card does not stream.
  Found by agenor-research.

- **An external A2A agent's refusal or unusual state is no longer a success.** `AgenorA2AClient`
  read any task state the converter did not name as `INFORM`: `auth-required` and `unknown`
  arrived as answers. Both are now a `FAILURE` naming the state, and every state is mapped, with
  no default. `rejected` became `REFUSE` with the executor fix above. A reply's `data` and `file`
  parts are still not read, since a `DialogueMessage` has one content and no transport carries
  anything beside it, but they are no longer dropped in silence: a WARN counts them, on the
  client and on an exposed agent's incoming request. Found by agenor-research.

- **An MCP server whose tool names use hyphens gives the LLM its tools.** `FunctionDefinition`
  accepted only Java-style identifiers, and `McpFunctionAdapter` converted the tool list in one
  go, so a single hyphen failed the whole list: against `server-everything`, which names 15 of
  its 16 tools that way, the model received no tool at all. A name is now 1 to 64 letters,
  digits, underscores or hyphens, the rule every supported provider accepts, so it may also begin
  with a digit. A tool whose name breaks it is left out with a WARN that names it, and the rest
  still reach the model. Found by agenor-research.

- **An MCP tool is not run with arguments the model did not give it.** `McpFunctionAdapter`
  turned arguments that are not one JSON object (`{"count": 1`, `count=1`, `[1]`) into `{}`, and
  the tool ran on its defaults with no error: three links where the model asked for one. The tool
  is no longer called; `execute` returns a `FUNCTION` message naming the malformed arguments, so
  the model can retry, and logs a WARN. A tool whose input schema is not a JSON object is left
  out of the list with a WARN, instead of being offered with no parameters. Found by
  agenor-research.

  Migration: a caller relying on the fallback to `{}` now gets the error message, not the tool's
  result.

- **Seven documented snippets compile.** They named `MessageService` (removed in 0.22.0),
  `AgenorBehaviorType`, `LLMRequest.builder(String)`, a `hasMemory()` guard that never existed,
  `Message.getContent()` without a type, and passed `void` methods where a `MessageHandler` is
  expected. Fixed in `llm-integration.md`, `memory.md`, `spring-boot-starter.md`,
  `agent-development.md`, `message-filtering.md` and `behaviors/OneShotBehavior.md`; each was
  compiled against 0.39.0-SNAPSHOT. Found by agenor-research.

- **`observability.md` no longer documents telemetry Agenor does not emit.** Its metrics table
  listed seven `agenor.*` metrics, and nothing ever emitted one: ADR-019 deferred metrics. The
  `llm.chat` span is not emitted for calls an `LLMAgent` subclass makes, because the runtime
  instruments a copy of the provider the subclass cannot reach; the page now says so and gives the
  workaround, wrapping the provider in `InstrumentedLLMProvider` by hand. The runtime itself still does not trace those calls.
  The page also said the example's compose file starts Prometheus and a collector, which it does
  not, and named the wrong service. Found by running `ObservabilityExample` against Jaeger.

- **Structured content reaches an A2A peer as JSON, not as Java's `toString()`.** An agent
  exposed through `AgenorAgentExecutor` that answered with a map or a record sent the client
  `{risposta=..., note=[...]}`, which no A2A client can parse; `AgenorA2AClient` did the same with
  a message's content going out. A `String` is still sent as it is; anything else is now JSON,
  with dates as ISO text. Found by agenor-research, whose coordinator answers with a map.

  Migration: a peer that parsed the `toString()` form receives JSON.

- **An approval decided after a restart says it will not be acted on.** `JdbcApprovalGate`
  stored the decision and, finding no waiting future, said so at DEBUG: the operator saw
  "approved" and the action never happened, with nothing in the log. Without Postgres NOTIFY,
  `submit` now logs a WARN naming the request and its action. With NOTIFY it stays at DEBUG,
  because the future may be on another node. `hitl-persistence.md` describes what such a
  decision leaves in the table, and no longer claims that non-Postgres databases propagate
  decisions by polling: nothing polls. Delivering the decision after a restart is still out of
  scope (ADR-024). Found by agenor-support.

### Deprecated

- **`DialogueA2AConverter.mapPerformativeToTaskState(Performative)` is deprecated, for removal in
  `1.0.0`.** Nothing calls it, inside Agenor or in the applications built on it, and its mapping
  contradicts the one an exposed agent gets: `AgenorAgentExecutor` ends a task on `REFUSE` as
  `rejected`, where this says `failed`, and fails it on a performative that does not end a
  request, where this says `working`. A custom `AgentExecutor` ends a task with the SDK's
  `TaskUpdater` (`complete()`, `fail(Message)`, `reject(Message)`), as `AgenorAgentExecutor` does.

## [0.38.0] - 2026-10-21

### Fixed

- **A dialogue whose message cannot be sent fails at once.** `DefaultConversationManager`
  discarded the future `sendTo` returns. A request to an agent that does not exist, or that Redis
  cannot reach, failed with a `TimeoutException` after 30 seconds, and its commitment was later
  declared violated; a call for proposals waited its deadline for such a participant. The request
  now fails with the dispatcher's cause and cancels its commitment. The CFP leaves the participant
  out with a WARN, and fails when it reached nobody. Found by re-running agenor-jobs against
  0.38.0-SNAPSHOT.

  Migration: code expecting a `TimeoutException` for an unknown target receives
  `AgentNotFoundException`; a CFP that reaches no participant fails instead of returning an
  empty list.

- **A Redis send to an agent it cannot reach fails instead of vanishing.** An agent registered
  by a runtime without a Redis dispatcher is advertised with a blank `nodeId` and transport
  `local`. `RedisMessageDispatcher.sendTo` wrote messages for it to `agenor:node:`, a stream no
  consumer reads, and reported success: a call for proposals completed with no proposals, and a
  request timed out. The in-memory dispatcher already dead-lettered the same case. The send now
  fails with an `AgentNotFoundException` that names the endpoint, and the message is
  dead-lettered. Found by two external applications on 0.37.0.

- **The starter fails startup when a configured provider's module is missing.** With
  `agenor.messaging.provider=redis` and no Lettuce, the Redis configuration was skipped and the
  runtime kept the in-memory dispatcher: each node started alone, with no error. A JDBC directory
  or HITL queue without `agenor-adapters-persistence`, and a telemetry exporter without
  `agenor-adapters`, fell back the same way. Each now fails with a message naming the artifact,
  as `agenor.llm.provider` already did. Found by an external application on 0.37.0.

  Migration: an application that sets one of these properties without the module stops
  starting. Add the module, or remove the property to keep the in-memory default.

- **Nodes in different time zones agree on `last_seen` and on an approval's deadline.** The
  JDBC directory and HITL queue converted their zone-less `TIMESTAMP` columns with each JVM's
  default zone, so a node nine hours ahead read a live agent as `UNKNOWN` and an approval with an
  hour left as expired. Both now write and read UTC. Found while building an external
  application on 0.37.0.

  Migration: rows written before the upgrade by a non-UTC node are read shifted by its offset
  once. `last_seen` heals at the next heartbeat; a `PENDING` approval's deadline moves.

- **Five things an external application had to find in the source are now written down.**
  The 30-second default of `request` and `query`, and when `callForProposals` returns. The
  5-minute commitment deadline, and how to change it without losing the protocol registry. That
  a Redis test on one node never crosses Redis. How a starter agent gets an `ApprovalGate` or an
  application bean, and which versions Spring Boot replaces. What `decision_data` holds.
  `tools/docs-versions-check.sh` now also checks the `jackson-2-bom.version` and
  `lettuce.version` overrides in snippets. Found by building `agenor-support` against 0.37.0.

- **`docs/spring-boot-starter.md` no longer asks for a lifecycle bean next to your own runtime.**
  The starter's lifecycle bean starts any `AgenorRuntime` in the context, so the one the page
  recommended made the runtime start twice. The page now says to declare the runtime alone, and
  `AgenorAutoConfigurationTest` checks it is started once. Found by an external application on
  0.37.0.

- **`docs/guardrails.md` says where a guardrail chain runs.** The page called `agent.ask(...)`,
  which exists on no Agenor type, and the `LLMAgent.setGuardrailChain` Javadoc said the chain ran
  "around every LLM call". `LLMAgent` makes no LLM call of its own, so a chain that was set but
  never called let customer text reach the provider unredacted. The page and the Javadoc now
  show the two hooks the agent calls, and `GuardrailChain.applyInput` for code outside an
  `LLMAgent`. Found by an external application on 0.37.0.

- **`PiiRedactionGuardrail` redacts an Italian mobile written in groups.** `PHONE_IT` allowed
  one separator after the `3xx` prefix, so `347 123 4567`, the most common way to write the
  number, reached the LLM unchanged. Groups of 3-3-4, 3-4-3 and 3-3-3 digits are now matched,
  separated by spaces, dots or dashes. `docs/guardrails.md` now names what the guardrail does
  not detect. Found by an external application on 0.37.0.

- **`LLMException.isRetryable()` is `true` when the LLM server cannot be reached.** A stopped
  Ollama daemon surfaced as `NETWORK` with `isRetryable() == false`, so code following
  `docs/llm-integration.md` gave up on a failure that clears once the daemon is up. A plain
  `IOException` in the cause chain is now retryable. Where LangChain4j marks the exception
  itself, as for a host that does not resolve, its verdict still stands. The page now says that
  the client has already retried before the exception arrives. Found by an external
  application on 0.37.0.

- **An approval payload reads the same from every gate.** `JdbcApprovalGate.getPendingRequests()`
  returned each payload as the JSON it stored, where the in-memory gate returned the object, so
  code tested in memory threw on JDBC. A `Modified` decision submitted on another node reached
  the waiting future the same way. `ApprovalRequest.payloadAs(Class)` and
  `ApprovalDecision.Modified.newPayloadAs(Class)` convert either form, like
  `DialogueMessage.contentAs`. Found by an external application on 0.37.0.

  Migration: replace casts of `payload()` and `newPayload()` with the two accessors.

- **A Spring Boot application with its own Flyway starts with Boot's defaults.** Agenor's
  migrations were under `db/migration`, which Boot's Flyway scans, and failed it with `more than
  one migration with version 1`. They are now in `db/agenor/`. The starter also migrated Agenor's
  tables before Boot's Flyway, which then refused the non-empty schema. Its JDBC beans now wait
  for it.

  Migration: if you pass `classpath:db/migration/agenor-*` yourself, switch to
  `classpath:db/agenor/directory` or `classpath:db/agenor/hitl`. Unchanged files keep existing
  histories valid.

- **The Spring Boot starter puts Redis messaging and a JDBC directory in the same runtime.**
  Each backend had its own runtime factory, and only one could win. With
  `agenor.messaging.provider=redis` and `agenor.directory.provider=jdbc` the JDBC one won, so the
  runtime kept the in-memory dispatcher. Agents were then advertised with a blank `node_id` and
  transport `local`, and a message to an agent on another node was lost with no error and no
  warning. The starter now builds a single runtime, and each backend contributes its part.
  `docs/spring-boot-starter.md` § More than one node shows the configuration, and
  `StarterTwoNodeRedisJdbcIT` covers it with two nodes on Valkey.

  Migration: none. An application that declares its own `AgenorRuntime` bean is not affected.

- **The startup agent summary reports what each agent advertises.** It read type and
  capabilities from `@Agent`, so an agent that declares its capabilities at runtime was logged
  with `Capabilities: []` while its directory row held them. The summary now reads the directory
  row, and falls back to the annotation when the row cannot be read.

- **The JDBC directory and HITL queue start on MySQL.** The module shipped Flyway's PostgreSQL
  support only, so on MySQL both migrations failed with `Unsupported Database`, although MySQL was
  documented as supported. `flyway-mysql` is now an optional dependency, like the driver, and
  MySQL 8.4 has integration tests. See `docs/adapters/jdbc-directory.md` § On MySQL.

  Migration: on MySQL, declare `org.flywaydb:flyway-mysql` next to `mysql-connector-j`, at your
  `flyway-core` version (omit it under Spring Boot).

- **The JDBC directory and HITL queue can share a database.** Both recorded themselves in
  `flyway_schema_history` with a `V1`, so whichever migrated second failed validation. That broke
  the starter's default of reusing `agenor.directory.jdbc.url` for HITL. Each schema now has its
  own history table. A database that already holds other tables no longer makes the directory
  skip its `V1` silently. The ADR-023 amendment has the details.

  Migration: none. A 0.37.0 database is picked up as it is. Its old row in `flyway_schema_history`
  can be deleted if your application migrates into that table.

- **The persistence docs no longer ask you to declare the PostgreSQL driver.** The module already
  includes it, with Flyway's PostgreSQL support. The copied block pinned 42.7.5, which under
  Spring Boot downgraded the version Boot manages. An ADR-022 amendment records that a supported
  database needs its Flyway module as well as its driver.

- **`docs/observability.md` § 2b compiles.** It called `otlpHttpExporter(...)`, which
  `OtelTelemetryFactory.Builder` does not have; it now uses `exporter(...)` and `endpoint(...)`.
- **`docs/adapters/jdbc-directory.md` shows how to put your own schema next to the
  directory.** With Flyway's default baseline, an application's `V1` is skipped silently on a
  database that already holds Agenor's tables. The page gives the settings that avoid this.
- **Four behaviours that surprised an external application are now written down.** The third
  legitimate `Protocol violation` warning (a reply after a restart), and that duplicates are the
  handler's to detect. How each handler lane fills a dead letter's `reason`. The span volume of
  an idle service, and `directory.heartbeat` in the span taxonomy. That `start()` succeeds when
  one agent fails to start. Found by building `agenor-jobs` against 0.37.0.
- **The Lettuce and OpenTelemetry snippets resolve outside Spring Boot.** Three of them used
  `${lettuce.version}` or `${opentelemetry.version}`, properties a consumer does not define, and
  `docs/observability.md` gave no version at all. They now name the versions the adapters are
  built against, and `tools/docs-versions-check.sh` fails when a page and the POMs disagree.

### Deprecated

- **The migration locations `classpath:db/migration/agenor-directory` and
  `classpath:db/migration/agenor-hitl` are deprecated, for removal in `1.0.0`.** They are mapped to
  `db/agenor/` with a warning; Flyway would otherwise resolve them to nothing and create no tables.

## [0.37.0] - 2026-10-14

### Changed

- **ADR-003 records why Agenor ships no `module-info.java` yet.** Compiled against draft
  descriptors until `javac -Xlint:exports` was clean, the six modules that could carry one hide 8
  of 61 packages, none in `agenor-core`; the adapters cannot carry one while LangChain4j, A2A, MCP
  and Flyway declare no stable module name. Every module keeps its `Automatic-Module-Name`, and
  nothing changes for anyone. The amendment gives the measurements, the cost at `1.0.0`, and what
  would reopen the question.

### Fixed

- **A `@DialogueHandler` that throws is now redelivered and dead-lettered instead of being
  swallowed.** `DialogueHandlerRegistry` and `DialogueCapability` both caught the exception, so
  the message was acknowledged as a success: no redelivery on Redis and no dead letter on either
  transport, although `docs/messaging.md` promised one. The dialogue lane now behaves like an
  `@AgenorMessageHandler` since 0.28.0, and the dead letter names the handler's own exception
  rather than `InvocationTargetException`. The ADR-033 amendment has the details.

  *Migration*: make dialogue handlers idempotent — on Redis a failing one sees the message again
  and resends any reply it sent before throwing. To contain a failure, catch it and answer
  `failure(...)`.

- **An application on the module path can now find out what it needs.** Getting Started's new
  *On the module path* section gives the descriptor: one `opens` line, plus `requires org.slf4j`
  and `requires com.fasterxml.jackson.databind`, because automatic modules bring none of their
  dependencies into the graph. Without the `opens` line the runtime starts and the agents do
  nothing. ADR-003's amendment had said the `opens` line was enough; it now names the two
  `requires` lines too.
- **`docs/llm-integration.md` no longer names a default model that does not exist.** It said
  Anthropic's default is `claude-3-5-sonnet-20241022`; `getDefaultModel()` returns
  `claude-sonnet-4-6`, and the Ollama table called `modelName` required when it defaults to
  `llama3.2`. The two hand-written "Available models" lists, which documented the
  `Models` enums scheduled for removal at `1.0.0`, are replaced by a pointer to the section that
  explains why. `tools/docs-defaults-check.sh`, run by `tools/preflight.sh`, now fails when a
  documentation line says "default" and names a model that no adapter or the starter returns.
- **`AIAssistantExample` no longer loses the turn when a model chains tool calls one at a time.**
  `AIAssistantAgent`'s follow-up request carried no functions, so a model that asked for a second
  tool after seeing the first result got `400 Tool choice is none, but model called a tool` from the
  server (seen with `openai/gpt-oss-20b` on Groq, London then Rome). Every request of a turn now
  declares the same functions and the agent keeps executing calls until the model answers in text,
  up to five rounds. This is a loop in the example, not a tool loop in the framework. A mocked
  provider never showed the defect; `AIAssistantAgentTest` scripts the chained calls.
- **The default Anthropic model is `claude-haiku-4-5-20251001`, in the Spring Boot starter and the
  examples.** `claude-3-haiku-20240307` answers `404 not_found_error`, so `agenor.llm.provider=anthropic`
  with no `agenor.llm.model` failed on the first request, and so did `LLM_BACKEND=anthropic`. The
  starter keeps defaulting to the smallest tier, not to `AnthropicProvider.getDefaultModel()`; set
  `agenor.llm.model` to keep a different model.
- **The examples' default Groq model is `openai/gpt-oss-20b`.** `llama-3.3-70b-versatile` answered
  `404 model_not_found`, so `LLM_BACKEND=groq` failed before the first request unless `GROQ_MODEL`
  was set. Both `ExampleLLMProvider` and the support chatbot's `LLMConfig` carried the old value.

## [0.36.0] - 2026-10-07

### Added

- **Contract Net now has a cross-runtime integration test.** `ContractNetCrossRuntimeIT` runs
  `ContractNetExample`'s manager and workers on separate nodes over a shared Valkey transport and
  PostgreSQL directory, so `sendTo` cannot take the in-process fast path. It pins three things:
  every worker resolves to the node that owns it, a call-for-proposals fanned out across the wire
  collects all three bids and awards the cheapest, and the commitment an `AGREE` creates reaches
  `FULFILLED` once the worker's `INFORM` crosses back — exercising `ContractNetProtocol`'s
  `senderPerforms` override after a real network hop. `Manager` gains a package-private
  `awaitedCommitment()` accessor for the third assertion.

### Changed

- **BREAKING: `LLMMessage` carries the id of the function call a result answers.** A fifth
  record component, `functionCallId`, changes the canonical constructor and every record
  pattern over `LLMMessage`. OpenAI and Anthropic now send a `FUNCTION`-role message as a tool
  result paired to its call, and keep an assistant turn's function calls on the outgoing
  request; a `FUNCTION` message with no id now fails with `LLMException` `INVALID_REQUEST` on
  both, where it used to go out as an ordinary user message. See ADR-007's amendment.

  Migration: replace `LLMMessage.function(name, result)` with `LLMMessage.function(call,
  result)`, using the `FunctionCall` from `response.functionCalls()`. A direct
  `new LLMMessage(...)` passes `null` as the fifth argument.

### Deprecated

- **`LLMMessage.function(String, String)` is deprecated, for removal in `1.0.0`.** It still
  compiles, but OpenAI and Anthropic now reject the message it builds, since it carries no call
  id; use `LLMMessage.function(FunctionCall, String)` instead.

- **Each LLM adapter's `Models` enum is deprecated, for removal in `1.0.0`.**
  `OpenAIProvider.Models`, `AnthropicProvider.Models` and `OllamaProvider.Models` go stale the
  day the vendor ships a model they do not list, and removing a retired constant is itself a
  breaking change — so offering one at all works against ever shipping a release with no
  breaking entry. Name a model by its string id instead; every request has honoured one since
  0.35.0, and each provider's `getDefaultModel()` still supplies a sensible default.
  `getAvailableModels()`, on `LLMProvider` and all three adapters, is now documented for what it
  always was: the models an adapter recognises a context window for, not a live query against
  the vendor's API.

### Fixed

- **Contract Net: a `REFUSE` now ends the conversation it is sent on.** `ContractNetProtocol`
  kept a conversation in `AWAITING_RESPONSE` after a `REFUSE`, so a worker declining a
  call-for-proposals and a manager rejecting a proposal both left a non-terminal conversation
  that the retention sweep never removed. `callForProposals` opens one conversation per
  participant, so the transition is now `REFUSED`, as in the request and query protocols.
  `ContractNetExample`'s manager now sends that `REFUSE` to every proposer it does not select.
  Not marked BREAKING: a participant that sends `PROPOSE` after its own `REFUSE` on the same
  conversation is now checked against a terminal state. Also in the example: the time estimate
  no longer truncates before applying efficiency, and a negative complexity is refused.

- **A Redis subscription whose connection fails now fails at `subscribeTopic` / `subscribe`.** The
  consumer connection used to be opened on the loop's own thread, so a refusal killed that thread
  unobserved and left a `Subscription` that was live by every signal and delivered nothing; it is
  opened on the caller's thread now, and `ConsumerLoop.stop()` waits a bounded time for the loop
  to close it, so closing the factory cannot shut the client down under a running loop.

- **Two cross-runtime integration tests no longer race Postgres's own startup.**
  `ContractNetCrossRuntimeIT` and `CrossRuntimeDialogueIT` now wait for the second "ready to
  accept connections" line, as the three ITs in `agenor-adapters-persistence` already did; before,
  a client connecting while `initdb`'s temporary server was up failed with "the database system is
  starting up", which made the nightly `Integration Tests` run intermittently red.

- **`EmbeddingProviderContractTest`'s own self-check now actually runs.** Its stub
  implementation was a static class nested inside the abstract test itself, which the normal
  build never collects — only a test filter naming it explicitly does, and no build step did.
  It is a top-level class now, next to `StubLLMProviderContractTest`, which was made top-level
  for the same reason. Confirmed with a clean run before and after: nested, it produced no
  surefire report at all; top-level, it runs its five assertions on every `mvn test`.

- **Four small, unrelated defects in the Spring Boot starter and the LLM adapters, found and
  fixed in the same pass:**

  - `agenor.llm.base-url` now applies to `provider=openai` too, not only `ollama` — the recipe
    for an OpenAI-compatible endpoint under a different provider (Groq, for one) already worked
    in code and is now reachable from Spring configuration;
  - the starter's OpenAI and Anthropic defaults were each a string literal repeated at two call
    sites in the same class; each is now one named constant, value unchanged — deliberately not
    aligned to `getDefaultModel()`, which would have silently moved a user from the smaller,
    cheaper default this starter has always shipped onto a larger, pricier one;
  - `AnthropicProvider` and `OllamaProvider` built their streaming client without
    `logRequests`/`logResponses`, present on their own non-streaming client two lines above —
    the debug flag was off exactly when streaming was being debugged;
  - a chat response with no id metadata failed with a bare `NullPointerException` from inside
    `LLMResponse.builder` on OpenAI and Anthropic; both now fall back to a generated id the same
    way Ollama already did, instead of the same defect twice.

- **Seven `LLMRequest` fields no adapter read now reach the client.** `topP`, `stop`,
  `presencePenalty`, `frequencyPenalty` and `functionCall` ("none"/"auto"/"required") were
  validated, documented and silently dropped on all three adapters; `additionalParameters` now
  reaches OpenAI's own `customParameters`, the one provider-specific escape hatch a bundled
  adapter exposes for it. `n` and a `functionCall` naming one specific function stay unhonoured
  and are now documented as such — neither has an equivalent in the client library these
  adapters build on, and guessing one from a string is not done here.

- **LLM adapter failures are now classified into `LLMException.ErrorType`.** OpenAI and
  Anthropic used to let the underlying client's exception travel bare inside a
  `CompletionException`; Ollama wrapped every failure as `UNKNOWN` regardless of cause. All
  three now walk the whole cause chain and classify it, and populate `getStatusCode()` and
  `isRetryable()` from the same pass:

  - authentication, rate limit, model-not-found, network, server error, content-filtered and
    unsupported-operation are all recognised, and a plain HTTP failure is classified by status
    code when the client library raises nothing more specific;
  - `QUOTA_EXCEEDED` and `CONTEXT_LENGTH_EXCEEDED` stay `UNKNOWN` on every adapter — neither has
    a matching signal in the client library these adapters build on, and guessing from message
    text is not done here.

  The Level 4 `LLMProviderExample` now prints a next step instead of a bare message — which
  backend to start, which model to pull — reading `getErrorType()` the same way a caller should.

- **`ModelTokenLimits` resolves an ambiguous prefix match deterministically.** `getLimit` and
  `getLimitOrDefault` returned whichever registered key a `ConcurrentHashMap` happened to visit
  first when more than one was a valid prefix of the requested model — for
  `"gpt-4-turbo-2024-04-09"`, both `"gpt-4"` and `"gpt-4-turbo"` matched, and which one answered
  depended on hash-bucket layout, not on which registration is more specific. The longer,
  registered key now always wins. A new `ModelTokenLimits.isKnown(model)` lets a caller tell a
  real registered limit apart from the `DEFAULT_LIMIT` fallback; `SimpleTokenEstimator` uses it
  to log one warning per unrecognised model, naming the `register` call that fixes it, instead of
  silently trimming that model's conversations to a 4,096-token budget.

- **`agenor-spring-boot-starter`'s documented Quick Start now works on a consumer's own
  classpath.** `agenor-runtime-scanning` was `optional=true`, so declaring only the starter did not
  get it — but the Quick Start is exactly `agenor.agents.base-package: com.example.agents`,
  which needs it, and failed at startup naming no dependency to add. The starter's own tests
  missed this: `optional=true` still puts the jar on the module's test classpath, unlike a
  consumer's.

  `agenor-runtime-scanning` (3 classes, no third-party dependencies) is now a regular
  dependency. A native-image consumer not using classpath discovery can still exclude it; a
  new `ScanningMissingGuard` bean then fails fast, naming the dependency, if `base-package`/
  `scan-packages`/`scan-paths` is set — the same pattern already used for `agenor-adapters`.
  `agenor-adapters` and `agenor-adapters-persistence` stay `optional=true` (ADR-018),
  as mutually exclusive `provider=` choices.

## [0.35.0] - 2026-09-24

### Changed

- **The `1.0.0` promotion criteria are revised again**, six weeks after the last revision.
  Criterion 1 now reads **three consecutive releases with no `BREAKING` entry, across the whole
  public API** — not the hand-picked, pre-enumerated subset the previous one asked for, which is
  not what SemVer asks for either — and the old criterion 2 folds into it. The count is currently
  zero, reset by this release's own Logback change. The second amendment to ADR-025 §D3 carries
  the argument, the five-release evidence behind it, and the two alternatives set aside:
  `docs/api-stability.md` and independent per-module versioning.

- **The README installs Agenor from Maven Central.** Now that 0.34.0 is there, the BOM import is
  the one installation instruction instead of option two of three below a `git clone`, with a
  Maven Central badge on top; building from source moved to Development Setup, with the
  JDK-not-JRE warning that only a build needs. Every coordinate the README names was resolved from
  Central with an empty local repository first — all nine modules, their full transitive closure,
  and the Logback snippet — and `agenor-examples` was confirmed absent there, which settles the
  one publishing check that had no local equivalent.

- **The README says Agenor ships no logging backend**, with a Logback snippet. Without it, the
  first agent a newcomer copies has a `log.info` that prints nothing, because 0.34.0 took Logback
  off the consumer classpath.

- **`docs/getting-started.md` stops telling readers to run `mvn install`** "until Agenor is
  published to Maven Central". Its clone step stays: that page is a tour of the examples, which
  are not published.

- **`docs/first-agent.md` works in a reader's own project.** It promised "every line written by
  you" but told the reader to build Agenor first, showed no imports, gave only a command that runs
  the repository's copy of the program from a clone, and listed an output line its own `main` did
  not print. It now opens with the Central dependency — `agenor-runtime` alone is enough — shows
  the seven imports, runs the reader's own class, prints both lines it promises, and says the SLF4J
  "no providers" warning above them is expected. Verified by extracting the page's snippets and its
  run command into an empty project and running them against Central.

- **The README's Support section links the maintainer's blog**, which carries worked examples
  and the reasoning behind design decisions. Releases are recorded here and on the GitHub
  releases page; the blog is not a release-notes channel and does not cover every version.

- **The README stops positioning Agenor against other frameworks, and drops the claims nobody
  could check.** The "vs. JADE" and "vs. Building from Scratch" blocks are gone, replaced by two
  lists — *Reach for Agenor when* and *Look elsewhere when* — that describe the shapes of problem
  the framework does and does not fit, naming no framework at all. Deliberate, not cautious: a
  young project with no track record that argues against far larger communities buys friction it
  cannot afford, and the lists say more about whether to use Agenor than a comparison did. One
  non-comparative lineage sentence stays, on the concepts JADE pioneered.

  The same pass removed the **Vision** section, **"Zero-configuration"** and
  **"production-grade"**: none could be checked against anything.

- **The documentation stops deferring work to an "Enterprise tier" that does not exist.** The
  phrase was written once as a placement rule in ADR-018 and spread from there: ADR-020 through
  ADR-024, the ADR index and `docs/hitl-persistence.md` all sent deferred work to a commercial
  tier, one of them naming its module. No such tier, module or roadmap entry was ever decided, so
  all of them now read *out of scope*, which is what is true — *deferred to the Enterprise tier*
  claims a future the project has not committed to. The paired "OSS tier" phrasing went with it.
  ADR-018 carries the dated amendment and keeps its now-inert row; no code changes.

- **CONTRIBUTING asks for verification against a second transport.** Behaviour verified only
  against `InMemoryMessageDispatcher` is not verified: Agenor ships more than one
  `MessageDispatcher`, and code that only ever ran against the in-memory one has shipped broken
  against the others three times. A change touching the message path is now expected to be
  exercised against a second transport — an `*IT.java` against the Redis adapter, for instance —
  before it counts as verified.

- **The LLM documentation stops claiming things the adapters do not do.** Five statements were
  false when read against the code, found by the pass applied to the README and the guides over
  the last several releases — this was the area it had not reached.

  - `docs/llm-integration.md` said all three providers support function/tool calling.
    `OllamaProvider` reports `supportsFunctionCalling()` as `false` and never passes tool
    definitions, so functions on a request sent through it are ignored in silence.
  - Its error-handling section opened with "all LLM errors extend `LLMException`" and taught a
    retry built on `switch (e.getErrorType())`. No bundled adapter produces a classified
    `LLMException`, so that `switch` reaches `default` every time; the section now says what the
    three adapters deliver, and leaves the example as a description of what the type offers.
  - `docs/architecture.md` documented `LLMProviderFactory.create("openai", key)` — **a method
    that does not exist**. It now shows the builder form that does, and says there is no
    resolution by name.
  - The same page listed function calling for OpenAI only, and streaming for neither Anthropic
    nor Ollama.
  - `agenor-adapters/README.md` said `ToolConversionUtils` is called by all three providers,
    where Ollama does not reference it at all.

  The two claims about streaming per token were left standing, because this release made them true
  rather than because they were harmless.

- **CONTRIBUTING lists only the communication channels that exist.** It sent readers to a Discord
  server that was never created, and named email without an address. GitHub Discussions is now
  enabled, and both CONTRIBUTING and the README's Support section point to it; the email is
  info@agenor.dev, the address `SECURITY.md` already gave.

- **`build.yml` checks the CHANGELOG budget and public references.** The budget has been binding
  since 0.35.0 with nothing running it, which is the failure mode the removal-schedule check was
  added to fix in the first place. The build summary's per-module coverage table now comes from
  `tools/coverage-report.sh` instead of a second copy of the same `awk`.

- **`CLAUDE.md` and `.claude/` are tracked, and CONTRIBUTING states which document wins.**
  Precedence is `docs/adr/` > `CONTRIBUTING.md` > `CLAUDE.md`, stated because two of the three are
  now public and say overlapping things. `CLAUDE.md` lost the release-by-release census narrative
  and the passages restating CONTRIBUTING, keeping the rules and the lessons. Nothing in `.claude/`
  is required to contribute: it holds hooks and a release skill that run only inside an assistant
  session, and no project check depends on any of it.

### Added

- **The pre-release checklist is something you can run.** `bash tools/preflight.sh` reports every
  item as PASS, FAIL or SKIP and says whether the run satisfies the checklist at all — a SKIP is
  not a pass, which is the distinction 0.28.0 shipped without. Four scripts, each usable on its
  own:

  - `tools/preflight.sh` — the table, orchestrating the others; `--fast` drops the two Maven rows.
  - `tools/public-refs-check.sh` — fails when a tracked file points at material that is not
    published, so a reader who has only the repository cannot resolve it.
  - `tools/coverage-report.sh` — per-module line coverage from the reports JaCoCo already writes,
    worst first, marking what is under the 80% target. It never fails: the threshold is measured,
    not enforced, and four modules are under it today.
  - `tools/bump-poms.sh` — the twelve POMs and nothing else, with the three traps checked:
    `agenor-bom` included, `tools/central-smoke/pom.xml` excluded, and the released version left
    where it legitimately survives.
- **`LLMSupport`** in `agenor-adapters`, the shared plumbing behind the three LLM providers,
  mirroring what `EmbeddingSupport` already is for the embedding side. It holds the virtual-thread
  executor the three of them were missing, and the ADR-017 model resolution, which had been written
  out three times once every adapter needed it.

- **`LLMProviderContractTest`**, an abstract contract test every LLM provider is now held to,
  alongside the one the embedding providers already had. The three adapters get a subclass each,
  and a fourth implementation written against the interface alone — owing nothing to LangChain4j,
  which all three adapters are built on — keeps a clause from quietly encoding that library's
  behaviour instead of the contract's. What it pins:

  - a non-blank provider name and model catalogue;
  - `validateRequest(null)` raising `LLMException`;
  - an assistant-role answer labelled with a model, and the per-request model taking precedence
    over the provider's own;
  - streaming delivering each partial as its own chunk, with a shared stream id, contiguous
    indices and exactly one terminal chunk;
  - deliberately not pinned: that failures arrive classified, which no adapter does and the
    interface does not promise, and that a request with no messages is rejected, which
    `LLMRequest` already makes unbuildable.

  **What it cannot see is recorded in it.** Run against the pre-release providers, the clauses
  fail six times on OpenAI and Anthropic and *not once* on Ollama, whose
  model defect was identical: it labelled the response correctly while querying the model it was
  built with, and a clause reading `LLMResponse.model()` cannot tell those apart.

- **Contract-shaped tests for the two defects above**, written across all three providers rather
  than per adapter: that a per-request model reaches the `ChatRequest` handed to the client and not
  only the response label, and that partials arrive as separate chunks in order with no duplicate
  delivery at the end. Both were run against the unfixed providers first — seven of eight and two
  of five failed respectively, and the ones that passed are the cases whose behaviour was
  deliberately preserved. One further test pins the LangChain4j behaviour the model fix relies on:
  that naming a model per request overrides only the model and leaves the client's other defaults,
  Anthropic's mandatory `max_tokens` included, standing.

- **`tools/doc-versions.sh`**, which finds every Agenor coordinate in the documentation by pattern
  and `--list`s, `--set`s or `--check`s its version. The coordinates had been kept by hand from a
  list of "the five documents" in CONTRIBUTING, which went stale the first time a page gained a
  coordinate — first-agent.md, in this same change — and never included the nine placeholder
  snippets above, which the script found on its first run. `release.yml` runs `--check` before
  deploying; `--check` also fails if the Logback version the README tells readers to add is not
  the one the build uses. A `-SNAPSHOT` is refused outright: documentation names only released
  versions.

### Fixed

- **Streaming now streams on every provider.** `supportsStreaming()` returned `true` for all
  three adapters, but only `OllamaProvider` implemented `onPartialResponse`: elsewhere the
  handler was called once, with the whole text, after the response was complete. A caller
  building an incremental UI on `chatStream` saw exactly the latency of `chat`, the
  `llm.chat.stream` span recorded `llm.stream.chunks = 2` for every response, and nothing
  reported an error. Both now deliver each partial as it arrives, and not the whole text again
  at the end; a reply that emits no incremental events at all still arrives in one chunk.

  The adapters' own tests encoded the defect: the Anthropic one asserting that chunks arrive drove
  the handler's completion callback directly and never emitted a partial.

- **A request that names a model is now answered by that model** (ADR-017, *Accepted* 2026-04-12).
  The decision says model resolution happens in the provider's execution path "where it is passed
  to the underlying client", with `LLMRequest.model()` taking precedence over the provider's
  build-time model. No adapter did that on the path that reaches the client: OpenAI and Anthropic
  never read `request.model()` at all and stamped the response with the build-time name, and
  Ollama read it only to *label* the response while querying the model it was constructed with.

  The visible damage was inside the framework, not in the adapters. Nothing failed; the answer
  simply came from somewhere other than where the trace said.

  - `SummarizationStrategy` takes a model in its constructor, documents it as the "model
    identifier passed to the provider", and puts it on every summarisation request — where it
    was dropped.
  - `InstrumentedLLMProvider` implements the ADR-017 precedence correctly and writes
    `llm.model = request.model()` into its span, so traces reported the model that had been asked
    for while the call went to another one.

- **An Ollama failure is now catchable.** `OllamaProvider.chat()` threw
  `RuntimeException(LLMException)`, so a caller writing `catch (LLMException e)` never matched, and
  one matching on a `CompletionException`'s cause found the wrapper instead of the exception. The
  wrapper bought nothing even syntactically: `LLMException` extends `AgenorException`, which is
  already unchecked. The `LLMException` is now the cause.

  This changes what comes out of the future, and it is recorded as a fix rather than a breaking
  change on the grounds that the unwrapped exception is the one the code already meant to deliver
  and the extra frame was not something a caller could sensibly depend on.

- **The LLM adapters no longer block the common ForkJoinPool.** All three called
  `CompletableFuture.supplyAsync` with no executor, putting an HTTP request that lasts seconds on a
  pool sized `cores - 1` and shared with the rest of the application. They now run on virtual
  threads through the new `LLMSupport`, as ADR-001 asks and as the embedding providers and the
  Redis adapters already did.

- **Nine documented dependency snippets named `${agenor.version}`** — in the Redis, MCP and JDBC
  directory adapter pages and the two adapter module READMEs. The property exists only inside
  Agenor's own build, so every reader who copied one got Maven's "version must be a valid version"
  error. They now name `0.34.0`, and CONTRIBUTING says to write coordinates as literal versions.

## [0.34.0] - 2026-09-12

**The first release published to Maven Central.** Every artifact before this one existed only in
the source tree: the POMs carried no licence, developer, scm or issue metadata, no signing or
publishing plugin, and `logback-classic` sat unscoped in the root `<dependencies>`, so a consumer
would have inherited a logging backend along with the framework. Install instructions asked a
reader to clone and build.

### Changed

- **BREAKING (transitive): no published module puts a logging backend on a consumer's
  classpath.** `logback-classic` sat in the root `<dependencies>` with no `<scope>`, so every
  module carried it and anything depending on Agenor inherited it. Choosing the SLF4J binding is
  the application's call, and a library that makes it silently wins that choice — including
  against a backend the application had already picked, which is how two bindings on one
  classpath and a startup warning happen.

  It is now `test` in the root, and `runtime` in `agenor-examples` and `agenor-tools`, which are
  executables and need one. The Spring Boot starter relies on Spring Boot's own logging.

  **A consumer who was relying on Agenor to supply a backend now sees SLF4J's "no providers"
  warning and logs nothing** until they add one — one dependency, their choice of which.
  `tools/central-smoke` fails the release if this ever regresses.

- **The `1.0.0` promotion criteria were unreachable, and are revised** (amendment to ADR-025 D3).
  The old criterion 1 required a distributed backend "validated in a real deployment outside of
  the project's own test suite" — the only one of the three outside the project's control, and
  circular besides: nobody deploys a `0.x` library to production *because* it is `0.x`. It also
  measured the wrong property. Semantic versioning's `1.0.0` is a commitment to a compatibility
  discipline, not a maturity certificate.

  Four criteria replace the three, all of them things the project can act on: the stable surface
  enumerated type by type in a published document; three consecutive releases with no break in
  it; no pending ADR that would change it; and a per-backend statement of what is
  production-ready. The old criterion 2's "two or three consecutive releases" is gone with them —
  a threshold that admits either answer settles nothing — as is its hardcoded interface list,
  which still named `Condition` (removed in 0.32.0) alongside `LLMProvider` and `MemoryStore`,
  both of which the README lists among the types most likely to move.

  **`1.0.0` will therefore no longer assert that the distributed story has been proven
  anywhere.** That claim moves to the documentation, per backend, where it can be specific.

- **`OffsetDateTime` and `ZonedDateTime` now survive a `Message` content round-trip.** They did
  not, on either transport: both mappers left `ADJUST_DATES_TO_CONTEXT_TIME_ZONE` at its
  default, so an offset-carrying timestamp came back normalised to UTC — the same instant, a
  different object, with `equals()` failing and "14:00 in Rome" arriving as "12:00 UTC".
  `Message.CONTENT_MAPPER` and `MessageCodec.MAPPER` both gain
  `disable(ADJUST_DATES_TO_CONTEXT_TIME_ZONE)` and `enable(WRITE_DATES_WITH_ZONE_ID)`, and must
  continue to move together. See the 2026-09-10 amendment to ADR-030 D2.

  **This widens the wire format for one type.** A `ZonedDateTime` now serialises as
  `2026-09-10T14:00:00+02:00[Europe/Rome]`; the bracketed zone is a Java extension to ISO-8601
  that the JDK reads natively and a strict parser in another language does not. Nothing else
  changes on the wire — `OffsetDateTime`, `Instant`, `LocalDateTime`, `LocalDate` and
  `Duration` serialise byte-for-byte as before. It is done now, ahead of the first Maven Central
  release, precisely because after it there would be persisted payloads in the old format.

  The existing round-trip test used `Instant`, the one `java.time` type with no offset or zone
  to lose, so it passed honestly and made the defect invisible. Three cases were added that fail
  if either setting is dropped from either mapper — one of them only after its first assertion
  was found to pass on the broken configuration, because AssertJ compares two `OffsetDateTime`
  values by instant and so ignored the very offset under test.

- **`build.yml` runs `tools/api-census.sh --check`**, the companion number nothing ran
  automatically. It fails when a deprecation is past its declared removal release, was never
  given one, or carries no `forRemoval` at all — the three shapes that let
  `dev.agenor.core.AgentDirectory` survive four releases past its date and `WebConsoleServer`
  twenty-nine without one.

- **`build.yml` reports coverage for every module, by glob.** It enumerated four of the eleven and
  went stale the moment ADR-027 split the runtime into four; the job summary is now a table with
  each module's line coverage read from `jacoco.csv`, and says in place that the 80% target is
  enforced by nobody.

- **`agenor-bom/README.md` lists all nine managed modules** instead of five, and says Spring Boot
  4.0.x instead of 3.5.x. The four ADR-027 runtime modules and `agenor-adapters-persistence` had
  been managed by the BOM and absent from its own documentation.

- **CONTRIBUTING gains the publish process**: the portal step and what to inspect there, the
  Central sync delay that makes an early smoke-test failure more likely to be the sync than the
  release, the smoke-test command, and the rule that root POM metadata must be mirrored in
  `agenor-bom/pom.xml` — the BOM has no parent, inherits nothing, and no build step catches a
  divergence because Central validates each POM on its own.

### Added

- **The POMs are publishable.** `licenses` (Apache-2.0), `developers`, `scm` and
  `issueManagement` in the root, where the child modules inherit them, and duplicated in
  `agenor-bom/pom.xml`, which has no parent and so inherits nothing. Central rejects a release
  that is missing any of those blocks. A `release` profile — kept out of the default build so a
  daily `mvn install` does not pay for it — attaches sources and javadoc, signs with
  `maven-gpg-plugin` using loopback pinentry because CI has no tty, and runs
  `central-publishing-maven-plugin` with `publishingServerId=central`, `autoPublish=false` for
  the first release, and `agenor-examples` excluded from the bundle.

  One detail worth recording because it is invisible until published:
  `child.project.url.inherit.append.path="false"` on `<project>` and the three `child.scm.*`
  equivalents on `<scm>`. Without them Maven appends each artifactId to every inherited URL, so
  `agenor-core` would publish a project URL of `https://agenor.dev/agenor-core` and an scm URL
  ending `.git/agenor-core` — neither of which exists. **langchain4j 1.20.0 ships exactly that
  defect on Central**, which is how the check was thought of: Central validates that these fields
  are present, not that they resolve.

- **An "API stability" section in the README**, before the module list, saying which parts are
  expected to move and why — the LLM split is recent, the embedding abstraction was bypassed by
  the project's own example, the commitment model has two open limitations, the A2A SDK is
  pre-1.0, `agenor-tools` lost a public type in 0.33.0, and the core test-jar is a test contract.
  It states explicitly that nothing follows about types *not* on the list: the enumerated stable
  surface that `1.0.0` will require does not exist yet, and this section is its informal
  precursor rather than the document itself.

- **A "Trust model" section in `docs/adapters/redis.md`.** Nothing authenticates a message
  crossing between nodes: `senderId` is a claim the sender wrote, not an identity, and anything
  that can reach the broker can name itself any agent. True since the transport shipped, written
  down nowhere until now. Repeated in `docs/distributed-quick-start.md`, and a filter example
  named `trusted` — keyed on exactly that unverified field — was renamed.

- **`.github/workflows/release.yml` — the publish itself.** Triggered by publishing a GitHub
  release, the same event that deploys the docs site, so the tag, the artifacts and the
  documentation cannot drift apart. It runs `mvn -P release clean deploy` with tests, and refuses
  two ways of publishing the wrong thing before it starts: a `-SNAPSHOT` version (what a
  `workflow_dispatch` from `main` would deploy) and a release tag that does not name the version
  it checked out. `autoPublish` stays `false`, so the deployment stops in the Central Portal
  validated and unpublished, which is also the only place the bundle contents can be inspected —
  `skipPublishing` skips bundling too, so there is no local equivalent.

- **`tools/central-smoke/` and `.github/workflows/central-smoke.yml` — the check that the release
  is usable.** A standalone Maven project, deliberately not a module, that imports the BOM at a
  version you pass in, resolves from Central only with an empty local repository, compiles the
  README's first agent *verbatim*, and runs it until a message arrives. A release that resolves
  but does not run fails here. The workflow additionally fails if a logging backend reached the
  consumer classpath, which is the standing check on the Logback change earlier in this release.

  **Its first run found a defect**, which is the case for it: the README's `@Agent("hello-agent")`
  printed `Hello from 02adb7cb-…`. No test in this repository was going to catch that, because
  every example writes its id twice — once in the annotation, once in `super(...)` — and it is
  the `super` call that works.

- **`.github/workflows/integration.yml` and `tools/assert-integration-tests-ran.sh`.** The
  integration tests are opt-in, so `build.yml` has always reported BUILD SUCCESS without running
  one of them; this is the first workflow that executes them (on push to `main`, nightly, and on
  demand). The script is the part that matters: a missing `-Dintegration.tests.enabled=true`
  makes the class-level `@EnabledIfSystemProperty` guard *skip* every IT rather than fail, so the
  run asserts both that failsafe reports exist at all and that CONTRIBUTING's "Skipped: 0" holds.

  The two Ollama ITs, which pull a model, run nightly only; that split is precautionary and
  unmeasured, and the workflow says so where the measurement should go. They are excluded by a
  new `@Tag("ollama")` rather than by a negated `-Dit.test='!Ollama*IT'`, which was the first
  attempt and is a trap: a negated pattern *replaces* failsafe's `*IT` includes, so failsafe
  picks up every test class in the tree and re-runs the entire unit suite under it — 355 report
  files instead of 11, measured before the workflow was committed.

### Fixed

- **`@Agent("my-agent")` now gives the agent that identity**, found by the Central smoke test above.
  It did not, on either registration path: the no-arg `BaseAgent()` constructor generated a UUID and
  never read the annotation, and the one site that did read it for identity —
  `AgentFactory.extractAgentId`, on the scanning path — has its result discarded, because
  `discoverAgents` iterates the map's `values()` and `registerAgent` re-keys by `getAgentId()`. So
  the annotation's only surviving effect anywhere was one log line, while the id it declared was the
  address the agent would be sent messages at, registered in the directory under, and publish its
  own messages as.

  **This changes agent identity, which is an address on the message path**, and it is done before
  the first Central release for that reason. An annotated agent that takes the no-arg constructor
  moves from a random UUID to the id its annotation always claimed. An explicit id still wins —
  `super(agentId)` does not consult the annotation, because an agent class instantiated several
  times needs per-instance ids and only the subclass knows that.

  Nothing in this repository moves: every example that is addressed by name already wrote its id
  **twice**, once in the annotation and once in `super(...)`, and it was the `super` call that
  worked. That duplication reads like a convention and was a workaround for this defect.

  Found by `tools/central-smoke` on its first run, which is the argument for having it: the
  README's first agent printed `Hello from 02adb7cb-8a4a-…`, and no test in the repository was
  positioned to notice. `Agent#value()`'s Javadoc is corrected in the same change — it promised a
  kebab-case class-name default that nothing ever implemented, and that would have given every
  instance of a class the same address.

- **`Performative.createsCommitment()` documents what it reaches.** It returns `true` for
  `REQUEST`, `PROPOSE`, `CFP` and `AGREE`, but the runtime has two call sites, guarded on
  `AGREE` and on `REQUEST`, so a `CFP` or a `PROPOSE` records no commitment. The gap stays a
  deliberate deferral (ADR-009's 2026-09-01 amendment); the Javadoc no longer implies otherwise.


## [0.33.0] - 2026-09-09

### Added

- **`docs/knowledge.md`** — how `KnowledgeStore` and `EmbeddingProvider` fit together, what
  `dimensions()` and `modelId()` are for, and the `ErrorType` cases worth branching on. The page
  exists because the types finally have a user, not the other way round.

- **`EMBEDDING_BACKEND` for the examples**, through `ExampleEmbeddingProvider`, on the same terms
  `LLM_BACKEND` already used: local Ollama by default **regardless** of which `*_API_KEY` happens
  to be in the shell. `SupportChatbotExample` previously used OpenAI whenever `OPENAI_API_KEY`
  was set, which is the silent paid-backend behaviour `ExampleLLMProvider` was written to avoid.

### Changed

- **LangChain4j 1.12.2 → 1.20.0**, seven minors in one step. Verified before the bump rather
  than after: `javap` over every type agenor names — 11 core classes and the 8 provider builders,
  i.e. every `import dev.langchain4j.*` in the tree — reports **zero removed methods** and
  nothing deprecated on that surface. `Response`, `EmbeddingModel.embedAll(List<TextSegment>)`,
  `ToolSpecification` and the four exception types the embedding classifier branches on all
  survive unchanged.

  `OllamaEmbeddingProvider` gets `.dimensions(...)` back on its builder. It was dropped one
  release earlier with a comment explaining that LangChain4j 1.12.x had no such method; 1.19
  added it, and the comment goes with the workaround.

  On the classpath: `langchain4j-reactive-streaming:1.20.0-beta30` is new — a beta-versioned
  artifact that the *stable* `langchain4j-open-ai` and `-anthropic` depend on, which is
  LangChain4j's own versioning rather than a preview opt-in here. `mutiny-zero` moves 1.1.1 →
  1.3.1 and `jspecify` 1.0.0 → 1.0.1. Nothing else moved.

- **Jackson 2.21.1 → 2.22.1 and slf4j 2.0.17 → 2.0.18**, forced by the above. These are floors,
  not preferences: LangChain4j 1.20.0 requires them and the enforcer's `requireUpperBoundDeps`
  fails when a transitive asks for more than the managed version. `jackson-annotations` tracks a
  shorter scheme (2.22, not 2.22.1) — Jackson's versioning, not a typo.

- **`mutiny-zero` is pinned to 1.3.1 project-wide.** LangChain4j 1.20.0 pulls it via
  `langchain4j-reactive-streaming`; the A2A SDK 0.3.2.Final pulls 1.1.1, and
  `dependencyConvergence` fails on the split — correctly. 1.3.1 is binary-compatible for the
  surface A2A actually uses: `Tube`, `TubeConfiguration.withBackpressureStrategy`/`withBufferSize`,
  `BackpressureStrategy`, `ZeroPublisher.create` and `operators.Transform` are identical across
  the two releases, checked with `javap` against the A2A jars' own bytecode references rather
  than inferred from the version numbers.

  The pin sits in the **root** pom, not in `agenor-adapters`. `dependencyManagement` travels down
  the parent chain, not across a dependency edge, so pinned in the adapter module
  `agenor-examples` still saw the split.

- **The OpenAI and Ollama embedding providers are backed by LangChain4j**, like the LLM providers
  beside them, replacing ~300 lines of hand-rolled `java.net.http` and Jackson. No new dependency:
  `langchain4j-open-ai` and `langchain4j-ollama` were already non-optional here.
  `EmbeddingProvider`, `EmbeddingException` and `EmbeddingProviderFactory`'s signatures are
  unchanged. Two behaviour improvements come with it: failures are classified into
  `AUTHENTICATION` / `RATE_LIMIT` / `MODEL_NOT_FOUND` / `NETWORK` / `SERVER_ERROR` rather than by
  HTTP status — the Ollama provider previously answered `SERVER_ERROR` to everything — and blank
  input is rejected as `INVALID_INPUT` instead of being sent.

  **Why this and not a deprecation.** All five embedding types scored as unused surface, and the
  reason turned out to be the opposite of the usual one: `SupportChatbotExample` needed embeddings
  and had reimplemented them against LangChain4j directly, hand-rolling a 146-line provider factory
  of its own. The one place that needed the abstraction had walked around it. Deprecating would
  have deleted the answer and left the need — anyone doing retrieval over an LLM needs embeddings.
  The example now uses `EmbeddingProvider`, and its `EmbeddingConfig` is gone.

- **`HybridKnowledgeStore` takes an `EmbeddingProvider` and no dimension count.** The provider
  already knows how wide its vectors are, so there is nothing left for a caller to get wrong. It
  also embeds the corpus in **one batched call** instead of one request per document, and
  `isEmbeddingsEnabled()` now reports whether embeddings are actually contributing rather than
  whether a provider was supplied — an unreachable backend leaves the store on TF-IDF, and saying
  otherwise misreported where the answers came from.

### Removed

- **BREAKING (transitive classpath): `agenor-adapters` no longer brings in the `langchain4j`
  aggregate**, only `langchain4j-core` plus the three provider modules. Nothing in the tree
  imported the aggregate: it carries AI services, chains, chat memory, document loaders and the
  in-memory embedding store, and none of those packages appears in an import or a fully-qualified
  name anywhere. `ToolSpecification`, the one type that looked like it justified the dependency,
  lives in core.

  `opennlp-tools` (1.3 MB) leaves with it — a natural-language toolkit nothing here calls,
  inherited purely through the aggregate.

  **What breaks:** code reaching LangChain4j's AI services, chains or chat memory *through*
  agenor rather than declaring them. That was always an accident of packaging; declare
  `dev.langchain4j:langchain4j` in your own project if you want it.

  This is the zero-usage rule one level down from the census: offered surface that nothing names.

- **BREAKING: `WebConsoleServer`**, `@Deprecated(since = "0.4.0")` and superseded by
  `JettyWebConsole` per ADR-008, with zero uses outside its own test. Twenty-nine releases is
  window enough. The deprecated two-argument `RestAPIHandler` constructor went with it;
  `RestAPIHandler` itself is unchanged and is what `JettyWebConsole` builds.

  It survived that long because the deprecation carried `since` and nothing else. The removal
  audit reads `forRemoval = true` sites, so a deprecation that never promised a removal could not
  be overdue, could not be undated, and could not be flagged — see the tooling change below.

### Fixed

- **BREAKING (Redis): a message addressed to a node that has not started yet is no longer
  skipped forever.** The node's inbound consumer group was created at offset `$`, lazily, on
  the first `subscribeRecipient`. Every entry `XADD`ed to `agenor:node:<nodeId>` before that
  moment was unreachable: still in the stream, still counted by `XLEN`, never in the group's
  pending list — so neither `XREADGROUP` nor the loop's `XAUTOCLAIM` pass would return it, and
  the dead-letter queue added in 0.32.0 could not see it either. A message that never enters a
  group is not one the framework gave up on; it stopped existing.

  Two windows were open, and the ordinary one was not the small one: an agent registered in the
  directory but not yet started (`BaseAgent` subscribes on start), and a whole node that had not
  come up — a rolling deploy.

  The node group is now created at offset `0`, by `RedisMessageTransport`'s constructor rather
  than by the first subscribe. **Topic groups are unchanged at `$`**: a topic subscriber asks
  for what is published from now on, while a node stream's entries are addressed to an agent,
  not to a subscription. `RedisStreamClient` offers both and the caller picks, because the
  offset is a property of what the stream is for.

  Creating at `0` replays nothing that was already handled — a group that has just been created
  has consumed nothing, so `0` and `$` differ by exactly the entries being lost, and a group
  that already exists keeps its offset.

  **What this costs you: a `nodeId` now names a durable mailbox rather than a process.** Reuse
  one and the new node inherits whatever that stream still holds, bounded by `maxStreamLength`.
  Retire an ID for good with `DEL agenor:node:<nodeId>`. Recorded as an amendment to ADR-021,
  with `docs/adapters/redis.md` and `docs/messaging.md`.

  `RedisMessageTransportIT` pins both windows
  (`send_beforeAnySubscriber_isDeliveredOnSubscribe`,
  `send_toNodeThatNeverRan_isDeliveredWhenItStarts`). The first is a rewrite of a test that
  asserted the loss.

- **`RedisStreamClient.ensureConsumerGroup` said it avoided the race it left open.** Its Javadoc
  claimed to be "intentionally synchronous so that callers can rely on the group existing before
  publishing; avoids a race between subscribe and publish" — the group was only created on
  subscribe, so a publish before that raced and lost. No test caught it; the sentence was the
  only place the behaviour was described.

- **The support example's embedding failures now say which failure it was.** An unreachable
  daemon and a model that was never pulled are the same HTTP failure from the outside and need
  opposite responses. `HybridKnowledgeStore` reads `EmbeddingException.ErrorType` and prints
  "run `ollama pull nomic-embed-text`" or "start Ollama, or run with `EMBEDDING_BACKEND=none`".

- **The embedding error classifier only looked at the outermost throwable.** LangChain4j's Ollama
  model reports a dead daemon as `RuntimeException: java.net.ConnectException`, which came back
  as `UNKNOWN` — the least useful answer available for the most common failure. Every unit test
  passed while it did, because they threw the library's exceptions directly. The classifier walks
  the cause chain and there is a regression test for the wrapped shape.

### Tooling

- **`tools/api-census.sh --check` now fails on a `@Deprecated` carrying no `forRemoval`**, as a
  third failure shape beside overdue and undated. It is the least visible of the three and the
  one that announces nothing enforceable: a permanent, silent "don't use this", indistinguishable
  by tooling from a type nobody got around to finishing. Two sites existed project-wide; both
  were removed above, so the check is green with the rule on.

- **An entry point is no longer reported as dead surface.** `AgenorCLI` scored zero on every
  column while being the packaged product's front door: a `public static void main` is named by a
  build property or a command line, never by an `import`, so a reference count built on imports
  can never see it. It gets its own verdict — *entry point*, carrying no action. Deliberately not
  extended to reflection or `ServiceLoader`: `main` is declared in the type's own source, so
  recognising it needs no knowledge of how anything is wired, which is what the others require.

- The census's `dead surface` column is at **0** — one type removed, one given the user it
  already had, one rescored. `documented, unnamed` did not move (95 of 263), and every verdict
  that changed did so because the code changed, not because a page appeared or disappeared.

### Tests

- **`OllamaEmbeddingProviderIT`** verifies the embedding path against a real Ollama in
  Testcontainers, in the shape `OllamaProviderIT` established. The unit tests mock LangChain4j's
  `EmbeddingModel`, so three claims were being taken on faith: that `nomic-embed-text` produces
  vectors as wide as `dimensions()` declares — the number a vector store is sized with, where a
  mismatch fails in the caller and not here; that the vectors are semantically useful at all,
  which is the only reason to prefer them over the keyword store and which no mock can show; and
  that an unpulled model really arrives as `MODEL_NOT_FOUND`, which is what the support example's
  "run `ollama pull …`" message depends on.

  The third is why the class exists. The same assumption — that a real failure has the shape a
  unit test invents — had already produced one defect here, and this release fixed it.

### Documentation

- **Three false claims removed from user-facing pages**, none of which any test could catch:
  `docs/messaging.md` still said `MessageService` "is deprecated in 0.20.0 and will be removed in
  0.22.0" and that a compatibility bridge kept old code compiling — the type has not existed
  since 0.22.0, eleven releases ago; the same page's custom-backend sample constructed a
  `RedisMessageDispatcher` from a Spring `RedisTemplate`, which is not how that adapter is built;
  and `docs/directory.md` showed a `RedisAgentRegistry` that has never existed, the Redis adapter
  covering messaging only.

- `docs/messaging.md` opens with what the page is for instead of what it replaced in 0.20.0.

## [0.32.0] - 2026-09-05

### Added

- **A message the framework gives up on now has somewhere to go, on every transport.** Two
  types in `agenor-core`: `DeadLetter` (the message, the reason, the recipient, the attempt
  count, the time) and `DeadLetterQueue`, a port with `record` and `recent(int)`. Reading is
  the half that matters — a queue that could only be written to would be a logger with more
  steps.

  Before this, the outcome future ADR-033 introduced had exactly one downstream consumer,
  `ConsumerLoop.processMessage`. `InMemoryMessageDispatcher` joined the identical future in
  three places and answered every failure with `log.error`. The same agent, the same mailbox
  and the same throwing handler therefore produced a dead letter on Redis and a log line in
  memory. ADR-033 carries a dated amendment reversing the clause that made this deliberate.

  - `InMemoryDeadLetterQueue` (`agenor-runtime`) is the default and needs no wiring: a bounded
    buffer, 256 entries, wired into the three dispatcher paths that used to end in `log.error`.
    Overflow reaches it too, so a saturated mailbox no longer loses messages to a `log.warn`.
  - `RedisDeadLetterQueue` (`agenor-adapters`) reads the `<stream>:dlq` streams that already
    existed. Hand it to the runtime with
    `AgenorRuntime.builder().deadLetterQueue(factory.deadLetterQueue())`.
  - Three cases in `MessageDispatcherContractTests` now hold both transports to the same
    answer (5 tests to 8 on each). This case could not previously be *stated* in the
    cross-transport suite, because in memory there was nothing to assert against.

  **This records; it does not retry, and it is not supervision.** No restart policy, no
  backoff, no escalation. `DeadLetter.attempts` reads 1 on a transport without redelivery,
  which is a fact about that transport rather than a placeholder.

- **`GET /api/deadletters` in the web console**, with a count in the dashboard stat grid and a
  list beside the live events. Unlike the conversation view added in 0.31.0, this one is not
  in-memory only: it reads a port rather than a Java predicate, so the same page answers on
  either transport.

### Changed

- **BREAKING (Redis): an undeliverable direct message is no longer acknowledged and dropped.**
  `RedisMessageDispatcher.routeToLocalAgent` logged a warning, returned a completed future and
  let the consumer loop `XACK` — so a message addressed to an agent that had not yet subscribed
  on that node disappeared silently, on the one transport with a DLQ. It now fails the future,
  and the message is retried and dead-lettered like any other failure.

- **Redis dead-letter entries carry why.** Alongside `dlq_source_stream` and `dlq_source_id`,
  an entry now has `dlq_reason`, `dlq_attempts` and `dlq_at`. Provenance alone could not
  reconstruct a `DeadLetter`, whose `reason` is required. The main stream format is unchanged.

- **The Redis DLQ stream is trimmed** to `maxStreamLength`, like every other stream this
  adapter writes. It used a bare `XADD` and grew without bound, while
  `docs/adapters/redis.md` said otherwise.

- **A direct message to a registered agent nobody listens for is dead-lettered in memory**,
  where it used to leave a `log.trace` and nothing else. This is not the unknown-agent case,
  which still answers `AgentNotFoundException` on the sender's future before delivery is
  attempted — it is an agent that resolves in the directory with no subscriber, which in
  practice means registered and not yet started. That transport hands off synchronously and has
  no redelivery, so recording it is the only answer available; the reason reads
  `AgentNotFoundException: no handler is subscribed for agent '<id>'`.

  It is deliberately **not** a case in `MessageDispatcherContractTests`, and the attempt to make
  it one is why. On Redis the same message reaches the node stream, but consumer groups are
  created at `$` on the first `subscribeRecipient`, so an entry written before anything
  subscribed on that node is skipped forever — present in the stream, absent from the group's
  PEL, never dead-lettered. `RedisMessageTransportIT.send_beforeAnySubscriber_isNeverDelivered`
  pins that, so the gap is recorded rather than hidden behind a contract Redis does not keep.
  The other Redis sub-case, where a consumer loop is already running on the node, was fixed
  earlier in this release.

- **`AgentNotFoundException` from the Redis consumer loop says what actually happened.** It read
  "Agent not found in directory", which was never true on that path — the entry reached the node
  precisely because the agent *was* resolved. Both transports now say
  "no handler is subscribed for agent '<id>'".

- **`sendTo` to an agent in the same JVM now dead-letters for itself on Redis.** That route is
  a local fast path that never touches a stream, so a failing handler there was invisible to
  the consumer loop and to the DLQ. It is recorded after a single attempt — the message is
  kept, only the retry is missing, and only for that route.

### Removed

- **BREAKING: the condition and rate-limit families and `CronExpression` are gone.** They were
  deprecated in 0.30.0 naming 0.32.0 as their removal release, and this is 0.32.0.
  `tools/api-census.sh --check` had been exiting non-zero on all twelve since the version was
  opened; it exits clean now, and `forRemoval` in `*/src/main` is back to **0**.

  - Conditions: `Condition`, `ConditionContext`, `SystemMetrics` (`agenor-core`);
    `ConditionEvaluator`, `AgentCondition`, `SystemCondition`, `TimeCondition`
    (`agenor-runtime-ext`). Test the condition where the work happens.
  - Rate limiting: `RateLimiter`, `RateLimit`, `RateLimiterStats` (`agenor-core`);
    `TokenBucketRateLimiter` (`agenor-runtime-ext`). Use a resilience library for outbound
    work; for inbound pressure the mailbox bounds concurrent handlers (ADR-033).
  - `CronExpression` (`agenor-runtime-ext`), reached only by the `ScheduledBehavior` that
    0.30.0 removed.

  **No migration is needed unless you named one of these types directly**, and the measurement
  says almost nobody could have: outside the twelve themselves, no file in any `src/main`
  imported `dev.agenor.core.condition`, `dev.agenor.core.ratelimit`,
  `dev.agenor.runtime.condition` or `dev.agenor.runtime.ratelimit`. No `META-INF/services`
  entry, no Spring property, no auto-configuration bean and no configuration metadata key
  named them, so **no configuration changes shape** and `application.yml` files need no edit.

  `ADR-025`'s promotion criteria for `1.0.0` list `Condition` among the core interfaces that
  must not break; that list is now one shorter, and the ADR carries a scoped note saying so.
  The criterion itself is unchanged.

### Fixed

- **`agenor-examples/README.md`'s package map listed five examples that 0.30.0 deleted**
  (`ThrottledExample`, `ConditionalBehaviorExample`, `RetryExample`, `BatchProcessingExample`,
  `ScheduledExample`), so a reader following the map looked for files that are not there. The
  Level 1 table above it was already correct. `README.md`'s feature checklist had the same rot
  from the same release, advertising seven advanced behavior types that no longer exist.

- **`docs/index.md` sent a reader to `message-filtering.md` for rate limiting**, which that
  page has never covered.

- **Two documentation claims that were false as written.** `docs/adapters/redis.md` said the
  redelivery chain "runs all the way to your agent's code" without excepting the local
  `sendTo` fast path, which never reaches Redis; and `docs/messaging.md` promised that a
  saturated agent "applies backpressure to whatever is delivering to it" without saying that
  in memory the thing delivering is a virtual thread nobody awaits, so nothing reaches the
  publisher. Both now say which transport they mean. `docs/adapters/redis.md` also no longer
  claims there is no way to read the DLQ from code, and `docs/spring-boot-starter.md` no
  longer presents dead-lettering as something only `provider=redis` has.

- **The `/api/messages` javadoc had been orphaned** above `handleGetConversations` since
  0.31.0, documenting the wrong method.

## [0.31.0] - 2026-09-02

### Added

- **A conversation can now be read as a conversation, in two ways, and the documentation says
  which one works where.** JADE's Sniffer is the thing people remember about it, and until now
  Agenor could show you a flat list of messages and nothing above it.

  *Across nodes, no code required.* Every `agent.receive` span carries `conversation.id`, so
  filtering on that tag in any OpenTelemetry backend returns the whole exchange — CFP, proposals,
  acceptance, result — across every agent and node that took part. The collector is the fan-out a
  distributed sniffer would otherwise have to build. `docs/observability.md` now says so, with the
  Jaeger stack it already shipped.

  *Without a collector*, the web console groups the message sniffer's buffer:
  `GET /api/conversations` lists the ids with their message counts, `GET /api/conversations/{id}`
  returns one exchange oldest-first. Same data in code through
  `SnifferSupport.findByConversation(runtime, id)` and `getConversations(runtime)`, and on
  `MessageHistoryService` directly.

  **The console route is in-memory only, and this is now written down where you meet it.** The
  sniffer captures through `FilterableSubscriber`, which no remote backend implements by design
  (ADR-020: a Java predicate cannot be evaluated server-side). Against Redis it logs
  *"sniffer disabled"* at startup and captures nothing. That limit had never been stated
  anywhere; the span route exists precisely because it does not have it.


- **The mailbox emits an `agent.receive` span, so tracing an inbound message no longer depends
  on the transport that delivered it.** The Redis adapter emitted `message.receive` from its
  consumer loop; the in-memory dispatcher emitted nothing on the receive side. The same agent
  code was therefore observable on one transport and invisible on the other — the asymmetry
  ADR-032 left when it designated the mailbox drain as the home for receive-side telemetry and
  did not fill it.

  The span carries `agent.id`, `message.id`, `message.topic`, `agent.sender`,
  `message.correlation_id`, and two attributes available nowhere else: `mailbox.lane`
  (`dialogue` or `push`), the routing decision only the mailbox makes, and `conversation.id`,
  which is what lets a whole exchange be reassembled from spans. It is named apart from the
  transport's own `message.receive` so that on Redis the two nest rather than collide.

  Telemetry now reaches an agent the way its dispatcher and directory do:
  `AgenorRuntime` calls `BaseAgent.setTelemetry(...)` at registration, and `createMailbox` passes
  it on. An agent that is never registered, or a mailbox built with the three-argument
  constructor, keeps the no-op and behaves exactly as before.

  `DialogueMessage.CONVERSATION_ID_HEADER` and `PERFORMATIVE_HEADER` are now public constants.
  The mailbox reads the conversation id off a `Message` without building a `DialogueMessage`,
  and the key was a string literal repeated in four places.

### Changed

- **`ContractNetExample` reads the commitment its negotiation creates.** Accepting a proposal
  binds the winning worker, and the manager now prints what it is owed and by whom, then the
  commitment's state once the work is reported done:

  ```
  [Manager] Selected: worker-2
  [Manager] worker-2 now owes me: Task[type=data-processing, complexity=100] (ACTIVE)
  [Manager] Task completed by worker-2: SUCCESS
  [Manager] Commitment by worker-2 is now FULFILLED
  ```

  The manager also accepts with the task rather than with a congratulation, because the content
  of the `AGREE` becomes the content of the commitment — accepting with `"You win!"` left the
  tracker holding an obligation whose subject was a pleasantry.

### Fixed

- **A commitment's performer and requester now come from the protocol, not from the performative
  alone.** `DefaultCommitmentTracker` read `AGREE` as "the sender performs", which is right for
  `RequestProtocol` — you asked, I agreed, I perform — and backwards for Contract Net, where the
  initiator sends `AGREE` to *accept* a proposal and the participant is the party taking on the
  work. A contract-net manager therefore held an active commitment naming itself as the performer
  of the task it had just delegated, with the acceptance string as the content, while
  `getActiveAsRequester(managerId)` — documented as "commitments I'm waiting on" — returned
  nothing.

  `Protocol` gains `senderPerforms(Performative)` as a `default` method, with the static
  `Protocol.senderPerformsByDefault(...)` for implementations that override some performatives
  and defer the rest. `ContractNetProtocol` overrides it. This is where the question already
  belongs: `allowedPerformatives(state, isInitiator)` has read from the sender's perspective
  since ADR-029, because direction is a property of the protocol. A protocol you write yourself
  now participates without the tracker knowing about it.

  `DefaultCommitmentTracker` takes the `ProtocolRegistry` that resolves a message's protocol, and
  `DialogueCapability` hands it the same instance it uses itself. A tracker built without one
  keeps the previous behaviour for every message.

  Two related defects are recorded in ADR-009's amendment and deliberately not fixed here: the
  commitment record is created by the sender only, so the party that took the work on holds
  nothing; and although `Performative.createsCommitment()` reports four performatives,
  commitments are created for `REQUEST` and `AGREE` only.

- **`tools/api-census.sh` no longer reads a fenced package tree or ASCII architecture diagram as
  documentation.** `docs/dialog-protocol.md`'s "Package Structure" listing named
  `ProtocolState`, `ContractNetProtocol` and `QueryProtocol` nowhere except inside that box, so
  they scored **documented, unnamed** — a verdict whose two outcomes both point at removal — for
  a reason unrelated to whether anyone reads about them. Only a *bare* fenced block is excluded,
  though — a first cut stripped every fence alike, `` ```java `` samples included, and that took
  `AgentContext` and `SimpleTokenEstimator` down to **plumbing** even though `docs/*.md` shows
  working, tested code calling both. Only a bare fence (a diagram, a tree, a log line) is
  excluded now; a language-tagged one is kept, because it is the strongest form prose offers.

  A **documented, unnamed** type that also has `framework > 0` can be reached through a getter
  an example never has to name; the census explained this in prose but the verdict itself did
  not say so, and the same misreading recurred across independent reviews of the report. That
  verdict now reads **documented, unnamed — check getters**.

  `tools/api-census-diff.sh <before.md> <after.md>` compares two saved reports per type instead
  of by the summary counts, which a page deletion has fooled before. `CONTRIBUTING.md`'s release
  checklist now points to it where it already asked for the comparison.

- **The census now covers all nine modules that contain code, not five.**
  `agenor-adapters`, `agenor-adapters-persistence`, `agenor-spring-boot-starter` and
  `agenor-tools` had never been measured — two of them, the Spring Boot starter and the
  console/CLI, are how most developers meet the framework at all. Widened only after the
  fenced-block fix above landed, and read as its own diff: 67 new types, zero verdict changes on
  the 204 already measured. Totals move from 204 to 271, and **documented, unnamed** from 77 to
  96.

  The new surface came with one thing the previous five modules never had: an entry point.
  `AgenorCLI` scores **dead surface** — the census counts imports and same-package word matches,
  and nothing ever imports a class the JVM starts by fully-qualified name
  (`agenor-tools/pom.xml`'s `exec:java` `mainClass` property). It is documented, by example, in
  `agenor-examples/.../CLIExample.java`'s Javadoc, but as an `mvn exec:java
  -Dexec.mainClass=...` invocation, which the census's import index cannot see either. Recorded,
  not fixed: an entry point is invisible to this method the same way a getter path already is.

  `WebConsoleServer` also scores **dead surface**, and reading it turned up something the
  verdict itself did not: it has been `@Deprecated(since = "0.4.0")` — twenty-seven releases —
  with no `forRemoval`, so `--check` has never once seen it, because `--check` only audits
  deprecations that carry `forRemoval = true`. `JettyWebConsole` is the live implementation
  (**named by user code**) that ADR-008 says replaced it. A
  deprecation with no `forRemoval` at all is as invisible to every tool as an undated one, and
  nothing here checks for that shape either.

## [0.30.0] - 2026-09-01

### Changed

- **A composite behavior no longer declares a `BehaviorType`; it derives one from its
  `SchedulingHint`.** `SchedulingHint` has said since 0.14.0 that it exists because
  `BehaviorType` cannot answer the question for a composite — a sequence is cyclic or one-shot
  depending on whether it carries an interval — and it was then applied to one branch of the
  hierarchy while the scheduler kept dispatching on the enum. `SimpleBehaviorScheduler` now
  routes every `CompositeBehavior` to the hint before looking at the type at all, and
  `CompositeBehavior.getType()` returns `CYCLIC` for a repeating composite and `ONE_SHOT`
  otherwise. `SequentialBehavior` and `ParallelBehavior` lost their `getType()` overrides;
  `FSMBehavior` keeps its own, because a state machine really is a third shape.

  Behaviour is unchanged for every composite in the tree. If you wrote your own
  `CompositeBehavior`, you can delete its `getType()` override.

- **`ParallelBehavior` is no longer deprecated.** Its 0.28.0 deprecation said in its own text
  that it was about the annotation route — "deprecated as an annotation target … building the
  composite directly keeps working" — but the annotation sat on the class, which scheduled the
  class itself for deletion and left `BehaviorType.PARALLEL`'s migration note pointing at
  something that would not survive the same release. The annotation route is gone with the
  constant; the class stays, alongside its sibling `SequentialBehavior`, which was never
  deprecated at class level.

- **`ExtBehaviorAnnotationExtension` now serves `FSM` alone**, having delivered seven types
  before the constants that reached six of them were removed. Whether an SPI is the right shape
  for a single type is left open on purpose: it is a decision about the extension point, not a
  consequence of this removal.

- **Level 1 of the examples learning path is one example instead of five.**
  `CoreBehaviorsExample` shows `ONE_SHOT`, `CYCLIC` and `FSM` in a single agent, with an
  annotated method and a built composite side by side. It replaces `ThrottledExample`,
  `ConditionalBehaviorExample`, `RetryExample`, `BatchProcessingExample` and `ScheduledExample`,
  each of which demonstrated a type that no longer exists.

### Deprecated

- **The twelve types that existed only to serve the removed behavior types are deprecated for
  removal in 0.32.0.** `docs/architecture.md` had already written the finding down — "rate
  limiting and `Condition` gating exist to serve behavior types deprecated in 0.28.0" — and what
  this release changes is that those types are now gone, so what served them serves nothing.

  The measurement, taken after the removal above: outside `dev.agenor.core.condition` and
  `dev.agenor.runtime.condition`, **no file in the tree imports either package**; the same holds
  for `dev.agenor.core.ratelimit` and `dev.agenor.runtime.ratelimit`. Each family is a closed
  island whose members are named only by each other. There are no examples, and the one
  user-facing page that named them is the one quoted above.

  - Conditions: `Condition`, `ConditionContext`, `SystemMetrics` (`agenor-core`);
    `ConditionEvaluator`, `AgentCondition`, `SystemCondition`, `TimeCondition`
    (`agenor-runtime-ext`). Test the condition where the work happens.
  - Rate limiting: `RateLimiter`, `RateLimit`, `RateLimiterStats` (`agenor-core`);
    `TokenBucketRateLimiter` (`agenor-runtime-ext`). Use a resilience library for outbound work;
    for inbound pressure the mailbox bounds concurrent handlers (ADR-033).
  - `CronExpression` (`agenor-runtime-ext`), reached only by the removed `ScheduledBehavior`.

  Two things worth recording rather than quietly fixing. `Condition` was listed in `CLAUDE.md`
  as one of the core contracts `agenor-core` defines; it was **designed** as one and never
  became one, and the list could not tell you the difference. And `SlidingWindowRateLimiter` was
  removed in this same release on the stated grounds that "the rate limiting the framework does
  itself goes through `TokenBucketRateLimiter`" — once `ThrottledBehavior` went, nothing goes
  through that either. Both notes are now in the deprecation Javadoc, where the next reader
  meets them.

  `CompletionStrategy` is **not** deprecated. It was on the same tail, reachable only through
  `ParallelBehavior`, and it keeps a real user because that class survived.

### Removed

- **The twelve `BehaviorType` constants deprecated in 0.28.0 are gone, with the eleven
  `@Behavior` elements that parameterised them and the fourteen types they reached.** Three
  constants remain — `ONE_SHOT`, `CYCLIC`, `FSM` — which is the number of answers the enum has
  to the only question it asks: when does this work run. `tools/api-census.sh --check` went from
  38 overdue entries to zero.

  BREAKING CHANGE:

  Removed `BehaviorType` constants, and where each concern belongs now:

  - `WAKER` — use `ONE_SHOT` with `@Behavior(initialDelay = "...")`, which honours the delay.
    A waker was a polling behavior and the scheduler drove it exactly once, at registration,
    when its wake condition was by construction still false; through the annotation it never
    fired.
  - `EVENT_DRIVEN` — use `@AgenorMessageHandler`. This one never worked either: the processor
    subscribed the behavior to a topic derived from the method name and to nothing else, and the
    scheduler skips event-driven behaviors on purpose.
  - `CUSTOM` — implement `Behavior` and let its owner drive it. Its scheduling path parked a
    platform thread per behavior in the common pool and could not be cancelled.
  - `CONDITIONAL` — gating is a property of a behavior, not a kind of one. Test the condition
    where the work happens.
  - `THROTTLED` — rate limiting wraps a call rather than scheduling one. Use a resilience
    library outbound; inbound, the mailbox drain is where receive-side policy belongs
    (ADR-032, ADR-033).
  - `BATCH` — buffering inbound messages has been the mailbox's concern since ADR-032. Batch
    your own data in your handler.
  - `RETRY` — Resilience4j and Failsafe do this better, and compose with the timeouts and
    bulkheads that arrive with the same problem.
  - `CIRCUIT_BREAKER` — a resilience pattern rather than an agent concept; the class serving it
    went in 0.29.0.
  - `SCHEDULED` — cron is a scheduling concern: drive the agent from whatever already owns your
    schedule, or use `CYCLIC` for a fixed cadence.
  - `PIPELINE` — `SequentialBehavior` covers ordered stages and has real callers.
  - `SEQUENTIAL`, `PARALLEL` — build a `SequentialBehavior` or `ParallelBehavior` and add it
    with `agent.addBehavior()`. Both classes are still here. An annotation cannot carry a list
    of children, which is what made these two constants unable to express what they named.

  Removed `@Behavior` elements, all of which parameterised a removed constant: `condition`,
  `rateLimit`, `batchSize`, `maxWaitTime`, `maxRetries`, `backoff`, `cron`, `stepTimeout`,
  `parallelStrategy`, `requiredCompletions`, `childTimeout`.

  Removed types:

  - `dev.agenor.core.exceptions.MessageException` — nothing threw, caught or declared it.
  - `dev.agenor.runtime.behavior.WakerBehavior`, `EventDrivenBehavior` — see the constants above.
  - `dev.agenor.runtime.behavior.advanced.BatchBehavior`, `ConditionalBehavior`, `RetryBehavior`,
    `ScheduledBehavior`, `ThrottledBehavior` — see the constants above.
  - `dev.agenor.runtime.filter.CompositeFilter`, `PredicateFilter` — `MessageFilter.and/or/negate`
    and `MessageFilter.of(Predicate)` in `agenor-core` do this, and have users.
  - `dev.agenor.runtime.hitl.WebhookApprovalNotifier` — implement `ApprovalNotifier` against
    whatever your deployment actually notifies.
  - `dev.agenor.runtime.ratelimit.SlidingWindowRateLimiter` — the framework's own rate limiting
    goes through `TokenBucketRateLimiter`.
  - `dev.agenor.runtime.guardrail.JsonSchemaOutputGuardrail` — apply a JSON-schema library inside
    an `OutputGuardrail` you write.
  - `dev.agenor.runtime.memory.llm.TokenBudgetManager` — token budgets reach users through
    `LLMMemoryManager` and the context-window strategies.

### Fixed

- **An `@AgenorMessageHandler` can now be asynchronous, and until this release it could not
  be.** The framework's primary documented way to receive a message could only be written as a
  `void` method: `isValidMessageHandlerMethod` accepted `void` or `Void` and nothing else, so a
  handler declaring `CompletableFuture<Void>` was rejected as an invalid signature, logged as a
  warning, and never registered. The only shape left for asynchronous work — start a chain,
  return — is the one that opts out of every guarantee ADR-033 makes: D-5, that a handler's
  failure is no longer swallowed, and D-2, that in-flight handlers are bounded. Both count what
  a handler *returns*, and a `void` method returns as soon as it has started the work.

  A handler may now return a `CompletionStage`, and the framework waits on it: the message is
  acknowledged when the stage completes, a failure in the chain reaches the transport rather
  than vanishing, and the work counts against the mailbox's limit on concurrent handlers. A
  `void` handler behaves exactly as before. Any other return type is still rejected.

  `LLMDirectMessagingExample` was the shipped demonstration of the pattern that opts out — three
  researchers and a coordinator, each doing `llm.chat(...).thenAccept(...)` from a `void`
  handler — and now returns its chains. Running it shows the difference directly: an agent
  stopped while its LLM call is still in flight now logs *"Mailbox … stopped with handlers still
  running"*, where before the mailbox saw nothing running and shut down on a false all-clear. The cross-transport case is in
  `MailboxDeliverySemanticsIT`: a handler whose returned future fails is redelivered and reaches
  the dead-letter stream, exactly as one that throws. It cannot live in
  `MessageDispatcherContractTests` — that suite is in `agenor-core`, which cannot see
  `BaseAgent` or the annotation processor.

- **The behavior scheduler no longer parks an unreclaimable platform thread per behavior.**
  `scheduleCustom` ran a `Thread.sleep` loop on `ForkJoinPool.commonPool` with no
  `ManagedBlocker`, never registered itself in `scheduledBehaviors` — so `cancel()` could not
  reach it — and served `CUSTOM`, `CONDITIONAL`, `THROTTLED` and `BATCH`. It lost every caller
  with those four constants and was deleted rather than repaired. `scheduleWaker` went the same
  way.

## [0.29.0] - 2026-08-31

### Changed

- **`docs/mailbox.md` is gone; the two rules it held that change your code are in
  `docs/messaging.md`.** The mailbox is infrastructure — you never create one, wire one or call into
  one — and a dedicated user-facing page for it was exactly what the project's rule that plumbing
  stays out of user-facing documentation is written against. What survives is the part a reader acts
  on: handlers for one agent may overlap and are not serialised, and a handler must be idempotent
  because a transport with redelivery will run it again. Both now sit in *Delivery Semantics*, where
  they correct two claims that had been false since 0.27.0 — that page still said delivery was
  "at-most-once" and that there was "no backpressure", neither of which survived ADR-032 and
  ADR-033. Why the inbound path is shaped this way stays in those two ADRs, which is where a
  maintainer looks and a user does not.

  The mailbox itself is unchanged. Nothing was deprecated: `MailboxConfig`, `OverflowPolicy`
  and `MailboxOverflowException` are still public and still supported. They now have no
  documentation page and no user outside `src/main`, which is a question about them rather than
  an answer, and it is recorded as such rather than settled by deleting them.

### Removed

- **The six deprecations whose removal was promised for this release are paid.** All six were
  past their own date the moment `0.29.0-SNAPSHOT` opened, which is what
  `tools/api-census.sh --check` exists to say out loud — it exited non-zero on every one of
  them. Each had zero users outside its own test or its own demonstration, so the census
  verdict and the removal are the same decision, taken twice.

  BREAKING CHANGE:

  - `LLMRequest.builder(String model)` — use `LLMRequest.builder()` and `.model(String)` when
    a per-request override is actually needed. Deprecated since 0.16.0, thirteen releases. Its
    only caller anywhere was the test asserting that `builder(null)` does not throw; the
    equivalent guarantee on `builder().model(null)` is now what that test asserts.
  - `LLMMemoryQuery` — build the query arguments at the call site. It was the only type in the
    census with a zero in every column: no framework code, no example, no documentation page.
  - `CircuitBreakerBehavior`, `PipelineBehavior`, `ReflectionBehavior` — with
    `CircuitBreakerExample`, `PipelineExample` and `ReflectionExample`, which existed to
    demonstrate them and were their only callers. Circuit breaking belongs to a resilience
    library; `SequentialBehavior` already covers ordered stages and has real callers; compose
    a critique loop with `ReflectionStrategy`, which survives and is where the judgement lives.
  - `DialogueCapability.initialize(MessageDispatcher)` — call `initialize()`, which resolves
    the dispatcher from the agent. No `src/main` file called the overload; the twenty-one call
    sites were all in one test, whose fake agent returned `null` from `getMessageDispatcher()`
    precisely so the overload had to be used. Giving the fake a dispatcher migrated all of them.

  `BehaviorType.CIRCUIT_BREAKER` and `BehaviorType.PIPELINE` deliberately **stay** until their
  own date of 0.30.0. A constant is what a user writes in `@Behavior(type = …)`, so it is the
  unit of the deprecation contract; retiring it a release early to tidy up after the class
  would break the promise the annotation made, in the release whose subject is keeping them.

  Two consequences worth stating rather than discovering. `ReflectionBehavior` was the sole
  emitter of the `reflection.iteration` span, so that span no longer exists — ADR-019's table
  lists an instrument with no source. And ADR-012 remains **Accepted** and is unaffected: its
  decision was to place `ReflectionStrategy` in `agenor-core`, and the strategy is what stayed.

  This takes the surface scheduled for removal from 44 to 38, and `--check` from red to green.
  The count going *down* is the point: it measures surface still scheduled, not work done.

### Fixed

- **The core Javadoc taught a constant that is being removed.** `Behavior.getType()` said to
  "use `BehaviorType.CUSTOM` for behaviors that don't fit standard patterns", and
  `CompositeBehavior`'s implementation example returned it — while `CUSTOM` is deprecated for
  removal in 0.30.0 with no user of any kind. Both now teach the answer that already exists in
  the code: a composite has no type of its own and answers with the one its `getSchedulingHint()`
  implies, `CYCLIC` when it has an interval and `ONE_SHOT` when it does not. Doing this before
  the removal is what keeps that release mechanical instead of turning it into a redesign.

- **`Agent`'s class Javadoc still contained both fictions that 0.29.0 had already fixed
  twenty lines lower.** The fix to `addBehavior`'s example replaced an invented
  `CyclicBehavior(String, Runnable)` constructor and a `MessageBehavior` type that exists
  nowhere — and the class-level example above it used the same two. It now uses the real factory,
  `CyclicBehavior.from(name, interval, action)`. A sweep of every type used *as a type* inside a
  `{@code}` block across all of `src/main` — `new X(`, `extends X`, `X.method(`, `X var =` —
  turned up one more: `@RequiresApproval`'s only example had a behaviour `extends AgentBehavior`,
  which does not exist, and named `WebhookApprovalNotifier`, which is dead surface already
  deprecated for removal.

- **`MessageHandler`'s error-handling contract described the framework as it was before
  ADR-033.** It promised an unhandled exception would "not affect other handlers or messages"
  and would "be logged by the message service". The first is now the opposite of true — a failed
  future is exactly how the failure reaches the mailbox, which then does not acknowledge the
  message, so it is redelivered and eventually dead-lettered — and the second names
  `MessageService`, a type removed at 0.22.0. `sync()`'s own note claimed it *prevented*
  propagation, which inverts the mechanism ADR-033 D-5 depends on. `MessageService` also appeared
  as a live type in two of the interface's code examples, one of them as a method parameter; both
  now use `TopicSubscriber.subscribeTopic`, which is the API that exists.

- **The README's first paragraph names an audience instead of a lineage.** It opened with
  *"a contemporary multi-agent framework … modernizing the concepts pioneered by JADE"*, which
  answers *what this is* rather than *who it is for*. The JADE lineage is still there, one
  paragraph down, where it informs rather than introduces.

- **`javac` now rejects a broken Javadoc reference at compile time.**
  `-Xdoclint:all,-missing` on `maven-compiler-plugin`. javac already parses the Javadoc while
  compiling, so validating it costs nothing and moves the check from *"when the release is
  published"* to `mvn compile`. The whole reactor compiles with zero diagnostics, so it needed
  no cleanup campaign — only four unescaped `<` in one example's prose (`CPU < 50%`, which javac
  reads as an opening tag). `-missing` stays off deliberately: it asks whether everything is
  documented, a different question from whether what is written is correct, and would bury the
  second under thousands of absent `@param` tags.

- **The build fails in `validate` when `JAVA_HOME` is not a JDK 21+.** `README.md` and
  `CONTRIBUTING.md` have always said "Java 21+" and nothing checked it; a wrong `JAVA_HOME` died
  inside the compiler with `release version 21 not supported`, naming neither the requirement nor
  the fix. `requireJavaVersion` joins the existing enforcer execution. A version number was never
  the whole requirement, either — a JRE satisfies it and still has no `javac` — so both
  prerequisite lists now say **JDK**, and the enforcer message says so too.

- **The integration tests skip when Docker is absent instead of failing.**
  `@EnabledIfSystemProperty(named = "integration.tests.enabled")` asks whether you requested
  them, not whether the machine can run them. On a host with no reachable daemon the ten ITs
  errored, Testcontainers cached the first failure (*"Will not retry"*), the reactor stopped in
  `agenor-adapters`, and four ITs in later modules were never reached — four errors, six tests
  silently not run, nothing wrong with the code. `@EnabledIfDockerAvailable` now asks the second
  question: 49 tests skipped with the reason recorded, and the build reaches the last module.

- **`OllamaProviderIntegrationTest` is now `OllamaProviderIT`.** Ending in `Test` matched
  surefire's default includes, so the suite's heaviest Docker test — it pulls the ollama image
  and a 397MB model — ran in the unit-test phase, discovered by a different convention from the
  nine tests it belongs with. The root pom already says `*IT.java` means an integration test
  needing Docker.


- **`@AgenorMessageHandler` documented a wildcard feature that does not exist, and used one in
  its own example.** The Javadoc promised that `"orders.*"` matches `"orders.new"` and that
  `"#"` matches any topic; the example subscribed to `"inventory.*"`; `docs/message-filtering.md`
  repeated it with the comment *"Topic already filtered by annotation pattern"*. Both delivery
  paths resolve a handler by exact map lookup — `InMemoryMessageDispatcher.deliverToTopic` does
  `topicSubscriptions.get(topic)` and `BaseAgent.handleDirectMessage` does
  `directTopicHandlers.get(message.topic())` — so such a handler was registered and never fired.
  No test covered it and no example used it: the only place a pattern appeared was the
  documentation promising it.

  The promise is gone from the annotation, from `value()` (whose *"wildcard support is
  implementation-dependent"* was the hedge that kept a false claim alive) and from the guide,
  each now pointing at the mechanism that does work — `TopicFilter.wildcard()` applied through
  `FilterableSubscriber.subscribeFiltered()`, which is almost certainly where the claim came
  from: the filter's capability was attributed to the annotation.

  **A pattern is now rejected when the agent is registered**, naming the topic, the reason and
  the alternative. It is raised outside the per-handler `catch` that logs and continues, because
  this is not one handler that failed to build — it is an agent whose declared contract cannot be
  honoured. Silence cost an afternoon; a startup error costs a minute.

  Wildcard subscription was deliberately **not** implemented. Nothing uses it, nothing tests it,
  and making a Javadoc sentence true is not a reason to add a third way to route a message.

- **`Agent.addBehavior`'s Javadoc example was fiction, in the central interface of the core
  module.** Not one of its three lines was real: `MessageBehavior` does not exist anywhere in
  the repository, `TopicFilter` has no `matching()` (its wildcard factory is `wildcard()`), and
  `CyclicBehavior`'s constructors are `protected` and take `(Duration)` or `(String, Duration)`
  — not the `(String, Runnable, Duration)` the example invented, which is what the real factory
  `CyclicBehavior.from(name, interval, action)` already does. The example now uses that factory
  and the anonymous-subclass idiom the shipped examples actually use, and says plainly that
  reacting to a message is not a behavior but `@AgenorMessageHandler`.

  `-Xdoclint` does not reach inside `{@code}` blocks, so nothing catches this class of defect;
  a sweep of every type named in a Javadoc code block across `src/main` turned up no other
  invented framework type.

- **An agent's `@AgenorMessageHandler` topic subscriptions outlived it.**
  `AgentAnnotationProcessor` kept only `subscriptionId()` from `subscribeTopic()`, for a log
  line, and discarded the `Subscription` itself — so nothing could ever cancel it and the
  subscription survived the agent for the life of the process. `BaseAgent` already held and
  released its own direct-message subscription; the asymmetry was the defect. The handle is now
  handed to the agent via `registerTopicSubscription()` and released on stop, next to
  `unsubscribeDirectMessages()`.

- **Removing the `AgentDirectory` facade broke Javadoc, and 0.28.0 shipped that way.**
  `AgentQuery` lives in `dev.agenor.core` and referred to `{@link AgentDirectory}` unqualified,
  which resolved to the facade in its own package until the facade was removed. `mvn clean
  verify` stayed green through the entire release — `verify` does not run javadoc, and neither
  does `build.yml` — so the error first appeared in `deploy-docs.yml`, which runs on `release:
  published`. The published API documentation for 0.28.0 was never generated. The reference is
  now qualified; nothing about runtime behaviour was ever affected.

  The pre-removal audit grepped for the fully-qualified name and missed this the same way it
  missed `AgenorRuntime`: a name that resolves without being spelled out. There it was
  `import dev.agenor.core.*`, here same-package resolution inside a Javadoc tag. The compiler
  caught the first kind. Nothing caught this one, because Javadoc references are not compiled.

- **Two tests in `agenor-runtime-ext` passed only under surefire's default invocation.**
  `WebhookApprovalNotifierTest` registered `WireMockExtension` as a *static* field, binding its
  lifecycle to the enclosing class — which has four `@Nested` children. Any `-Dtest=…` puts
  surefire in specified-tests mode, where those are discovered as separate entries sharing the
  one static object, so an `afterAll` from one stopped the server another still needed: 492
  tests, one error, every time. An instance field binds per test method instead. Separately,
  five approval tests called `execute()`, slept 50ms and took `getPendingRequests().getFirst()`
  — a guess rather than a wait, which threw `NoSuchElementException` under load. They now poll.

## [0.28.0] - 2026-08-29

### Deprecated

- **The behaviour taxonomy keeps the three types that have users.** `tools/api-census.sh` now
  counts `BehaviorType` constants as well as types, because a user writes
  `@Behavior(type = THROTTLED)` and never names `ThrottledBehavior` — so every annotation-driven
  behaviour had been scoring zero example references for a reason unrelated to whether anyone
  used it. Across the 90 example files, `CYCLIC` is named by 18, `ONE_SHOT` and `FSM` by two
  each, and the other twelve constants by their own demonstration or by nothing.

  The usage count is not the whole argument, and on its own it would not justify removing a
  concept rather than waiting for a user. `SchedulingHint` has said the rest since 0.14.0: the
  scheduler consults it *"instead of relying on `BehaviorType` alone"* because
  *"control-flow composites (`RETRY`, `CIRCUIT_BREAKER`, `FSM`, `PIPELINE`) are wrappers
  triggered by external events."* A wrapper is a decorator, not a schedule, and `BehaviorType`
  had been answering two questions at once. Classifying by that criterion reaches the same three
  survivors the usage count does.

  Deprecated for removal in 0.30.0: `EVENT_DRIVEN`, `WAKER`, `CUSTOM`, `PIPELINE`,
  `CIRCUIT_BREAKER`, `PARALLEL`, `SEQUENTIAL`, `CONDITIONAL`, `THROTTLED`, `BATCH`, `RETRY`,
  `SCHEDULED`, together with the eleven `@Behavior` elements that exist only to parameterise
  them (`condition`, `rateLimit`, `batchSize`, `maxWaitTime`, `maxRetries`, `backoff`, `cron`,
  `stepTimeout`, `parallelStrategy`, `requiredCompletions`, `childTimeout`) and the eight
  behaviour classes nothing else names. Each constant's Javadoc names where its concern belongs
  instead: a resilience library for retry, circuit breaking and outbound rate limiting; the
  mailbox drain for inbound shaping (ADR-032, ADR-033); `CompositeBehavior` with its
  `SchedulingHint` for composition; a strategy on `LLMAgent` for LLM reasoning patterns, as
  reflection already is.

  `SequentialBehavior`, `ParallelBehavior` and `CompositeBehavior` remain as classes — only
  their annotation route goes. `OrderOrchestratorAgent` composes them directly, which is the
  supported way.

  **Two of the twelve never worked.** `EVENT_DRIVEN` built a behaviour subscribed to a topic
  derived from the method name and to nothing else, and `SimpleBehaviorScheduler` skips
  event-driven behaviours on purpose, so nothing ever called it. `WAKER` is a polling behaviour
  that the scheduler drove exactly once, at registration, when its wake condition was by
  construction still false — so through the annotation it never woke. Both had unit tests; both
  were tested at the class and never through the wiring.

- **Seven types nothing in the repository references**, for removal in 0.30.0: `PredicateFilter`
  and `CompositeFilter` (superseded by `MessageFilter.of` and `MessageFilter.and/or/negate` in
  `agenor-core`, which have users), `SlidingWindowRateLimiter`, `JsonSchemaOutputGuardrail`,
  `TokenBudgetManager`, `WebhookApprovalNotifier` — whose only mention in the tree is the
  `@RequiresApproval` Javadoc snippet offering it — and `MessageException`, an exception nothing
  throws, catches or declares.

The public surface scheduled for removal goes from 7 to 45: **20 types, 12 enum constants and
13 members**. One removal does land — the `AgentDirectory` facade, below — and every other
deprecated API keeps working until 0.29.0 or 0.30.0 as its Javadoc says.

- **Two deprecations that named no release now name one.** `LLMRequest.builder(String)` has
  carried `forRemoval = true` since 0.16.0 and
  `DialogueCapability.initialize(MessageDispatcher)` since 0.26.0, neither with a target
  release. Both are now scheduled for **0.29.0**. A deprecation with no declared release can
  never *become* overdue, so nothing would ever have flagged it — which is how the
  `AgentDirectory` facade outlived its own date by four releases unnoticed.

### Fixed

- **`initialDelay` was documented for two behaviour types and honoured by neither.** The
  `@Behavior` element advertised itself as *"applicable to CYCLIC and SCHEDULED"*, and
  `createOneShotBehavior` and `createCyclicBehavior` both ignored it: the only reader was
  `createWakerBehavior`, whose behaviour never fired. The delay now lives where a delay belongs
  — `Behavior.getInitialDelay()` is read by `SimpleBehaviorScheduler` for both one-shot and
  cyclic scheduling, so `@Behavior(type = ONE_SHOT, initialDelay = "10s")` runs once after ten
  seconds and a cyclic behaviour waits before its first tick and then keeps its interval. An
  absent `initialDelay` still means *start now*: `parseDuration` answers a blank string with one
  second, which is the right default for `interval` and would have postponed every behaviour
  that never asked to be delayed.

### Changed

- **A `@Behavior(type = ONE_SHOT, initialDelay = "5s")` that ran immediately now waits five
  seconds.** The element was ignored before, so this moves from silently wrong to documented —
  but it is observable, and it is the one behaviour change in this release.

- **The documentation stops offering plumbing as surface.** `docs/architecture.md` listed types
  by module in §1, §3, §4 and §16; 55 of the 112 types the census reported as *documented but
  named by no user code* were named by that one page. Its inventories are replaced by the seams
  a user actually names, and the behaviour section now points at the guide. Eleven behaviour
  pages are removed with their nav entries, `docs/behaviors/README.md` covers the three
  surviving types plus what is deliberately not a behaviour, and the filtering guide is written
  against `MessageFilter`'s own combinators rather than the ext duplicates.

- **`CONTRIBUTING.md` taught an API removed at 0.22.0.** Its canonical "Good" sample and the
  test beneath it both called `messageService.send(...)`; no `MessageService` type has existed
  in the tree for six releases. Both are rewritten against `MessageDispatcher`.

- **`tools/api-census.sh --check` audits the removal schedule and exits non-zero.** It reports
  two failures: a declared release at or below the version being built, and — the worse one —
  `forRemoval = true` with no release declared anywhere, which can never become overdue and so
  would never be flagged. The report the script prints without the flag is unchanged. Nothing
  runs the check automatically; it is a command you can run, not a gate in CI.

### Removed

- **`dev.agenor.core.AgentDirectory` is gone.** Change the import to
  `dev.agenor.core.directory.AgentDirectory` — same simple name, same methods, same behaviour,
  only the package path differs. This is the release's one breaking change.

  It matters beyond the one interface. The facade was deprecated at 0.22.0 with a Javadoc
  promising removal at 0.24.0, and it was still shipping at 0.28.0. This release takes the count
  of surface scheduled for removal from 7 to 45 on the argument that the number measures a
  decision rather than an intention; postponing an overdue removal a fifth time while making
  that argument would have been the release contradicting its own thesis.

  Nothing is lost with it. The five `default` bridge methods it carried are overridden concretely
  in both `InMemoryAgentDirectory` and `CompositeAgentDirectory`, and
  `JdbcAgent{Resolver,Discovery,Presence}` implement the capability interfaces directly — no
  implementation ever inherited a default. Its `heartbeat` default was read-then-write and its
  own Javadoc admitted the race; the implementations do that touch atomically under
  `computeIfPresent` (ADR-028). Removing the facade removed a documented race rather than
  introducing one.

  If you reach the directory through `AgenorRuntime.getAgentDirectory()`, nothing changes for
  you: the accessor returned the deprecated type only because `AgenorRuntime` imports
  `dev.agenor.core.*`, and it now returns the replacement.

- `AgentContextExample` and `WebConsoleExample`, whose only reason to exist was to demonstrate a
  type that the framework itself depends on. The types stay; the demonstrations were the census's
  *plumbing with a demo* verdict, and deleting them is what that verdict asks for. The
  demonstrations of the newly deprecated behaviours stay until 0.30.0, with the APIs they show.


## [0.27.0] - 2026-08-25

### Added

- **A first-agent path that fits in fifteen minutes.** `QuickStartExample` plus
  [Your First Agent](docs/first-agent.md): one agent asks, another answers, and the page states
  the number of concepts it costs — six — so that the count can be defended rather than
  assumed. `docs/getting-started.md` now sends a newcomer there instead of to a
  production-style FSM orchestration example.

- **`tools/api-census.sh`** — counts, for every public type in the runtime modules, who names it
  in code and who documents it, and separates a *use* from a *demonstration*: an example whose
  only reason to exist is to show an API off is not evidence anyone needs it. It reads the tree
  only — no build, no network — and writes its report to stdout.

- **Every `BaseAgent` now has a mailbox, and it owns the agent's inbound path (ADR-032).**
  An agent that also spoke the dialogue protocol subscribed to its own recipient channel
  **twice** — once from `BaseAgent.autoSubscribeDirectMessages()`, once from
  `DialogueCapability.doInitialize()` — and what happened next depended on which dispatcher
  was wired in. `DefaultAgentMailbox` registers the agent's single persistent
  `subscribeRecipient` and drains it with one consumer: a message carrying a known
  performative goes to `@DialogueHandler`, everything else to `@AgenorMessageHandler` /
  `onDirectMessage()`. Routing happens once, in one place, and identically on every transport.

  `AgentMailbox`, `MailboxConfig` and `OverflowPolicy` live in `agenor-core`;
  `DefaultAgentMailbox` in `agenor-runtime`. No new SPI and no runtime accessor (ADR-027 C1
  and C2): the mailbox is reached through the agent that owns it, via `BaseAgent.mailbox()`,
  which is typed on the contract. Two protected hooks on `BaseAgent`, both read once at
  start: `mailboxConfig()` for a different capacity or policy, and `createMailbox()` to
  supply a different `AgentMailbox` altogether — the only place the runtime's implementation
  is named.

  The mailbox is `BaseAgent`'s. The `Agent` interface declares no message handling, so there
  is no lane for a drain to route non-dialogue traffic into; an agent implemented directly
  against `Agent` keeps whatever inbound path it arranges for itself, and `DialogueCapability`
  still subscribes on its behalf. Nothing changes for such agents — the framework never gave
  them a recipient subscription.

  ```java
  @Override
  protected MailboxConfig mailboxConfig() {
      return new MailboxConfig(4096, OverflowPolicy.REJECT);
  }
  ```

  Transient subscribers are unaffected: correlated request/reply helpers such as
  `AgenorA2AAdapter.sendInternal()` still subscribe for the life of one request. The
  invariant is one *persistent* subscription per agent, not one subscription ever.

  See [ADR-032](docs/adr/ADR-032-agent-mailbox-single-inbound-path.md) and
  [the mailbox guide](docs/mailbox.md).

### Changed

- **A handler that throws is now retried instead of being swallowed (ADR-033).** ADR-032 gave
  the mailbox the agent's inbound path and placed delivery semantics out of scope, on the
  reading that the mailbox added none. What it did was *end* the chain the Redis adapter
  provides and documents: `BaseAgent` handed the consumer loop
  `MessageHandler.sync(box::offer)`, which returns as soon as the message is queued, so every
  message was acknowledged at enqueue and a failing handler ran on a detached thread where its
  exception was logged and forgotten. With the default `DROP_OLDEST` policy, an overflowing
  mailbox acknowledged and discarded messages with only a warning.

  `AgentMailbox.offer` now returns `CompletableFuture<Void>` completing when the *handler*
  completes, so the transport acknowledges after processing. A failing handler is redelivered
  and reaches the dead-letter stream; so does a message dropped by overflow. Two further
  changes come with it: concurrent handlers per agent are bounded
  (`MailboxConfig.maxConcurrentHandlers`, default 64) — which is the backpressure the queue
  bound alone never provided, since it sat in front of an unbounded thread spawn — and `stop()`
  waits for handlers already running before discarding what is left.

  `BaseAgent.handleDirectMessage` also stopped swallowing `@AgenorMessageHandler` failures; it
  was the second place the chain ended, and without it the headline case stayed broken.

  *Migration*: **make handlers idempotent** — a failing one will see the same message again. An
  agent that wants a failure contained should catch it in the handler. `AgentMailbox` and
  `MailboxConfig` were introduced in this same unreleased version, so no published API changes.

  See [ADR-033](docs/adr/ADR-033-mailbox-delivery-semantics.md).

- **BREAKING — a dialogue message no longer reaches `onDirectMessage()`.** ADR-029 D3
  accepted that fallthrough because `BaseAgent` "has no way to know whether dialogue is
  active without a coupling that does not exist today". The drain creates that knowledge in a
  legitimate place — it already sees both consumers — so each message is now routed to
  exactly one of them. ADR-029 is amended **in scope**: its D1, D2 and D4–D6 are untouched and
  its Status stays `Accepted`.

  *Migration*: an agent that overrides `onDirectMessage()` and watches its own dialogue
  traffic there will stop seeing it. Move that logic to a `@DialogueHandler`. Agents that
  filtered with `isDialogueMessage()` inside `onDirectMessage()` can simply drop the filter
  and the branch it guarded.

- **Inbound messages are now claimed in arrival order.** In-memory delivery started a virtual
  thread per handler per message with no sequencing, so two messages sent a microsecond apart
  could be processed in either order, while the Redis transport was already FIFO per node —
  the same program behaved differently depending on configuration. The drain claims one
  message at a time.

  The guarantee is **claim order, not completion order**: handler invocation is still
  dispatched onto a virtual thread, so handlers may overlap and finish out of order. Agents
  must keep guarding shared state. Running handlers on the drain thread would give full
  ordering at the cost of letting one slow handler stall its agent's whole queue.

- **A new failure mode: mailbox overflow.** The receive side is bounded for the first time —
  1024 messages by default, dropping the oldest with a WARN. An agent whose producers outrun
  it now drops messages visibly where it previously accumulated an unbounded backlog. Set
  `OverflowPolicy.REJECT` to fail the sender with `MailboxOverflowException` instead, or
  raise `capacity`. Blocking the producer is deliberately not offered: it may be a transport
  consumer loop serving an entire node.

### Deprecated

- **`ReflectionBehavior`, `CircuitBreakerBehavior`, `PipelineBehavior` and `LLMMemoryQuery`**,
  for removal in 0.29.0. The API census (`tools/api-census.sh`) found no code naming the three
  behaviours except the example written to demonstrate each one, while six to eight user-facing
  pages describe them; `LLMMemoryQuery` is referenced by nothing at all.
  Circuit breaking is a resilience pattern rather than an agent concept and dedicated libraries
  do it better; `SequentialBehavior`, which has real callers, already covers ordered stages.
  Each demonstration example is removed together with the API it demonstrates, in 0.29.0.

### Fixed

- **Redis redelivery had never worked; `pendingEntriesTimeoutMs` was read by nothing.**
  `ConsumerLoop` issued `XREADGROUP` with a `lastConsumed` offset and nothing else, which
  returns only entries nobody has read yet. An unacknowledged entry therefore stayed in the
  Pending Entries List forever: `XAUTOCLAIM` was called nowhere in the adapter, so
  `maxDeliveryAttempts` and the dead-letter hop in `processMessage` were unreachable — reaching
  them requires seeing the same entry twice, and nothing ever delivered an entry twice. The
  documented failure-mode chain in `docs/adapters/redis.md` described behaviour that did not
  exist, before ADR-032 as much as after.

  The loop now runs a reclaim pass, no more often than `pendingEntriesTimeoutMs`, issuing
  `XAUTOCLAIM` from `0-0` with `minIdleTime = pendingEntriesTimeoutMs` and reprocessing what it
  reclaims. This also delivers the restart recovery the adapter already promised: a node picks
  up its own pending entries again after a crash.

  Found by writing the integration test for ADR-033 first — repairing only the mailbox would
  have restored a chain whose far end was missing.

- **Annotated methods inherited from a base class or an interface were silently ignored.**
  `AgentAnnotationProcessor` scanned with `getDeclaredMethods()`, which stops at the class
  itself, so an agent inheriting a `@Behavior` or an `@AgenorMessageHandler` from an abstract
  base got neither registered — with no warning, no error, and an agent that simply never
  receives anything. Putting shared handlers on a base agent is the natural way to write a
  family of agents, and it did not work.

  This is the defect 0.26.0 fixed for `@DialogueHandler`; the other two annotations still had
  it. The hierarchy walk that fix introduced is now extracted to
  `dev.agenor.runtime.support.MethodHierarchy` and used by both scanners, so the rule lives in
  one place — and it now covers **interface `default` methods** as well, which the original
  fix did not: a capability interface carrying shared handlers works for `@DialogueHandler`,
  `@Behavior` and `@AgenorMessageHandler` alike.

  The order is classes first, most-derived first, then interfaces, most-derived first, with
  each method taken once at the first declaration found and synthetic and bridge methods
  skipped. So a class declaration wins over an interface default it overrides, a subclass
  override wins over the method it overrides, nothing is registered twice, and dispatch stays
  virtual — even a base-class or interface `Method` runs the most-derived implementation.

  One rule follows from that, and Java rather than Agenor imposes it: **the most-derived
  declaration decides**. Method annotations are not inherited, so overriding an annotated
  method without re-annotating it removes it from the scan's view, whether it came from a base
  class or an interface. Only `default` methods are taken from interfaces: an abstract one has
  no body, and its implementation is seen first anyway.

- **An Ollama integration test reported a failed model pull as a success.** `pullModel` checked
  only the status code of `POST /api/pull`, and Ollama answers 200 even when the pull fails —
  the failure arrives in the body. A failed pull therefore printed "Model pull initiated
  successfully", the helper slept a fixed 30 seconds, and the test that followed died on
  `model 'qwen2.5:0.5b' not found`, accusing `OllamaProvider` of a defect that belonged to the
  pull. The cost is not the red test: the failure stops the reactor before the integration
  tests a release is actually about ever run, so a release can be "verified" by a suite that
  never executed.

  The request now asks for `stream=false`, so the response arrives when the pull has finished
  rather than when it has started. The body is checked for an error, the model is confirmed
  present via `/api/tags` before returning, and a failure throws with the URI and the cause
  instead of being printed to stderr and swallowed. The helper also returns early when the
  model is already there, so its five callers no longer each pay for it: the class runs in 50s
  where it took 207s.

## [0.26.0] - 2026-08-23

### Added

- **Agent presence over JDBC, and something to drive it (ADR-028 Phase A).**
  `JdbcAgentPresence` completes the JDBC directory's fourth capability, so a deployment can
  be entirely JDBC-backed instead of pairing durable registration with an in-memory presence
  that dies with the node. No new table, column or migration: `agenor_agents` already carries
  `status` and `last_seen`. `heartbeat` touches only `last_seen`; `getStatus` answers
  `UNKNOWN` when the row is missing **or** older than the staleness window, checked at read
  time because a relational store has no key expiry. Reach it via
  `JdbcAgentDirectory.presence()` (90-second window) or `presence(Duration)`.

  Nothing in the framework had ever called `heartbeat` — one delegating call site and no
  scheduler anywhere — so a backend that expires entries would have reported `UNKNOWN` for
  every agent one window after start-up. `AgentHeartbeatDriver` closes the loop: one daemon
  thread per runtime, beating for the agents it is actually running, and **off unless an
  interval is configured**. Heartbeats are writes, and turning them on for every existing
  deployment unasked is the write volume ADR-023 objected to.

  ```java
  AgenorRuntime.builder()
      .agentPresence(dir.presence())
      .heartbeatInterval(Duration.ofSeconds(30))   // required, or presence goes UNKNOWN
      .build();
  ```

  ```yaml
  agenor:
    directory:
      provider: jdbc
      presence: jdbc            # opt-in, separate from provider
      heartbeat-interval: 30s
      staleness-window: 90s     # optional; see below
  ```

  An unset `staleness-window` is derived: three times the heartbeat interval, or —
  when nothing is configured to heartbeat — **unbounded**. That default is deliberate. A
  bounded window with no driver behind it fails silently, reporting every agent as `UNKNOWN`
  on a healthy cluster with nothing in the logs to explain it; unbounded instead reports what
  the registry last wrote, exactly as the in-memory backend always has. Programmatically, the
  same escape hatch is `JdbcAgentPresence.UNBOUNDED_STALENESS_WINDOW`.

  Detection is coarse by construction — tens of seconds, not milliseconds — and only as
  trustworthy as the clock agreement between the writing and reading nodes. A `last_seen` in
  the future reads as fresh, so a fast clock costs visibility rather than producing a false
  liveness claim. Redis TTL presence is designed in ADR-028 Phase B and not built.
  See [ADR-028](docs/adr/ADR-028-agent-presence-jdbc-and-redis.md) and
  [the JDBC directory guide](docs/adapters/jdbc-directory.md#presence-and-heartbeats).

- **The four directory contract suites moved to `agenor-core`** and are published as a
  `test-jar` (ADR-028 D-6). `InMemoryAgentDirectoryContractTest` promised that "future
  adapters (Redis, JDBC) follow the same pattern", but the suites lived in `agenor-runtime`
  and no `test-jar` existed anywhere in the reactor, so no adapter could keep that promise.
  `AgentPresenceContractTests` is now typed on the capability rather than on `AgentDirectory`,
  and `JdbcAgentPresenceTest` runs it — one source of truth for what presence means.

- **`CrossRuntimeExample` and `CrossRuntimeDialogueIT`** (`agenor-examples`): two isolated
  `AgenorRuntime` instances — separate dispatchers, directories and connection pools, sharing only
  a PostgreSQL and a Valkey — exchanging a typed REQUEST/INFORM. Every dialogue test before this
  used the in-memory dispatcher, where `sendTo` resolves the recipient in a local map and the
  message never leaves the JVM; nothing exercised the path where the directory has to tell one
  node how to reach another. That is precisely the gap the three defects below hid in.
- **`docs/distributed-quick-start.md`** and a root **`compose.yml`** (PostgreSQL + Valkey). The
  page states the rule that was written down nowhere: the transport's `nodeId` is what the
  directory advertises and what peers route to, and any disagreement between the two loses
  messages without an error. `docs/adapters/redis.md` and `RedisMessagingExample` referred to a
  compose file that did not exist.


- **`Message.getContent(Class<T>)` now actually converts** (ADR-030): it was an unchecked cast
  that did nothing, so it read like the answer to the payload-typing problem and was not.
  `Message.content` is declared `Object` and carries no type information on the wire, so the
  in-memory dispatcher hands the receiver the sender's original object while a serialising
  transport such as Redis hands it a `LinkedHashMap` rebuilt from JSON — a `ClassCastException`
  that no in-memory test can reproduce and that every dialogue test therefore missed. The
  accessor now returns the same reference when the content is already of the requested type
  (no allocation, no Jackson), converts it when it arrived as a `Map`, and throws
  `IllegalArgumentException` naming both types when it can do neither. `DialogueMessage` gains
  `contentAs(Class<T>)`, delegating to the same implementation, and `toMessage()` writes the
  payload's Java type into a `content-class` header — informational only, since conversion is
  driven by the type the caller asks for and the wire format stays language-neutral.
  Deliberately **not** named `content-type`: that key already means a domain label in ADR-005's
  own example and an HTTP-style media type in `docs/message-filtering.md`.
  **Limitation, by design**: conversion is lenient about unknown properties so that a receiver
  keeps reading a payload whose sender added a field. Reading a post-transport payload as an
  *unrelated* record therefore succeeds with null fields instead of throwing. The accessor
  removes the `ClassCastException`, not the need to ask for the right type.
  `MessageFilterBuilder.contentType(Class)` has the same root cause — it filters with
  `instanceof` and silently stops matching after a serialising transport — and is knowingly
  left unfixed until someone needs it.
- **Optional-module diagnostics at startup** (ADR-027 § Amendment 2026-08-15): the ADR-027 seam
  degrades silently — without `agenor-runtime-llm` a `@WithGuardrails` agent runs unguarded, and
  nothing says so. `AgenorRuntime.start()` now logs one INFO line naming the optional modules that
  resolved (`ServiceLoader` finding nothing looks exactly like finding everything from the
  outside), and one aggregated WARN per annotation type that no loaded extension claims, naming
  the affected agents. `AgentRegistrationExtension` gains a diagnostics-only default method
  `handledAnnotations()`, so each module declares what it processes and the runtime needs no
  annotation→artifact map; `agenor-core` contributes only `OPTIONAL_FEATURE_ANNOTATIONS`, a list
  of its own types. Existing extensions keep compiling and claim nothing.
  The shipped extensions also report the case the runtime cannot see: `@WithGuardrails` on an
  agent that is not an `LLMAgent`, and `@RequiresApproval` on one that is not a `BaseAgent`, do
  nothing even with the module present — each extension now says so.
- **`LifecycleHooks` (`agenor-core`)**: `onStartHook`/`onStopHook` extracted from the
  concrete `BaseAgent`, so framework capabilities can wire themselves to an agent's
  lifecycle without downcasting. Deliberately kept out of the `Agent` interface — hook
  support stays opt-in. `PersistenceManager` migrated to it, dropping its cross-module
  `instanceof BaseAgent`.
- **Injection seam for dialogue collaborators**: `DialogueCapability.builder(agent)` accepts
  a `ConversationManagerFactory`, a `ProtocolRegistry` (so a custom `Protocol` can be
  registered without bypassing `DialogueCapability`) and a `CommitmentTracker`. The
  capability now stores and exposes the interfaces, not the default implementations, as
  required by ADR-002 — a persistent or distributed `ConversationManager` no longer requires
  forking the class. `ConversationManager` gains `getCommitmentTracker()` and
  `CommitmentTracker` gains `getByMessageId(String)`.
- **Commitment deadline violations are detected automatically**: `checkViolations()` existed
  but nothing ever called it, so a commitment whose deadline passed stayed `ACTIVE` forever
  unless the consumer wrote its own polling loop — "observable promises" that nobody observed.
  The retention sweep introduced above now runs it, so an overdue commitment moves to
  `VIOLATED` on its own and is logged at WARN naming performer, requester and conversation.
  Detection is delayed by up to one sweep interval (default one minute), configurable via
  `DialogueCapability.builder(agent).sweepInterval(...)`. The sweep prunes *before* it
  violates, so a commitment marked violated survives at least one full interval and stays
  observable through `get(commitmentId)`.

### Changed

- **BREAKING — a heartbeat signals liveness, not progress (ADR-028 D-1).**
  `AgentPresence.heartbeat` used to promote the agent to `RUNNING`:
  `InMemoryAgentDirectory.heartbeat` was literally `updateStatus(agentId, RUNNING)`. It now
  refreshes `lastSeen` and leaves `status` untouched, so an agent stuck in `STARTING` keeps
  reporting `STARTING` however many heartbeats it sends — which is the truth, and the whole
  point of asking. A single heartbeat could previously report an agent as running before it
  had finished starting.

  **Migration**: call `updateStatus(agentId, AgentStatus.RUNNING)` explicitly wherever a
  heartbeat was relied on to make that transition. The deprecated `AgentDirectory` facade's
  default `heartbeat` was changed the same way. Nothing in this repository depended on the old
  behaviour; the only assertion that did was the contract test that specified it.

- **`getStatus` may now answer `UNKNOWN` for a registered agent.** Staleness is part of the
  `AgentPresence` contract: an agent not seen within the backend's staleness window reads
  `UNKNOWN`. `InMemoryAgentDirectory`'s window is unbounded, so the default runtime is
  unaffected and behaves exactly as before — this is visible only on a backend that expires,
  which today means JDBC presence with a heartbeat interval configured.

- **Integration tests now actually run.** The build had no `maven-failsafe-plugin`, and surefire's
  default includes do not match `*IT.java`, so the four existing integration tests
  (`JdbcAgentDirectoryIT`, `JdbcApprovalGateIT`, `RedisMessageTransportIT`,
  `RedisTopicPublisherIT`) had been compiled and never executed. Failsafe is now bound in the
  parent POM. Each test keeps its `@EnabledIfSystemProperty(named = "integration.tests.enabled")`
  guard, so `mvn verify` is unchanged; `mvn verify -Dintegration.tests.enabled=true` runs them and
  requires Docker.
- `DialogueCapability.request(...)` Javadoc corrected: it promised "first-reply, typically AGREE"
  semantics, which stopped being true when ADR-026 moved resolution to the final `INFORM`/
  `FAILURE`. The implementation was right; only the contract as documented was stale.


- **`DialogueCapability` wires itself into the agent lifecycle**: constructing it registers
  `initialize()`/`shutdown()` on the agent's `LifecycleHooks` when the agent supports them
  (`BaseAgent` does), so agents no longer need `onStart()`/`onStop()` overrides for dialogue.
  Agents implementing `Agent` directly get a warning naming what leaks if they never call
  `shutdown()`. `initialize()` is idempotent and resolves the dispatcher from the agent
  itself. Every public method now fails with an actionable `IllegalStateException` instead
  of a bare `NullPointerException` when the capability was never initialized, and
  `shutdown()` clears the manager so a stopped agent can be started again.
  `getCommitmentTracker()` returns `CommitmentTracker` rather than the concrete
  `DefaultCommitmentTracker`.
- Dialogue examples and the docs quick-starts no longer show manual `onStart()`/`onStop()`
  dialogue wiring; `dialog-protocol.md` now states explicitly that conversation state is
  per-agent, in-memory and node-local, and what an agent without `LifecycleHooks` must do.
- **The durability contract for dialogue state is now written down** (ADR-031). It was
  unspecified, and the "node-local" phrasing added above could be read as "dialogue only works
  within one node" — which is false and now stated as such. The two axes are separated
  explicitly: agents in **different runtimes can hold a dialogue** whenever the transport spans
  them (Redis messaging, A2A), while an agent's **own conversation state does not survive its
  own process** — by design, not by omission. `dialog-protocol.md` gains a restart/failover
  section (the peer waits out its own timeout, in-flight commitments are lost and will never be
  marked `VIOLATED`, a pending future cannot be recovered by any store), and `Conversation` and
  `Commitment` carry the same contract in their Javadoc for anyone reading only the API. No
  persistent `ConversationManager` is shipped: the factory seam added in this release means one
  can be added later without changing agent code, so building it before an adopter needs it
  would buy nothing — and it would not fix the part that actually breaks on restart.

### Deprecated

- `DialogueCapability.initialize(MessageDispatcher)` (since 0.26.0, for removal) — use the
  no-arg `initialize()`. The overload still honours the dispatcher passed to it, so existing
  call sites keep working unchanged.

### Fixed

- **A HITL decision could be announced to other nodes without being stored.**
  `JdbcApprovalGate.submit` reads the request, finds it `PENDING`, then writes — and the
  timeout scheduler writes to the same row in between. The write itself was always guarded
  (`UPDATE ... WHERE status = 'PENDING'`), but `submit` ignored whether it matched: it
  completed the local future and emitted the Postgres `NOTIFY` regardless. The future was
  safe by accident, since `CompletableFuture.complete` returns false on an already-completed
  future, but every other node received an approval for a request whose row said `EXPIRED` —
  a decision existing only as a notification — and the submitting caller was told nothing was
  wrong. `persistDecision` now reports whether it matched and `submit` stops when it did not.

- **A timed-out HITL approval could be reported before the store agreed.**
  `JdbcApprovalGate.scheduleTimeout` completed the caller's future exceptionally and *then*
  marked the row `EXPIRED`. The write is synchronous, but it runs on the scheduler thread
  after the caller has already been released, so anyone who read the request straight after
  catching `ApprovalTimeoutException` could still see `PENDING` — and on another node, so
  could a reader with no exception to go on. The row now decides, and decides first: a
  conditional `UPDATE ... WHERE status = 'PENDING'` runs before the future is completed, and
  the timeout is only reported if that update matched. A decision submitted just before the
  deadline therefore wins outright instead of racing. Surfaced by `JdbcApprovalGateIT` under
  a loaded full build, where the window widens enough to lose.

- **The PostgreSQL integration tests did not wait for PostgreSQL.** All three used
  `GenericContainer` with the default wait strategy, which only checks that the port is
  listening. The container's entrypoint runs a temporary server for `initdb` first, so a
  client connecting in between is refused with `FATAL: the database system is starting up`.
  They now wait for the real server's readiness line.

- **`agenor.directory.provider=jdbc` never started a Spring context.** The Spring Boot starter
  exposes the runtime's `AgentDirectory` as a bean, and `AgentDirectory` extends all four
  capability interfaces — so it also answers to `AgentRegistry`, `AgentDiscovery` and
  `AgentResolver`. Alongside the JDBC capability beans that gave two candidates for every
  capability, and the JDBC runtime factory could not be constructed: the context failed to refresh
  with `NoUniqueBeanDefinitionException`, before a single agent existed. The JDBC beans are now
  `@Primary`, resolving injection in favour of the backend the user configured. Nothing had ever
  exercised the property — the starter's only JDBC test covered the HITL queue — so ADR-023's
  headline feature had never worked from Spring. Found while wiring ADR-028's presence property.

- **A failed agent registration could be reported as a success.** `JdbcAgentRegistry.register`
  inserts first and falls back to an `UPDATE` when the row already exists, and it asked
  `JdbcHelper.isUniqueViolation` whether the failure was a duplicate key. That method matched the
  entire ANSI `23xxx` integrity-constraint class, so a NOT NULL violation (`23502`) or a foreign-key
  violation (`23503`) also looked like "the agent is already registered": the insert failed, the
  fallback update matched no rows, the transaction committed empty, and the returned future
  completed normally. Registering a descriptor without an `agentType` — a NOT NULL column — stored
  nothing and told nobody. The check is now a duplicate-key check: `23505` on PostgreSQL and H2, or
  `23000` with vendor code 1062/1586 on MySQL, which collapses the whole class into one SQLState.
  Genuine constraint failures now surface as a failed future. Found while writing the JDBC presence
  tests for ADR-028.

- **`@AgenorMessageHandler` direct delivery was dead on the Redis transport.** An agent
  subscribes to its own recipient channel more than once — `BaseAgent.autoSubscribeDirectMessages()`
  always, plus `DialogueCapability` when dialogue is enabled — and
  `RedisMessageDispatcher.directHandlers` was a `Map<String, MessageHandler>` written with `put`.
  Dialogue registers from a start hook, which runs *after* the agent's own subscription, so on
  Redis it silently replaced `BaseAgent.handleDirectMessage`: every `@AgenorMessageHandler`
  method on a dialogue-enabled agent stopped being invoked for direct messages. Unsubscribing
  either capability also revoked whichever handler happened to hold the slot. The routing table
  now holds a list per agent and delivers to every handler, matching `InMemoryMessageDispatcher`;
  `unsubscribe()` removes only its own handler. Found while writing ADR-032, which removes the
  double subscription entirely — this fix restores the documented contract in the meantime.

- **An agent's endpoint was discarded the moment it started.** `AgenorRuntime.registerAgent`
  stamped the dispatcher's endpoint onto the descriptor, but `BaseAgent.start()` re-registers
  itself as `RUNNING` from its own descriptor, which it rebuilt field by field — without the
  endpoint. The correct row survived milliseconds before being overwritten with a blank
  `node_id`. Compounding it, `AgenorRuntime` never handed the descriptor it had just built to the
  agent, so an agent registered as a plain instance (rather than created by `AgentFactory`) also
  overwrote its annotation-derived `agentType` and capabilities with the bare defaults from its
  constructor. `registerWithDirectory()` now carries the endpoint over, and `registerAgent` calls
  `setAgentDescriptor(...)`. The pre-existing unit test passed throughout because it asserted the
  directory contents after `registerAgent` and before `start()`.

- **`JdbcAgentRegistry.register()` could not re-register an agent on PostgreSQL.** The upsert
  attempts an `INSERT` and falls back to `UPDATE` on a unique violation, but PostgreSQL aborts the
  entire transaction on any failed statement: the expected primary-key conflict poisoned the
  connection, and the `UPDATE` — plus the capability sync after it — failed with *"current
  transaction is aborted"*. Every re-registration therefore failed on the database the adapter
  exists to support, while passing on the H2 used by the unit tests. The `INSERT` now runs inside
  a savepoint. `JdbcAgentDirectoryIT.upsertOnDuplicate` covers exactly this and would have caught
  it — it had never been executed, for the reason described under *Changed*.

- **Cross-node delivery silently dropped every message when a persistent directory was combined
  with a networked transport.** Nothing in the registration path ever populated
  `AgentDescriptor.endpoint`: `AgentDescriptors.create()` leaves it null, and
  `InMemoryAgentDirectory.register()` quietly compensated by synthesising
  `AgentEndpoint.local(nodeId)` from its own node id. `JdbcAgentRegistry` has no such
  compensation, so it stored `node_id = ""` — and `RedisMessageDispatcher.sendTo()`, which routes
  on the resolved endpoint's node id, then wrote to the stream `<prefix>:node:` that no consumer
  loop reads. The message vanished with **no exception and no warning**. No test caught it
  because no test combined the two: each was exercised only against its in-memory counterpart.
  A dispatcher that knows how its own node is addressed now says so, through the new opt-in
  `LocalEndpointProvider` (`agenor-core`), and `AgenorRuntime` stamps that endpoint on the
  descriptor before registering it. `RedisMessageDispatcher` implements it, advertising the very
  node stream its own consumer loop reads — deriving the value from anywhere else would let the
  two drift, and a drift has exactly the same silent symptom. `InMemoryMessageDispatcher`
  deliberately does **not** implement it: it has no node identity worth publishing, so
  single-node behaviour is byte-for-byte unchanged. `AgentDescriptor` gains `withEndpoint(...)`
  for the hand-off.

- **Two lost-update races in the dialogue runtime**: a conversation is mutated from arbitrary
  threads — `InMemoryMessageDispatcher` delivers every message on its own virtual thread with no
  per-recipient serialisation, and the timeout path writes from another — while
  `DefaultConversation` performed `state = protocol.nextState(state, ...)` as an unguarded
  read-modify-write over a `volatile` field. Two concurrent deliveries could each transition from
  the same state, discarding one; more damagingly, a `setState(TIMEOUT)` could be overwritten by a
  transition computed from the state that preceded it, leaving a conversation that looks live
  after its own timeout has fired — and therefore still eligible for the ADR-026 resolution gate.
  The history append, the ADR-029 validation and the transition now happen under one lock;
  `state` and `lastActivity` stay `volatile` so readers need not take it.
  `DefaultConversationManager.handleIncoming()` had a second, distinct race: a check-then-act
  (`get` → null → `new` → `put`) on the conversation map. Two messages opening the same unknown
  conversation built two objects and kept whichever `put` ran last, so the message written to the
  discarded one was **lost outright** — not a wrong state, a missing message. Replaced with
  `computeIfAbsent`. Both races are covered by looped concurrency tests that fail without the fix.

- **Protocol violations were silently absorbed** (ADR-029): `Protocol.isValid()` existed but
  nothing ever called it, so a peer sending a performative the protocol does not allow in the
  current state produced no state change, no error and no log line — the framework detected the
  malformed exchange and discarded the finding. `DefaultConversation.addMessage()` now checks
  each message and reports a violation at WARN, naming the conversation, the sender, the
  performative, the state and what that state allows. Nothing else changes: the message is still
  appended to the history and the transition still runs, so this is observability, not
  enforcement.
  The check uses the **sender's** perspective — `allowedPerformatives(state, isInitiator)`
  answers "what may this party send now?", so validating an inbound reply against the local
  agent's own role would flag every legitimate exchange.
  Expect new warnings in two legitimate-but-late cases: a reply arriving after the initiator's
  timeout finds the conversation in `TIMEOUT`, and one arriving after `cancel()` finds it in
  `CANCELLED`; neither state allows anything. The report is correct — the reply genuinely arrived
  out of protocol.
- **`RequestProtocol` contradicted itself** (ADR-029): `nextState()` routed
  `AWAITING_RESPONSE` + `FAILURE` to `FAILED`, but `allowedPerformatives(AWAITING_RESPONSE,
  isInitiator = false)` omitted `FAILURE`. A responder failing outright without first agreeing —
  which `DialogueCapability.failure(...)` supports — followed a transition the same state machine
  declared invalid. Harmless while `isValid()` was dead; a false violation report once it is
  enforced. `FAILURE` is now listed, and a test asserts the two halves of the FSM agree for every
  performative.
- **Plain direct messages were reinterpreted as dialogue** (ADR-029): an agent's recipient
  channel carries every message sent to it, and a `BaseAgent` with dialogue holds two
  subscriptions on it — its own and the capability's. `DialogueMessage.fromMessage()` defaults a
  missing `performative` header to `INFORM` and generates a `conversationId`, so an ordinary
  `sendTo()` message became a synthetic `INFORM` in a conversation nobody started: it was
  dispatched to any matching `@DialogueHandler`, and it added a permanent entry to the
  conversation map. **This was a fourth resource leak, and the retention sweep added above could
  not reclaim it** — such a conversation never reaches a terminal state, and the sweep only
  removes terminal ones. `DialogueCapability` now classifies inbound traffic with the new
  `DialogueMessage.isDialogueMessage(Message)` and leaves everything else to the direct-message
  path. A message whose `performative` header holds an unrecognised value is likewise not routed
  to dialogue — it is logged at WARN instead of being executed as an `INFORM` its sender never
  sent. `fromMessage()` itself is unchanged, so callers converting a reply they are already
  waiting for (the A2A adapters) are unaffected. Note that a dialogue message still reaches
  `onDirectMessage()`: an agent *without* dialogue must keep receiving it, so `BaseAgent`
  deliberately does not filter.
- **Dialogue Protocol resource leaks**: three maps in the dialogue runtime grew for the
  entire lifetime of an agent. `DefaultConversationManager` only removed a pending-response
  future on the success path, so every timed-out `request()`/`query()` leaked an entry and
  `callForProposals()` leaked one per participant that never proposed — the exact failure
  mode Contract-Net is built to tolerate. `conversations` and `commitments` were never
  pruned at all: `getActiveConversations()` filters the view, not the map, and
  `DefaultCommitmentTracker.cleanup(Duration)` existed but nothing ever called it (and it
  left its `messageId -> commitmentId` index behind). Terminated conversations and
  commitments are now swept periodically — default retention 5 minutes, sweep every
  minute, both configurable via `DialogueCapability.builder(agent)` — by a single daemon
  thread per agent, started in `initialize()` and stopped in `shutdown()`.
  `ConversationManager` and `CommitmentTracker` gain a `default` no-op `cleanup(Duration)`
  so store-backed implementations with their own expiry are unaffected.
  Investigated and **not** present: the suspected per-task subscription leak in
  `AgenorAgentExecutor` — `execute()` already unsubscribes in a `finally` block.
- **`@DialogueHandler` methods inherited from a base class were silently ignored**:
  `DialogueHandlerRegistry.scan()` used `getDeclaredMethods()`, so an `AbstractWorkerAgent`
  holding shared handlers registered zero handlers for its concrete subclasses, with no
  warning. The scan now walks the class hierarchy, de-duplicating by signature so an
  override is registered once and wins over the method it overrides. `scan()` also clears
  its state first, so scanning twice can no longer double-dispatch.

### Migration Guide (0.25.x → 0.26.0)

> Concerns you only if you **implement** the dialogue core interfaces yourself, or if you
> declared a dialogue collaborator with its concrete type. Code that uses `DialogueCapability`
> on a `BaseAgent` needs no changes — the examples in this repo were migrated by deleting
> lifecycle wiring, not by adding any.

**Signature changes**

| Change | Breaks |
|---|---|
| `ConversationManager.getCommitmentTracker()` — new abstract method | external *implementors* of the interface |
| `CommitmentTracker.getByMessageId(String)` — new abstract method | external *implementors* of the interface |
| `DialogueCapability.getCommitmentTracker()` now returns `CommitmentTracker`, not `DefaultCommitmentTracker` | binary always; source only if the caller declared the concrete type |
| `DefaultConversationManager.getCommitmentTracker()` — same return-type change | same |
| `DefaultConversationManager(String, MessageDispatcher, ProtocolRegistry, DefaultCommitmentTracker)` — 4th parameter widened to `CommitmentTracker` | binary; source-compatible |

```java
// Before (0.25.x)
DefaultCommitmentTracker tracker = dialogue.getCommitmentTracker();

// After (0.26.0)
CommitmentTracker tracker = dialogue.getCommitmentTracker();
```

**Behaviour changes** — these compile unchanged and only show up at runtime:

- `shutdown()` clears the conversation manager, so `getConversation(...)` after an agent stops
  now throws `IllegalStateException` instead of returning data. This is what makes a stopped
  agent restartable: the next `initialize()` builds a fresh manager and re-subscribes.
- Public methods called before `initialize()` throw `IllegalStateException` with an actionable
  message instead of `NullPointerException`.
- Terminated conversations and commitments are swept after the retention window (default 5
  minutes). Code that reads the history of a long-finished dialogue must read it sooner, or
  raise the window:

```java
private final DialogueCapability dialogue = DialogueCapability.builder(this)
    .retention(Duration.ofHours(1))
    .build();
```

- `Message.getContent(Class<T>)` converts instead of casting blindly (ADR-030), and throws
  `IllegalArgumentException` — not `ClassCastException` at the use site — when it cannot. This
  is a widening: content already of the requested type still comes back as the same reference,
  and a call that used to blow up later either succeeds now or fails immediately with a message
  naming both types. Nothing that worked stops working. If you catch `ClassCastException` around
  a `getContent(...)` call, that catch no longer fires.

**Recommended change** — casting `content()` is a latent bug on any transport that serialises:

```java
// Before — works in one JVM, throws ClassCastException over Redis or A2A
Bid bid = (Bid) proposal.content();

// After — works on every transport
Bid bid = proposal.contentAs(Bid.class);
```

## [0.25.0] - 2026-08-11

### Added

- **Local-first LLM backend selection for examples**: Level 4/5 LLM examples
  previously hardcoded `LLMProviderFactory.openai()`, requiring a paid
  `OPENAI_API_KEY` just to run them. `ExampleLLMProvider` now selects the
  backend via an explicit `LLM_BACKEND` env var (`ollama` default / `groq` /
  `openai` / `anthropic`), so a local Ollama server with no signup works out
  of the box, and a stale `*_API_KEY` sitting in the shell never silently
  hijacks the default. Applied across the 8 Level 4 LLM examples and
  `McpExample`'s optional LLM round-trip; warns when the selected provider
  doesn't support function calling (the Ollama adapter doesn't wire up tool
  calls). `SupportChatbotExample`'s `LLMConfig` is aligned to the same
  `LLM_BACKEND` selector (adding Groq as a fourth option), with `NONE`
  (template-based responses) kept as its zero-config default; `LLMConfig`
  now also exposes the resolved `getModelName()`/`getBaseUrl()` and fixes a
  hardcoded per-provider model switch that previously ignored `*_MODEL`
  overrides. `OpenAIProviderExample` renamed to `LLMProviderExample`
  (no longer OpenAI-specific).

### Changed

- **BREAKING — `AgenorRuntime.getApprovalService()` now returns `ApprovalHandle` instead of the concrete `ApprovalService` class (ADR-027)**:
  introduces a `ServiceLoader`-based SPI in `dev.agenor.core.spi`
  (`AgentRegistrationExtension`, `AgentDiscoveryEngine`, `HitlSupportProvider`,
  `DefaultLLMMemoryManagerProvider`) plus `dev.agenor.core.hitl.{ApprovalHandle,NoopApprovalHandle}`,
  so `AgenorRuntime` no longer hard-imports `agent.LLMAgent`, `guardrail.*`, `hitl.*`,
  `discovery.*`, or `memory.llm.*` directly. This is the prerequisite decoupling step for
  splitting `agenor-runtime` into `agenor-runtime-llm`/`-ext`/`-scanning` modules, so that a
  pure multi-agent-system consumer will eventually be able to depend on `agenor-runtime`
  alone with zero LLM/HITL/scanning dependencies. When no HITL provider is on the classpath,
  `getApprovalService()` returns a `NoopApprovalHandle` whose decision-submitting methods
  fail fast with `UnsupportedOperationException` instead of silently doing nothing.
  **Migration**: callers that only invoke interface methods (`approve`/`reject`/`modify`/
  `submit`/`getPendingRequests`) are source-compatible but must recompile against the new
  return type. See [ADR-027](docs/adr/ADR-027-minimal-runtime-llm-generic-split.md).

- **`agenor-runtime-llm` extracted as a new module (ADR-027, physical split step 1 of 3)**:
  `LLMAgent` (renamed `dev.agenor.runtime.agent.LLMAgent` → `dev.agenor.runtime.llm.LLMAgent`
  — **breaking change**), `memory/llm/*`, `guardrail/*`, and `reflection/DefaultReflectionStrategy`
  moved out of `agenor-runtime` into `agenor-runtime-llm`. **Migration**: consumers that use
  `LLMAgent`, guardrails, LLM memory management, or the built-in reflection strategy must add
  a new `dev.agenor:agenor-runtime-llm` dependency and update the `LLMAgent` import. A pure
  multi-agent-system consumer with no LLM usage is unaffected and pulls zero new dependencies.
  See [ADR-027](docs/adr/ADR-027-minimal-runtime-llm-generic-split.md).

- **`agenor-runtime-ext` and `agenor-runtime-scanning` extracted as new modules (ADR-027,
  physical split steps 2 and 3 of 3)**: message filtering, rate limiting, conditions,
  file-based persistence, composite/advanced behaviors (FSM, parallel, sequential, retry,
  circuit breaker, batch, scheduled, throttled, conditional, human-checkpoint), the
  human-in-the-loop implementation (`ApprovalService`, `InMemoryApprovalGate`, approval
  notifiers), the knowledge store, and `InMemoryStore` moved out of `agenor-runtime` into
  `agenor-runtime-ext`. Classpath scanning and DI-based discovery (`AgentFactory`,
  `AgentScanner`) moved into `agenor-runtime-scanning`, which depends only on
  `agenor-runtime` (see the annotation-processing fix below — `agenor-runtime-scanning` no
  longer needs `agenor-runtime-ext`). No classes were renamed — every package moved
  wholesale, so this is **not a breaking change** for code
  that already depends on the affected `dev.agenor.runtime.*` packages by their existing
  names. **Migration**: consumers using any of the above (filters, rate limiting,
  conditions, file persistence, composite/advanced behaviors, HITL, knowledge, `InMemoryStore`)
  must add a `dev.agenor:agenor-runtime-ext` dependency; consumers relying on
  `@Agent`/`@Behavior`/`@AgenorMessageHandler` classpath scanning (`scanPackage(...)`,
  `AgenorRuntime.createAgent(Class)`, or Spring Boot's `agenor.agents.base-package`) must
  add `dev.agenor:agenor-runtime-scanning` (declared `optional` in
  `agenor-spring-boot-starter`, matching the existing adapter opt-in pattern from ADR-018).
  A pure multi-agent-system consumer using only `registerAgent(...)` with no filtering,
  rate limiting, HITL, or scanning is unaffected and pulls zero new dependencies. See
  [ADR-027](docs/adr/ADR-027-minimal-runtime-llm-generic-split.md).

### Fixed

- **`@Behavior`/`@AgenorMessageHandler` silently inert for manually-registered agents when `agenor-runtime-scanning` was absent (ADR-027 amendment)**:
  annotation processing was gated behind the `AgentDiscoveryEngine` SPI purely because of
  `AnnotationProcessor`'s historical package location, even though it never used classpath
  scanning — the practical effect was that any `registerAgent(Agent)`-registered agent
  (including every example in `agenor-examples`) lost `@Behavior`/`@AgenorMessageHandler`
  processing without `agenor-runtime-scanning` on the classpath, with only a log line as
  evidence. Split `AnnotationProcessor` by actual dependency: a new
  `dev.agenor.runtime.annotation.AgentAnnotationProcessor` in `agenor-runtime` now handles
  `@AgenorMessageHandler` and the `ONE_SHOT`/`CYCLIC`/`WAKER`/`EVENT_DRIVEN`/`CUSTOM`
  `@Behavior` types unconditionally, with no optional-module dependency. The remaining
  types (`CONDITIONAL`/`THROTTLED`/`BATCH`/`RETRY`/`SEQUENTIAL`/`PARALLEL`/`FSM`, whose
  implementation classes live in `agenor-runtime-ext`) are covered by a new
  `dev.agenor.core.spi.BehaviorAnnotationExtension` SPI, implemented by
  `agenor-runtime-ext`. Unlike other ADR-027 SPI seams, using one of these ext-only types
  without `agenor-runtime-ext` present now fails `start()` loudly with a clear
  `IllegalStateException` rather than silently skipping — a `@Behavior` annotation names
  its required type explicitly, so there's no legitimate "app doesn't use annotations"
  ambiguity to justify a silent no-op. **Also removed**: `AgenorRuntime.registerAgent(Class<T>)`
  (added earlier this same unreleased cycle) — its only purpose was working around this
  bug for `Class`-based registration; with the fix, plain `registerAgent(Agent)` plus
  annotations works correctly with zero optional modules present, making the extra
  overload redundant (it also introduced a `registerAgent(null)` overload-resolution
  ambiguity, now gone). See [ADR-027](docs/adr/ADR-027-minimal-runtime-llm-generic-split.md).

- **`@AgenorMessageHandler` never fired for direct (point-to-point) messages sent via `sendTo()`/`receiverId`**:
  `AnnotationProcessor` only wired annotated handlers onto the topic pub/sub channel
  (`TopicSubscriber.subscribeTopic`), which is triggered by `publish()`. Messages sent with
  `MessageDispatcher.sendTo()` are routed through a separate direct-receiver channel that
  simply invoked `BaseAgent.onDirectMessage()` — a no-op by default — regardless of any
  matching `@AgenorMessageHandler`, contradicting `onDirectMessage()`'s own Javadoc ("only
  called if no `@AgenorMessageHandler` matches"). Agents addressed directly by `receiverId`
  (e.g. `LLMDirectMessagingExample`) silently dropped every task message and never replied.
  `BaseAgent` now tracks annotated handlers per topic (`registerDirectTopicHandler`) and
  `handleDirectMessage()` dispatches to a matching handler before falling back to
  `onDirectMessage()`.

## [0.24.1] - 2026-07-26

### Fixed

- **REQUEST protocol two-phase response (AGREE/INFORM) resolved on the wrong reply (ADR-026)**:
  `ConversationManager.request()` and `AgenorA2AAdapter.sendInternal()` previously resolved
  their returned `CompletableFuture` on the first reply received — typically the intermediate
  `AGREE` — because both `AGREE` and `INFORM` correlate to the original `REQUEST` message. The
  final `INFORM`/`FAILURE` was silently discarded. Both now resolve on the final outcome
  (`INFORM`/`FAILURE`, or an immediate `REFUSE`); `AGREE` no longer completes the future.
  **Migration**: callers that relied on receiving the `AGREE` message from `request()`'s
  future must switch to `ConversationManager.onMessage(conversationId, handler)` to observe
  it. `ContractNetProtocol.callForProposals()` and `QueryProtocol` are unaffected. See
  [ADR-026](docs/adr/ADR-026-request-protocol-final-resolution.md).

### Added

- **`ConversationManager.onMessage(String, Consumer<DialogueMessage>)`** promoted from
  `DefaultConversationManager` onto the `ConversationManager` interface, so callers can
  observe intermediate dialogue messages (e.g. `AGREE`) that no longer resolve the
  `request()` future.

## [0.24.0] - 2026-07-13

### Changed

- **BREAKING — Project rebranded from Jentic to Agenor**. Maven coordinates
  move from `dev.jentic:jentic-*` to `dev.agenor:agenor-*`; Spring Boot properties from
  `jentic.*` to `agenor.*`; structural annotations drop their prefix (`@JenticAgent` →
  `@Agent`, `@JenticBehavior` → `@Behavior`, `@JenticPersist` → `@Persist`,
  `@JenticPersistenceConfig` → `@PersistenceConfig`); `@JenticMessageHandler` is renamed to
  `@AgenorMessageHandler` to avoid collision with Spring's `@MessageMapping`. No backward
  compatibility shim is provided (clean cut — no consumers on Maven Central yet). Full
  migration table and rationale in [ADR-025](docs/adr/ADR-025-agenor-rebrand.md).

### Fixed

- **`InMemoryAgentDirectory` — registration race condition**: `register()`, `unregister()`, and `updateStatus()` used `CompletableFuture.runAsync()`, queuing `ConcurrentHashMap` writes on the `ForkJoinPool`. Because `JenticRuntime.registerAgent()` never awaited the returned future, `resolveEndpoint()` could be called before the write completed — manifesting as `AgentNotFoundException` on loaded CI runners even though the agent had been registered at the API level. All three methods are now synchronous (direct map operations, returning `CompletableFuture.completedFuture(null)`), consistent with the already-synchronous `resolveEndpoint()`. A null/blank agentId guard was also added to `register()`: missing constructors resolved as `null` could produce descriptors with no id; the case is now logged as a warning and skipped gracefully instead of throwing a silent NPE.

## [0.23.0] - 2026-05-22

### Added

- **`JdbcApprovalGate` — persistent HITL approval queue (ADR-024)**: new class in `dev.jentic.adapters.persistence.hitl` that persists approval requests in the `jentic_hitl_requests` table. Approval requests survive JVM restarts; pending requests are visible from any node via `getPendingRequests()`.

  New classes and migration:
  - `JdbcApprovalGate` — implements `ApprovalGate` and `AutoCloseable`. Maintains an in-memory `CompletableFuture` map per JVM (local-future constraint — see ADR-024). Timeout scheduler uses virtual threads.
  - `HitlSchemaManager` — Flyway wrapper for `classpath:db/migration/jentic-hitl`. Idempotent.
  - `PostgresNotificationListener` — optional cross-node decision propagation via Postgres `LISTEN/NOTIFY` on channel `jentic_hitl`. Activated automatically when the JDBC URL contains `postgresql`.
  - `V1__create_hitl_queue.sql` — Flyway migration creating `jentic_hitl_requests` table with status, decision, and audit columns.

  Startup recovery: call `gate.recoverExpired()` once after construction to mark rows with `expires_at <= NOW()` as `EXPIRED`.

  ```java
  new HitlSchemaManager(dataSource, "classpath:db/migration/jentic-hitl").migrate();
  var gate = new JdbcApprovalGate(dataSource, jdbcUrl);
  gate.recoverExpired();
  var runtime = JenticRuntime.builder().withDefaultConfig().approvalGate(gate).build();
  ```

- **`JenticRuntime.Builder.approvalGate(ApprovalGate)`** (since 0.23.0): injects a custom `ApprovalGate` into the runtime. Defaults to `InMemoryApprovalGate` when not set — no behavioral change for existing users.

- **Spring Boot auto-configuration — `jentic.hitl.provider=jdbc`**: new `JdbcHitlConfiguration` inner class in `JenticAutoConfiguration`. Activates when `dev.jentic.adapters.persistence.hitl.JdbcApprovalGate` is on the classpath and `jentic.hitl.provider=jdbc` is set. Exposes a `JdbcApprovalGate` bean and wires it into `JenticRuntime`. New `JenticProperties.Hitl` record with `provider` and `jdbc` sub-record.

  ```yaml
  jentic:
    hitl:
      provider: jdbc
      jdbc:
        url: jdbc:postgresql://localhost:5432/mydb  # fallback: directory.jdbc.url
        username: jentic
        password: ${DB_PASSWORD}
  ```

### Changed

- **Spring Boot starter — typed provider sub-sections replace generic `properties` map (breaking)**

  `jentic.messaging` and `jentic.directory` now use named, type-safe sub-sections instead of a flat `Map<String,String> properties`. This enables IDE auto-complete, native types (int, long), and Bean Validation.

  **Migrate `jentic.messaging.provider=redis`:**
  ```yaml
  # Before (0.22)
  jentic:
    messaging:
      provider: redis
      properties:
        uri: redis://localhost:6379
        read-block-timeout-ms: "2000"

  # After (0.23+)
  jentic:
    messaging:
      provider: redis
      redis:
        uri: redis://localhost:6379
        read-block-timeout-ms: 2000   # native long, no quotes
  ```

  **Migrate `jentic.directory.provider=jdbc`:**
  ```yaml
  # Before (0.22)
  jentic:
    directory:
      provider: jdbc
      properties:
        url: jdbc:postgresql://localhost:5432/jentic
        pool-size: "10"

  # After (0.23+)
  jentic:
    directory:
      provider: jdbc
      jdbc:
        url: jdbc:postgresql://localhost:5432/jentic
        pool-size: 10   # native int, no quotes
  ```

## [0.22.0] - 2026-05-19

### Added

- **`jentic-adapters-persistence` — JDBC agent directory (ADR-022, ADR-023)**: new dedicated Maven module providing durable, relational-database-backed implementations of `AgentRegistry`, `AgentDiscovery`, and `AgentResolver` via plain JDBC (PostgreSQL, MySQL, H2).

  New classes in `dev.jentic.adapters.persistence.directory`:
  - `JdbcAgentDirectory` — factory and lifecycle holder. Owns the HikariCP connection pool, runs Flyway schema migrations on startup, and exposes the three JDBC capability implementations via `registry()`, `discovery()`, and `resolver()`. Implements `Closeable`.
  - `JdbcAgentRegistry` — implements `AgentRegistry`; upsert semantics on register (idempotent re-registration updates the endpoint and metadata).
  - `JdbcAgentDiscovery` — implements `AgentDiscovery`; supports `findById`, `findByCapability`, `findByType`, and paginated `findAgents(AgentQuery, PageRequest)`.
  - `JdbcAgentResolver` — implements `AgentResolver`; resolves `AgentEndpoint` by agent ID.
  - `JdbcDirectoryConfig` — immutable configuration record (`jdbcUrl`, `username`, `password`, `maximumPoolSize`, `migrationLocation`).
  - `DirectorySchemaManager` — thin Flyway wrapper; runs migrations from `classpath:db/migration/jentic-directory`.
  - `JdbcHelper` — centralised JDBC utility (connection acquisition, parameter binding, result-set mapping).

  Flyway migration `V1__create_agent_directory.sql` creates two tables:
  - `jentic_agents` — agent registration, status, endpoint, and metadata.
  - `jentic_agent_capabilities` — normalised capability set; FK cascade-deletes on agent removal.

  `AgentPresence` is intentionally **not** implemented by JDBC — heartbeat/liveness writes belong to purpose-built backends (Redis TTL keys, Consul session leases). The in-memory `AgentPresence` from `InMemoryAgentDirectory` is used as the default fourth capability when combining a JDBC directory with `JenticRuntime.Builder`.

  HikariCP and Flyway are declared as regular (`compile`) dependencies inside `jentic-adapters-persistence`. The persistence stack does not reach the default classpath of applications that only declare `jentic-runtime` — see ADR-022.

  ```java
  try (var dir = JdbcAgentDirectory.create(
          JdbcDirectoryConfig.of("jdbc:postgresql://localhost:5432/jentic", user, pass))) {
      var runtime = JenticRuntime.builder()
              .agentRegistry(dir.registry())
              .agentDiscovery(dir.discovery())
              .agentResolver(dir.resolver())
              .build();
      runtime.start().join();
  }
  ```

- **Spring Boot starter — JDBC directory auto-configuration**: `JenticAutoConfiguration` gains a new `JdbcDirectoryConfiguration` inner class, activated when `JdbcAgentDirectory` is on the classpath and `jentic.directory.provider=jdbc`.
  - `JdbcAgentDirectory` bean is lifecycle-managed (`destroyMethod="close"`).
  - `AgentRegistry`, `AgentDiscovery`, and `AgentResolver` beans backed by the JDBC implementations.
  - `JenticRuntime` bean built with the three JDBC capabilities plus the in-memory presence fallback.
  - `jentic-adapters-persistence` declared as `optional=true` in the starter POM — no impact on applications that use `provider=local` or `provider=inmemory`.
  - Provider-specific properties go in the `jentic.directory.properties` map, consistent with the messaging provider pattern:
    ```yaml
    jentic:
      directory:
        provider: jdbc
        properties:
          url: jdbc:postgresql://localhost:5432/jentic
          username: jentic
          password: ${DB_PASSWORD}
          pool-size: "10"
    ```

- **ADR-022 — `jentic-adapters-persistence` module split**: documents the decision to use a dedicated Maven sub-module rather than `optional=true` inside `jentic-adapters` for the persistence stack (HikariCP, Flyway, JDBC drivers).

- **ADR-023 — Persistent agent directory with JDBC**: documents the schema design, upsert semantics, capability-split rationale, and the deliberate exclusion of `AgentPresence` from the JDBC backend.

- **`jentic-examples` — `JdbcDirectoryExample`**: runnable demo using H2 in-process (no external infrastructure). Demonstrates `JdbcAgentDirectory.create()`, `JenticRuntime.Builder` per-capability wiring, and capability-based discovery across two agents (`OrchestratorAgent`, `DataWorkerAgent`).

- **Docs — `docs/adapters/jdbc-directory.md`**: full adapter guide covering prerequisites, Maven dependency, schema, programmatic quick start, Spring Boot auto-configuration, configuration reference, mixed JDBC+in-memory backend design, multi-node scenario, and integration test commands.

- **`jentic-adapters-persistence` — OTel instrumentation for JDBC directory adapters**: all three JDBC capability implementations now emit `JenticTelemetry` spans, consistent with the rest of the Jentic adapter layer. Spans are emitted only when a non-noop `JenticTelemetry` is wired; the default remains zero-overhead noop.

  New spans and emitting classes:

  | Span name | Emitted by | Key attributes |
  |-----------|------------|----------------|
  | `directory.resolve` | `JdbcAgentResolver` | `agent.id`, `endpoint.type` (`not-found` if absent) |
  | `directory.register` | `JdbcAgentRegistry` | `agent.id` |
  | `directory.unregister` | `JdbcAgentRegistry` | `agent.id` |
  | `directory.update_status` | `JdbcAgentRegistry` | `agent.id`, `agent.status` |
  | `directory.find` | `JdbcAgentDiscovery` | `directory.find.type` (`by_id`\|`by_capability`\|`by_type`\|`query`), `directory.find.result_count` |

  All spans follow the async pattern (`spanBuilder()` before the `JdbcHelper` virtual-thread call, `whenComplete()` to set attributes and end the span) so the OTel parent context is captured on the calling thread before the JDBC I/O boundary.

  **`JdbcAgentDirectory.create(JdbcDirectoryConfig, JenticTelemetry)`** — new overload that forwards the telemetry instance to all three adapter constructors. The existing single-argument `create(JdbcDirectoryConfig)` is retained and delegates to the new overload with `JenticTelemetry.noop()`.

  **Spring Boot starter** — `JdbcDirectoryConfiguration.jdbcAgentDirectory()` now injects `ObjectProvider<JenticTelemetry>` and passes `telemetry.getIfAvailable(JenticTelemetry::noop)` to the factory, consistent with the `RedisMessagingConfiguration` wiring pattern.

  **ADR-019** and **`docs/observability.md`** span inventory tables extended with the five new JDBC spans (`@since 0.22.0`).

- **`jentic-adapters-persistence` — span emission tests**: `JdbcAgentDirectoryTest` gains a `RecordingTelemetry` inline test helper (zero new test dependencies) and 9 new test methods verifying span name, attributes, and `SpanStatus` for every instrumented operation (`directory.resolve`, `directory.register`, `directory.unregister`, `directory.update_status`, `directory.find` for all four find types).

### Changed

- **Spring Boot starter — Redis messaging YAML format** (**breaking** for 0.21.x users): the `jentic.messaging.redis.*` sub-section is replaced by the flat `jentic.messaging.properties.*` map, matching the pattern used by the new JDBC directory provider. The `JenticProperties.Messaging.Redis` sub-record is removed.

  ```yaml
  # Before (0.21.x)
  jentic:
    messaging:
      provider: redis
      redis:
        uri: redis://localhost:6379
        consumer-group-prefix: my-app

  # After
  jentic:
    messaging:
      provider: redis
      properties:
        uri: redis://localhost:6379
        consumer-group-prefix: my-app
  ```

  All other `redis.*` keys (`read-block-timeout-ms`, `max-stream-length`, `pending-entries-timeout-ms`, `max-delivery-attempts`) move to the same `properties` map as string values. Default values are unchanged.

### Removed

> These APIs were deprecated in **0.20.0** and are now removed.

- **`dev.jentic.core.MessageService`** — use `dev.jentic.core.messaging.MessageDispatcher`.
- **`dev.jentic.runtime.messaging.InMemoryMessageService`** — use `dev.jentic.runtime.messaging.InMemoryMessageDispatcher`.
- **`dev.jentic.runtime.directory.LocalAgentDirectory`** — use `dev.jentic.runtime.directory.InMemoryAgentDirectory`.
- **`JenticRuntime.getMessageService()`** — use `JenticRuntime.getMessageDispatcher()`.
- **`JenticRuntime.Builder.messageService()`** — use `Builder.messageDispatcher()`.
- **`JenticRuntime.Builder.agentDirectory()`** — use `Builder.agentRegistry()` / `agentResolver()` / `agentDiscovery()` / `agentPresence()`.
- **`AgentDescriptor(String, String, String, AgentStatus, Set, Map, Instant, Instant)` constructor** — use `AgentDescriptor.builder(agentId)` and call `.endpoint(AgentEndpoint.local(nodeId))`. The 8-argument constructor silently set `endpoint = null`, breaking `AgentResolver` logic in distributed deployments.
- **`AgentQuery.customFilter(Predicate<AgentDescriptor>)`** — remote backends cannot evaluate Java predicates server-side. Use structured criteria: `.agentType()`, `.status()`, `.requiredCapabilities()`.

### Deprecated

- **`dev.jentic.core.AgentDirectory`** — this pre-0.20.0 composite interface will be removed at 0.24.0 (Agenor rebranding). Use `dev.jentic.core.directory.AgentDirectory` instead. The runtime, starter, and all built-in implementations already implement the new interface; only the package path changes.

### Tests

- **`JdbcAgentDirectoryTest`** (unit): full `AgentRegistry`, `AgentDiscovery`, and `AgentResolver` coverage against H2 in-process — runs as part of `mvn test` with no flags.
- **`JdbcAgentDirectoryIT`** (integration): Testcontainers PostgreSQL 16; gated by `-Dintegration.tests.enabled=true` to avoid Docker dependency in CI by default.

### Fixed

- **`Span.makeCurrent()` — OTel context propagation for non-async spans**: without this
  method, every Jentic span was silently emitted as a root span. `Context.current()` at
  `spanBuilder()` time never carried a parent because no span was ever made "current",
  so `behavior.execute`, `reflection.iteration`, `guardrail.evaluate`, and
  `message.receive` spans had no children even when they triggered LLM, MCP, or guardrail
  calls during execution.

  New public type `SpanScope` in `dev.jentic.core.telemetry` — an `AutoCloseable` whose
  `close()` never throws, returned by `Span.makeCurrent()`. The noop implementation
  returns a singleton (zero allocation). The OTel implementation delegates to
  `io.opentelemetry.api.trace.Span.makeCurrent()`.

  Call sites updated to `try (var scope = span.makeCurrent()) { ... }`:
  - `SimpleBehaviorScheduler.executeBehavior()`
  - `ConsumerLoop.processMessage()`
  - `ReflectionBehavior.action()` loop
  - `GuardrailChain.applyInput()` / `applyOutput()`

  Async spans (`llm.chat`, `llm.chat.stream`) use `CompletableFuture.whenComplete` and
  are unaffected — their parent is captured at `spanBuilder()` call time, which is
  correct as long as the caller already holds the right context.

## [0.21.0] - 2026-05-13

### Added

- **Redis Streams messaging adapter (ADR-021)**: distributed messaging over Redis Streams, backed by [Lettuce 7.5.1](https://lettuce.io/) (RESP-compatible with Valkey 8.x). Delivers at-least-once guarantees via consumer groups, virtual-thread consumer loops, and a dead-letter queue after configurable retry exhaustion.

  New classes in `dev.jentic.adapters.messaging.redis`:
  - `RedisMessageDispatcher` — implements the full `MessageDispatcher` interface; **primary entry point** for `JenticRuntime` integration. Routes `sendTo` via a local fast-path (same-JVM handler map) or a remote path (`AgentResolver` → `RedisMessageTransport`). Starts a shared node-stream consumer loop on first `subscribeRecipient` call.
  - `RedisTopicPublisher` — implements `TopicPublisher` + `TopicSubscriber` for fan-out via per-subscription consumer groups (`jentic:topic:<topic>` streams).
  - `RedisMessageTransport` — implements `MessageTransport` for point-to-point delivery via a shared node-scoped consumer group (`jentic:node:<nodeId>` streams).
  - `RedisMessagingFactory` — fluent builder that wires all components from a shared Lettuce `RedisClient`. Exposes `messageDispatcher()` and `messageDispatcher(Supplier<AgentResolver>)` as the recommended entry points. Implements `AutoCloseable`.
  - `RedisMessagingConfig` — immutable configuration record.
  - `RedisStreamClient` — thin Lettuce wrapper isolating sync/async API calls.
  - `ConsumerLoop` — virtual-thread consumer loop; creates the consumer group synchronously before starting, eliminating the subscribe/publish race condition.
  - `MessageCodec` — JSON serialization/deserialization of `Message` records to/from Redis stream entries.

  The Lettuce dependency is declared `optional=true` in `jentic-adapters/pom.xml` per ADR-018 — the adapter is only activated when the caller explicitly declares `io.lettuce:lettuce-core` on the classpath.

  Test coverage: 47 unit tests (Mockito + AssertJ) covering codec, config, transport, publisher, and dispatcher; Testcontainers integration tests gated by `-Dintegration.tests.enabled=true`.

- **Spring Boot starter — Redis messaging auto-configuration**: `JenticAutoConfiguration` gains a new `RedisMessagingConfiguration` inner class, activated when `io.lettuce.core.RedisClient` is on the classpath and `jentic.messaging.provider=redis`.
  - `RedisMessagingFactory` bean is lifecycle-managed (`destroyMethod="close"`).
  - `MessageDispatcher` bean (`redisMessageDispatcher`) backed by `RedisMessageDispatcher`; uses a lazy `ObjectProvider<AgentResolver>` to avoid circular dependency with `JenticRuntime`.
  - `JenticRuntime` bean (`jenticRuntime`) built with the Redis dispatcher as its messaging backend.
  - When `provider=redis` but Lettuce is absent, the starter falls back to the in-memory runtime — no startup failure.
  - New `JenticProperties.Messaging.Redis` nested record with URI-based connection configuration and sensible defaults.

  Minimal Spring Boot wiring:
  ```yaml
  jentic:
    messaging:
      provider: redis
      redis:
        uri: redis://localhost:6379
  ```

- **`jentic-examples` — `RedisMessagingExample`**: runnable demo illustrating `RedisMessageDispatcher` integrated with `JenticRuntime` — two agents (`OrderAgent` CYCLIC pub/sub producer, `FulfillmentAgent` `@JenticMessageHandler` consumer with direct reply) communicating over Redis Streams. Requires a local Redis/Valkey instance on `localhost:6379`.

- **`docs/adapters/redis.md`**: MkDocs-compatible adapter guide covering setup, `RedisMessagingFactory` builder API, Spring Boot wiring, at-least-once delivery semantics, dead-letter queue, and Testcontainers integration test recipe.

- **ADR-021 — Redis-based `MessageTransport`**: documents the choice of Redis Streams over Redis Pub/Sub and Kafka for the first distributed `MessageTransport` implementation, covering the at-least-once delivery model, consumer group strategy, dead-letter queue design, and Lettuce dependency placement.

### Tests

- **Spring Boot starter — Redis dispatcher wiring verified**: added `lettuce-core` as a `test`-scope dependency to `jentic-spring-boot-starter` (version aligned with `jentic-adapters`) and introduced two new tests in `JenticRedisMessagingAutoConfigurationTest`:
  - `redisMessageDispatcherRegisteredWhenLettucePresent` — asserts that the `MessageDispatcher` bean is an instance of `RedisMessageDispatcher` when `provider=redis` and Lettuce is on the classpath.
  - `jenticRuntimeIsWiredWithRedisDispatcherWhenLettucePresent` — asserts that `JenticRuntime.getMessageDispatcher()` returns the Redis dispatcher (not the in-memory default), proving that Spring's `@ConditionalOnMissingBean` ordering resolves `jenticRuntimeWithRedis` before `jenticRuntime`.

  Both tests use a mock `RedisMessagingFactory` supplied via `ApplicationContextRunner.withBean()` — no Redis connection required.

### Changed

- **`TopicPublisher.publish` — redundant `topic` parameter removed** (**breaking**): signature changes from `publish(String topic, Message msg)` to `publish(Message msg)`. Routing now reads `msg.topic()` directly. `IllegalArgumentException` is thrown if `msg.topic()` is `null` or blank. All callers must set `.topic(...)` on the `Message` before publishing.

- **`DirectMessenger.sendTo` — redundant `recipientAgentId` parameter removed** (**breaking**): signature changes from `sendTo(String recipientAgentId, Message msg)` to `sendTo(Message msg)`. Routing now reads `msg.receiverId()` directly. `IllegalArgumentException` is thrown if `msg.receiverId()` is `null` or blank. All callers must set `.receiverId(...)` on the `Message` before sending.

- **`MessageFilter` — dependency on deprecated `MessageService` replaced with `FilterableSubscriber`**: `MessageFilter` now accepts the focused `FilterableSubscriber` capability interface. Source-compatible for callers that pass a `MessageDispatcher` (which extends `FilterableSubscriber`).

- **Built-in agent response messaging — `sendTo` replaced with `publish`**: several built-in agents were using `sendTo` for topic-based responses. Corrected to use `publish`, aligning with pub-sub semantics.

### Migration Guide (publish / sendTo signature change)

```java
// Before (0.20.x)
dispatcher.publish("orders.created", msg);
dispatcher.sendTo("inventory-agent", msg);

// After — set topic / receiverId on the message, then drop the first argument
dispatcher.publish(Message.builder().topic("orders.created").content(data).build());
dispatcher.sendTo(Message.builder().receiverId("inventory-agent").content(data).build());

// If the message already carries topic / receiverId, simply drop the first argument:
dispatcher.publish(msg);   // routes on msg.topic()
dispatcher.sendTo(msg);    // routes on msg.receiverId()
```

## [0.20.0] - 2026-05-03

### Added

- **Core API Refactor — Capability-Sized Interfaces (ADR-020)**: the monolithic `MessageService` and `AgentDirectory` interfaces have been decomposed into focused capability interfaces that compose cleanly and work with distributed backends (Redis, JDBC, Kafka, etc.) without semantic compromise.

  **Messaging** — new interfaces in `dev.jentic.core.messaging`:
  - `TopicPublisher` — `publish(topic, msg)`
  - `TopicSubscriber` — `subscribeTopic(topic, handler)` → `Subscription`
  - `DirectMessenger` — `sendTo(agentId, msg)` with `AgentNotFoundException` on unknown agents
  - `DirectReceiver` — `subscribeRecipient(localAgentId, handler)` → `Subscription`
  - `FilterableSubscriber` — `subscribeFiltered(Predicate<Message>, handler)` → `Subscription`
  - `MessageDispatcher` — composite of the four core messaging interfaces
  - `Subscription` — replaces raw `String` subscription IDs; call `subscription.unsubscribe()` to cancel
  - `MessageTransport` — low-level transport abstraction for future remote backends

  **Directory** — new interfaces in `dev.jentic.core.directory`:
  - `AgentRegistry` — `register`, `unregister`, `updateStatus`
  - `AgentResolver` — `resolveEndpoint(agentId)` → `Optional<AgentEndpoint>`
  - `AgentDiscovery` — `findById`, `findByCapability`, `findByType`, `findAgents(AgentQuery, PageRequest)`
  - `AgentPresence` — `heartbeat`, `getStatus`
  - `AgentDirectory` — composite of all four directory interfaces

  **New value types** in `dev.jentic.core`:
  - `AgentEndpoint(nodeId, transportType, transportProps)` — transport routing record; `AgentEndpoint.local(nodeId)` factory
  - `TransportEndpoint(transportType, address, properties)` — low-level transport address record
  - `Page<T>(content, totalElements, pageNumber, pageSize)` — paginated result record
  - `PageRequest(page, size)` — pagination parameters; `PageRequest.of(page, size)` and `PageRequest.first(size)` factories
  - `AgentQuery.all()` — factory matching every registered agent
  - `AgentQuery.customFilter` deprecated; not evaluated by `InMemoryAgentDirectory` (documented in ADR-020)

  **New exception**: `AgentNotFoundException` in `dev.jentic.core.exceptions` — thrown by `sendTo` when the recipient agent is not registered.

  **`jentic-runtime` — new default implementations**:
  - `InMemoryMessageDispatcher` — replaces `InMemoryMessageService` as the default dispatcher. Delivers messages via virtual threads. Routes `sendTo` via `AgentResolver`; throws `AgentNotFoundException` for unknown recipients. Emits `message.send` OTel spans.
  - `InMemoryAgentDirectory` — replaces `LocalAgentDirectory` as the default directory. Assigns `AgentEndpoint.local(nodeId)` to newly registered agents automatically. Emits `directory.resolve` OTel spans.

  **`JenticRuntime.Builder`** — new capability setter methods (`messageDispatcher`, `agentRegistry`, `agentResolver`, `agentDiscovery`, `agentPresence`) for per-capability overrides without replacing the entire directory.

  **Spring Boot starter** — new capability beans: `jenticMessageDispatcher`, `jenticAgentDirectory`, `jenticAgentRegistry`, `jenticAgentResolver`, `jenticAgentDiscovery`, `jenticAgentPresence`. Each is `@ConditionalOnMissingBean`, so user-provided implementations always win.

  **`Agent` interface** — `getMessageDispatcher()` is now an abstract method on the core `Agent` interface. Implementations that extend `BaseAgent` are unaffected (inherited automatically). Direct `Agent` implementors must add `@Override public MessageDispatcher getMessageDispatcher()` returning their dispatcher instance.

  **Docs**: `docs/messaging.md` and `docs/directory.md` — full API reference with migration tables, Spring Boot wiring, and custom backend extension points.

- **ADR-020 — Core API Refactor for Distributed Backends**: documents the decomposition rationale, backward-compat strategy, removal timeline (0.22.0), and the decision not to evaluate `customFilter` in the paginated `findAgents` path.

### Deprecated

> These APIs will be removed in **0.22.0**. Migrate at your own pace — all deprecated code continues to compile and run unchanged.

- `dev.jentic.core.MessageService` — use `dev.jentic.core.messaging.MessageDispatcher` (and `FilterableSubscriber` for predicate subscriptions).
- `dev.jentic.core.AgentDirectory` — use `dev.jentic.core.directory.AgentDirectory`.
- `dev.jentic.runtime.messaging.InMemoryMessageService` — use `dev.jentic.runtime.messaging.InMemoryMessageDispatcher`.
- `dev.jentic.runtime.directory.LocalAgentDirectory` — use `dev.jentic.runtime.directory.InMemoryAgentDirectory`.
- `JenticRuntime.getMessageService()` — use `JenticRuntime.getMessageDispatcher()`.
- `JenticRuntime.Builder.messageService()` — use `Builder.messageDispatcher()`.
- `JenticRuntime.Builder.agentDirectory()` — use `Builder.agentRegistry()` / `agentResolver()` / `agentDiscovery()` / `agentPresence()`.
- `AgentDirectory.listAll()` — use `AgentDiscovery.findAgents(AgentQuery.all(), PageRequest.first(n))`.
- `Agent.getMessageService()` — use `Agent.getMessageDispatcher()`. The method is now a default bridge that delegates to `getMessageDispatcher()`; it throws `UnsupportedOperationException` if the returned dispatcher does not implement `MessageService`.
- `AgentDiscovery.findAgents(AgentQuery)` (non-paginated) — use `findAgents(AgentQuery, PageRequest)`.
- `AgentQuery.customFilter` field and builder method — not evaluated by the paginated path; use `AgentQuery` structured fields instead.
- `AgentDescriptor(8-arg constructor)` — use `AgentDescriptor.builder(agentId)...build()`.

### Migration Guide (0.19.x → 0.20.0)

```java
// Before (0.19.x)
MessageService svc = runtime.getMessageService();
svc.send(msg);
String id = svc.subscribe("my.topic", handler);
svc.unsubscribe(id);

// After (0.20.0)
MessageDispatcher dispatcher = runtime.getMessageDispatcher();
dispatcher.publish("my.topic", msg);
Subscription sub = dispatcher.subscribeTopic("my.topic", handler);
sub.unsubscribe();
```

```java
// Before (0.19.x)
List<AgentDescriptor> all = directory.listAll().join();

// After (0.20.0)
Page<AgentDescriptor> page = directory
    .findAgents(AgentQuery.all(), PageRequest.first(100)).join();
List<AgentDescriptor> all = page.content();
```

## [0.19.0] - 2026-04-26

### Added

- **OpenTelemetry integration (ADR-019)** — distributed tracing is now a first-class feature of the Jentic framework:
  - **`jentic-core` — observability SPI** (`JenticTelemetry`, `Span`, `SpanBuilder`, `SpanStatus`, `NoopJenticTelemetry`): a thin, dependency-free interface layer so `jentic-core` remains free of third-party imports (ADR-002). `NoopJenticTelemetry` is the zero-allocation default used whenever no OTel SDK is present.
  - **`jentic-adapters` — OTel SDK adapter** (`OtelJenticTelemetry`, `OtelTelemetryFactory`): backed by `opentelemetry-sdk` and `opentelemetry-exporter-otlp`, both declared `optional=true` per ADR-018. `OtelTelemetryFactory` provides a fluent builder and a `fromEnvironment()` factory respecting the standard `OTEL_SERVICE_NAME`, `OTEL_EXPORTER_OTLP_ENDPOINT`, and `OTEL_EXPORTER_TYPE` environment variables. Supports `otlp-http`, `otlp-grpc`, and `none` exporter types.
  - **`jentic-runtime` — `InstrumentedLLMProvider`**: decorator that wraps any `LLMProvider` and emits `llm.chat` / `llm.chat.stream` spans with `llm.provider`, `llm.model`, `llm.tokens.input`, `llm.tokens.output`, and `llm.latency_ms` attributes.
  - **Instrumentation points** — the following components now emit spans when a non-noop `JenticTelemetry` is installed:

    | Component | Span name | Key attributes |
    |-----------|-----------|----------------|
    | `InstrumentedLLMProvider` | `llm.chat`, `llm.chat.stream` | `llm.provider`, `llm.model`, `llm.tokens.input/output`, `llm.latency_ms` |
    | `GuardrailChain` | `guardrail.evaluate` | `guardrail.name`, `guardrail.decision` |
    | `HumanCheckpointBehavior` | `hitl.approval` | `hitl.request_id`, `hitl.decision`, `hitl.wait_ms` |
    | `SimpleBehaviorScheduler` | `behavior.execute` | `behavior.id`, `behavior.type`, `agent.id` |
    | `JenticMcpClientAdapter` | `mcp.tool.call` | `mcp.tool.name`, `mcp.transport` |
    | `ReflectionBehavior` | `reflection.iteration` | `reflection.iteration`, `reflection.accepted` |

  - **`JenticRuntime.Builder.telemetry(JenticTelemetry)`**: wires a telemetry instance into the runtime; all components receive it automatically. Falls back to `NoopJenticTelemetry` when not set.
  - **`LLMAgent.installTelemetry(JenticTelemetry)`**: wraps the agent's `LLMProvider` in `InstrumentedLLMProvider`; called automatically by `JenticRuntime.registerAgent()`.
  - **Spring Boot starter — `TelemetryConfiguration`** (`@ConditionalOnClass(OpenTelemetry.class)`): auto-configures `OtelJenticTelemetry` when the OTel SDK is on the classpath. New YAML properties: `jentic.telemetry.enabled`, `jentic.telemetry.exporter` (`otlp-http` | `otlp-grpc` | `none`), `jentic.telemetry.endpoint`, `jentic.telemetry.service-name`. Falls back to `NoopJenticTelemetry` when OTel is absent or `jentic.telemetry.enabled=false`.
  - **`jentic-examples` — `ObservabilityExample`** and companion `docker-compose.yml` (Jaeger all-in-one): a runnable example demonstrating opt-in OTel activation via `OtelTelemetryFactory`, LLM calls with guardrails, and trace visualisation in Jaeger at `http://localhost:16686`.
  - **`docs/observability.md`**: span taxonomy, metrics reference, OTel Collector setup guide, and step-by-step opt-in instructions for both programmatic and Spring Boot wiring.
- **ADR-018 — Optional adapter dependencies pattern**: codifies when to use `optional=true` inside `jentic-adapters` vs a dedicated Maven sub-module. Prevents per-adapter re-debate as new backends (Redis, JDBC, Kafka) are added. ADR-003 updated to cross-reference ADR-018; `jentic-adapters/README.md` extended with the opt-in contract and a minimum consumer POM snippet.
- **ADR-019 — OpenTelemetry instrumentation strategy**: documents the no-op abstraction layer, the `optional=true` dependency placement, the instrumentation points, context propagation via `ScopedValue` on virtual threads, and the classpath-isolation guarantee.

### Changed

- **`OtelJenticTelemetry` now implements `AutoCloseable`**: retains a reference to the `OpenTelemetrySdk` instance (previously discarded after construction, making the SDK eligible for GC along with its `BatchSpanProcessor`). `close()` calls `OpenTelemetrySdk.close()`, which blocks until the `BatchSpanProcessor` has exported all buffered spans.
- **`JenticRuntime.stop()` flushes telemetry on shutdown**: after stopping all agents and the behavior scheduler, `stop()` calls `close()` on the `JenticTelemetry` instance if it implements `AutoCloseable`. This ensures the OTel `BatchSpanProcessor` exports its buffer before the process exits.

### Fixed

- **`OtelJenticTelemetry` — spans silently discarded on process exit**: the `OpenTelemetrySdk` instance created by `OtelTelemetryFactory.build()` was not retained by `OtelJenticTelemetry`. Only the `Tracer` was stored; the SDK (including its `BatchSpanProcessor` and export queue) became eligible for GC immediately after `build()` returned. Combined with the missing `stop()` integration, all buffered spans were dropped on shutdown and never reached the collector. Fixed by retaining the SDK reference and calling `sdk.close()` from the new `AutoCloseable.close()` implementation.
- **`OtelTelemetryFactory` — HTTP exporter returned HTTP 404 from Jaeger**: `OtlpHttpSpanExporter.setEndpoint()` takes the full URL including the signal path — it does **not** auto-append `/v1/traces`. Passing a bare base URL (e.g. `http://localhost:4318`, as produced by the standard `OTEL_EXPORTER_OTLP_ENDPOINT` environment variable) caused Jaeger to return HTTP 404. The factory now appends `/v1/traces` when the supplied endpoint does not already contain a `/v1/` path segment. The internal `DEFAULT_ENDPOINT_HTTP` constant is updated to `http://localhost:4318/v1/traces` accordingly.

## [0.18.0] - 2026-04-15

### Changed
- **`jentic-spring-boot-starter` — migrated to Spring Boot 4.0.5** (from 3.5.13): Spring Boot 3.x reaches end of open-source support in June 2026. Spring Boot 4.0.5 requires Spring Framework 7 and Jakarta EE 11.
  - Spring Boot BOM version updated to `4.0.5`; redundant SnakeYAML version pin removed (managed by Boot BOM).
  - `SmartLifecycle` implementation now overrides `isPauseable()` returning `false` — Spring Framework 7 introduced context-pausing support; the Jentic runtime has no pause/resume semantics.
  - **Breaking change for actuator users**: Spring Boot 4.0 renamed the actuator health package from `org.springframework.boot.actuate.health` to `org.springframework.boot.health.contributor`. `JenticHealthIndicator` and the `@ConditionalOnClass` guard in `JenticAutoConfiguration.ActuatorConfiguration` updated accordingly. Applications using a custom `HealthIndicator` bean that overrides Jentic's must update their import.
- **ADR-016** updated to reflect the completed Spring Boot 4.0.x migration and document the actuator package rename.

## [0.17.0] - 2026-04-14

### Fixed
- **`JenticRuntime` — `LLMMemoryManager` not injected into non-`BaseAgent` `LLMMemoryAware` agents**: the injection block was nested inside `if (agent instanceof BaseAgent)`, so any plain `Agent` implementor that implemented `LLMMemoryAware` never received an `LLMMemoryManager`. The check is now independent of the `BaseAgent` guard.
- **`JenticRuntime` — `LLMMemoryManager` injection gated on `memoryStore != null`**: when a custom `llmMemoryManagerFactory` was provided without an explicit `MemoryStore`, the factory was silently skipped because the injection was nested inside the `if (memoryStore != null)` block. The two checks are now independent.

### Changed
- **`AgentFactory` — removed redundant service injection**: `configureBaseAgent()` was duplicating the service injection already performed by `JenticRuntime.registerAgent()`. `AgentFactory.createAgent()` now only handles instantiation and descriptor creation; all service injection (including `LLMMemoryManager`) is the sole responsibility of `registerAgent()`.

### Tests
- **`JenticRuntimeTest` — added coverage for `LLMMemoryManager` injection**: four new tests verify the scenarios addressed by the fix: injection into a `BaseAgent`+`LLMMemoryAware` agent, injection without a `MemoryStore`, injection into a plain `Agent` implementor that is `LLMMemoryAware`, and absence of injection (no NPE) when no factory is configured.
- **Docs — split memory and persistence guides**: extracted the Agent State Persistence section from `docs/memory.md` into a dedicated `docs/persistence.md`. The memory guide now covers the key-value memory system only (`MemoryStore`, `MemoryScope`, `InMemoryStore`); persistence concepts (`Stateful`, `AgentState`, `FilePersistenceService`, `PersistenceManager`, `@JenticPersistenceConfig`) are documented in the new guide. Cross-links and the `mkdocs.yml` nav updated accordingly.

## [0.16.0] - 2026-04-12

### Added
- **ADR-017 — `LLMRequest.model` optional with provider fallback**: the `model` field on `LLMRequest` is now optional. Providers resolve the effective model using this precedence: `request.model()` (explicit per-request override) → provider's configured `modelName` → `LLMException("No model specified")`.
  - New `LLMRequest.builder()` no-arg factory — preferred entry point when no per-request override is needed.
  - New `LLMRequest.Builder.model(String)` setter for explicit per-request overrides.
  - `LLMProvider.validateRequest()` no longer rejects a null model; resolution happens at execution time inside each adapter.
  - `OpenAIProvider`, `AnthropicProvider`, and `OllamaProvider` each implement a private `resolveModel(LLMRequest)` method that applies the precedence rule.

### Fixed
- **`MessageHistoryService` race condition in `store()`**: concurrent calls could corrupt the size counter and evict extra messages due to a TOCTOU gap between `addFirst`, `incrementAndGet`, and `pollLast`. The add-increment-evict sequence is now protected by a `ReentrantLock`, making writes fully atomic. `clear()` acquires the same lock to prevent interleaving with concurrent stores.

### Changed
- **`LLMRequest.builder(String model)` deprecated** (`since = "0.16.0"`, `forRemoval = true`): replaced by `LLMRequest.builder()` + optional `.model(String)` call. Existing callers compile with a deprecation warning and behave identically.
- **`DefaultReflectionStrategy`**: removed the hard-coded `"critique"` placeholder model from its internal `LLMRequest`; the injected provider's configured model is now used automatically.

## [0.15.0] - 2026-04-09

### Added
- **.editorconfig**: added project-wide coding style configuration file.
- **New models support (2026-04 update)**: updated LLM providers with current state-of-the-art models:
  - OpenAI: GPT-4.1 family, o3/o4-mini.
  - Anthropic: Claude 4.x series.
  - Ollama: Llama 3.x, Qwen 2.5, DeepSeek-R1.

### Changed
- **Model Enums Implementation**: replaced static maps with provider-specific enums (`OpenAIModel`, `AnthropicModel`, `OllamaModel`) for better type safety and maintainability.
- **`ModelTokenLimits` Decentralization (BREAKING CHANGE)**: moved token limit ownership from `jentic-runtime` to individual adapters (`jentic-adapters`).
  - `ModelTokenLimits` is now a generic registry in `jentic-core` (`dev.jentic.core.memory.llm`).
  - Adapters now register their own models and context sizes on class load.
  - Dependency inversion fix: adapters no longer depend on runtime for model registration.
- **Dependency updates**: bumped `langchain4j` to version `1.12.2`.

### Fixed
- **`WebhookApprovalNotifier`**: now correctly restores the interrupt flag on HTTP client timeout, ensuring retry loops are not interrupted prematurely.
- **Dual source of truth for models**: synchronized `getAvailableModels()` and `ModelTokenLimits` in all providers to prevent divergence.
- **Documentation**: updated `configuration.md` to remove outdated "future" references.

## [0.14.1] - 2026-03-30

### Fixed

- `SequentialBehavior` (repeating mode): `ONE_SHOT` child behaviors were silently
  skipped on the second and subsequent cycles because `isActive()` returned `false`
  after their first execution. The index wrap-around now calls `activate()` on all
  children (via `instanceof BaseBehavior` cast) to re-arm them for the next cycle.

## [0.14.0] - 2026-03-30

### Added
- **Spring Boot Starter (ADR-016)**: Introduced `jentic-spring-boot-starter` for seamless integration with Spring Boot applications.
  - Auto-configuration for `JenticRuntime` based on classpath scanning and configuration properties.
  - Support for `JenticProperties` to configure agent packages, LLM providers, and memory settings.
  - Dedicated documentation guide for Spring Boot Starter in `docs/spring-boot-starter.md`.
- **`SchedulingHint` enum** (`jentic-core`, `dev.jentic.core.composite`): declares how a `CompositeBehavior` wants to be driven by the scheduler (`ONCE`, `CYCLIC`, `ON_DEMAND`). Eliminates the need to wrap workflow composites in a `CyclicBehavior` driver.
- **`CompositeBehavior.getSchedulingHint()`**: new method (default `ON_DEMAND`) that workflow composites override to express their scheduling intent.
- **`SimpleBehaviorScheduler.scheduleComposite()`**: new private method that reads `SchedulingHint` and dispatches `SEQUENTIAL`/`PARALLEL` to `scheduleOneShot()` or `scheduleCyclic()` automatically. `FSM`, `RETRY`, `CIRCUIT_BREAKER`, and `PIPELINE` remain `ON_DEMAND`.
- **`SequentialBehavior.withStepTimeout(Duration)`**: fluent method to set a per-step timeout on both one-shot and repeating instances without requiring a dedicated constructor.

### Changed
- **`SequentialBehavior` — auto-scheduling (BREAKING CHANGE)**: `addBehavior()` is now sufficient to start a `SequentialBehavior`; no manual `execute()` call required.
  - One-shot mode (`SchedulingHint.ONCE`): all steps run once, then `active=false`. `getCurrentStep()` returns the total step count on completion.
  - Repeating mode (`SchedulingHint.CYCLIC`): each scheduler tick advances one step and wraps around immediately after the last step.
  - **Constructor API simplified**: removed `boolean repeatSequence` parameter and the 3-arg `(String, boolean, Duration)` / 4-arg constructors. Mode is now implicit: `new SequentialBehavior(id)` → one-shot; `new SequentialBehavior(id, interval)` → repeating.
  - `isRepeatSequence()` removed; replaced by `isRepeating()` (derived from `interval != null`).
- **`ParallelBehavior` — auto-scheduling**: `addBehavior()` is now sufficient; the behavior fires all children immediately upon registration (`SchedulingHint.ONCE`).
  - Fixed double-increment bug in `executeNOfM()`: `completedCount` was incremented twice per successful child (once in `executeChild()`, once in `executeNOfM()`), causing the N-of-M future to complete prematurely.
  - `addChild()` references in documentation corrected to `addChildBehavior()`.
- **`@JenticBehavior` annotation**: removed `repeatSequence()` attribute. Repeating sequential behaviors are now expressed via the existing `interval()` attribute, consistent with `CYCLIC` behavior.
- **`AnnotationProcessor.createSequentialBehavior()`**: updated to use new `SequentialBehavior` constructor API and `withStepTimeout()`.
- **`CompositeBehavior`**: added `protected Duration interval` field and improved Javadoc (class-level sections for scheduling, child management, thread safety, and implementation guide).
- **Documentation**: Standardized documentation headers and formatting across core and runtime packages for better consistency.
- **Project Structure**: Updated parent `pom.xml` and module-specific configurations to include the new Spring Boot Starter module.

### Fixed
- **`SequentialBehavior` one-shot**: `getCurrentStep()` now correctly returns `size()` (total steps) after completion instead of resetting to `0`.
- **`SequentialBehavior` repeating**: `currentIndex` now wraps to `0` immediately after the last step, not deferred to the next `execute()` call.
- **`SimpleBehaviorScheduler`**: `SEQUENTIAL`/`PARALLEL` behaviors registered via `addBehavior()` were silently ignored (treated as on-demand). Now dispatched correctly via `scheduleComposite()`.
- **`ParallelBehavior.executeNOfM()`**: fixed premature completion caused by double-counting `completedCount`.

## [0.13.0] - 2026-03-25

### Added
- **Human-in-the-Loop Checkpoint (ADR-015)**: Introduced a mechanism to pause agent execution and wait for human approval before proceeding.
  - Core abstractions in `jentic-core`: `ApprovalRequest`, `ApprovalDecision`, `ApprovalGate`, `ApprovalNotifier`, and `ApprovalTimeoutException`.
  - `@RequiresApproval` annotation for declarative wiring of human checkpoints to agents.
  - Implementation in `jentic-runtime`: `ApprovalService` to manage the lifecycle of approval requests.
  - Built-in `ApprovalGate` implementations: `InMemoryApprovalGate` for local testing.
  - Built-in `ApprovalNotifier` implementations: `WebhookApprovalNotifier` for remote notifications and `LoggingApprovalNotifier`.
  - New dedicated guide for Human-in-the-Loop and `HumanCheckpointBehaviorTest` in `jentic-runtime`.
- **Guardrails Layer (ADR-014)**: Introduced a declarative interceptor chain for `LLMAgent` to validate and transform inputs and outputs.
  - Core abstractions in `jentic-core`: `GuardrailResult` (sealed interface), `InputGuardrail`, `OutputGuardrail`, and `GuardrailContext`.
  - `GuardrailChain` in `jentic-runtime` for sequential execution and short-circuiting on violations.
  - `@WithGuardrails` annotation for declarative wiring of guardrails to agents.
  - Built-in implementations: `PiiRedactionGuardrail`, `ContentPolicyGuardrail`, `MaxTokensInputGuardrail`, and `JsonSchemaOutputGuardrail`.
  - New dedicated guide for Guardrails and `GuardrailsExample` in `jentic-examples`.
- **Model Context Protocol (MCP) Integration (ADR-013)**: Support for official MCP SDK to connect external tools to LLM workflows.
  - `JenticMcpClientAdapter` and `McpClientFactory` for synchronous to asynchronous SDK bridging.
  - `McpToolRegistry` with TTL support for efficient tool caching and discovery.
  - `McpFunctionAdapter` to map MCP tools to Jentic function-calling framework.
  - Core abstractions: `McpClient`, `McpTool`, and `McpToolResult` in `jentic-core`.
- **MCP Documentation**: Detailed guide for MCP adapter and architecture overview in `docs/adapters/mcp.md`.
- **MCP Example**: `McpExample` demonstrating Docker-based STDIO transport for MCP servers in `jentic-examples`.
- **Branding Assets**: Added official Jentic logo and wordmark to `docs/assets`.

### Changed
- **Documentation**: Significant refactoring of the documentation structure, including updated ADRs (ADR-002, ADR-004, ADR-015) and a simplified `README.md` with removed outdated roadmap.
- **Project Structure**: Updated ADR documentation with ADR-013, ADR-014, ADR-015 and expanded `mkdocs.yml` navigation for MCP, Guardrails and HITL support.

### Fixed
- **Documentation**: Fixed version annotation in `ReflectionBehavior.md`.

## [0.12.0] - 2026-03-14

### Added
- **Reflection Pattern (ADR-012)**: Introduced `ReflectionStrategy` and `ReflectionBehavior` for the Generate → Critique → Revise loop.
  - `ReflectionStrategy`, `CritiqueResult`, and `ReflectionConfig` added to `jentic-core` as core abstractions.
  - `DefaultReflectionStrategy` and `ReflectionBehavior` added to `jentic-runtime` for LLM-backed self-critique.
- **Reflection Example**: Added `ReflectionExample` demonstrating the self-correction loop in `jentic-examples`.
- **Documentation**: New dedicated guide for `ReflectionBehavior` and updated `mkdocs.yml` navigation.

### Changed
- **Project Structure**: Expanded ADR documentation with ADR-012 and updated README with Support and Development sections.

## [0.11.0] - 2026-03-11

### Added
- **Configuration-driven package scanning**: `JenticRuntime` now uses `getAllScanPackages()` from configuration for agent discovery.

### Changed
- **Configuration Guide**: Clarified builder method behavior and unchecked `ConfigurationException` handling in documentation.
- **Exception Hierarchy (BREAKING CHANGE)**: Restructured all core exceptions (LLM, Persistence, Memory, Embedding) to inherit from `JenticException` (a `RuntimeException`) and moved them to their respective functional packages (e.g., `dev.jentic.core.persistence`).
- **Configuration Loading**: Simplified `ConfigurationLoader` API by removing explicit checked `ConfigurationException` from `loadFromFile`.
- **Validation Logic**: Improved configuration validation in `JenticRuntime.Builder`, ensuring invalid configurations are caught early.

### Fixed
- **Documentation Workflows**: Fixed table formatting in ADR index and link formatting in documentation deployment workflows.

## [0.10.0] - 2026-03-07

### Added
- **`LLMMemoryAware` interface** in `dev.jentic.core.llm`: marker interface that allows any `Agent` implementor (including those that cannot extend `LLMAgent`) to receive an injected `LLMMemoryManager` from the runtime. `LLMAgent` now implements this interface; `JenticRuntime` injects via `LLMMemoryAware` instead of `instanceof LLMAgent`.
- **`AgentContext` support** for plain `Agent` implementations and improved runtime agent creation.
- **LLM-based summarization** in `SummarizationStrategy` for context window management.
- Promotion of `KnowledgeStore` and `EmbeddingProvider` from adapters to core/runtime for broader availability.

### Fixed
- Increased timing thresholds in `ParallelBehaviorTest` and `SequentialBehaviorTest` for CI reliability.
- Use of dedicated `CachedThreadPool` in test behaviors to prevent ForkJoinPool starvation on CI.

### Changed
- Update of LLM integration guide with new summarization and knowledge store features.
- Updated Logback to version `1.5.32`.
- Updated AssertJ to version `3.27.7`.

## [0.9.0] - 2026-03-04

### Added
- "Getting Started" guide and documentation index.
- GitHub Actions workflow for automatic documentation deployment.
- Test coverage for `jentic-adapters` module.
- Support for detailed Javadoc annotations and usage examples in Jentic annotations.

### Fixed
- Synchronization in `ratelimit` to prevent limit overruns in concurrency scenarios.
- Broken links in README.md file.
- Path normalization in documentation deployment workflow.

### Changed
- Optimization of Maven Javadoc configuration.
- Standardization of link formatting throughout documentation.

## [0.8.0] - 2026-02-28

### Added
- Complete documentation for all behavior types.
- README "Learning Path" for `jentic-examples` module.

### Changed
- Refactoring of examples for a more linear structure and pattern-oriented naming.
- Replacement of `ConfigurationLoader` class with a cleaner interface.
- Improvement of `SimpleBehaviorScheduler` to handle additional behavior types.

### Fixed
- Correction of thresholds in system conditions (CPU usage).
- Simplification of agent registration in `BatchProcessing` example.

## [0.7.1] - 2026-02-24

### Fixed
- Improvement of `STOPPING` state validation in `LifecycleManagerTest`.
- More robust handling of asynchronous operations in the agent lifecycle.

## [0.7.0] - 2026-02-22

### Added
- **Bill of Materials (BOM)** module for centralized version management.
- Support for **A2A (Agent-to-Agent)** protocol with Jetty/HTTP-based implementation.
- LLM integration pattern: **Orchestrator-Workers**.
- **Support Chatbot** example with RAG (Retrieval-Augmented Generation) and TF-IDF semantic search.
- Support for **Automatic-Module-Name** (JPMS) in all modules.
- Extended test framework with JaCoCo coverage and new unit tests for core, runtime, and adapters.
- Code of Conduct and Security Policy.

### Fixed
- Handling of NaN/negative values in system metrics.
- Race condition in agent registration during startup.
- Various fixes in timing tests (ScheduledBehavior, WakerBehavior).

## [0.6.0] - 2026-02-14

### Added
- **LLM Memory Management** system with automatic context injection.
- Strategies for Context Window management in AI agents.
- `AIAgent` base class to facilitate development of agents with LLM support.
- Integration of `MemoryStore` into `JenticRuntime`.

### Changed
- Moved `LLMMemoryManager` responsibility directly into `LLMAgent`.

## [0.5.0] - 2026-02-07

### Added
- **Agent Evaluation Framework** for agent testing and validation.
- Full implementation of dialogue protocols: **ContractNet, Query, Request**.
- Support for utilities to convert dialogues into A2A messages.
- A2A integration example.

### Changed
- Refactoring of `ContractNet` example to use `JenticRuntime`.

## [0.4.0] - 2025-11-20

### Added
- **Jentic Web Console**: web interface for agent monitoring and management.
- Support for message history storage with dedicated REST API.
- CLI tools for message monitoring and watching.
- `MessageSnifferAgent` for passive traffic monitoring.
- `AIAssistantAgent` example with LLM-based tool execution.

### Fixed
- Reactivation of behaviors after agent restart.
- Resolution of classpath in `AgentScanner` for CLI execution.
- Uptime calculation in `RestAPIHandler`.

## [0.3.0] - 2025-11-04

### Added
- Integration with LLM providers: **OpenAI, Anthropic, and Ollama**.
- Support for streaming, function calling, and LLM request/response logging.
- `ResearchTeam` example with agent collaboration and dynamic discovery.
- `baseUrl` configuration for LLM providers (support for proxies and local LLMs).

### Fixed
- Metadata loss in `AgentDescriptor`.
- NPE in handling null content in `OpenAIProvider`.

## [0.2.0] - 2025-10-27

### Added
- Support for **YAML Configuration**.
- New Behavior types:
  - `BatchBehavior`: batch processing by size or time.
  - `RetryBehavior`: retry strategies with backoff.
  - `CircuitBreakerBehavior`: resilience patterns.
  - `PipelineBehavior`: staged processing.
  - `ScheduledBehavior`: cron-like scheduling.
  - `ThrottledBehavior`: rate limiting (Token Bucket, Sliding Window).
  - `CompositeBehavior`: sequential, parallel, and FSM.
  - `ConditionalBehavior`.
- Support for file-based persistence and lifecycle hooks.
- Advanced message filtering and direct messaging.

## [0.1.1] - 2025-10-18

### Fixed
- Minor documentation fixes (README).

## [0.1.0] - 2025-10-17

### Added
- Initial release of Jentic framework.
- Core abstractions for Agents and Behaviors.
- `JenticRuntime` for agent lifecycle management.
- `LifecycleManager` for agent state monitoring.
- Support for agent discovery via annotations.
- ADR-based architecture (Architectural Decision Records).
- Architecture guide and initial documentation.

[Unreleased]: https://github.com/mauro-mura/agenor/compare/v0.44.0...HEAD
[0.44.0]: https://github.com/mauro-mura/agenor/compare/v0.43.0...v0.44.0
[0.43.0]: https://github.com/mauro-mura/agenor/compare/v0.42.0...v0.43.0
[0.42.0]: https://github.com/mauro-mura/agenor/compare/v0.41.0...v0.42.0
[0.41.0]: https://github.com/mauro-mura/agenor/compare/v0.40.0...v0.41.0
[0.40.0]: https://github.com/mauro-mura/agenor/compare/v0.39.0...v0.40.0
[0.39.0]: https://github.com/mauro-mura/agenor/compare/v0.38.0...v0.39.0
[0.38.0]: https://github.com/mauro-mura/agenor/compare/v0.37.0...v0.38.0
[0.37.0]: https://github.com/mauro-mura/agenor/compare/v0.36.0...v0.37.0
[0.36.0]: https://github.com/mauro-mura/agenor/compare/v0.35.0...v0.36.0
[0.35.0]: https://github.com/mauro-mura/agenor/compare/v0.34.0...v0.35.0
[0.34.0]: https://github.com/mauro-mura/agenor/compare/v0.33.0...v0.34.0
[0.33.0]: https://github.com/mauro-mura/agenor/compare/v0.32.0...v0.33.0
[0.32.0]: https://github.com/mauro-mura/agenor/compare/v0.31.0...v0.32.0
[0.31.0]: https://github.com/mauro-mura/agenor/compare/v0.30.0...v0.31.0
[0.30.0]: https://github.com/mauro-mura/agenor/compare/v0.29.0...v0.30.0
[0.29.0]: https://github.com/mauro-mura/agenor/compare/v0.28.0...v0.29.0
[0.28.0]: https://github.com/mauro-mura/agenor/compare/v0.27.0...v0.28.0
[0.27.0]: https://github.com/mauro-mura/agenor/compare/v0.26.0...v0.27.0
[0.26.0]: https://github.com/mauro-mura/agenor/compare/v0.25.0...v0.26.0
[0.25.0]: https://github.com/mauro-mura/agenor/compare/v0.24.1...v0.25.0
[0.24.1]: https://github.com/mauro-mura/agenor/compare/v0.24.0...v0.24.1
[0.24.0]: https://github.com/mauro-mura/agenor/compare/v0.23.0...v0.24.0
[0.23.0]: https://github.com/mauro-mura/jentic/compare/v0.22.0...v0.23.0
[0.22.0]: https://github.com/mauro-mura/jentic/compare/v0.21.0...v0.22.0
[0.21.0]: https://github.com/mauro-mura/jentic/compare/v0.20.0...v0.21.0
[0.20.0]: https://github.com/mauro-mura/jentic/compare/v0.19.0...v0.20.0
[0.19.0]: https://github.com/mauro-mura/jentic/compare/v0.18.0...v0.19.0
[0.18.0]: https://github.com/mauro-mura/jentic/compare/v0.17.0...v0.18.0
[0.17.0]: https://github.com/mauro-mura/jentic/compare/v0.16.0...v0.17.0
[0.16.0]: https://github.com/mauro-mura/jentic/compare/v0.15.0...v0.16.0
[0.15.0]: https://github.com/mauro-mura/jentic/compare/v0.14.0...v0.15.0
[0.14.0]: https://github.com/mauro-mura/jentic/compare/v0.13.0...v0.14.0
[0.13.0]: https://github.com/mauro-mura/jentic/compare/v0.12.0...v0.13.0
[0.12.0]: https://github.com/mauro-mura/jentic/compare/v0.11.0...v0.12.0
[0.11.0]: https://github.com/mauro-mura/jentic/compare/v0.10.0...v0.11.0
[0.10.0]: https://github.com/mauro-mura/jentic/compare/v0.9.0...v0.10.0
[0.9.0]: https://github.com/mauro-mura/jentic/compare/v0.8.0...v0.9.0
[0.8.0]: https://github.com/mauro-mura/jentic/compare/v0.7.1...v0.8.0
[0.7.1]: https://github.com/mauro-mura/jentic/compare/v0.7.0...v0.7.1
[0.7.0]: https://github.com/mauro-mura/jentic/compare/v0.6.0...v0.7.0
[0.6.0]: https://github.com/mauro-mura/jentic/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/mauro-mura/jentic/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/mauro-mura/jentic/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/mauro-mura/jentic/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/mauro-mura/jentic/compare/v0.1.1...v0.2.0
[0.1.1]: https://github.com/mauro-mura/jentic/compare/v0.1.0...v0.1.1
[0.1.0]: https://github.com/mauro-mura/jentic/releases/tag/v0.1.0
