# Messaging

How one agent reaches another: publish to a topic, send to a named recipient, and what happens when delivery fails. The API is a set of capability-sized interfaces, so the same code runs over the in-memory dispatcher and over a distributed backend.

## Overview

The messaging API is split into five focused interfaces, each representing a single capability:

| Interface | Capability | Method |
|-----------|-----------|--------|
| `TopicPublisher` | Publish to a topic | `publish(msg)` |
| `TopicSubscriber` | Subscribe to a topic | `subscribeTopic(topic, handler)` |
| `DirectMessenger` | Send to a named agent | `sendTo(msg)` |
| `DirectReceiver` | Receive messages addressed to self | `subscribeRecipient(agentId, handler)` |
| `FilterableSubscriber` | Subscribe with a predicate | `subscribeFiltered(filter, handler)` |

All subscribe methods return a `Subscription` object. Call `subscription.unsubscribe()` to cancel.

`MessageDispatcher` is the composite interface bundling the four core capabilities:

```java
interface MessageDispatcher extends TopicPublisher, TopicSubscriber, DirectMessenger, DirectReceiver {}
```

`FilterableSubscriber` is kept separate because not all distributed backends can support arbitrary in-process predicates efficiently.

## Getting the Dispatcher

### Via AgenorRuntime

```java
AgenorRuntime runtime = AgenorRuntime.builder().build();
runtime.start().join();

MessageDispatcher dispatcher = runtime.getMessageDispatcher();
```

### Via Spring Boot

`MessageDispatcher` is exposed as a Spring bean automatically by `AgenorAutoConfiguration`:

```java
@Service
public class MyService {
    private final MessageDispatcher dispatcher;

    public MyService(MessageDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }
}
```

### Standalone (no runtime)

```java
InMemoryAgentDirectory directory = new InMemoryAgentDirectory();
InMemoryMessageDispatcher dispatcher = new InMemoryMessageDispatcher(directory);
```

## Publishing

```java
Message msg = Message.builder()
    .topic("order.created")
    .content(new Order("ORD-001", BigDecimal.valueOf(99.99)))
    .header("region", "us-east-1")
    .build();

dispatcher.publish(msg);  // routing reads msg.topic()
```

## Topic Subscriptions

```java
Subscription sub = dispatcher.subscribeTopic("order.created", msg -> {
    Order order = msg.getContent(Order.class);
    log.info("New order: {}", order.id());
    return CompletableFuture.completedFuture(null);
});

// Later:
sub.unsubscribe();
```

## Direct (Point-to-Point) Messaging

Direct messages are routed to a specific agent by ID. The agent must be registered in the `AgentDirectory`.

**Send side:**

```java
Message msg = Message.builder()
    .receiverId("inventory-agent")
    .content(payload)
    .build();

dispatcher.sendTo(msg)  // routing reads msg.receiverId()
    .exceptionally(ex -> {
        if (ex.getCause() instanceof AgentNotFoundException) {
            log.warn("Agent not found");
        }
        return null;
    });
```

**Receive side:**

```java
Subscription sub = dispatcher.subscribeRecipient("inventory-agent", msg -> {
    log.info("Direct message from {}: {}", msg.senderId(), msg.content());
    return CompletableFuture.completedFuture(null);
});
```

If the recipient agent ID is not found in the directory, `sendTo` completes exceptionally with `AgentNotFoundException`.

## Predicate Filtering

For fine-grained subscription logic, use `FilterableSubscriber`:

```java
InMemoryMessageDispatcher dispatcher = new InMemoryMessageDispatcher(directory);
// InMemoryMessageDispatcher also implements FilterableSubscriber

MessageFilter highPriorityOrders = MessageFilter.builder()
    .topicStartsWith("order.")
    .headerEquals("priority", "HIGH")
    .build();

Subscription sub = dispatcher.subscribeFiltered(highPriorityOrders, msg -> {
    // Only fires for high-priority order messages
    return CompletableFuture.completedFuture(null);
});
```

See [Message Filtering](message-filtering.md) for the full filter DSL reference.

## Subscription Lifecycle

Every subscription returns a `Subscription` object:

```java
Subscription sub = dispatcher.subscribeTopic("my.topic", handler);

String id = sub.subscriptionId(); // Unique identifier
sub.unsubscribe();                // Cancel and clean up
```

Subscriptions are not automatically cleaned up on agent stop — call `unsubscribe()` in `onStop()` or use a try-with-resources pattern via a custom `AutoCloseable` wrapper.

## Delivery Semantics

- **Virtual threads**: each handler invocation runs on a new virtual thread (Java 21)
- **Fire-and-forget**: `publish` and `sendTo` return `CompletableFuture<Void>` that completes
  when all handler invocations have been dispatched, not when they finish
- **Redelivery depends on the transport**: in-memory delivery is at-most-once and a missed
  message is not replayed. Redis Streams redelivers a message whose handler did not acknowledge
  it, and dead-letters it after `maxDeliveryAttempts`
- **What the framework gives up on does not depend on the transport**: however many attempts
  a transport makes, the message that survives none of them is recorded in the runtime's
  [dead-letter queue](#when-delivery-fails-for-good) rather than lost to a log line

Three consequences reach the code you write.

**Your handlers may overlap.** An agent claims its messages in arrival order, one at a time, but
it does not *handle* them one at a time: each handler runs on its own virtual thread, so
handlers may overlap and finish out of order. Guard shared state exactly as you would without
an agent framework. Up to 64 of one agent's handlers run at once by default; past that the agent
applies backpressure to whatever is delivering to it — and *what* is delivering to it decides
who feels that. On Redis it is the node's consumer loop, so a saturated agent slows delivery
for every agent on its node. In memory it is a virtual thread nobody is waiting on, so the
sender's future has already completed and nothing reaches the publisher: the bound protects the
agent, not the producer. The send side is unbounded on both.

**Make your handlers idempotent.** A handler that throws does not acknowledge its message, so on
a transport with redelivery the same message arrives again — see
[Redis Messaging](adapters/redis.md#failure-modes-and-recovery). If you want a failure contained
rather than retried, catch it in the handler, where the decision is visible.

**Return your future when the work is not done yet.** Everything above applies to what a
handler *returns*, so a handler that starts an LLM call or a database write and returns `void`
is finished as far as the framework is concerned: the message is acknowledged immediately, a
later failure in the chain is invisible, and the work does not count against the 64. Declare the
handler as returning `CompletableFuture<Void>` and return the chain instead. This holds for an
`@AgenorMessageHandler` and, since 0.45.0, for a `@DialogueHandler`, whose returned future was
ignored before: the message counted as handled and a failure was not even logged. The one chain not to
return is one waiting for a reply from an agent on another Redis node, which
[can only time out](adapters/redis.md#one-loop-per-node).

```java
// Inside the guarantees.
@AgenorMessageHandler("research.request")
public CompletableFuture<Void> onRequest(Message message) {
    return llm.chat(request(message)).thenAccept(this::publishFindings);
}

// Outside them: acknowledged before the call has even started.
@AgenorMessageHandler("research.request")
public void onRequest(Message message) {
    llm.chat(request(message)).thenAccept(this::publishFindings);
}
```

Before 0.30.0 the first form did not register at all — a handler returning anything but `void`
was rejected as an invalid signature — so the second was the only shape an asynchronous handler
could have.

Nothing addressed to an agent is handled while it starts. Its mailbox subscribes first and queues
what arrives, and routes it only after the start hooks have run, which is where a
`DialogueCapability` attaches: before 0.41.0 a dialogue message arriving in between went to
`onDirectMessage()` and was lost. So `onStart()` and a start hook must not wait for one of the
agent's own messages to be handled; on Redis a `sendTo` to an agent on the same node completes
only when its handler does.

Stopping is the mirror: the agent stops taking messages and waits for the handlers already
running, up to five seconds, before its stop hooks run. Until 0.41.0 the hooks ran first, so a
dialogue handler still running at an orderly stop found its `DialogueCapability` shut down, its
reply was refused, and on Redis its entry was left pending on a node that was going away. What is still
queued when the agent stops is handed back unacknowledged: on Redis it stays pending, for the
node's next start under the same `nodeId`.

Why the inbound path is shaped this way is
[ADR-032](adr/ADR-032-agent-mailbox-single-inbound-path.md); what a failed handler costs is
[ADR-033](adr/ADR-033-mailbox-delivery-semantics.md).

## When delivery fails for good

A handler that keeps throwing eventually exhausts whatever its transport was willing to try.
What happens then is the same on every transport: the message is recorded in the runtime's
dead-letter queue, with the reason, the recipient, how many attempts were made and when the
framework gave up.

```java
for (DeadLetter dl : runtime.getDeadLetterQueue().recent(20)) {
    log.warn("gave up on {} to {} after {} attempt(s): {}",
            dl.message().id(), dl.recipientId(), dl.attempts(), dl.reason());
}
```

Reading is the point. Without it this would be a logger with more steps — the entry exists so
that an operator can find the payload that has to be re-sent by hand, a test can assert on the
failure, and the console can show it (`GET /api/deadletters`).

What the queue *reaches* differs, and is worth knowing before you rely on it:

| | Default | Attempts before it lands here | How far back `recent` sees |
|---|---|---|---|
| In-memory | `InMemoryDeadLetterQueue`, 256 entries | 1 — there is no retry | the buffer, forgotten on restart |
| Redis | `RedisDeadLetterQueue` over `<stream>:dlq` | `maxDeliveryAttempts`, default 3 | as far as the stream is retained |

The in-memory queue is the default and needs no wiring. On Redis, hand the runtime the
adapter's queue so both the console and your own code read the durable one:

```java
AgenorRuntime.builder()
        .messageDispatcher(factory.messageDispatcher())
        .deadLetterQueue(factory.deadLetterQueue())
        .build();
```

How a handler fails decides what `reason()` says. A `@DialogueHandler` that throws, or
returns a future that fails, is recorded with its own exception. An `@AgenorMessageHandler` that throws is recorded with a wrapper,
`RuntimeException: Error executing message handler: <method>`, and the real cause is nested out of
sight. To get the cause into the dead letter from a topic or direct handler, return
`CompletableFuture.failedFuture(e)` instead of throwing. A failure carried by a returned stage is
passed through untouched.

One dead letter is not a failed handler but one that never ran. A dialogue request sent with a
timeout carries its deadline, and a `DialogueCapability` that receives it after the deadline
records it here instead of handling it, with `attempts` 1 and a reason that starts
`deadline <instant> passed before delivery`: the sender has stopped waiting, so the reply would
reach nobody. On Redis this is a request that waited while its node was down
([Point-to-point mechanics](adapters/redis.md#point-to-point-mechanics)).

Recording is not retrying, and it is not supervision: nothing restarts an agent or backs off on
its behalf. The failure becomes visible; deciding what to do about it is still yours.

### Sending to an agent that has not started

An agent is in the directory from the moment it is registered, but it subscribes when it starts,
so there is a window in which `sendTo` resolves a recipient that is not listening yet. The two
transports answer differently, and both answers are deliberate:

- **In memory**, the message is dead-lettered, with the reason
  `AgentNotFoundException: no handler is subscribed for agent '<id>'`. That transport hands off
  synchronously to a subscriber map — there is nowhere to park a message and no redelivery to
  give it a second chance, so recording it is the only honest answer.
- **On Redis**, the message waits in the recipient node's stream and is delivered when that node
  comes up, whether the wait is milliseconds or a deploy. See
  [Redis messaging](adapters/redis.md#point-to-point-mechanics) for what that costs you: a
  `nodeId` names a durable mailbox.

Neither is a case in the cross-transport contract suite, because there is no single answer for
it to assert.

## Observability

Every `publish` and `sendTo` call creates an OpenTelemetry span named `message.send` with the following attributes:

| Attribute | Source |
|-----------|--------|
| `message.topic` | `msg.topic()` (publish) |
| `message.recipient` | `msg.receiverId()` (sendTo) |
| `message.id` | `msg.id()` |
| `agent.sender` | `msg.senderId()` |
| `endpoint.type` | resolved transport type (sendTo only) |

## Custom Backends

To plug in a custom messaging backend (Redis Streams, Kafka, etc.):

1. Implement `MessageDispatcher` (and optionally `FilterableSubscriber`).
2. Register it as a Spring bean or pass it to `AgenorRuntime.Builder.messageDispatcher()`.

```java
@Bean
public MessageDispatcher myMessageDispatcher() {
    return new MyMessageDispatcher(/* ... */);
}
```

Redis is already written: `RedisMessagingFactory` in `agenor-adapters` hands you a
`MessageDispatcher` over Redis Streams. See [Redis messaging](adapters/redis.md).

The runtime will use your implementation instead of the default `InMemoryMessageDispatcher`.
