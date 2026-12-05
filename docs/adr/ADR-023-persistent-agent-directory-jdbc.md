# ADR-023: Persistent Agent Directory with JDBC

**Status**: Accepted  
**Date**: 2026-05-17  
**Last Modified**: 2026-12-05  
**Authors**: Project Team  
**References**: ADR-001 (Virtual Threads), ADR-002 (Interface-First Architecture),
ADR-004 (Progressive Complexity), ADR-019 (OpenTelemetry Instrumentation),
ADR-020 (Core API Refactor for Distributed Backends), ADR-022 (`agenor-adapters-persistence` Module Split)

---

## Context

`InMemoryAgentDirectory` is JVM-local: agent registrations are lost on restart and invisible
to other nodes. Any multi-node deployment — even before introducing clustering — requires
directory state that survives restarts and is shared across instances.

The Core API refactor (ADR-020) split `AgentDirectory` into four capability interfaces:
`AgentRegistry`, `AgentResolver`, `AgentDiscovery`, and `AgentPresence`. This split is the
enabling precondition for this ADR: a relational backend can implement the three read/write
interfaces that map naturally to SQL, while leaving `AgentPresence` (heartbeat/liveness) to
a backend better suited to high-frequency writes.

---

## Decision

### Capability scope

The JDBC implementation covers three of the four capabilities defined in ADR-020:

| Interface | Implemented | Rationale |
|-----------|-------------|-----------|
| `AgentRegistry` | Yes | upsert + `DELETE` on `agenor_agents` — low write frequency; see Registration semantics |
| `AgentDiscovery` | Yes | `SELECT` by capability, type, status — well-suited to relational indexes |
| `AgentResolver` | Yes | Single-row `SELECT` by `agent_id` — hot path, covered by PK index |
| `AgentPresence` | **No** | See below |

### Why `AgentPresence` is not implemented

> **Amended 2026-08-19 by ADR-028.** This section is superseded: the JDBC module
> now implements `AgentPresence`, opt-in and at a coarse cadence. The heartbeat
> interval this section reasons from was never implemented. See the amendment at
> the end of this document.

`AgentPresence.heartbeat` is called by every agent on a regular interval (default: every
10 seconds). At 100 agents this is 10 writes/second to a single table; at 1 000 agents it is
100 writes/second. Postgres is not optimised for this pattern: each `UPDATE` acquires a row
lock, generates WAL, and triggers autovacuum churn on the updated rows.

The right tool for liveness is a TTL-based store (Redis key expiry, Consul health checks) or
an in-process heartbeat map. The runtime assembles a mixed backend: JDBC for the three
read/write capabilities, in-memory `AgentPresence` for single-node liveness, or a dedicated
presence backend (out of scope) for multi-node liveness. The capability split from
ADR-020 makes this mix-and-match possible without any compromise in either implementation.

Attempting to configure `agenor.directory.presence: jdbc` yields a clear startup error
(`UnsupportedCapabilityException`) rather than silent degradation.

### Data access strategy: pure JDBC

No JPA, no Spring Data, no jOOQ. The module uses `PreparedStatement` directly via a thin
`JdbcHelper` utility class.

Rationale:

- **Spring Data JDBC / JPA**: would pull Spring Data Commons and Spring Context as hard
  compile dependencies, tying a non-Spring module to the Spring ecosystem. The module must
  be usable outside Spring (standalone, other DI frameworks). Spring's `DataSource` autowiring
  is supported at the Spring Boot starter level without requiring Spring Data in the module
  itself.
- **jOOQ**: introduces a code-generation step and a significant compile-time dependency for a
  query surface that is small and stable. `PreparedStatement` covers all required queries
  without a build-time DSL. Removing the code-gen step reduces contributor setup friction.
- **Pure JDBC**: portable across all JDBC-compatible databases, no annotation processing,
  no runtime proxies, predictable SQL visible in the source.

All queries use `PreparedStatement`; no SQL string concatenation is used anywhere in the
module (verified in code review and enforced by a SpotBugs rule).

---

## Schema Migration Tool

### Decision: Flyway

Flyway manages schema versioning for `agenor-adapters-persistence`.

### Candidates evaluated

#### Flyway

Flyway applies versioned SQL files (`V1__description.sql`, `V2__description.sql`) in
order, tracking execution in `flyway_schema_history`.

| Property | Flyway |
|----------|--------|
| Migration format | Plain SQL (or Java callbacks) |
| Rollback | Not supported |
| Mental model | Sequential versioned files |
| Dependency footprint | Light (`flyway-core` only) |
| Spring Boot integration | First-class (`spring.flyway.*`) |
| Multi-database support | Yes (dialect-aware DDL) |
| Barrier to entry | Low — plain SQL, no DSL |

#### Liquibase

Liquibase uses changesets identified by `id` + `author`, expressed in XML, YAML, JSON, or SQL.

| Property | Liquibase |
|----------|-----------|
| Migration format | XML / YAML / JSON / SQL |
| Rollback | Supported (explicit rollback blocks) |
| Mental model | Changeset DAG with author identity |
| Dependency footprint | Heavier (snakeyaml + transitive deps) |
| Spring Boot integration | First-class |
| Multi-database support | Yes (stronger abstraction) |
| Barrier to entry | Medium — changeset model requires learning |

### Why Flyway

1. **Additive-only evolution.** Schema changes add tables and columns; destructive DDL is
   avoided. Rollback support — Liquibase's main differentiator — is not a requirement: a
   deployment that needs to downgrade recreates the schema from scratch via a fresh Flyway run.

2. **SQL purity.** Plain SQL migrations are consistent with the no-JPA / no-DSL principle of
   this module. Any contributor who knows SQL can write a migration without learning a tool.

3. **Footprint.** `flyway-core` is a single self-contained JAR. Liquibase's transitive
   dependencies would widen the classpath of a module whose purpose is to stay lean.

4. **Contributor accessibility.** `V1__create_agent_directory.sql` is self-describing.
   Liquibase changesets with `id`, `author`, `preConditions`, and `context` blocks add
   cognitive overhead for occasional contributors.

5. **Spring Boot reuse.** The Spring Boot starter delegates to Spring Boot's native Flyway
   auto-configuration (`spring.flyway.*`) with zero additional wiring.

### Migration file placement

Each logical concern has its own Flyway configuration instance, with migrations under a
dedicated classpath location:

```
agenor-adapters-persistence/
└── src/main/resources/db/migration/
    ├── agenor-directory/         ← agent directory schema
    │   └── V1__create_agent_directory.sql
    └── agenor-hitl/              ← HITL schema (added with persistent HITL support)
        └── V1__create_hitl_requests.sql
```

Independent configuration instances allow directory and HITL migrations to be applied and
disabled selectively. `DirectorySchemaManager` runs only the `agenor-directory` location;
a future `HitlSchemaManager` runs only `agenor-hitl`.

---

## Schema Design

### Tables

```sql
-- V1__create_agent_directory.sql

CREATE TABLE agenor_agents (
    agent_id                VARCHAR(255)  PRIMARY KEY,
    agent_name              VARCHAR(255)  NOT NULL,
    agent_type              VARCHAR(255)  NOT NULL,
    status                  VARCHAR(50)   NOT NULL,
    node_id                 VARCHAR(255)  NOT NULL,
    endpoint_transport_type VARCHAR(100)  NOT NULL,
    endpoint_props          TEXT,                    -- JSON
    metadata                TEXT,                    -- JSON
    registered_at           TIMESTAMP     NOT NULL,
    last_seen               TIMESTAMP     NOT NULL
);

CREATE TABLE agenor_agent_capabilities (
    agent_id    VARCHAR(255)  NOT NULL REFERENCES agenor_agents(agent_id) ON DELETE CASCADE,
    capability  VARCHAR(255)  NOT NULL,
    PRIMARY KEY (agent_id, capability)
);

CREATE INDEX idx_agenor_agents_status ON agenor_agents(status);
CREATE INDEX idx_agenor_agents_type   ON agenor_agents(agent_type);
CREATE INDEX idx_agenor_agents_node   ON agenor_agents(node_id);
```

### Registration semantics: upsert

`agent_id` in the framework is a **stable logical identity**, not an ephemeral UUID. The
`Agent` interface Javadoc specifies: *"Recommended format: lowercase alphanumeric with hyphens
(e.g., `order-processor-1`)"*. The `BaseAgent(String agentId)` constructor and the
`@Agent` annotation value both reinforce this: agents are expected to carry the same
`agent_id` across restarts.

Consequence: `AgentRegistry.register()` must use **upsert semantics**, not a plain `INSERT`.
A plain `INSERT` would fail with a PK violation on any restart of an already-registered agent.

```sql
-- Postgres
INSERT INTO agenor_agents (agent_id, agent_name, agent_type, status, node_id,
                           endpoint_transport_type, endpoint_props, metadata,
                           registered_at, last_seen)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
ON CONFLICT (agent_id) DO UPDATE SET
    node_id                 = EXCLUDED.node_id,
    endpoint_transport_type = EXCLUDED.endpoint_transport_type,
    endpoint_props          = EXCLUDED.endpoint_props,
    status                  = EXCLUDED.status,
    last_seen               = EXCLUDED.last_seen;
    -- registered_at is intentionally NOT updated: it records first registration time
```

**SQL portability:**

| Database | Upsert syntax |
|----------|--------------|
| Postgres | `ON CONFLICT (agent_id) DO UPDATE SET ...` |
| MySQL / MariaDB | `ON DUPLICATE KEY UPDATE ...` |
| H2 | `MERGE INTO ... USING ... ON ...` or `ON CONFLICT` (H2 2.x supports both) |

`JdbcAgentRegistry` selects the upsert variant at construction time based on the JDBC URL
prefix (`jdbc:postgresql`, `jdbc:mysql`, `jdbc:h2`). The Flyway DDL itself is portable — only
the upsert DML differs per dialect.

**Singleton semantics:**

The PK constraint on `agent_id` encodes a deliberate invariant: **one active registration per
logical agent identity, across all nodes**. If node B registers `"payment-agent"` while node A
has an existing row for `"payment-agent"`, node B's upsert overwrites node A's `node_id` and
`endpoint`. From that moment, `AgentResolver.resolveEndpoint("payment-agent")` routes to node
B. Node A's instance of `payment-agent` becomes unreachable until it re-registers.

This is the correct behaviour for restart/migration scenarios. For horizontal scaling of the
same logical agent across multiple nodes simultaneously, callers must use distinct `agent_id`
values (e.g., `"payment-agent-1"`, `"payment-agent-2"`) and discover by type via
`AgentDiscovery.findByType`. A multi-endpoint resolver is out of scope.

### Design notes

- `agent_id` is a stable logical identity (see Registration semantics above) and the sole
  lookup key for `AgentResolver` — covered by the PK index, no additional index needed on the
  hot path.
- `AgentEndpoint` (from ADR-020) is stored as two columns: `endpoint_transport_type` (e.g.
  `"local"`, `"redis"`) and `endpoint_props` (JSON-serialised `Map<String,String>`).
  Reconstructed into an `AgentEndpoint` record on read. No JSONB-specific features are used
  so the schema works on Postgres, MySQL, and H2.
- `node_id` is a UUID generated once at `AgenorRuntime` startup. It identifies the owning JVM
  and is written into `AgentEndpoint.transportProps` for Redis-based point-to-point routing.
- `agenor_agent_capabilities` is normalised (not a JSON array) to allow
  `findByCapability(String)` to use an index scan rather than a JSON path expression.
- `endpoint_props` and `metadata` use `TEXT` (not `JSONB`) to preserve cross-database
  compatibility. Postgres users who need JSON indexing on these columns can apply a
  custom migration.
- `last_seen` is written on `register` and `updateStatus`. It is **not** updated by
  `AgentPresence.heartbeat` — the JDBC module does not implement heartbeat (see above).

---

## Implementation

### Classes

| Class | Interface(s) | Responsibility |
|-------|--------------|----------------|
| `JdbcAgentRegistry` | `AgentRegistry` | `register`, `unregister`, `updateStatus` |
| `JdbcAgentDiscovery` | `AgentDiscovery` | `findById`, `findByCapability`, `findByType`, `findAgents` |
| `JdbcAgentResolver` | `AgentResolver` | `resolveEndpoint` — single-row PK lookup |
| `JdbcDirectoryConfig` | — (record) | DataSource URL, pool size, schema location |
| `DirectorySchemaManager` | — | Runs Flyway on the `agenor-directory` location at startup |
| `JdbcHelper` | — | `PreparedStatement` execution, result mapping, shared by all three adapters |

Package root: `dev.agenor.adapters.persistence.directory`

### `JdbcHelper`

A thin internal utility — not public API — that wraps `DataSource.getConnection()`, handles
`SQLException → RuntimeException` wrapping, and provides typed result-set mappers for
`AgentDescriptor` and `AgentEndpoint`. Shared by all three adapter classes to avoid
duplicating connection-handling boilerplate.

### Multi-node behaviour

Two runtimes on the same database are fully independent writers. Each registers its own
agents with its own `node_id`. `AgentResolver.resolveEndpoint` returns the `AgentEndpoint`
stored at registration time — if an agent is local to node A, node B resolves it to node A's
transport endpoint and routes accordingly (via Redis transport or A2A, depending on what is
configured).

There is no distributed lock on `register` or `updateStatus`. Upsert is atomic at the
database level (row-level lock for the duration of the statement); no application-level
coordination is required. The singleton constraint (one row per `agent_id`) is enforced by
the PK and the upsert: whichever node registers last owns the routing entry for that identity.

### Observability

OTel spans emitted via `AgenorTelemetry` (ADR-019):

| Operation | Span name | Key attributes |
|-----------|-----------|----------------|
| `AgentRegistry.register` | `directory.register` | `agent.id`, `agent.type` |
| `AgentRegistry.updateStatus` | `directory.update_status` | `agent.id`, `agent.status` |
| `AgentResolver.resolveEndpoint` | `directory.resolve` | `agent.id`, `endpoint.type` |
| `AgentDiscovery.findByCapability` | `directory.find` | `query.capability` |
| `AgentDiscovery.findAgents` | `directory.find` | `query.type`, `page.size` |

### Testing

| Test type | Target | Tool |
|-----------|--------|------|
| Unit | `JdbcAgentRegistry`, `JdbcAgentDiscovery`, `JdbcAgentResolver` | H2 in-process |
| Integration | Full Postgres behaviour, multi-node scenario | Testcontainers Postgres |
| Integration | MySQL cross-DB compatibility | Testcontainers MySQL |
| Contract | Reuse `AgentRegistry`, `AgentDiscovery`, `AgentResolver` contract suites from ADR-020 | — |
| Classpath | Consumer without `agenor-adapters-persistence` builds and uses `InMemoryAgentDirectory` | Maven Invoker plugin |

Integration tests are gated by `-Dintegration.tests.enabled=true`, consistent with the
Redis adapter convention established in ADR-021.

---

## Consequences

**Positive:**

- Agent registrations survive JVM restarts; multiple nodes share a consistent directory view.
- `AgentResolver` latency is bounded by a single indexed PK lookup — predictable under load.
- Capability-based discovery (`findByCapability`) uses a normalised table with an implicit PK
  index; no full-table scan or JSON path evaluation.
- Pure JDBC keeps the module framework-agnostic and usable without Spring.
- The contract test suites from ADR-020 are reused unchanged, proving semantic equivalence
  with `InMemoryAgentDirectory` for the three implemented capabilities.

**Negative / trade-offs:**

- `AgentPresence` is not provided. Single-node deployments fall back to in-memory presence;
  multi-node liveness requires a dedicated presence backend (out of scope).
- `endpoint_props` and `metadata` as `TEXT` columns lose Postgres JSONB indexing. Users who
  need it can apply a custom migration; the default schema favours cross-database portability.
- The singleton constraint (one registration per `agent_id`) means horizontal scaling of the
  same logical agent across multiple nodes simultaneously requires distinct `agent_id` values.
  This is a documented constraint, not a limitation to be worked around silently.

---

## Alternatives Considered

**Use Spring Data JDBC.**  
Rejected: introduces Spring Data Commons + Spring Context as hard compile dependencies,
coupling the module to the Spring ecosystem. The module must remain usable outside Spring.

**Use jOOQ for type-safe queries.**  
Rejected: requires a code-generation step and a significant compile-time dependency for a
small, stable query surface. `PreparedStatement` is sufficient and removes the code-gen step
from contributor setup.

**Use Liquibase instead of Flyway.**  
Rejected: Flyway's sequential plain-SQL model covers the additive-only schema evolution of
this module. Liquibase's rollback support and changeset DSL are not required, and its heavier
dependency footprint contradicts the lean-classpath goal of the module.

**Use composite PK `(agent_id, node_id)` to allow multiple nodes to register the same logical agent simultaneously.**  
Rejected: `AgentResolver.resolveEndpoint(agentId)` would return multiple
endpoints and require tie-breaking logic (random selection, round-robin, liveness check).
This is load-balancing / multi-endpoint routing — a concern out of scope here, alongside
clustering and leader election. The PK on `agent_id` alone keeps the resolver
trivial (single-row PK lookup) and makes routing behaviour predictable.

**Implement `AgentPresence` over JDBC with batched updates.**  
Rejected: batching reduces write frequency but does not eliminate WAL pressure, autovacuum
churn, or the lock contention that makes relational stores a poor fit for high-frequency
liveness signals. Presence semantics are also fundamentally different from registry
semantics (TTL-based vs explicit write), so conflating them in one backend leads to
accidental coupling.

---

## Related ADRs

- ADR-001: Virtual threads — all JDBC operations run on virtual threads; blocking calls are safe
- ADR-002: Interface-first architecture — module implements only the capability subset it supports
- ADR-004: Progressive complexity — in-memory directory remains the default; JDBC is opt-in
- ADR-019: OpenTelemetry instrumentation — span taxonomy for directory operations
- ADR-020: Core API refactor — `AgentRegistry`, `AgentDiscovery`, `AgentResolver`, `AgentPresence`
  are the interfaces this ADR reasons about; contract test suites are reused from ADR-020
- ADR-022: Module split — placement rationale for `agenor-adapters-persistence`
- ADR-028: Agent Presence — amends this ADR's presence exclusion in scope; reuses this
  ADR's schema unchanged, adding no table, column or migration

---

## Amendment — 2026-08-19: `AgentPresence` over JDBC, superseded by ADR-028

**Scope: the section "Why `AgentPresence` is not implemented" only.** Every other decision in
this ADR — the three implemented capabilities, the schema, the pure-JDBC data access strategy,
the rejection of multi-endpoint routing — is untouched and remains in force. This ADR's Status
stays `Accepted`; it is not replaced.

**Superseded**: the conclusion that the JDBC module will not implement `AgentPresence`. ADR-028
Phase A implements it, opt-in and at a coarse cadence.

**Corrected**, because a later reader would otherwise take them as descriptions of the code:

- "called by every agent on a regular interval (default: every 10 seconds)", and the 10 and
  100 writes/second figures derived from it, describe a mechanism that was never built. At the
  time of writing, `AgentPresence.heartbeat` had exactly one production call site in the whole
  repository — `CompositeAgentDirectory:111-113`, a pure delegation — and nothing called it on
  any schedule. The arithmetic is right for a 10-second cadence; the cadence was hypothetical.
- "Attempting to configure `agenor.directory.presence: jdbc` yields a clear startup error
  (`UnsupportedCapabilityException`)" is not true. No such exception type exists and
  `agenor.directory.presence` was never a property the starter read, so setting it did nothing.

The engineering judgement underneath — that a relational store is a poor fit for
*high-frequency* liveness — stands. ADR-028 bounds it to the frequency it was actually about,
recommends a 15–30 second cadence, and makes the heartbeat driver opt-in precisely so that no
existing deployment starts writing without asking.

---

## Amendment — 2026-10-16: one history table per schema

**Scope: "Migration file placement", and the line under "Flyway" that names
`flyway_schema_history`.** Everything else stands.

The section promised independent configuration instances for the directory and HITL. They were
independent in location only. Both recorded themselves in Flyway's default history table, and
both have a `V1`. On one database, which the starter's HITL URL fallback produces by default,
whichever migrated second failed validation with a checksum mismatch for version 1. Running the
`repair` that Flyway suggests made HITL report success without creating its table. Found by
building on 0.37.0 from outside, then confirmed on PostgreSQL and H2.

**Decided**: each schema keeps its own history table, `agenor_directory_schema_history` and
`agenor_hitl_schema_history` (`SchemaMigrations`). The default table is left to the application.
When a schema's history table does not exist yet, the baseline is chosen from its own marker
table rather than from whether the database is empty. If the marker exists, the baseline is 1:
the database was migrated by 0.37.0, which had only `V1`. Otherwise it is 0, so `V1` runs next to
any other tables. The default baseline of 1 had skipped the directory's `V1` silently on any
database that already held a table.

The SQL scripts are unchanged. Making them idempotent would have changed their checksums and
needed `CREATE INDEX IF NOT EXISTS`, which MySQL does not have.

---

## Amendment — 2026-10-16: the MySQL integration test exists, and MySQL needed `flyway-mysql`

**Scope: "Testing", the MySQL row.** That test was planned but never written. The module said it
supported MySQL while shipping Flyway's PostgreSQL support only. On MySQL 8.4 both schemas failed
with `Unsupported Database`, so neither the directory nor HITL could start. The SQL was portable
all along.

`flyway-mysql` is now an `optional` dependency, like the MySQL driver. Consumers on MySQL declare
both. `JdbcPersistenceMySqlIT` and `SharedDatabaseMigrationMySqlIT` cover the row. MariaDB remains
untested.

---

## Amendment — 2026-10-19: the migrations move out of `db/migration`, and the starter migrates after Spring Boot

**Scope: "Migration file placement".** Everything else stands.

The tree that section draws put both schemas under `db/migration/`. That is Spring Boot's
default Flyway location, and Boot scans it recursively. An application using the starter
with Flyway of its own found Agenor's two `V1`s next to its own `V1`, and failed to start with
`Found more than one migration with version 1`. The migrations now live in
`db/agenor/directory/` and `db/agenor/hitl/`. The files are unchanged, so their checksums and
script names still match the history of existing databases. A caller that still passes a
`db/migration/agenor-*` location is moved to the new one with a warning until `0.43.0`. Without
that, Flyway would resolve the old location to nothing and create no tables, with no error.

The one-history-table amendment above made a second problem visible. The starter created both
schemas while building its beans, before Boot's `flywayInitializer` ran. Boot then found a
non-empty schema with no history table of its own and refused to migrate. The starter's JDBC
beans are now `@DependsOnDatabaseInitialization`, so the application's Flyway always runs first.
Agenor's baseline is chosen from its own marker tables, so it does not care what is already
there. Both problems were found by building on 0.37.0 from outside, and confirmed against the
0.38.0 snapshot.

## Amendment — 2026-12-05: an old migration location is refused

**Scope: the old-location fallback of the 2026-10-19 amendment.** Everything else stands.

At `0.43.0` the fallback ends as scheduled, but not by being deleted. Deleting it would bring
back the failure it existed for: Flyway resolves `db/migration/agenor-*` to nothing and creates
no tables, with no error. A caller that still passes an old location now gets an
`IllegalArgumentException` naming the new one, before anything migrates.
