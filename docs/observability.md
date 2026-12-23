# Observability

Agenor ships with a thin, dependency-free telemetry abstraction (`AgenorTelemetry`) in
`agenor-core`. By default, every instrumented component uses the built-in **no-op
implementation**, which has zero overhead and introduces no external dependencies. The
real OpenTelemetry SDK integration lives in `agenor-adapters` and is entirely **opt-in**.

## Opting in to OpenTelemetry

### 1 — Add the OTel dependency

`agenor-adapters` declares `opentelemetry-sdk` as an **optional** dependency (per
`ADR-018`). You must
explicitly pull it in your own `pom.xml`:

```xml
<!-- Your application POM -->
<dependencies>
    <dependency>
        <groupId>dev.agenor</groupId>
        <artifactId>agenor-adapters</artifactId>
    </dependency>

    <!-- Opt-in: OTel SDK + OTLP exporter.
         With Spring Boot, omit both versions: Boot manages the OpenTelemetry family -->
    <dependency>
        <groupId>io.opentelemetry</groupId>
        <artifactId>opentelemetry-sdk</artifactId>
        <version>1.51.0</version>
    </dependency>
    <dependency>
        <groupId>io.opentelemetry</groupId>
        <artifactId>opentelemetry-exporter-otlp</artifactId>
        <version>1.51.0</version>
    </dependency>
</dependencies>
```

Consumers who do **not** add these dependencies compile and run cleanly — no
`ClassNotFoundException` at runtime.

### 2a — Spring Boot applications (auto-configuration)

When `io.opentelemetry.api.OpenTelemetry` is on the classpath, the Spring Boot starter
auto-configures `OtelAgenorTelemetry` via `@ConditionalOnClass`. Add the following to
`application.yml`:

```yaml
agenor:
  telemetry:
    enabled: true
    service-name: my-agent-service
    exporter: otlp-http           # otlp-http | otlp-grpc | none
    endpoint: http://localhost:4318
```

With an exporter other than `none`, the `LLMProvider` the starter creates from `agenor.llm.*` is
traced too; one you declare yourself is not
([Which LLM calls produce `llm.chat`](#which-llm-calls-produce-llmchat)).

### 2b — Manual wiring (no Spring)

```java
import dev.agenor.adapters.telemetry.OtelTelemetryFactory;
import dev.agenor.core.telemetry.AgenorTelemetry;

AgenorTelemetry telemetry = OtelTelemetryFactory.builder()
        .serviceName("my-agent-service")
        .exporter("otlp-http")                 // the default; also otlp-grpc | none
        .endpoint("http://localhost:4318")     // /v1/traces is appended when absent
        .build();

AgenorRuntime runtime = AgenorRuntime.builder()
        .telemetry(telemetry)
        .build();
```

---

## Span taxonomy

The table below lists every span emitted by Agenor components. Spans marked
**Redis adapter** are only emitted when the Redis messaging backend is active
(`agenor.messaging.provider: redis`).

| Span name | Component | Key attributes |
|-----------|-----------|----------------|
| `llm.chat` | `InstrumentedLLMProvider` | `llm.provider`, `llm.model`, `llm.tokens.input`, `llm.tokens.output`, `llm.latency_ms` |
| `llm.chat.stream` | `InstrumentedLLMProvider` | same as `llm.chat` + `llm.stream.chunks` |
| `guardrail.evaluate` | `GuardrailChain` | `guardrail.name`, `guardrail.direction` (`input`\|`output`), `guardrail.decision` (`passed`\|`blocked`) |
| `hitl.approval` | `HumanCheckpointBehavior` | `hitl.request_id`, `hitl.action`, `hitl.decision`, `hitl.wait_ms` |
| `behavior.execute` | `SimpleBehaviorScheduler` | `behavior.id`, `behavior.type`, `agent.id`, `behavior.duration_ms` |
| `mcp.tool.call` | `AgenorMcpClientAdapter` | `mcp.tool.name`, `mcp.transport` (`streamable-http`\|`stdio`\|`sse`) |
| `message.send` | `InMemoryMessageDispatcher` | `message.topic` or `message.recipient`, `message.id`, `agent.sender` |
| `agent.receive` | `DefaultAgentMailbox` | `agent.id`, `message.id`, `message.topic`, `agent.sender`, `message.receiver`, `message.correlation_id`, `conversation.id`, `mailbox.lane` (`dialogue`\|`push`) |
| `directory.resolve` | `InMemoryAgentDirectory`, `JdbcAgentResolver` (**JDBC adapter**) | `agent.id`, `endpoint.type` (`not-found` if missing) |
| `directory.register` | `JdbcAgentRegistry` (**JDBC adapter**) | `agent.id` |
| `directory.unregister` | `JdbcAgentRegistry` (**JDBC adapter**) | `agent.id` |
| `directory.update_status` | `JdbcAgentRegistry` (**JDBC adapter**) | `agent.id`, `agent.status` |
| `directory.heartbeat` | `JdbcAgentPresence` (**JDBC adapter**) | `agent.id` |
| `directory.find` | `JdbcAgentDiscovery` (**JDBC adapter**) | `directory.find.type` (`by_id`\|`by_capability`\|`by_type`\|`query`), `directory.find.result_count` |
| `message.publish` | `RedisTopicPublisher` (**Redis adapter**) | `message.topic`, `message.id`, `agent.sender`, `transport.type` |
| `transport.send` | `RedisMessageTransport` (**Redis adapter**) | `transport.type`, `transport.endpoint`, `message.id`, `agent.sender` |
| `message.receive` | `ConsumerLoop` (**Redis adapter**) | `message.id`, `message.topic`, `agent.sender`, `message.receiver`, `message.correlation_id`, `conversation.id`, `transport.type` |

All spans use **`SpanStatus.OK`** on success and **`SpanStatus.ERROR`** on exception.
Exceptions are recorded via `Span.recordException(Throwable)`.

The `message.correlation_id` attribute on `message.receive` spans carries the same value
set by the publisher, enabling correlation between `message.publish` and
`message.receive` spans in your APM tool even without native OTel span links.

### Which LLM calls produce `llm.chat`

`llm.chat` and `llm.chat.stream` come from the provider, not from the agent: a call is traced when
the `LLMProvider` it goes through is an `InstrumentedLLMProvider`, whoever makes it — an
`LLMAgent`, a `BaseAgent` or application code. Who wraps the provider depends on who builds it:

| The provider comes from | Traced | How |
|---|---|---|
| The Spring Boot starter (`agenor.llm.provider`) | Yes, when `agenor.telemetry.exporter` is not `none` | The starter wraps the `LLMProvider` bean it creates |
| An `LLMProvider` bean you declare | Only if you wrap it | The starter leaves it alone, so that injecting it by its own class keeps working |
| Your code, on a runtime built by hand | Only if you wrap it | `new InstrumentedLLMProvider(provider, telemetry)`, with the telemetry you give the runtime |

At registration the runtime also wraps a provider handed to `LLMAgent.setLLMProvider`, and skips
one that is already wrapped, so nothing is traced twice. That wrapper serves only `LLMAgent`'s
default reflection strategy: a subclass that calls a provider it holds gets its spans from that
provider, so that is the one to wrap.

### An idle service is not a quiet one

`behavior.execute` is emitted on every tick of a cyclic behavior, whether or not the tick found
work, and `directory.heartbeat` on every beat of every agent. A manager with two one-second cycles
and two agents beating every ten seconds was measured at 66 spans in 30 seconds while doing
nothing — about 190,000 a day, almost all of them `behavior.execute`. The interval is fixed in
`@Behavior(interval = ...)` and the runtime has no switch to turn one behavior's spans off, so the
place to cut this volume is sampling in the collector. That mitigation has not been measured here.

### `agent.receive` is the transport-independent one

`message.receive` is emitted by the Redis adapter's consumer loop, so it exists only on that
transport: run the same agent on the in-memory dispatcher and nothing was traced on the receive
side at all. Whether an arriving message showed up in your traces therefore depended on where it
came from.

`agent.receive` is emitted by the mailbox, which every message addressed to an agent goes
through, whatever delivered it. On Redis the two nest — the transport's hop around the agent's
handling — which is why they carry different names rather than one name meaning two things.

A message published to a topic does not go through the mailbox: the dispatcher hands it straight
to the `@AgenorMessageHandler` subscribed to that topic. It has no `agent.receive` on any
transport, so in memory nothing traces its arrival, and on Redis only `message.receive` does.

Two attributes are only available at this point. `mailbox.lane` records the routing decision
between the dialogue consumer and the handlers reached by `@AgenorMessageHandler` and
`onDirectMessage`. `conversation.id` is present for dialogue traffic and is what lets a whole
exchange be reassembled: filter on it and you get one negotiation, in order, across every agent
that took part.

---

## Watching a conversation

A negotiation between agents is several messages across several agents, and reading it as a flat
log is the difference between having telemetry and being able to use it. Every `agent.receive`
span carries `conversation.id`, so the exchange is already grouped — you just have to ask for it.

### Across nodes: filter on `conversation.id`

This is the one that works in a distributed deployment, and it needs no code. Each node exports
its own spans; the collector is the fan-out. In Jaeger, search on the tag:

```
conversation.id=<the id>
```

You get every message of that conversation, in order, across every agent that took part and
whichever node each of them runs on — a contract net's CFP, the proposals, the acceptance and the
result, as one trace. `mailbox.lane` tells you which inbound path each message took, and
`agent.id` which agent handled it.

The local Jaeger stack in [Local development](#local-development-jaeger-all-in-one-via-docker-compose)
is enough to try this on a single machine with two runtimes.

### Without a collector: the built-in console

If you are not running OpenTelemetry, the web console can show the same grouping from the
message sniffer's ring buffer:

```
GET /api/conversations           → { "conv-1": 4, "conv-2": 2 }   ids with message counts
GET /api/conversations/{id}      → the conversation, oldest message first
```

Register the sniffer before the runtime starts; it starts with it:

```java
SnifferSupport.register(runtime);
```

and the same data is available in code:

```java
List<StoredMessage> exchange = SnifferSupport.findByConversation(runtime, "conv-1");
Map<String, Integer> all     = SnifferSupport.getConversations(runtime);
```

Until 0.43.0 the sniffer was annotated `autoStart = false`, so a sniffer registered this way
stayed stopped and captured nothing, on any transport.

#### On Redis: capture from the receive spans

The sniffer captures by subscribing with a Java predicate through `FilterableSubscriber`, which by
design no remote backend implements — a predicate cannot be evaluated server-side (ADR-020). On
Redis it falls back to the two receive spans above, when the telemetry of both the runtime and the
Redis factory is a `MessageCaptureTelemetry` (in `agenor-tools`). The factory's is the one that
sees topic messages:

```java
var telemetry = new MessageCaptureTelemetry(otelOrNoop);   // every span still reaches the delegate
var factory = RedisMessagingFactory.builder().uri(uri).nodeId("node-1")
        .telemetry(telemetry).build();
var runtime = AgenorRuntime.builder()
        .messageDispatcher(factory.messageDispatcher(() -> directory))
        .telemetry(telemetry)
        .build();
SnifferSupport.register(runtime, console.getMessageHistory());
```

`ScenarioRunner` falls back the same way. This is less than the sniffer sees in memory, and each
limit comes from reading spans rather than messages:

- **No payload.** A span carries the addressing, so `/api/messages` shows `"payload": null` and a
  filter on content matches nothing.
- **This node only.** A message from a local agent to an agent on another node shows up in that
  node's console, if it runs one.
- **Once per message.** A message seen by both spans, by several topic subscriptions, or again
  after a restart is listed the first time.
- **The time of receipt**, not of sending.

Without a `MessageCaptureTelemetry` the sniffer logs that it is disabled and captures nothing.
For the whole system rather than one node, use the span route above.

---

## Seeing what failed

Traces show you the messages that arrived. The ones that never did are a different question,
and the console answers it on every transport:

```
GET /api/deadletters             → the recent entries, newest first
GET /api/deadletters?limit=20    → at most 20 of them
```

Each entry says what failed and why:

```json
{
  "messageId": "3f1c...",
  "topic": "orders.created",
  "senderId": "order-service",
  "recipientId": null,
  "reason": "IllegalStateException: inventory unavailable",
  "attempts": 3,
  "deadLetteredAt": "2026-09-04T07:41:12.884Z",
  "payload": "Order[id=88123, total=42.00]"
}
```

The dashboard shows the same list beside the live events, with a count in the stat grid.

Unlike the conversation view above, **this one is not in-memory only.** It reads
`runtime.getDeadLetterQueue()` — a port, not a Java predicate — so it answers from whatever
queue the runtime was built with: the bounded in-memory buffer by default, the durable Redis
DLQ stream when the runtime is given `RedisMessagingFactory.deadLetterQueue()`. Same page,
either transport.

The same data is available in code, and the reach of each implementation is in
[Messaging](messaging.md#when-delivery-fails-for-good).

---

## Metrics reference

Agenor emits no metrics. ADR-019 deferred OTel metrics and covered tracing only, and that is
still the case: a table of `agenor.*` counters and histograms stood here, and nothing in the tree
ever emitted one. Derive rates and latencies from the spans above, in the collector.

---

## Collector setup

### Local development (Jaeger all-in-one via Docker Compose)

The `agenor-examples` module ships a ready-made
`agenor-examples/src/main/resources/observability/docker-compose.yml`:

```bash
cd agenor-examples/src/main/resources/observability
docker compose up -d
```

This starts one container, Jaeger all-in-one: the traces UI at `http://localhost:16686`, and
OTLP receivers on port `4318` (HTTP) and `4317` (gRPC). The `compose.yml` at the repository root
is a different stack, Postgres and Valkey, and starts no Jaeger.

Point your application at `http://localhost:4318` (OTLP/HTTP) or `http://localhost:4317`
(OTLP/gRPC).

---

### Running the observability example

```bash
# Start the collector stack first
cd agenor-examples/src/main/resources/observability && docker compose up -d

# Run the example
mvn exec:java -pl agenor-examples \
  -Dexec.mainClass="dev.agenor.examples.observability.ObservabilityExample"
```

Open `http://localhost:16686` and search for service `agenor-example` (or the value of
`OTEL_SERVICE_NAME`). You will see `guardrail.evaluate` and `llm.chat` spans. The example
builds its runtime by hand, so it wraps its provider itself, as
[the span taxonomy](#which-llm-calls-produce-llmchat) describes.

---

## Context propagation

OTel context propagation uses the standard `io.opentelemetry.context.Context`.
Parent-child relationships work in two steps:

1. **Parent makes itself current** — instrumented components call `span.makeCurrent()`
   inside a `try-with-resources` block. This writes the span into `Context.current()` for
   the duration of the block.
2. **Child captures the parent** — `OtelAgenorTelemetry.spanBuilder()` reads
   `Context.current()` at call time and stores it as the parent context. Any span started
   from that builder is automatically linked to the active parent.

```java
Span parent = telemetry.spanBuilder("behavior.execute").startSpan();
try (var scope = parent.makeCurrent()) {
    // spans created here (e.g. llm.chat, mcp.tool.call) are children of parent
    doWork();
    parent.setStatus(SpanStatus.OK);
} catch (Exception e) {
    parent.recordException(e).setStatus(SpanStatus.ERROR);
    throw e;
} finally {
    parent.end(); // end after scope closes — scope only removes from context
}
```

`SpanScope.close()` never throws and only pops the span from the context stack; it does
**not** end the span. `span.end()` must still be called in the `finally` block.

Spans emitted for async operations (`llm.chat`, `llm.chat.stream`) use `CompletableFuture`
and cannot call `makeCurrent()` because the async work completes on a different thread.
Their parent is captured at `spanBuilder()` call time (step 2 above) — correct as long as
the caller already has the right parent in `Context.current()`.

---

## Zero-cost no-op (default)

When OTel is absent (or `agenor.telemetry.enabled: false`), all instrumented components
use `NoopAgenorTelemetry`:

- `spanBuilder(name)` returns the same singleton builder (no allocation).
- `startSpan()` returns the same singleton noop span (no allocation).
- `makeCurrent()` returns the same singleton noop scope (no allocation).
- All methods are no-ops that return `this` or the singleton immediately.

This is verified by `TelemetryClasspathIsolationTest` in `agenor-core`, which asserts
that `io.opentelemetry.api.OpenTelemetry` is **not** on the core classpath.

---

## Verifying no OTel leakage in agenor-core

```bash
mvn dependency:analyze -pl agenor-core
```

The output must not list any `io.opentelemetry` artifact — confirmed by the CI quality
gate.
