# Dialogue Protocol

> Semantic communication layer for agent-to-agent interaction.

## Overview

The Dialogue Protocol provides structured, meaningful communication between agents using:
- **Performatives** - Communicative acts (REQUEST, INFORM, AGREE, etc.)
- **Conversations** - Multi-turn dialogue tracking with state machines
- **Commitments** - Observable promises created during interaction
- **Protocols** - Predefined interaction patterns (Request, Query, Contract-Net)

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                        AGENOR CORE                          │
│  ┌─────────────┐  ┌─────────────┐  ┌─────────────────────┐  │
│  │ Performative│  │DialogueMsg  │  │ Conversation        │  │
│  │ (enum)      │  │ (record)    │  │ (interface)         │  │
│  └─────────────┘  └─────────────┘  └─────────────────────┘  │
│  ┌─────────────┐  ┌─────────────┐  ┌─────────────────────┐  │
│  │ Commitment  │  │ Protocol    │  │ @DialogueHandler    │  │
│  │ (interface) │  │ (interface) │  │ (annotation)        │  │
│  └─────────────┘  └─────────────┘  └─────────────────────┘  │
└─────────────────────────────────────────────────────────────┘
                            │
┌─────────────────────────────────────────────────────────────┐
│                      AGENOR RUNTIME                         │
│  ┌────────────────────┐  ┌──────────────────┐               │
│  │ DefaultConversation│  │ DefaultCommitment│               │
│  │ Manager            │  │ Tracker          │               │
│  └────────────────────┘  └──────────────────┘               │
│  ┌───────────────────┐  ┌──────────────────┐                │
│  │ DialogueCapability│  │ DialogueHandler  │                │
│  │ (composition)     │  │ Registry         │                │
│  └───────────────────┘  └──────────────────┘                │
│  ┌────────────────────────────────────────┐                 │
│  │ Protocol Implementations               │                 │
│  │ • RequestProtocol                      │                 │
│  │ • QueryProtocol                        │                 │
│  │ • ContractNetProtocol                  │                 │
│  └────────────────────────────────────────┘                 │
└─────────────────────────────────────────────────────────────┘
                            │
┌─────────────────────────────────────────────────────────────┐
│                     AGENOR ADAPTERS                         │
│  ┌──────────────────┐  ┌──────────────────┐                 │
│  │ AgenorA2AAdapter │  │ AgenorA2AClient  │                 │
│  │ (routing)        │  │ (HTTP client)    │                 │
│  └──────────────────┘  └──────────────────┘                 │
│  ┌───────────────────┐  ┌────────────────────┐              │
│  │AgenorAgentExecutor│  │DialogueA2AConverter│              │
│  │ (server)          │  │ (conversion)       │              │
│  └───────────────────┘  └────────────────────┘              │
└─────────────────────────────────────────────────────────────┘
```

## Performatives

10 communicative acts based on FIPA ACL:

| Performative | Purpose | Creates Commitment |
|--------------|---------|-------------------|
| `REQUEST` | Ask agent to perform action | Yes (pending) |
| `QUERY` | Ask for information | Yes (pending) |
| `INFORM` | Provide information/result | No |
| `AGREE` | Accept a request | Yes (active) |
| `REFUSE` | Decline a request | No |
| `FAILURE` | Report execution failure | No |
| `PROPOSE` | Submit a proposal | Yes (pending) |
| `CFP` | Call for proposals | Yes (pending) |
| `CANCEL` | Cancel ongoing action | No |
| `NOTIFY` | Asynchronous notification | No |

## Quick Start

### 1. Add DialogueCapability to Your Agent

```java
public class MyAgent extends BaseAgent {

    // No lifecycle wiring needed: the capability registers itself on the agent's
    // start/stop hooks when it is constructed (since 0.26.0)
    private final DialogueCapability dialogue = new DialogueCapability(this);

    // Handle incoming requests
    @DialogueHandler(performatives = Performative.REQUEST)
    public void handleRequest(DialogueMessage msg) {
        // Process and respond
        dialogue.agree(msg);
        
        // ... do work ...
        
        dialogue.inform(msg, result);
    }
}
```

> **Agents that do not extend `BaseAgent`.** Auto-wiring works through the
> `LifecycleHooks` interface, which `BaseAgent` implements. An agent implementing
> `Agent` directly (or one that overrides `start()`/`stop()` wholesale instead of
> `onStart()`/`onStop()`) must do the wiring itself: call `dialogue.initialize()` from
> its `start()` and `dialogue.shutdown()` from its `stop()`. Skipping `shutdown()`
> leaks its inbound registration and its retention sweep thread for the lifetime of the
> process. Calling `initialize()` twice is harmless — it is idempotent, so mixing
> automatic and manual wiring is safe.

### How dialogue receives messages

Since **0.27.0**, dialogue does not hold a subscription of its own on a `BaseAgent`. The
agent's mailbox ([ADR-032](adr/ADR-032-agent-mailbox-single-inbound-path.md)) owns the
single subscription to its recipient channel and
routes each message to exactly one consumer: anything carrying a known performative goes to
dialogue, everything else goes to the direct-message path. `initialize()` registers that
consumer and `shutdown()` withdraws it.

Three consequences worth knowing:

- **A dialogue message no longer also reaches `onDirectMessage()`.** ADR-029 D3 allowed that
  fallthrough; ADR-032 amends it in scope. An agent that watched its own dialogue traffic from
  `onDirectMessage()` must use a `@DialogueHandler` instead.
- **An agent that is not a `BaseAgent` has no mailbox**, so dialogue subscribes to the
  recipient channel directly, exactly as before, and its own classifier guard still applies.
- **A `@DialogueHandler` that fails is retried, then dead-lettered**, whether it throws or returns
  a future that fails, exactly like an `@AgenorMessageHandler` — see [When delivery fails for good](messaging.md#when-delivery-fails-for-good).
  Before 0.37.0 the exception was logged and the message acknowledged; before 0.45.0 a returned
  future was ignored. On Redis the handler
  sees the message again, so make it idempotent; to contain a failure instead, catch it in the
  handler and answer `failure(...)`, which also tells the peer.

### Handlers on a base class

`@DialogueHandler` methods are discovered across the whole class hierarchy, so shared
handlers can live on an abstract base agent. An override of an annotated method is
registered once, and the subclass version is the one invoked.

### 2. Send Requests

```java
public class Example {
    public void example(DialogueCapability dialogue) {
        // Simple request — the future resolves on the final INFORM/FAILURE,
        // never on an intermediate AGREE (ADR-026)
        dialogue.request("other-agent", taskData)
            .thenAccept(response -> {
                if (response.performative() == Performative.INFORM) {
                    // Success!
                    var result = response.content();
                }
            });

        // To observe an intermediate AGREE (e.g. for progress reporting),
        // register a listener instead of relying on the request() future
        dialogue.getConversationManager()
            .onMessage(conversationId, msg -> {
                if (msg.performative() == Performative.AGREE) {
                    // Request accepted, work is starting
                }
            });

        // Query with timeout
        dialogue.query("data-agent", "what is X?", Duration.ofSeconds(10))
            .thenAccept(response -> {
                String answer = response.content().toString();
            });
    }
}
```

`request(target, content)` and `query(target, query)` without a `Duration` wait **30 seconds**,
then fail with a `TimeoutException`. A message that cannot be sent does not wait: when the target
does not exist or its endpoint cannot be reached, the future fails at once with the dispatcher's
cause, usually `AgentNotFoundException`. A reply that arrives later does not complete the future; it
is logged as a [protocol violation](#protocol-violations-are-reported-not-enforced). For a wait measured in hours, such as a human
approval, do not raise the timeout. Close the request early and keep the wait somewhere else:
see [Restart and failover semantics](#restart-and-failover-semantics).

**Do not block on these futures in a handler if the target may be on another node.** On Redis,
`dialogue.request(...).join()` in a `@DialogueHandler` always times out when the other agent is on
another node, because the handler holds the loop that would read the reply. It passes in memory and
on one node. Returning the chain does not help, because the loop waits for it too. Chain on the future
in a `void` handler: see
[One loop per node](adapters/redis.md#one-loop-per-node).

### 3. Contract-Net (Multi-Party Negotiation)

```java
public class NegotiationExample {
    public void negotiate(DialogueCapability dialogue, List<String> workers, Object taskSpec) {
        // Manager broadcasts CFP
        var proposals = dialogue.callForProposals(
            workers,
            taskSpec,
            Duration.ofSeconds(30)
        ).join();

        // Select best proposal
        var best = proposals.stream()
            .filter(p -> p.performative() == Performative.PROPOSE)
            .min(Comparator.comparing(p -> p.content().toString())) // Example comparator
            .orElseThrow();

        // Accept the winner. The content of the AGREE becomes the content of the commitment,
        // so send the task rather than a congratulation.
        dialogue.reply(best, Performative.AGREE, taskSpec);

        // Each proposer has its own conversation, and the losers' stay open until refused
        proposals.stream()
            .filter(p -> p.performative() == Performative.PROPOSE && p != best)
            .forEach(p -> dialogue.reply(p, Performative.REFUSE, "Another proposal was selected"));
    }
}
```

`callForProposals` completes when every participant has answered, or at the deadline with the
answers received so far. It does not return early on the first proposal. One participant that
never answers, such as a dead node whose directory row is still there, costs the whole
deadline on every call. Before calling, drop the participants whose `lastSeen` is older than
your heartbeat allows. A participant the CFP cannot be sent to — unknown, or advertised at an
endpoint the transport cannot reach — is different: it is left out of the result with a WARN
and costs nothing. If no participant can be sent to, the future fails with the cause.

At the deadline, the conversation of a participant that has not answered ends in `TIMEOUT`, and the
retention sweep collects it. The conversation of a participant that proposed stays open: reply to
every proposal, with `AGREE` or `REFUSE`, or neither side ever closes it.

## Protocols

### Request Protocol

```
Initiator                    Participant
    │                            │
    │───── REQUEST ─────────────►│
    │                            │
    │◄──── AGREE/REFUSE ─────────│
    │                            │
    │◄──── INFORM/FAILURE ───────│
    │                            │
```

State transitions:
- `INITIATED` → REQUEST → `AWAITING_RESPONSE`
- `AWAITING_RESPONSE` → AGREE → `AGREED`
- `AWAITING_RESPONSE` → REFUSE → `REFUSED`
- `AWAITING_RESPONSE` → INFORM → `COMPLETED` (responder collapsing AGREE + INFORM)
- `AWAITING_RESPONSE` → FAILURE → `FAILED` (responder failing without agreeing first)
- `AGREED` → INFORM → `COMPLETED`
- `AGREED` → FAILURE → `FAILED`

### Query Protocol

```
Initiator                    Participant
    │                            │
    │───── QUERY ───────────────►│
    │                            │
    │◄──── INFORM/REFUSE ────────│
    │                            │
```

Direct response without AGREE phase.

### Contract-Net Protocol

```
Manager                      Workers (multiple)
    │                            │
    │───── CFP ─────────────────►│ (broadcast)
    │                            │
    │◄──── PROPOSE/REFUSE ───────│ (multiple responses)
    │                            │
    │───── AGREE ───────────────►│ (to selected worker)
    │───── REFUSE ──────────────►│ (to every other proposer)
    │                            │
    │◄──── INFORM/FAILURE ───────│ (from selected worker)
    │                            │
```

### Protocol violations are reported, not enforced

Every message added to a conversation that has a protocol is checked against it. A performative
the protocol does not allow in the current state is logged at WARN, naming the conversation, the
sender, the state and what that state allows:

```
Protocol violation in conversation conv-42 (request): agent-b sent INFORM in state INITIATED,
which allows [REQUEST]
```

Nothing is rejected: the message still enters the history and the state machine still runs, so a
non-compliant peer degrades exactly as before — you just find out about it. The check is made
from the **sender's** point of view, so a normal reply is never flagged.

Three legitimate situations do produce a warning, and they are not bugs. The first two are a reply
that arrives after the initiator's timeout (state `TIMEOUT`) or after `cancel()` (state
`CANCELLED`). Neither state allows anything, because the conversation is over, so the reply really
did arrive out of protocol. The third is a reply that reaches an agent restarted since it opened
the conversation. Conversations live in memory, so the reply opens a new one in `INITIATED`, and
an `INFORM` that answers an `AGREE` from before the restart gets flagged:

```
Protocol violation in conversation <id> (contract-net): worker-1 sent INFORM in state INITIATED,
which allows [CFP]
```

The message still reaches its `@DialogueHandler`.

Because nothing is rejected, a duplicate is not rejected either. If an `AGREE` is redelivered or
sent twice, both copies reach the participant, and the only sign is a warning on each side. On a
transport with at-least-once delivery, duplicate detection belongs to the handler. The protocol
check will not do it.

A conversation with no protocol is never checked; there is no state machine to check against.

## Commitments

Commitments track obligations created during dialogue. Which party is bound depends on the
**protocol**, not on the performative alone: under `RequestProtocol` an `AGREE` binds its sender
— you asked, I agreed, I perform — while under Contract Net the initiator sends `AGREE` to
accept a proposal, so the participant is the one taking on the work. Each protocol answers this
through `Protocol.senderPerforms(Performative)`; a protocol you write yourself overrides it when
it reverses the direction of a committing performative, and inherits the request-shaped reading
otherwise.

Two limits worth knowing before you build on this. The record is held by the **sender** only: a
contract-net manager knows it is owed work, while the worker that took the work on holds
nothing. And although `Performative.createsCommitment()` reports four performatives, commitments
are created for `REQUEST` and `AGREE` only — a `PROPOSE` does not create one.

```java
// Check active commitments as performer
var myCommitments = dialogue.getCommitmentTracker()
    .getActiveAsPerformer(agentId);

// Check commitments I'm waiting on
var waitingFor = dialogue.getCommitmentTracker()
    .getActiveAsRequester(agentId);

// Force an immediate violation check (deadline exceeded).
// You rarely need this: the retention sweep already runs it — see below.
var violations = dialogue.getCommitmentTracker()
    .checkViolations();
```

A commitment is overdue **5 minutes** after it is created, the default deadline of
`DefaultCommitmentTracker`. The deadline is set per agent, not per commitment, by giving the
builder a tracker of your own. Give it the same `ProtocolRegistry` as the capability. A tracker
built without one reads every protocol as request-shaped, so under Contract Net it records the
manager, not the worker, as the party that performs:

```java
private final ProtocolRegistry protocols = new ProtocolRegistry();
private final DialogueCapability dialogue = DialogueCapability.builder(this)
    .protocolRegistry(protocols)
    .commitmentTracker(new DefaultCommitmentTracker(Duration.ofMinutes(30), protocols))
    .build();
```

`VIOLATED` is an observation, not an action. Nothing is cancelled or blocked, no message is
sent, and a reply that arrives after the deadline is still delivered to your handlers.

The one consequence is for the conversation the commitment was made in. A participant that died
after `AGREE` sends neither `INFORM` nor `FAILURE`, so the conversation would otherwise stay
`AGREED` for the lifetime of the agent. The sweep after the one that marks the commitment
`VIOLATED` ends the conversation in `TIMEOUT`, and the retention window then removes it like any
other. A conversation that a `request()` is still waiting on is left to that request's own
timeout. A result that arrives later is still recorded in the conversation's history, and still
reaches the handler.

The commitment deadline is the framework's (`DefaultCommitmentTracker`, default 5 minutes), not
your application's. If your application waits longer than that for a result, it keeps its own
deadline. The conversation ending does not stop that result from arriving.

While the capability is initialized, its background sweep marks overdue commitments as
`VIOLATED` on its own and logs each one at WARN. Detection is delayed by at most one sweep
interval (default one minute):

```java
private final DialogueCapability dialogue = DialogueCapability.builder(this)
    .sweepInterval(Duration.ofSeconds(5))   // tighter violation detection
    .build();
```

The same sweep drops terminated commitments once they are older than the retention window
(default 5 minutes), so poll `get(commitmentId)` within that window or raise `retention()`.
Pruning runs before the violation check, so a commitment that has just been marked `VIOLATED`
stays readable for at least one full interval.

Commitment states:
- `PENDING` - Created but not yet accepted
- `ACTIVE` - Accepted, execution expected
- `FULFILLED` - Successfully completed
- `VIOLATED` - Deadline exceeded or broken
- `CANCELLED` - Cancelled by performer
- `RELEASED` - Released by requester

## A2A Integration

The adapter layer enables communication with external A2A agents:

```java
public class A2AExample {
    public void send(AgenorA2AAdapter adapter, Object data) {
        // Send to internal agent (auto-detected)
        adapter.send(DialogueMessage.builder()
            .receiverId("internal-agent")
            .performative(Performative.REQUEST)
            .content(data)
            .build());

        // Send to external A2A agent (URL)
        adapter.send(DialogueMessage.builder()
            .receiverId("https://external-agent.com")
            .performative(Performative.QUERY)
            .content("question")
            .build());
    }
}
```

`new AgenorA2AAdapter(dispatcher, directory, localAgentId, timeout)` builds it: replies from
external agents are addressed to `localAgentId`, and `timeout` bounds every send. A URL is the
agent's base URL, because the SDK reads the card from `/.well-known/agent-card.json` at the root
of the host, whatever path the URL has. The future completes on the agent's answer: `completed`
is `INFORM`, `failed` is `FAILURE`, `rejected` is `REFUSE`, `input-required` is `QUERY`, and a
reply sent as a message is `INFORM`. `auth-required` and `unknown`, which Agenor cannot act on,
are a `FAILURE` whose content names the state. Only text parts become the content: a `data` or
`file` part is dropped, with a WARN that counts it. Going out, a `String` content is sent as it
is and any other content as JSON, so a map or a record reaches the peer as `{"key":"value"}`.
A2A carries it as text: an Agenor on the other side receives that JSON as a `String`, and
parses it itself. Without streaming the request is non-blocking and the client
reads the task until it ends; `sendWithStreaming` streams when the card declares it and sends
without otherwise. Nothing within the timeout fails the future with `A2AClientException`.

### Exposing Agenor Agent as A2A Server

`AgenorAgentExecutor` implements the A2A SDK's `AgentExecutor`. The SDK calls it, not your code:
each A2A task becomes a `REQUEST` to one Agenor agent. `AgenorA2AServer`, below, puts it behind
the SDK's handlers.

```java
AgentExecutor executor = new AgenorAgentExecutor(
    "support-agent", runtime.getMessageDispatcher(), runtime.getAgentDirectory(), Duration.ofMinutes(2));
// The SDK invokes executor.execute(RequestContext, EventQueue) for each message/send
```

The agent replies to a recipient that exists only for the task, `a2a-client-<taskId>`. On a
distributed transport such as Redis, an agent on another node finds that recipient through the
directory, so the executor registers it there for the life of the task, and needs the directory
to do so. The three-argument constructor, without one, works only when the agent is on the
executor's node, and logs a WARN at construction when the dispatcher is distributed.
`AgenorA2AAdapter` does the same for the sender of a message it sends to an internal agent, when
the directory does not already know that sender.

#### Serving it: `AgenorA2AServer`

The executor is the innermost piece. The SDK also needs a request handler, a task store, a queue
manager, a JSON-RPC handler and a call context per request; `AgenorA2AServer` assembles them and
leaves you two endpoints to mount in whatever HTTP server you already run. Its signature names no
SDK type, so a later SDK version changes it inside Agenor rather than in your code.

```java
var server = AgenorA2AServer.of(
    A2AAdapterConfig.create()
        .agentName("support")
        .agentDescription("Answers support questions")
        .baseUrl("http://localhost:8081")
        .streamingEnabled(true),
    new AgenorAgentExecutor("support-agent", runtime.getMessageDispatcher(),
        runtime.getAgentDirectory(), Duration.ofMinutes(2)));
```

| Endpoint | Call |
|---|---|
| `GET /.well-known/agent-card.json` | `server.agentCardJson()`, as `application/json` |
| `POST /`, when `server.isStreamingRequest(body)` | each item of `server.handleStream(body)` as an SSE `data:` line |
| `POST /`, otherwise | `server.handle(body)`, as `application/json` |

In Spring MVC the two endpoints are a controller:

```java
@RestController
class A2AController {
    private final AgenorA2AServer server;

    A2AController(AgenorA2AServer server) { this.server = server; }

    @GetMapping(value = "/.well-known/agent-card.json", produces = "application/json")
    String card() { return server.agentCardJson(); }

    @PostMapping(value = "/", produces = {"application/json", "text/event-stream"})
    Object call(@RequestBody String body) {
        if (!server.isStreamingRequest(body)) {
            return server.handle(body);
        }
        var emitter = new SseEmitter(0L);
        server.handleStream(body).subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            public void onNext(String event) {
                try { emitter.send(event); } catch (IOException e) { emitter.completeWithError(e); }
            }
            public void onError(Throwable e) { emitter.completeWithError(e); }
            public void onComplete() { emitter.complete(); }
        });
        return emitter;
    }
}
```

It answers `message/send`, `message/stream`, `tasks/get` and `tasks/cancel`; any other method
gets JSON-RPC `-32601`, a body that is not JSON `-32700`, one without a method `-32600`. Serve one
agent per host and port: the SDK reads the card at the root of the host, whatever path the URL
has. Tasks are held in memory, so a `tasks/get` after a restart, or on another instance, does not
find the task. Close the server when the HTTP server stops; it owns the handler threads. A
blocking `message/send`, the default, is answered when the task ends or needs input, up to the
executor's timeout: the SDK on its own stops waiting after 5 s and loses what the agent sends
later.

`SupportChatbotExample --a2a` in `agenor-examples` (`dev.agenor.examples.support.a2a`) runs it
end to end behind Jetty. Its agents work on topics rather than answering a `REQUEST`, so a small
gateway agent turns each task into a query; agents that answer a `REQUEST` need none.

The task ends on the agent's **final** reply, as `request()` does (ADR-026):

| Agent replies | A2A task |
|---|---|
| `AGREE` | stays `working`; the AGREE's text becomes a status message |
| `INFORM` | `completed`, its content as the artifact: a `String` as it is, anything else as JSON |
| `FAILURE` | `failed`, its content as the status message |
| `REFUSE` | `rejected`, its content as the status message |
| any other performative | `failed`, with a status message naming it |
| nothing within the timeout | `failed`: `No final reply from '<agent>' within <timeout>` |

`tasks/cancel` sends `CANCEL` to the agent, from the requester's id, and ends the task `canceled`.

**A task that failed on the timeout is dead-lettered, not run.** The timeout ends the wait, and
the `REQUEST` may already be in the agent's mailbox: on Redis, an agent whose node is down with
its directory entry in place finds it there when the node comes back under the same `nodeId`.
Since 0.43.0 the `REQUEST` carries the end of the wait in `DialogueMessage.DEADLINE_HEADER`, and
the agent's `DialogueCapability` records a request past it in the dead-letter queue instead of
handing it to a handler. Up to 0.42.0 the agent ran the task after the client was told `failed`,
and a client that retried on `failed` got the work done twice.

Two limits remain. The deadline is an instant on the executor's clock compared with the agent's,
so a skew between the two nodes moves it by as much. And only a `DialogueCapability` reads it:
an agent that subscribes to its recipient channel by hand still sees the request.
[Point-to-point mechanics](adapters/redis.md#point-to-point-mechanics) has the rest of what
waiting mail does.

A blocking `message/send` returns when the task ends or when the SDK stops waiting, whichever
comes first. `DefaultRequestHandler.create(...)` stops after 5 seconds and closes the task's
event queue: what the agent sends later is dropped, and the task stays `working` for good. A
client of an agent that may take longer has to send non-blocking (`"blocking": false`) and read
the task with `tasks/get`, or stream. `AgenorA2AClient` does one or the other.

## Package Structure

```
agenor-core/
└── dialogue/
    ├── Performative.java           # Enum (10 values)
    ├── DialogueMessage.java        # Record wrapping Message
    ├── Conversation.java           # Interface
    ├── ConversationManager.java    # Interface  
    ├── Commitment.java             # Interface
    ├── CommitmentState.java        # Enum
    ├── CommitmentTracker.java      # Interface
    ├── DialogueHandler.java        # Annotation
    └── protocol/
        ├── Protocol.java           # Interface
        └── ProtocolState.java      # Enum

agenor-runtime/
└── dialogue/
    ├── DefaultConversation.java
    ├── DefaultConversationManager.java
    ├── DefaultCommitment.java
    ├── DefaultCommitmentTracker.java
    ├── DialogueCapability.java     # Agent composition
    ├── DialogueHandlerRegistry.java
    └── protocol/
        ├── RequestProtocol.java
        ├── QueryProtocol.java
        ├── ContractNetProtocol.java
        └── ProtocolRegistry.java

agenor-adapters/
└── a2a/
    ├── AgenorA2AAdapter.java       # Main routing
    ├── AgenorA2AClient.java        # External client
    ├── AgenorAgentExecutor.java    # Server-side
    ├── DialogueA2AConverter.java   # Conversion
    └── A2AAdapterConfig.java       # Configuration
```

## Examples

See `agenor-examples/src/main/java/dev/agenor/examples/dialogue/`:

- `RequestProtocolExample.java` - Request protocol (order processing)
- `QueryProtocolExample.java` - Query protocol (knowledge base)
- `ContractNetExample.java` - Contract-Net (multi-worker task allocation), and the one
  example that reads a commitment back: the manager prints what the accepted worker now
  owes it, and its state once the work is reported done

### Running Examples

```bash
# Request Protocol
mvn exec:java -pl agenor-examples \
    -Dexec.mainClass="dev.agenor.examples.dialogue.RequestProtocolExample"

# Query Protocol
mvn exec:java -pl agenor-examples \
    -Dexec.mainClass="dev.agenor.examples.dialogue.QueryProtocolExample"

# Contract-Net Protocol
mvn exec:java -pl agenor-examples \
    -Dexec.mainClass="dev.agenor.examples.dialogue.ContractNetExample"
```

## Conversation state: what it is and how long it lives

Conversation state is **per-agent**, not a shared blackboard. Every `DialogueCapability`
owns its own `ConversationManager`, `CommitmentTracker` and handler registry; nothing is
shared between agents in the same JVM except the transport (`MessageDispatcher`). There is
no central place to query "all conversations in the runtime" — each agent tracks the
dialogues it takes part in, from its own point of view.

### Two different questions, two different answers

"Node-local" describes where the *state* lives, not how far a dialogue can reach. Keep the
two apart (ADR-031):

| | Answer |
|---|---|
| **Can agents in different runtimes hold a dialogue?** | **Yes**, and always could. A dialogue is an exchange of `Message`s over whatever `MessageDispatcher` the agent holds — with Redis messaging (ADR-021) or the A2A adapter, the peer can be in another process, on another host. |
| **Does an agent's conversation state survive that agent's restart?** | **No**, by design. |

### Restart and failover semantics

Conversation state is **held in memory, in the agent's own process**. When an agent
restarts:

- every in-flight conversation it was tracking is gone, and so are its commitments — nothing
  will mark an abandoned commitment `VIOLATED` after the restart;
- the peer is **not** notified. It waits out its own timeout and its future completes
  exceptionally — that timeout *is* the failover mechanism, and it is armed on every
  `request()`, `query()` and `callForProposals()`;
- a `CompletableFuture` the restarted agent was going to complete cannot be recovered by any
  means, since it was a live object in a process that no longer exists.
- a reply that reaches the restarted agent for a conversation it no longer holds is delivered
  to its `@DialogueHandler` methods as usual, but it opens no conversation. The same holds for a
  reply to a conversation the retention sweep has already removed. Until 0.41.0 such a reply
  opened a conversation in the protocol's initial state, where no further message moves it, and
  the sweep never collected it.

So **do not model anything durable on top of a `Conversation` or a `Commitment`**. If a
business process must survive a restart, keep it in the agent's own persistent state
(`@Persist`, or the HITL approval queue) and use dialogue to carry its steps, not to record
them. Dialogue is built for exchanges measured in seconds to minutes, not for long-running
sagas.

This is a contract, not a limitation waiting to be fixed: `ConversationManager` is an
interface and `DialogueCapability` takes it through a factory, so a persistent implementation
can be added later without changing any agent code — see ADR-031 for why one has not been
built.

Conversations and commitments that have reached a terminal state are swept automatically
(default: every minute, keeping the last 5 minutes), so long-lived agents do not accumulate
them. The window is configurable:

```java
DialogueCapability dialogue = DialogueCapability.builder(this)
    .retention(Duration.ofMinutes(30))
    .sweepInterval(Duration.ofMinutes(5))
    .build();
```

## Mixing dialogue with plain direct messages

An agent can use `@AgenorMessageHandler`/`onDirectMessage()` and dialogue at the same time.
Both read the same recipient channel, so the framework has to decide which path each inbound
message belongs to. The rule is a single pure function:

```java
DialogueMessage.isDialogueMessage(message)   // performative header present and recognised
```

A message that does not qualify is **never** turned into a conversation: it is left to the
direct-message path. A message whose `performative` header holds a value this runtime does not
know is treated the same way and logged at WARN, rather than being executed as an `INFORM` its
sender never sent.

The reverse is decided by the mailbox. On a `BaseAgent` with a `DialogueCapability`, a dialogue
message goes to the `@DialogueHandler` methods and **not** to `onDirectMessage()`, so an override
needs no guard. It reaches `onDirectMessage()` only while no capability is attached — on an agent
that does not speak dialogue, or after `shutdown()` — so a peer's dialogue traffic is still
received rather than dropped. While the agent starts, the mailbox queues and routes nothing until
the start hooks have attached the capability, so a message arriving then is not misrouted either.

An agent that implements `Agent` directly has no mailbox: dialogue takes a subscription of its
own next to the agent's, both receive every message, and the agent's own handler has to skip
dialogue traffic with `DialogueMessage.isDialogueMessage(message)`.

ADR-029 D3 introduced the fallthrough; [ADR-032](adr/ADR-032-agent-mailbox-single-inbound-path.md)
replaced it with routing on a `BaseAgent`.

## Swapping the conversation manager

`DialogueCapability` depends only on the `ConversationManager` and `CommitmentTracker`
interfaces. An alternative implementation — or a `ProtocolRegistry` carrying a custom
`Protocol` — is supplied through the same builder, without forking anything:

```java
DialogueCapability dialogue = DialogueCapability.builder(this)
    .protocolRegistry(registryWithMyProtocol)
    .conversationManagerFactory(MyConversationManager::new)
    .build();
```

## Best Practices

1. **Let DialogueCapability wire itself** — override `onStart()`/`onStop()` only for your
   own logic. If your agent is not a `BaseAgent`, call `initialize()`/`shutdown()` yourself
2. **Use appropriate timeouts for async operations**
3. **Handle all response types (INFORM, REFUSE, FAILURE)**
4. **Track commitments for long-running operations**
5. **Use protocol-specific handlers when possible**
6. **Prefer composition (DialogueCapability) over inheritance**

## Version History

- **0.29.0** - `initialize(MessageDispatcher)` removed; call `initialize()`
- **0.26.0** - Lifecycle and resource-management hardening
  - `DialogueCapability` self-registers via `LifecycleHooks`; `initialize()` is idempotent
    and resolves the dispatcher from the agent (`initialize(MessageDispatcher)` deprecated)
  - Injectable `ConversationManager` / `ProtocolRegistry` / `CommitmentTracker` via
    `DialogueCapability.builder(agent)`
  - Terminated conversations, commitments and timed-out pending responses no longer
    accumulate for the lifetime of the agent
  - `@DialogueHandler` methods inherited from a base class are now discovered
- **0.5.0** - Initial dialogue protocol implementation
  - Core types and interfaces
  - Three protocol implementations
  - Agent integration via DialogueCapability
  - A2A adapter for external communication
