# ADR 0005: Service boundaries

Status: accepted · Date: 2026-10-07

**Context.** The system should read like a small bank, each part scaling on its own axis, with the
load generator outside the bank. **Decision**: one PostgreSQL with a schema and role per service;
Kafka (`transfers`, `transfer-results`) and, outside the money flow, HTTP under `/internal`.

| Service | Owns | Scales by |
|---|---|---|
| `gateway` | Client-facing transfer API, idempotency at the edge, outbox to Kafka, result status | Replicas; the outbox publisher is safe to run concurrently |
| `ledger-service` | Double-entry postings, journal, reconciliation, result events | Replicas up to the number of partitions; beyond that PostgreSQL is the limit |
| `control` (planned) | Runs, sessions, invite tokens, UI, crashes every ledger instance mid-run | One replica is enough |
| `generator` | Plays the bank's clients against the gateway's client-facing API | Replicas, each producing a share of the target rate |

**Consequences.** Accounts and journal share one transaction, the guarantee; sharding by account
range is the next step beyond one PostgreSQL (not built). Reconciliation needs one snapshot, so it
stays in the ledger. The generator knows only `gateway/openapi.json` (ADR 0011), or the demo would
prove nothing about the gateway.
