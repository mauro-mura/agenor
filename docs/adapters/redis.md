# Redis Messaging Adapter

Implements the full `MessageDispatcher` interface on top of **Redis Streams**
(`XADD` / `XREADGROUP` / `XACK`). Provides at-least-once delivery, message durability,
and fan-out pub/sub across multiple JVM nodes without requiring additional infrastructure
beyond a RESP-compatible server.

`RedisMessageDispatcher` is the primary entry point — it composes `RedisTopicPublisher`
(topic pub/sub) and `RedisMessageTransport` (inter-node point-to-point) into the single
`MessageDispatcher` interface that `AgenorRuntime` expects. Lower-level components are
available via `RedisMessagingFactory` for cases where fine-grained control is needed.

Architectural rationale: ADR-021 — Redis MessageTransport (repository: `docs/adr/`)

> **Before you wire this up:** the transport authenticates nothing that crosses between nodes.
> It assumes a trusted network. See [Trust model](#trust-model-the-transport-authenticates-nothing).

---

## Prerequisites

Start a Valkey (or Redis-compatible) server before using this adapter:

```bash
# Valkey via Docker — recommended for local development
docker run -d -p 6379:6379 valkey/valkey:8

# or with compose.yml at the repository root
docker compose up -d valkey
```

For a two-node setup — Redis transport plus a shared JDBC directory — see the
[Distributed Quick Start](../distributed-quick-start.md).

---

## Maven dependency (opt-in)

`agenor-adapters` declares Lettuce as `optional=true` per ADR-018 (Optional Adapter Dependencies Pattern).
Consumers that want Redis messaging must add Lettuce explicitly:

```xml
<dependency>
    <groupId>dev.agenor</groupId>
    <artifactId>agenor-adapters</artifactId>
    <version>0.44.0</version>
</dependency>
<dependency>
    <groupId>io.lettuce</groupId>
    <artifactId>lettuce-core</artifactId>
    <version>7.5.1.RELEASE</version>
</dependency>
```

Consumers that declare only `agenor-adapters` continue to use the in-memory dispatcher —
no `ClassNotFoundException`, no configuration required.

### Dependency convergence note

Lettuce 7.5.1 pulls `reactor-core:3.6.x`. If your project also depends on MCP (which requires
`reactor-core:3.9.0`), pin the upper bound in your `dependencyManagement`:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>io.projectreactor</groupId>
            <artifactId>reactor-core</artifactId>
            <version>3.9.0</version>
        </dependency>
    </dependencies>
</dependencyManagement>
```

---

## Quick start — with AgenorRuntime (recommended)

```java
try (var factory = RedisMessagingFactory.builder()
        .uri("redis://localhost:6379")
        .consumerGroupPrefix("my-app")
        .build()) {

    // messageDispatcher() returns a RedisMessageDispatcher — the full MessageDispatcher
    // implementation that AgenorRuntime.Builder.messageDispatcher() accepts.
    AgenorRuntime runtime = AgenorRuntime.builder()
            .messageDispatcher(factory.messageDispatcher())
            .build();

    runtime.registerAgent(new MyAgent());
    runtime.start().join();

    // ... run for a while ...

    runtime.stop().join();
} // factory.close() stops all consumer loops and closes the Lettuce connection
```

Agent code is identical to the in-memory case — swap the dispatcher, keep the agents.

### Direct API (advanced)

Use `factory.topicPublisher()` and `factory.messageTransport()` directly only when you
need fine-grained control outside of a `AgenorRuntime` context:

```java
try (var factory = RedisMessagingFactory.builder()
        .uri("redis://localhost:6379")
        .build()) {

    var publisher = factory.topicPublisher();  // TopicPublisher + TopicSubscriber

    // Fan-out subscribe
    publisher.subscribeTopic("orders.created", msg -> {
        System.out.println("Received: " + msg.content());
        return CompletableFuture.completedFuture(null);
    });

    // Publish
    publisher.publish(Message.builder()
            .topic("orders.created")
            .senderId("checkout-service")
            .content("{\"orderId\":\"ORD-001\"}")
            .build()).join();
}
```

---

## Stream topology

| Stream | Redis key pattern | Consumer group | Usage |
|--------|------------------|----------------|-------|
| Topic stream | `<prefix>:topic:<topicName>` | `<prefix>:cg:<subscriptionId>` | Fan-out pub/sub (one group per subscription) |
| Node stream | `<prefix>:node:<nodeId>` | `<prefix>:cg:node` | Point-to-point delivery |
| Dead-letter | `<sourceStreamKey>:dlq` | — (written with `XADD`) | Messages that exceeded `maxDeliveryAttempts` |

`<prefix>` defaults to `agenor`, configurable via `consumerGroupPrefix`.

`nodeId` is what `Builder.nodeId(...)` sets, or `agenor.messaging.redis.node-id` in the
starter; unset, it is a UUID generated once at `RedisMessagingFactory.build()`. In a multi-node
deployment each JVM instance has a different `nodeId` and therefore a different node stream.

### Fan-out mechanics

Every call to `subscribeTopic(topic, handler)` creates a **new consumer group** with a
unique subscription ID. All groups on the same topic stream each receive every message
independently — this is how Redis Streams achieves fan-out. Two subscribers on the same
topic each receive a copy even within the same JVM.

### Point-to-point mechanics

`RedisMessageDispatcher.sendTo(msg)` routes on `msg.receiverId()`:

1. **Local fast-path** — if the recipient called `subscribeRecipient(agentId, handler)` on
   the same dispatcher instance (same JVM), the message is delivered directly to the handler
   with no Redis hop.
2. **Remote path** — if an `AgentResolver` is configured, the dispatcher resolves
   `receiverId → AgentEndpoint → nodeId` and calls `RedisMessageTransport.send()`, which
   writes to `agenor:node:<nodeId>`. The target node's consumer loop picks up the message
   and routes it to the matching local handler via `receiverId`.

`subscribeRecipient` also starts a node-stream consumer loop on the first call (lazy,
thread-safe double-checked locking). Subsequent registrations share the same loop.

**A test on one node does not test Redis point-to-point.** When sender and recipient share a
runtime, the local fast-path delivers without a Redis hop, so a direct message or a dialogue
passes the same way it would in memory. Only topics go through Redis on a single node. To verify
the transport, put the two agents in two runtimes, each with its own `RedisMessagingFactory` and
a directory both can read. `CrossRuntimeDialogueIT` in `agenor-examples` does this with two
runtimes in one JVM, and `StarterTwoNodeRedisJdbcIT` does it with two Spring contexts.

**A node stream is a mailbox, not a broadcast.** Its consumer group is created at offset `0`,
when `RedisMessagingFactory.build()` constructs the transport — before any agent has subscribed
and independently of whether one ever does. A message addressed to an agent on a node that is
starting up, or that has not started yet, waits in the stream and is delivered when the node
comes up. Topic groups are different by design: they are created at `$`, so a subscriber gets
what is published from the moment it subscribes and nothing earlier.

Consequences worth planning for:

- **Reuse a `nodeId` and you inherit its mail.** Whatever its stream still holds, within
  `maxStreamLength`, is delivered to the new node. Give an unrelated deployment its own ID.
- **A node that never comes back keeps a stream.** Nothing expires it; trimming bounds its
  size, not its existence. `DEL agenor:node:<nodeId>` when you retire an ID for good.
- **A node that restarts under a new `nodeId` does not get its old mail.** The default is a new
  UUID at every start. Until the directory row points at the new node, what is sent to the agent
  goes to the old stream, which nobody reads. The sender has already had its success: there is no
  error and no dead letter. If a node's mail should survive a restart, fix its `nodeId` — with the
  starter, `agenor.messaging.redis.node-id`.
- **A request waiting past its sender's timeout is dead-lettered, not run.** Since 0.43.0 a
  `request`, `query` or call for proposals sent with a timeout carries its deadline
  (`DialogueMessage.DEADLINE_HEADER`), as does the A2A executor's `REQUEST`. When the node comes
  back and its `DialogueCapability` finds one past the deadline, it records it in the dead-letter
  queue, with the deadline in the reason, and no handler runs. Up to 0.42.0 a `request` that had
  already failed with a `TimeoutException` still ran. The deadline is compared across two
  clocks, so a skew between nodes moves it by as much. Any other message has no deadline and
  still runs when its node comes back; a handler for which that matters can compare the
  message's `timestamp()` with its own clock before starting. The dead letter lands in the
  runtime's queue: build the runtime with `deadLetterQueue(factory.deadLetterQueue())` for it to
  be the Redis stream, as the Spring Boot starter does since 0.43.0.

---

## One loop per node

**One consumer loop reads a node's whole stream, one message at a time, and waits for the handler
before reading the next.** That is what makes at-least-once reach the handler (ADR-033), and it
has two costs that no in-memory test and no single-node test will show you.

**A handler cannot wait for a reply from another node.** The reply arrives on this node's stream,
and the loop that would read it is the one waiting for this handler. Nothing can break the tie, so
the wait always ends in the `TimeoutException`, 30 seconds by default, however fast the other agent
answered.

| A handler on this node asks an agent on another node | Result |
|---|---|
| `dialogue.request(...).join()` in a `@DialogueHandler` | **Times out** |
| `@AgenorMessageHandler` returning the chain that awaits the reply | **Times out**: the loop waits for the returned future too |
| `@DialogueHandler` returning the chain that awaits the reply | **Times out**, for the same reason, since 0.45.0. Before, the returned future was ignored |
| `void` `@DialogueHandler` that chains on the future | Gets the reply |
| Either form, in a handler for a **topic** message | Gets the reply: each topic has its own loop, and replies come in on the node's |
| Either form, when both agents are on **this** node | Gets the reply: the local fast path does not use the loop |

So when a handler for a direct message has to ask another node, chain in a `void`
method, and answer from the chain:

```java
@DialogueHandler(performatives = Performative.REQUEST)
public void onRequest(DialogueMessage message) {
    dialogue.request("worker", part(message)).whenComplete((reply, failure) -> {
        if (failure == null) {
            dialogue.inform(message, combine(reply));
        } else {
            dialogue.failure(message, "the worker did not answer");
        }
    });
}
```

The price is the one [`messaging.md`](../messaging.md) describes for any handler that returns
before its work is done: the message is acknowledged at once, so a crash in between loses it, and a
failure in the chain is not redelivered. Your answer to the caller is what is left to report it.
A handler that lets the timeout escape instead is redelivered like any other failure, and
times out again.

**A slow handler delays every agent on its node.** While it runs, messages for its neighbours wait
in the stream, whatever their own handlers would have cost. An LLM call inside a direct-message
handler is enough to notice. Bound what a handler can wait for, and give an agent that is slow by
nature a node of its own. Each topic's loop is separate, so this does not cross between topics and
the node stream.

`SerialNodeConsumerIT` holds each of these. Whether the loop should stay this way is an open
question in [ADR-033](../adr/ADR-033-mailbox-delivery-semantics.md).

---

## Delivery guarantees

| Property | Behaviour |
|----------|-----------|
| Guarantee | **At-least-once** — messages are redelivered until `XACK`'d, including into agent handlers (ADR-033) |
| Durability | Persisted in the Redis stream; survives broker restart with AOF/RDB |
| Order | Per-stream FIFO within a consumer group |
| Send before the recipient's node is up | Held in the node stream and delivered when it starts — the node group is created at offset `0` |
| Fan-out | Each subscription receives every message exactly once (within that subscription) |
| Handler contract | Handlers **must be idempotent** — a message is delivered again after a handler that failed, or after a crash before its `XACK`. A handler that succeeded whose `XACK` is lost is not run again: the entry is acknowledged when it is reclaimed |

---

## Trust model: the transport authenticates nothing

**Nothing verifies who sent a message that crosses between nodes.** There is no
authentication of the sender, no authorisation of the destination, and no integrity check on
the payload. `Message.senderId()` is a field the sender wrote; on this transport it is a claim,
not an identity. Anything that can reach the Redis server can write to any node's stream,
publish on any topic, and name itself any agent it likes.

This is a statement about Agenor, not about Redis. Redis itself has authentication
(`requirepass`, ACLs) and TLS, and the adapter passes your URI through — `rediss://` and
`redis://user:password@host` both work, see [URI schemes](#uri-schemes). Use them. But that
secures the connection *to the broker*; it says nothing about which of the clients already
holding those credentials sent a given message, and Agenor does not ask.

What follows from it:

- **Run this on a trusted network**, with the broker reachable only by the nodes that make up
  your deployment. Do not expose it to anything you would not let impersonate one of your own
  agents.
- **Do not use `senderId` as an authorisation input.** A filter or a handler branching on it is
  a routing convenience, not a control.
- **Do not put anything on a topic that every node should not be able to read.** Fan-out is
  unrestricted by design.

The gap is recorded and deliberate rather than overlooked: closing it needs an interception
point that belongs to the agent contract rather than to a base class, which is why it has not
been fixed piecemeal. Until it is, this section is the honest description of what you get.

---

## Failure modes and recovery

### Unacknowledged messages (handler exception)

If a handler throws or its returned `CompletableFuture` completes exceptionally, the
consumer loop does **not** call `XACK`. The message enters the Pending Entries List (PEL) and
is redelivered after `pendingEntriesTimeoutMs` (default 30 s) by the same consumer loop
on the next claim pass.

This chain runs all the way to your agent's code. An `@AgenorMessageHandler` or
`onDirectMessage()` that throws leaves the entry unacknowledged, so the message is redelivered
and eventually dead-lettered — the agent's mailbox reports the outcome of *processing*, not of
queueing (ADR-033). Two consequences worth planning for:

- **Handlers must be idempotent**, since a failing one will see the same message again, and so
  will a handler whose node dies after it ran and before the `XACK`. A lost `XACK` alone does
  not count: if the broker is unreachable when a handled entry is acknowledged, the loop
  remembers the entry and acknowledges it when it is reclaimed, without handling it again. That
  memory, like the delivery count, does not survive a restart.
- **A message dropped by mailbox overflow is also unacknowledged**, so it is redelivered and
  ends up in the DLQ rather than disappearing. An agent whose producers outrun it shows up
  here. See [ADR-032](../adr/ADR-032-agent-mailbox-single-inbound-path.md) for the bounds
  and the overflow policy.

An agent that wants a handler failure contained rather than retried should catch it inside the
handler.

**One route does not go through Redis at all.** `sendTo` addressed to an agent in the same JVM
is delivered locally, without a stream write — so there is no pending entry to redeliver. Such
a message is dead-lettered after a single attempt, and its entry reads `attempts = 1`. The
message is recorded either way; only the retry is missing, and only for that route.

### Maximum delivery attempts

After `maxDeliveryAttempts` consecutive failures (default 3) the message is moved to the
dead-letter stream (`<sourceStreamKey>:dlq`, e.g. `agenor:topic:orders.created:dlq`) and acknowledged from the source stream.
No further delivery is attempted.

### Dead-letter stream

The DLQ is a plain Redis stream, trimmed to `maxStreamLength` like every other stream this
adapter writes. Alongside the message it carries why the framework gave up: `dlq_reason`,
`dlq_attempts` and `dlq_at`, plus `dlq_source_stream` and `dlq_source_id` for provenance.

Monitor it from the shell:

```bash
xlen agenor:topic:orders.created:dlq        # entry count
xrange agenor:topic:orders.created:dlq - +  # inspect entries
```

Or read it from the application, which is what the web console does:

```java
var factory     = RedisMessagingFactory.builder().uri("redis://localhost:6379").build();
var deadLetters = factory.deadLetterQueue();

for (DeadLetter dl : deadLetters.recent(20)) {
    log.warn("{} to {} failed after {}: {}",
            dl.message().id(), dl.recipientId(), dl.attempts(), dl.reason());
}
```

`recent` scans every `<prefix>:*:dlq` key and merges them newest-first, so it reaches as far
back as the streams are retained rather than only as far as one process remembers. Point the
runtime at it — `AgenorRuntime.builder().deadLetterQueue(factory.deadLetterQueue())` — and
`GET /api/deadletters` in the console shows the same entries.

**Reading is built in; replay is not.** To replay, copy entries back to the source stream or
re-publish them via `publisher.publish()`. Re-sending is a decision about your data, and the
adapter deliberately does not make it for you.

### Consumer loop crash / JVM restart

Each consumer loop runs a reclaim pass — `XAUTOCLAIM` from `0-0` with
`minIdleTime = pendingEntriesTimeoutMs` — no more often than that same interval. Entries idle
for longer, whether this consumer failed to handle them or another consumer died holding them,
are claimed and reprocessed.

A node that restarts under the same `nodeId` does not wait for that pass. Its consumer name is
the same, so on start each loop first reads the entries pending under that name — read and not
acknowledged before the stop or the crash — and delivers them at once, before anything new.
Before 0.41.0 they came back only after `pendingEntriesTimeoutMs`, on a first reclaim pass that
ran that long after start. Entries pending under another node's name stay with the reclaim.
They are delivered at once, not before `start()` returns: an application that must not act
until they are handled still has to wait for them itself. The in-memory dispatcher has no
pending entries, so there is nothing to recover there.

Delivery attempts are counted per consumer-loop instance, in memory. A restart resets the
count, so an entry that had already failed twice starts again from one.

### Network partition

Consumer loops use `XREADGROUP BLOCK <readBlockTimeoutMs>`. On reconnect (Lettuce
auto-reconnect), the loop resumes reading from the last acknowledged ID. No messages are
lost; pending entries are claimed on the next iteration.

### A broker that comes back without its data

Durability needs AOF or RDB. A broker restarted without them comes back empty, consumer groups
included, and each consumer loop then gets `NOGROUP`. The loop recreates its group, logs one
ERROR, and reads again, with no restart of the process. What differs is where it starts:

- **A node's stream restarts at `0`.** A message sent to the node before the group came back is
  delivered, because `XADD` recreated the stream.
- **A topic subscription restarts at `$`.** What was published before the group came back is not
  delivered, as with any new subscription.

Whatever the broker held when it lost its data is gone: unread entries, pending entries and dead
letters. The agents never knew about it, and neither does the sender of a message that was in
one of those streams. A request with a timeout surfaces as that timeout.

This covers a broker that was reached and has lost its groups.

### A broker that cannot be reached

`RedisMessagingFactory.isBrokerReachable()` answers whether the broker responds, waiting at most
one second, and under the starter it decides the node's health:
[Actuator Health](../spring-boot-starter.md#actuator-health). The agents stay `RUNNING` throughout,
so they cannot be the signal.

It asks about the broker and not about the consumer loops. A loop that fails against a broker that
answers, on an ACL that forbids `XREADGROUP` for instance, does not change the result.

**A broker that comes back at a new address is reached there**, under the same name. Each reconnect
resolves the name with the JDK's resolver, so the new address is seen once the JVM's own cache
lets go of the old one: 30 seconds by default, `networkaddress.cache.ttl` to change it. Lettuce's
default resolver is replaced for this, and a `ClientResources` of your own cannot be passed in.

---

## RESP compatibility matrix

| Server | Version | Status | Notes |
|--------|---------|--------|-------|
| **Valkey** | 8.x | Tested | Primary target. `CLIENT MAINT_NOTIFICATIONS` logged as warning by Lettuce — non-fatal, Valkey does not support this Redis commercial command. |
| Valkey | 7.2 | Compatible | Same command surface |
| Redis OSS | 7.2 | Compatible | Last Apache-licensed release |
| Redis OSS | 7.4+ | Compatible | SSPL licence; commands unchanged |
| Redis Enterprise | 7.x | Compatible | No vendor-specific commands used |
| KeyDB | — | Untested | RESP3-compatible; likely works |

All commands used by this adapter (`XADD`, `XREADGROUP`, `XACK`, `XAUTOCLAIM`,
`XGROUP CREATE`, `XLEN`) are part of the standard RESP3 subset supported by all
implementations listed above.

---

## Configuration reference

All properties are set via `RedisMessagingFactory.builder()` (standalone) or
the `agenor.messaging.redis.*` sub-section (Spring Boot).

| Builder method | Spring Boot key | Default | Description |
|----------------|-----------------|---------|-------------|
| `uri(String)` | `agenor.messaging.redis.uri` | `redis://localhost:6379` | Redis connection URI. Supports `redis://`, `rediss://` (TLS), `redis-sentinel://` |
| `consumerGroupPrefix(String)` | `agenor.messaging.redis.consumer-group-prefix` | `agenor` | Prefix for all stream keys and consumer group names |
| `readBlockTimeoutMs(long)` | `agenor.messaging.redis.read-block-timeout-ms` | `2000` | How long `XREADGROUP BLOCK` waits before returning empty (ms) |
| `maxStreamLength(int)` | `agenor.messaging.redis.max-stream-length` | `100000` | Approximate maximum entries per stream before trimming |
| `pendingEntriesTimeoutMs(long)` | `agenor.messaging.redis.pending-entries-timeout-ms` | `30000` | Idle time before an unacknowledged pending entry is redelivered (ms) |
| `maxDeliveryAttempts(int)` | `agenor.messaging.redis.max-delivery-attempts` | `3` | Delivery failures before the message is moved to the DLQ |

### URI schemes

| Scheme | Usage |
|--------|-------|
| `redis://host:port` | Standalone (default) |
| `rediss://host:port` | TLS/SSL |
| `redis-sentinel://password@host:port,host:port/masterId` | Sentinel (HA) |

---

## Spring Boot auto-configuration

Add the starter and Lettuce to your POM:

```xml
<dependency>
    <groupId>dev.agenor</groupId>
    <artifactId>agenor-spring-boot-starter</artifactId>
    <version>0.44.0</version>
</dependency>
<dependency>
    <groupId>io.lettuce</groupId>
    <artifactId>lettuce-core</artifactId>
    <version>7.5.1.RELEASE</version>
</dependency>
```

Without Lettuce, `provider: redis` fails startup with a message naming `lettuce-core`. Up to
0.37.0 the application started on the in-memory dispatcher instead, with no error.

Then set the provider in `application.yml`:

```yaml
agenor:
  messaging:
    provider: redis
    redis:
      uri: redis://localhost:6379
      consumer-group-prefix: my-app
      read-block-timeout-ms: 2000
      max-stream-length: 100000
      pending-entries-timeout-ms: 30000
      max-delivery-attempts: 3
```

The auto-configuration activates only when **both** conditions are true:
- `io.lettuce.core.RedisClient` is on the classpath, and
- `agenor.messaging.provider=redis` is set.

If either condition is false the in-memory dispatcher remains active — no error is thrown.

### Beans registered

| Bean type | Bean name | Description |
|-----------|-----------|-------------|
| `RedisMessagingFactory` | `redisMessagingFactory` | Lifecycle-managed factory; `close()` called on context shutdown |
| `MessageDispatcher` | `redisMessageDispatcher` | `RedisMessageDispatcher` — full `MessageDispatcher` wired with lazy `AgentResolver` |
| `AgenorRuntime` | `agenorRuntime` | Runtime built with the Redis dispatcher as its messaging backend |

All beans are conditional on `@ConditionalOnMissingBean`, so you can override any of them
by declaring your own bean of the same type.

The `AgentResolver` is injected lazily via `ObjectProvider` to avoid a circular dependency:
the resolver (backed by `AgentDirectory`) is fetched only at `sendTo()` call time, after
the runtime has fully started.

---

## FilterableSubscriber — not supported

`FilterableSubscriber` (predicate-based subscriptions) is intentionally omitted. Redis
Streams do not support server-side predicate evaluation; implementing it client-side via
read-then-filter would defeat the purpose of the capability split in ADR-020. Apply
filtering logic inside the message handler, or use the in-memory dispatcher for
single-node deployments that need `subscribeFiltered`.

---

## Running the example

`RedisMessagingExample` in `agenor-examples` demonstrates both messaging patterns with two
real `AgenorRuntime` agents:

- **`OrderAgent`** (CYCLIC, 4 s) — publishes orders to `orders.created` and logs fulfillment ACKs received via `onDirectMessage`.
- **`FulfillmentAgent`** (`@AgenorMessageHandler("orders.created")`) — processes each order and replies directly to the sender via `sendTo(msg.reply(...))`.

Requires a running Valkey or Redis server on `localhost:6379` (or set `REDIS_URI`):

```bash
docker run -d -p 6379:6379 valkey/valkey:8

mvn exec:java -pl agenor-examples \
    -Dexec.mainClass="dev.agenor.examples.redis.RedisMessagingExample"

# custom Redis URI
REDIS_URI=redis://my-host:6379 mvn exec:java -pl agenor-examples \
    -Dexec.mainClass="dev.agenor.examples.redis.RedisMessagingExample"
```

Expected output (abridged):

```
=== Redis Agent Messaging Example ===
Connecting to redis://localhost:6379
Runtime started — 2 agent(s) running
[OrderAgent] Publishing order #1
[FulfillmentAgent] Processing order: {"orderId":"ORD-1","amount":99.95} (seq=1)
[OrderAgent] Fulfillment ACK — correlationId=... content=fulfillment queued by Fulfillment Agent
[OrderAgent] Publishing order #2
...
Stopping runtime...
[OrderAgent] Stopped after 5 orders published
[FulfillmentAgent] Stopped after 5 orders processed
=== Example completed ===
```

---

## Component overview

| Class | Interfaces | Responsibility |
|-------|-----------|---------------|
| `RedisMessagingFactory` | `AutoCloseable` | Builder; creates and wires all components; manages shared Lettuce connection. Entry point via `messageDispatcher()` or `messageDispatcher(Supplier<AgentResolver>)` |
| `RedisMessageDispatcher` | `MessageDispatcher` | **Primary entry point.** Composes topic pub/sub and point-to-point into the single interface `AgenorRuntime` expects. Local fast-path for same-JVM agents; remote path via `AgentResolver` + `RedisMessageTransport` |
| `RedisTopicPublisher` | `TopicPublisher`, `TopicSubscriber` | Publishes to topic streams; creates per-subscription consumer groups |
| `RedisMessageTransport` | `MessageTransport` | Sends to node streams; subscribes with a node-scoped consumer group |
| `RedisStreamClient` | — (internal) | `XADD`, `ensureConsumerGroup`, creates consumer connections |
| `ConsumerLoop` | — (internal) | Blocking `XREADGROUP` loop on a virtual thread; DLQ after `maxDeliveryAttempts` |
| `RedisMessagingConfig` | — (record) | All configuration parameters; key/group name generation |
| `MessageCodec` | — (internal) | `Message` ↔ Redis stream field map (Jackson) |

Package: `dev.agenor.adapters.messaging.redis`

---

## See also

- [Messaging guide](../messaging.md) — complete messaging API reference
- [Spring Boot starter](../spring-boot-starter.md) — auto-configuration reference
- ADR-021 — Streams vs Pub/Sub, topology, delivery guarantees (`docs/adr/`)
- ADR-018 — Optional adapter dependencies pattern, why Lettuce is `optional=true` (`docs/adr/`)
- ADR-020 — `TopicPublisher`, `TopicSubscriber`, `MessageTransport` interface contracts (`docs/adr/`)
