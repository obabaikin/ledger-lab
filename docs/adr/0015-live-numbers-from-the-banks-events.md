# ADR 0015: Live numbers from the bank's events, pods from Prometheus

Status: accepted · Date: 2026-10-13

## Context

The page shows a run live. Services run as replicas, any instance may die, final numbers must be
exact regardless, and the bank's databases must not answer statistics every second.

## Decision

- **`reporting` projects the bank's events** from `transfers` and `transfer-results`, in its own
  group and schema; gateway and ledger are unchanged. One row per `transferId`, command and result
  each upserting their own columns, so redelivery and any order are harmless; offsets are committed
  after the database; concurrent writers lock in `transferId` order.
- **One snapshot per read.** `GET /internal/runs/{runId}/stats` reads totals, rejections, posted
  amount, p50/p99 bank latency (`processedAt − acceptedAt`, `percentile_cont`) and a per-second
  series by event time in one repeatable-read transaction.
- **Clients from the generator, pods from Prometheus**: `up`, partitions held, and
  `ledger_duplicates_total{run}` (shown as "at least N", not in the verdict). Control keeps the last
  value of an unreadable source.
- **Final means caught up with the books**: control waits up to 60 s (past Kafka's 45 s session
  timeout) until the projection's counts equal the books'. The report keeps `projectionMatchesBooks`
  and `notes`, which never change the verdict.

## Considered and rejected

- **Business numbers from Prometheus counters** (built, measured, replaced): after `kill -9` of the
  gateway at 100 TPS the series stayed 31 of 2892 short for good while the books were `BALANCED`.
- **A statistics table in the booking transaction**: a hot row in every booking. **`count(*)` every
  second in the bank's databases**: loads the databases that book.
- **The projection inside control**: the events are the bank's internal contract. **"Consumer lag
  is 0" as final**: says nothing about unpublished outbox rows.
- **Clients' counts against the projection**: client reconciliation matches every transfer already.

## Consequences

Live numbers are a lower bound until the drain; bank latency mixes gateway and ledger clocks; a
killed reporting instance delays the report up to 60 s; debits equal credits in the projection by
construction, so the proof stays the ledger's reconciliation.
