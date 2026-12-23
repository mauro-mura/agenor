# Agenor Examples

Runnable examples for Agenor, organized as a learning path: one concept per level, from a first
agent to applications that combine several patterns.

## Prerequisites

- Java 21+
- Maven 3.9+

```bash
mvn clean install -DskipTests
```

## Running an example

```bash
mvn exec:java -pl agenor-examples \
  -Dexec.mainClass="dev.agenor.examples.<ClassName>"
```

---

## Learning Path

### Level 0 — First steps (5 min each)

Start here. Every example fits in a single file and introduces one concept.

| Example | Main class | Concept |
|---------|-----------|---------|
| `QuickStartExample` | `dev.agenor.examples.QuickStartExample` | **Start here.** One agent asks, another answers — six concepts |
| `PingPongExample` | `dev.agenor.examples.PingPongExample` | Two agents exchanging messages |
| `WeatherStationExample` | `dev.agenor.examples.WeatherStationExample` | Cyclic behavior + topic pub/sub |
| `TaskManagerExample` | `dev.agenor.examples.TaskManagerExample` | Agent state + task lifecycle |
| `SimpleExample` | `dev.agenor.examples.SimpleExample` | Agents created in code, without annotations |

Read: [Getting started](../docs/getting-started.md), [Agent development](../docs/agent-development.md).

---

### Level 1 — Core behaviors

There are three behavior types, and one example covers all of them, because the point is how
they differ.

| Example | Main class | Behavior |
|---------|-----------|---------|
| `CoreBehaviorsExample` | `dev.agenor.examples.behaviors.CoreBehaviorsExample` | `ONE_SHOT`, `CYCLIC` and `FSM` in one agent — annotated methods and a built composite side by side |

Five examples used to live here, one per behavior type: `ThrottledExample`,
`ConditionalBehaviorExample`, `RetryExample`, `BatchProcessingExample` and `ScheduledExample`.
Those types were removed in 0.30.0 — retrying, rate limiting, batching, gating and cron are not
kinds of schedule, so they were never behavior types. See
[Behaviors Overview](../docs/behaviors/README.md) for where each one belongs instead.

Read: [Behaviors Overview](../docs/behaviors/README.md).

---

### Level 2 — Messaging patterns

| Example | Main class | Pattern |
|---------|-----------|---------|
| `MessageFilterExample` | `dev.agenor.examples.filtering.MessageFilterExample` | Topic wildcards, predicate filters |
| `RequestProtocolExample` | `dev.agenor.examples.dialogue.RequestProtocolExample` | Request/reply |
| `QueryProtocolExample` | `dev.agenor.examples.dialogue.QueryProtocolExample` | Query/inform |
| `ContractNetExample` | `dev.agenor.examples.dialogue.ContractNetExample` | CFP → propose → accept |

Read: [Messaging](../docs/messaging.md), [Dialogue protocol](../docs/dialog-protocol.md),
[Message filtering](../docs/message-filtering.md).

---

### Level 3 — Agent discovery

| Example | Main class | Mechanism |
|---------|-----------|---------|
| `DiscoveryExample` | `dev.agenor.examples.DiscoveryExample` | `scanPackages` auto-discovery |
| `ChatAgentExample` | `dev.agenor.examples.agent.ChatAgentExample` | `AgentDirectory` queries + direct routing |

Read: [Agent directory](../docs/directory.md).

---

### Level 4 — LLM integration

These examples run for free by default against a **local Ollama** instance —
no signup, no API key, no env var needed. This holds even if you also have
`OPENAI_API_KEY`/`GROQ_API_KEY`/`ANTHROPIC_API_KEY` sitting in your shell:
local Ollama is always used unless you explicitly opt into a different
backend with `LLM_BACKEND`.

| `LLM_BACKEND` | Requires | Cost | Notes |
|----------------|----------|------|-------|
| _(unset)_ / `ollama` | — | **Free, local** | Default. Install from [ollama.com](https://ollama.com), then `ollama pull llama3.2`. Override host/model with `OLLAMA_BASE_URL`/`OLLAMA_MODEL`. |
| `groq` | `GROQ_API_KEY`, `GROQ_MODEL` | **Free tier** | Cloud, OpenAI-compatible endpoint, fast, supports function calling. Get a key at [console.groq.com](https://console.groq.com/keys). |
| `openai` | `OPENAI_API_KEY`, `OPENAI_MODEL` | Paid | |
| `anthropic` | `ANTHROPIC_API_KEY`, `ANTHROPIC_MODEL` | Paid | |

Example: `LLM_BACKEND=groq GROQ_API_KEY=... GROQ_MODEL=openai/gpt-oss-20b mvn exec:java -pl agenor-examples ...`

A hosted backend has no default model: vendors retire them, so you name one your
account can use. Only local Ollama has a default, `llama3.2`, which `OLLAMA_MODEL`
overrides. See `dev.agenor.examples.llm.ExampleLLMProvider` for the selection
logic used by every example below.

**Embeddings pick a backend the same way**, through `EMBEDDING_BACKEND` and
`dev.agenor.examples.llm.ExampleEmbeddingProvider`. Only `SupportChatbotExample`
uses one.

| `EMBEDDING_BACKEND` | Requires | Cost | Notes |
|----------------------|----------|------|-------|
| _(unset)_ / `ollama` | — | **Free, local** | Default. `ollama pull nomic-embed-text`. Override with `OLLAMA_BASE_URL`/`OLLAMA_EMBEDDING_MODEL`. |
| `openai` | `OPENAI_API_KEY` | Paid | Override with `OPENAI_EMBEDDING_MODEL`. |
| `none` | — | — | Lexical search only. |

If the backend does not answer, the example says so and falls back to TF-IDF
rather than failing — so it runs with nothing installed.

> **Function calling with Ollama:** the default model, `llama3.2`, calls tools,
> so the examples that use `FunctionDefinition` (`AIAssistantExample`, the
> capability/fault-tolerance research-team examples, `McpExample`'s LLM round
> trip) invoke them locally. An `OLLAMA_MODEL` without tool support fails with
> "does not support tools". A small local model calls tools less reliably than
> `LLM_BACKEND=groq` (free) or `openai`/`anthropic`.

| Example | Main class | Pattern |
|---------|-----------|---------|
| `LLMProviderExample` | `dev.agenor.examples.llm.LLMProviderExample` | Raw `LLMProvider` API |
| `CustomerSupportExample` | `dev.agenor.examples.llm.CustomerSupportExample` | LLM-driven intent routing |
| `AIAssistantExample` | `dev.agenor.examples.llm.tools.AIAssistantExample` | Function calling / tool use |
| `LLMDirectMessagingExample` | `dev.agenor.examples.llm.LLMDirectMessagingExample` | Manual registration + point-to-point direct messaging |
| `LLMCapabilityDiscoveryExample` | `dev.agenor.examples.llm.capabilities.LLMCapabilityDiscoveryExample` | `scanPackages` + `AgentDirectory` capability queries |
| `LLMFaultToleranceExample` | `dev.agenor.examples.llm.dynamic_discovery.LLMFaultToleranceExample` | Dynamic discovery + fault tolerance (agent stops mid-run) |
| `GuardrailsExample` | `dev.agenor.examples.guardrail.GuardrailsExample` | Input and output guardrails: PII redaction, content policy |

The three `LLM*` examples use the same research-team domain intentionally — comparing
them side by side shows how the same problem is solved with different discovery patterns.

Read: [LLM integration](../docs/llm-integration.md), [Memory](../docs/memory.md),
[Guardrails](../docs/guardrails.md), and [ADR-012](../docs/adr/ADR-012-reflection-behavior.md) for
reflection.

---

### Level 5 — Complete applications

End-to-end examples that combine multiple patterns.

| Example | Main class | Demonstrates |
|---------|-----------|-------------|
| `ECommerceApplication` | `dev.agenor.examples.ecommerce.ECommerceApplication` | FSM order lifecycle + parallel validators + sequential fulfillment |
| `SupportChatbotExample` | `dev.agenor.examples.support.SupportChatbotExample` | LLM + RAG + multi-agent synthesis + A2A protocol — [details](src/main/java/dev/agenor/examples/support/README.md) |
| `EvaluationFrameworkExample` | `dev.agenor.examples.eval.EvaluationFrameworkExample` | Agent evaluation harness |
| `HitlExample` | `dev.agenor.examples.hitl.HitlExample` | A person approves before an agent acts (human-in-the-loop checkpoint) |

Read: [Knowledge](../docs/knowledge.md), [Human-in-the-loop](../docs/behaviors/hitl.md).

---

### Level 6 — Tooling

| Example | Main class | Tool |
|---------|-----------|------|
| `CLIExample` | `dev.agenor.examples.cli.CLIExample` | Web console + CLI (`agenor list`, `agenor status`, `agenor logs -f`) |
| `A2AIntegrationExample` | `dev.agenor.examples.a2a.A2AIntegrationExample` | Agent-to-Agent HTTP protocol |
| `UserPreferenceMemoryExample` | `dev.agenor.examples.memory.UserPreferenceMemoryExample` | Agent memory / persistence |
| `McpExample` | `dev.agenor.examples.mcp.McpExample` | MCP tools from a filesystem server; needs Docker |
| `ObservabilityExample` | `dev.agenor.examples.observability.ObservabilityExample` | OpenTelemetry traces in Jaeger; needs Docker Compose |

Read: [MCP adapter](../docs/adapters/mcp.md), [Observability](../docs/observability.md),
[Dialogue protocol](../docs/dialog-protocol.md) for A2A.

---

### Level 7 — Across processes

Everything above runs in one JVM, in memory. These examples move messages, the directory or
pending approvals out of it.

| Example | Main class | Demonstrates |
|---------|-----------|-------------|
| `JdbcDirectoryExample` | `dev.agenor.examples.jdbc.JdbcDirectoryExample` | Agent registrations that survive a restart, in H2; no infrastructure |
| `PersistentHitlExample` | `dev.agenor.examples.hitl.PersistentHitlExample` | Approvals kept in a database, in H2; no infrastructure |
| `RedisMessagingExample` | `dev.agenor.examples.redis.RedisMessagingExample` | Two agents over Redis Streams; needs Redis or Valkey |
| `CrossRuntimeExample` | `dev.agenor.examples.distributed.CrossRuntimeExample` | Two runtimes, a request over Redis and a shared PostgreSQL directory; `docker compose up -d postgres valkey` |

Read: [Distributed quick start](../docs/distributed-quick-start.md),
[Redis adapter](../docs/adapters/redis.md), [JDBC directory](../docs/adapters/jdbc-directory.md),
[Persistent HITL](../docs/hitl-persistence.md).

---

## Package map

```
dev.agenor.examples
├── QuickStartExample          ← start here
├── PingPongExample
├── WeatherStationExample
├── TaskManagerExample
├── SimpleExample
├── DiscoveryExample
├── behaviors/                 CoreBehaviorsExample
├── agent/                     ChatAgentExample
├── filtering/                 MessageFilterExample
├── dialogue/                  ContractNet, Query, Request protocols
├── llm/                       LLMDirectMessagingExample, CustomerSupport, LLMProviderExample, AIAssistant
│   ├── capabilities/          LLMCapabilityDiscoveryExample
│   └── dynamic_discovery/     LLMFaultToleranceExample
├── ecommerce/                 ECommerceApplication
├── support/                   SupportChatbotExample  (see support/README.md)
├── eval/                      EvaluationFrameworkExample
├── guardrail/                 GuardrailsExample
├── hitl/                      HitlExample, PersistentHitlExample
├── cli/                       CLIExample
├── a2a/                       A2AIntegrationExample
├── memory/                    UserPreferenceMemoryExample
├── mcp/                       McpExample
├── observability/             ObservabilityExample
├── jdbc/                      JdbcDirectoryExample
├── redis/                     RedisMessagingExample
└── distributed/               CrossRuntimeExample
```

## Adding a new example

1. Place the file under the appropriate package (or create a new one at the right level).
2. Use `registerAgent()` for self-contained examples; `scanPackages()` only when
   auto-discovery is the concept being demonstrated.
3. Agent classes that are only used by one example should be `public static` inner classes.
4. Add a row to the table in this README at the correct level.
