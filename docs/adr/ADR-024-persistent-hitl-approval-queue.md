# ADR-024: Persistent HITL Approval Queue (JDBC)

**Status**: Accepted  
**Date**: 2026-05-22  
**Authors**: Project Team  
**References**: ADR-001 (Virtual Threads), ADR-004 (Progressive Complexity),
ADR-015 (Human-In-The-Loop Checkpoint), ADR-022 (`agenor-adapters-persistence` Module Split),
ADR-023 (Persistent Agent Directory with JDBC)

---

## Context

`InMemoryApprovalGate` loses all pending approval requests on JVM restart. For production HITL
workflows with human-scale timeouts (minutes, hours, days), this is unacceptable: a restart
mid-approval silently discards the pending request and the submitting agent either blocks
forever or times out without a trace.

The `agenor-adapters-persistence` module introduced for ADR-023 already provides Hikari,
Flyway, and a Postgres/H2-compatible JDBC stack. Extending this module with a persistent
`ApprovalGate` implementation requires no new Maven artifact and no new infrastructure
dependency.

---

## Decision

### `JdbcApprovalGate`

A new class `dev.agenor.adapters.persistence.hitl.JdbcApprovalGate` implements `ApprovalGate`.

**`requestApproval(ApprovalRequest request)`**:
1. INSERT a row into `agenor_hitl_requests` with `status = PENDING`.
2. Register a `CompletableFuture<ApprovalDecision>` in an in-memory `ConcurrentHashMap` keyed
   by `requestId` — this future lives only in the JVM that submitted the request.
3. Schedule a timeout callback (virtual thread, ADR-001) that marks the row `EXPIRED` and
   completes the future exceptionally with `ApprovalTimeoutException` if no decision arrives.
4. Return the future.

**`submit(String requestId, ApprovalDecision decision)`**:
1. UPDATE the row: set `status`, `decision_type`, `decision_data`, `decided_at`.
2. If a local future is registered: complete it with the decision.
3. If Postgres is detected (JDBC URL contains `postgresql`): emit
   `NOTIFY agenor_hitl, '<requestId>:<decisionJson>'` so other JVMs listening on this
   channel can complete their local futures.

**`getPendingRequests()`**:
Returns a list of `ApprovalRequest` rows with `status = PENDING` and `expires_at > NOW()`.
This query spans all JVMs — a dashboard on any node sees every pending request.

**Startup recovery** (`recoverExpired()`):
On gate construction, scan `PENDING` rows with `expires_at <= NOW()` and mark them `EXPIRED`.
Rows from dead nodes that have not yet expired are left untouched until their natural expiry —
their `CompletableFuture` is gone, but the audit record is preserved.

### Schema

```sql
CREATE TABLE agenor_hitl_requests (
    request_id      VARCHAR(255) NOT NULL,
    agent_id        VARCHAR(255) NOT NULL,
    action          VARCHAR(255) NOT NULL,
    payload         TEXT,
    metadata        TEXT,
    created_at      TIMESTAMP    NOT NULL,
    expires_at      TIMESTAMP    NOT NULL,
    status          VARCHAR(50)  NOT NULL,  -- PENDING | APPROVED | REJECTED | MODIFIED | EXPIRED
    decision_type   VARCHAR(50),
    decision_data   TEXT,
    decided_at      TIMESTAMP,
    decided_by      VARCHAR(255),
    CONSTRAINT pk_agenor_hitl_requests PRIMARY KEY (request_id)
);
```

Managed by a new Flyway migration location: `classpath:db/migration/agenor-hitl`.

### Cross-node propagation (Postgres-only, optional)

`PostgresNotificationListener` opens a dedicated non-pooled `Connection`, executes
`LISTEN agenor_hitl`, and runs a poll loop on a virtual thread. When a `NOTIFY` arrives,
it parses the payload as `requestId:decisionJson`, looks up the local future map, and
completes the future if present. This is a best-effort delivery: if the originating JVM
restarts before the decision is submitted by another node, the new JVM finds the row via
`getPendingRequests()` but has no local future to complete.

For non-Postgres databases the listener is not started; cross-node propagation requires
explicit polling via `getPendingRequests()` + re-submission.

### Module placement

`JdbcApprovalGate` lives in `agenor-adapters-persistence` (package
`dev.agenor.adapters.persistence.hitl`), reusing the Hikari/Flyway/JDBC infrastructure
already present. No pom.xml change is needed.

### `AgenorRuntime` builder

A new `approvalGate(ApprovalGate gate)` setter is added to `AgenorRuntime.Builder`. The
default (`InMemoryApprovalGate`) is used when no gate is provided.

### Spring Boot starter

A new `JdbcHitlConfiguration` inner class in `AgenorAutoConfiguration` activates when:
- `dev.agenor.adapters.persistence.hitl.JdbcApprovalGate` is on the classpath
- `agenor.hitl.provider=jdbc` is set

YAML:
```yaml
agenor:
  hitl:
    provider: jdbc        # default: inmemory
    jdbc:
      url: jdbc:postgresql://localhost:5432/mydb  # reuses directory.jdbc.url if set
```

The `JdbcApprovalGate` bean is exposed as `ApprovalGate` and wired into `AgenorRuntime` via
the new builder setter.

---

## Consequences

### Positive

- Pending approvals survive JVM restarts and are visible from any node via `getPendingRequests()`.
- Expired-on-restart rows are reconciled automatically, producing clean audit entries.
- The implementation reuses the existing Hikari/Flyway stack — zero new Maven dependencies.
- `InMemoryApprovalGate` remains the default; existing users see no change.
- Cross-node decision propagation is available for Postgres without external coordination.

### Negative / trade-offs

- The `CompletableFuture` lives only in the submitting JVM. A node crash before a decision
  arrives means the future is lost — the decision can still be submitted from any node and
  recorded in the DB, but the original agent will not receive it after restart. This is
  documented as a known constraint; full event-sourced replay is out of scope.
- Polling `getPendingRequests()` on non-Postgres databases is the only cross-node synchronisation
  mechanism; pull-based, not push-based.

### Out of scope

- Full event-sourced HITL replay (agent re-registers future after restart via persistent request ID)
- Consul / NATS / Kafka-based HITL propagation
- Distributed timeout coordination (currently each JVM sets its own local timeout)

---

## Amendment — 2026-11-30: nothing polls, and polling could not carry a decision

**Status**: Accepted. Corrects the last paragraph of *Cross-node propagation* and the second
*Negative / trade-offs* bullet; the design stands.

### What is so

**Without Postgres there is no cross-node propagation, by polling or otherwise.** Both sentences
named polling `getPendingRequests()` as the mechanism for non-Postgres databases. Nothing in the
tree polls it, and no caller could use it that way: it returns only rows still `PENDING`, so a
request drops out of it at the moment it is decided, and the decision is never in what it
returns. Re-submitting does not help either, since `submit` ignores a row that is no longer
`PENDING`. A decision reaches a waiting future only when it is submitted on the JVM that holds
it, or arrives there through Postgres `NOTIFY`. `docs/hitl-persistence.md` was corrected for the
same claim at `b093ff1`.

What a decision nobody waits for leaves behind is unchanged: the row says `APPROVED`, `REJECTED`
or `MODIFIED`, and nothing acts on it. Without `NOTIFY`, `submit` logs that at WARN, because the
local future is the only way a decision could travel. With `NOTIFY` it logs at DEBUG, because
`NOTIFY` is not acknowledged and the future may be on another node: the gate cannot tell a
delivered decision from one no node was waiting for.

### What is not decided here

Whether the gate should record delivery (for instance a column written when a future completes),
which would make an undelivered decision visible in the table on either transport. Recovering
decided requests after a restart stays with the application, as *Out of scope* says; the
`agenor-example-helpdesk` application does it from the request's own action and payload.
