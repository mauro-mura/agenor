# Spring Boot Starter

`agenor-spring-boot-starter` provides zero-configuration auto-wiring of `AgenorRuntime`
into any Spring Boot 4.2.x application. Add one dependency, configure `application.yml`,
and Agenor starts with the Spring context.

## Dependency

```xml
<dependency>
    <groupId>dev.agenor</groupId>
    <artifactId>agenor-spring-boot-starter</artifactId>
    <version>0.44.0</version>
</dependency>
```

All Spring Boot dependencies are declared `optional=true` — they do not appear on the
transitive classpath of non-Spring consumers. `agenor-runtime-scanning` is **not** optional:
it is what makes `agenor.agents.base-package` below work, and it is a small module with no
third-party dependencies of its own (see [`agenor-runtime-scanning`](https://github.com/mauro-mura/agenor/blob/main/README.md#agenor-runtime-scanning)
in the README). A consumer building for GraalVM native-image
who does not use classpath discovery can exclude it:

```xml
<dependency>
    <groupId>dev.agenor</groupId>
    <artifactId>agenor-spring-boot-starter</artifactId>
    <version>0.44.0</version>
    <exclusions>
        <exclusion>
            <groupId>dev.agenor</groupId>
            <artifactId>agenor-runtime-scanning</artifactId>
        </exclusion>
    </exclusions>
</dependency>
```

Setting `base-package`, `scan-packages`, or `scan-paths` with that exclusion in place fails
fast at startup with a message naming the dependency to add back.

## Quick Start

`application.yml`:
```yaml
agenor:
  agents:
    base-package: com.example.agents
```

That is all. `AgenorRuntime` is created, started, and stopped automatically by the
Spring lifecycle. Agents in the configured package are discovered and registered at startup.

## Configuration Reference

All keys are under the `agenor` prefix. Every key is optional and falls back to a default.

### `agenor.runtime`

| Key | Default | Description |
|-----|---------|-------------|
| `name` | `agenor-runtime` | Runtime instance name |
| `environment` | `development` | Environment label (`development`, `staging`, `production`, `test`) |
| `properties` | `{}` | Arbitrary key/value pairs forwarded to `RuntimeConfig` |

### `agenor.agents`

| Key | Default | Description |
|-----|---------|-------------|
| `auto-discovery` | `true` | Scan `base-package` and `scan-packages` for `@Agent` classes at startup; `false` skips the scan even when they are set |
| `base-package` | — | Root package to scan |
| `scan-packages` | `[]` | Additional packages to scan |
| `scan-paths` | `[]` | Legacy alias for `scan-packages` (kept for compatibility with `agenor.yml`) |

`base-package` and `scan-packages` are merged — both are scanned. This is the one part of
the starter that is not optional at the dependency level — see the exclusion note above.

Scanning works from a jar built by `spring-boot-maven-plugin` as well as from an extracted
layout. A package that exists and cannot be read fails startup. One that holds no agent, or
does not exist, is not an error: the runtime starts and logs a WARN naming the packages, so a
misspelled `base-package` shows up there.

### `agenor.scheduler`

| Key | Default | Description |
|-----|---------|-------------|
| `provider` | `simple` | Scheduler implementation |
| `thread-pool-size` | `10` | How many scheduled behaviors run at once |

### `agenor.messaging`

| Key | Default | Description |
|-----|---------|-------------|
| `provider` | `inmemory` | Implementation: `inmemory`, `redis` |
| `redis.uri` | `redis://localhost:6379` | Redis URI (only when `provider=redis`) |
| `redis.node-id` | new UUID per start | This instance's node id: names its stream and its consumer. Unique per running instance |
| `redis.consumer-group-prefix` | `agenor` | Prefix for stream keys and consumer groups |
| `redis.read-block-timeout-ms` | `2000` | XREADGROUP BLOCK timeout (ms) |
| `redis.max-stream-length` | `100000` | Max entries per stream before trimming |
| `redis.pending-entries-timeout-ms` | `30000` | Idle time before redelivery of pending entries (ms) |
| `redis.max-delivery-attempts` | `3` | Attempts before moving to dead-letter |

The `redis.*` sub-section is only read when `provider=redis`. That setting needs `agenor-adapters`
and `lettuce-core` on the classpath, and startup fails naming the missing artifact if one is
absent. The same holds for `agenor.directory.provider=jdbc` and `agenor.hitl.provider=jdbc`
(`agenor-adapters-persistence`), `agenor.llm.provider` and `agenor.telemetry.exporter`
(`agenor-adapters`). Up to 0.37.0 only the LLM provider failed; the others fell back to their
in-memory default with no error.
`@ConditionalOnMissingBean` allows providing a custom `RedisMessagingFactory` bean to override all defaults.

**Dead letters exist on both providers, and only their reach differs.** The two `redis.*` keys
above govern *redelivery* — how many times a message is retried and how long an unacknowledged
one waits — not whether a message the framework gives up on is recorded. With
`provider=inmemory` there is no redelivery, so a failing handler dead-letters on the first
attempt into a bounded in-memory buffer that forgets on restart; with `provider=redis` it
dead-letters after `redis.max-delivery-attempts` into a durable stream. Either way
`runtime.getDeadLetterQueue()` answers, and the console's `GET /api/deadletters` shows it. Up to
0.42.0 that was true of `inmemory` only: with `redis` the starter did not hand the stream to the
runtime, which answered from an empty buffer of its own. See
[Messaging](messaging.md#when-delivery-fails-for-good).

Redis example:
```yaml
agenor:
  messaging:
    provider: redis
    redis:
      uri: redis://localhost:6379
      consumer-group-prefix: my-app
```

### `agenor.directory`

| Key | Default | Description |
|-----|---------|-------------|
| `provider` | `local` | Implementation: `local`, `inmemory`, `jdbc` |
| `jdbc.url` | — | JDBC connection URL (required when `provider=jdbc`) |
| `jdbc.username` | `""` | Database username |
| `jdbc.password` | `""` | Database password |
| `jdbc.pool-size` | `10` | HikariCP connection pool size |

The `jdbc.*` sub-section is only read when `provider=jdbc` and `agenor-adapters-persistence` is on the classpath.
Flyway schema migration runs automatically on startup.

Your application's own Flyway (`spring-boot-starter-flyway`) can use the same database. Agenor's
migrations are outside `db/migration`, each schema keeps its own history table, and in one
process Agenor's migrations run after Boot's Flyway. So an application that is the only process
on its database needs no `spring.flyway.*` setting for Agenor.

Several processes on one database are different. A process that starts before yours, a second
node or a worker with only Agenor on it, may create Agenor's tables before your Boot Flyway runs.
With Boot's defaults, that Flyway then refuses a schema that holds tables but no history of its
own, `Found non-empty schema(s) "public" but no schema history table`, and the process does not
start, whatever restarts it. Set the baseline below your first version, in every process that
runs your migrations:

```yaml
spring:
  flyway:
    baseline-on-migrate: true
    baseline-version: 0
```

On a database that already holds Agenor's tables, Flyway records a baseline at 0 and runs your
`V1` and the rest. On an empty one it migrates as usual. With `baseline-on-migrate` alone, Boot's
default `baseline-version` of 1 marks your `V1` as applied without running it, with no error.

JDBC example:
```yaml
agenor:
  directory:
    provider: jdbc
    jdbc:
      url: jdbc:postgresql://localhost:5432/mydb
      username: agenor
      password: ${DB_PASSWORD}
```

### More than one node

A deployment across several JVMs needs both backends: Redis to carry messages between nodes,
and a shared JDBC directory so that each node can find which node owns an agent. Set both
providers; the starter builds one runtime with both:

```yaml
agenor:
  messaging:
    provider: redis
    redis:
      uri: redis://localhost:6379
  directory:
    provider: jdbc
    jdbc:
      url: jdbc:postgresql://localhost:5432/mydb
      username: agenor
      password: ${DB_PASSWORD}
```

Every node uses the same Redis URI, the same JDBC URL and the same `consumer-group-prefix`.
Each agent is advertised in `agenor_agents` under its node's id with
`endpoint_transport_type = redis`. A row with a
blank `node_id` or transport `local` means messages to that agent from another node are lost
without an error. [Distributed quick start](distributed-quick-start.md) shows the same setup
built by hand, with a fixed node id per node.

**Set `redis.node-id` on a node whose mail must survive a restart.** Unset, every start takes a
new UUID, and what the previous run left in its stream — requests it had accepted and not yet
handled — stays there with nobody reading it, while the requesters wait out their timeouts. Under
a fixed id the next start reads that stream again, beginning with what the last run read and did
not acknowledge. Until 0.41.0 the starter had no such property.

**Requests whose senders have given up are dead-lettered instead.** Since 0.43.0 a `request`
sent with a timeout, and an A2A task, carry their deadline, and the restarted node records one
past it in the dead-letter stream rather than run it. A message with no deadline still runs late,
and the deadline is compared across two clocks: see
[Redis messaging](adapters/redis.md#point-to-point-mechanics) and
[A2A](dialog-protocol.md#serving-it-agenora2aserver).

The id must be stable across restarts and unique among the instances running at once: two live
instances sharing one read each other's mail, and each takes the other's in-flight entries back
on its own restart. A hostname or a StatefulSet pod name fits; the pod name of a Deployment
changes at every restart and gives back the UUID's behaviour. Retiring an id leaves its stream
behind, see [Redis messaging](adapters/redis.md#point-to-point-mechanics).

```yaml
agenor:
  messaging:
    redis:
      node-id: ${HOSTNAME}
```

### `agenor.llm`

| Key | Default | Description |
|-----|---------|-------------|
| `provider` | `none` | LLM provider (`none`, `openai`, `anthropic`, `ollama`) |
| `api-key` | — | API key (required for `openai` and `anthropic`) |
| `model` | — | Model name (required unless `provider` is `none`) |
| `base-url` | — | Server URL. For `ollama`, `http://localhost:11434` when unset; for `openai`, an OpenAI-compatible endpoint. Not read for `anthropic` |

When `provider=none` (default), no `LLMProvider` bean is created. When a non-`none` provider
is set, `agenor-adapters` must be on the classpath — the starter will fail fast with a clear
error message otherwise.

The starter has no default model, and the application does not start without `agenor.llm.model`. An
agent with [LLM memory](llm-integration.md#modeltokenlimits) also needs the model's context window,
registered once at startup with `ModelTokenLimits.register`.

## LLM Provider Bean and Agent Injection

When `agenor.llm.provider` is set, the auto-configuration creates a `LLMProvider` bean and
registers it with the runtime. Agents that declare a `LLMProvider` constructor parameter
receive it automatically via `AgentFactory` constructor injection:

```java
@Agent("my-llm-agent")
public class MyLlmAgent extends BaseAgent {

    private final LLMProvider provider;

    // AgentFactory injects the configured LLMProvider automatically
    public MyLlmAgent(LLMProvider provider) {
        this.provider = provider;
    }

    @Behavior(type = BehaviorType.CYCLIC, interval = "30s")
    public void analyze() {
        LLMRequest req = LLMRequest.builder()
                .userMessage("Summarize the current system status.")
                .maxTokens(200)
                .build();
        log.info("LLM: {}", provider.chat(req).join().content());
    }
}
```

For agents that should work both with and without LLM, provide a no-arg fallback constructor:

```java
public MyLlmAgent(LLMProvider provider) { this.provider = provider; }
public MyLlmAgent()                     { this.provider = null; }   // fallback
```

`AgentFactory` prefers the most-parameter constructor. If `LLMProvider` is not available,
it falls back to the no-arg constructor.

With telemetry on (`agenor.telemetry.exporter` other than `none`), the bean is the provider
wrapped in `InstrumentedLLMProvider`, so every call through it emits an `llm.chat` span, from an
`LLMAgent`, a `BaseAgent` or any other bean. The bean's type is then `InstrumentedLLMProvider`:
inject it as `LLMProvider`, not as `OllamaProvider` or another concrete class. With telemetry off
it is the provider itself.

### Giving an agent anything else

A discovered agent's constructor can receive the `LLMProvider` and the runtime's own services
(`MessageDispatcher`, `AgentDirectory`, `BehaviorScheduler`, `MemoryStore`, `AgentContext`), and
nothing else. The `ApprovalGate` bean is wired into the runtime for `@RequiresApproval`, not
into constructors, and the application's own beans are not seen at all.

For an agent that needs either, leave it out of `agenor.agents.base-package`, build it as a
Spring bean, and register it with the runtime. The starter starts the runtime after the
context's beans are created, so an agent registered from a `@Bean` method starts with the
others:

```java
@Configuration
class AgentConfig {

    @Bean
    ReviewAgent reviewAgent(AgenorRuntime runtime, ApprovalGate approvals, TicketStore tickets) {
        var agent = new ReviewAgent(approvals, tickets);
        runtime.registerAgent(agent);
        return agent;
    }
}
```

## Lifecycle

The starter uses `SmartLifecycle` with `phase = Integer.MAX_VALUE - 1`. This means:

- **Start**: fires after all infrastructure beans (data sources, messaging, etc.) — blocks until all agents are running
- **Stop**: fires before infrastructure beans — blocks until all agents are stopped

This guarantees a clean startup/shutdown sequence and that the health endpoint reflects the
true state of the runtime.

## Actuator Health

When `spring-boot-starter-actuator` is on the classpath, the starter registers a
`HealthIndicator` automatically:

```bash
curl http://localhost:8080/actuator/health
```

```json
{
  "status": "UP",
  "components": {
    "Agenor": {
      "status": "UP",
      "details": {
        "runtime.name": "my-system",
        "agents.total": 3,
        "agents.running": 3
      }
    }
  }
}
```

With `agenor.messaging.provider=redis` the component also asks the broker, waiting at most one
second, and adds `transport.type` and `transport.reachable` to the details. A broker that does not
answer makes it `DOWN` and the endpoint answers 503, with `agents.running` unchanged: the agents do
not notice. It is `UP` again once the client has reconnected. One unanswered check is enough, so any
tolerance belongs to whatever reads the endpoint. A `MessageDispatcher` you declare yourself,
without that property, is not asked about.

Spring Boot's `liveness` and `readiness` groups include no component by default, so a Kubernetes
probe on them does not see this. To have an unreachable broker restart the process, include the
component, with a failure threshold longer than an outage you are willing to wait out:

```properties
management.endpoint.health.group.liveness.include=livenessState,Agenor
```

A restarted process needs the broker to start, so it stays down until the broker is back. What the
check does not see is in [the Redis page](adapters/redis.md#a-broker-that-cannot-be-reached).

### Keeping a broker outage away from what reads the endpoint

Since 0.40.0 a broker outage reaches whatever reads `/actuator/health`. A load balancer on that
path takes the whole application out of traffic, HTTP routes included. Point it at a group that
leaves the component out, and `/actuator/health` keeps reporting the outage:

```properties
management.endpoint.health.group.traffic.include=*
management.endpoint.health.group.traffic.exclude=Agenor
```

The load balancer then reads `/actuator/health/traffic`. To stop asking the broker altogether, declare
the indicator without it, under the same bean name so that the component keeps its name:

```java
@Bean
HealthIndicator AgenorHealthIndicator(AgenorRuntime runtime) {
    return new AgenorHealthIndicator(runtime);
}
```

`management.health.agenor.enabled=false` has no effect on this component.

Only a bean named `AgenorHealthIndicator`, or of that class, replaces the component. Any other
`HealthIndicator` of yours is a component next to it.

## User Bean Override

Every auto-configured bean is guarded by `@ConditionalOnMissingBean`. Declare your own bean
to override any default:

```java
@Configuration
public class MyAgenorConfig {

    // Overrides the auto-configured AgenorRuntime
    @Bean(name = "agenorRuntime")
    public AgenorRuntime agenorRuntime() {
        return AgenorRuntime.builder()
                .fromClasspathConfig("my-agenor.yml")   // use a custom YAML file
                .build();
    }
}
```

Do not declare a lifecycle bean next to it. The starter's `AgenorRuntimeLifecycle` starts and
stops whichever `AgenorRuntime` is in the context, yours included. A second `SmartLifecycle` that
calls `start()` only starts the runtime twice: the second call returns at once, but the runtime
is no longer started from one place. Override `AgenorRuntimeLifecycle` by that bean name only to
change how the runtime starts, not to make it start.

An `LLMProvider` bean you declare replaces the starter's, and the starter does not wrap it for
telemetry: wrapping would change its type under anything that injects it by its own class. To
trace its calls, declare it wrapped — `new InstrumentedLLMProvider(provider, telemetry)`, with the
`AgenorTelemetry` bean ([observability](observability.md#which-llm-calls-produce-llmchat)).

## Relationship with `agenor.yml`

The starter configures the runtime exclusively from `application.yml` via
`@ConfigurationProperties`. It does **not** load `agenor.yml` from the classpath.

If you need to load from a `agenor.yml` file, declare your own `AgenorRuntime` bean
(which suppresses auto-configuration via `@ConditionalOnMissingBean`):

```java
@Bean
public AgenorRuntime agenorRuntime() {
    return AgenorRuntime.builder()
            .fromClasspathConfig("agenor.yml")
            .build();
}
```

## Spring Boot 4.x

The starter targets Spring Boot **4.2.x** (see `ADR-016`). The auto-configuration API
(`AutoConfiguration.imports`, `@ConditionalOnMissingBean`, etc.) is stable across Spring Boot
4.x versions, and the jar built on 4.2.1 passed the starter's tests on 4.0.8 and 4.1.4 when the
target moved. Nothing re-checks those two lines.

### Versions Spring Boot replaces

An application whose parent is `spring-boot-starter-parent` gets Spring Boot's versions of the
libraries both manage, not Agenor's. On Boot 4.2, one of them is below what Agenor is built
against, and needs setting back:

```xml
<properties>
    <!-- Boot 4.2.x manages 2.21.x; LangChain4j in agenor-adapters needs 2.22 -->
    <jackson-2-bom.version>2.22.1</jackson-2-bom.version>
</properties>
```

An application still on Boot 4.0 with Redis messaging needs Lettuce too, as
`<lettuce.version>7.5.1.RELEASE</lettuce.version>`: Boot 4.0 manages 6.8.2.

Lettuce on Boot 4.2, Flyway and HikariCP go the other way: Boot manages a version above Agenor's
(Lettuce 7.8, Flyway 12, HikariCP 7). Leave them to Boot: the starter's own tests run on Boot's
versions.

## See Also

- [Configuration Guide](configuration.md) — native `agenor.yml` format and `AgenorRuntime` builder
- [Agent Development Guide](agent-development.md) — `@Agent`, behaviors, lifecycle
- [LLM Integration Guide](llm-integration.md) — `LLMProvider`, `LLMAgent`, providers
- [Architecture Guide](architecture.md) — module overview
