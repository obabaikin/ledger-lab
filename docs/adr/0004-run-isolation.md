# ADR 0004: Logical isolation of runs

Status: superseded by [ADR 0021](0021-one-bank-around-the-clock.md) · Date: 2026-10-07 · Superseded: 2026-11-15

**Context.** The demo is public; two concurrent runs on the same accounts would fail each other's
reconciliation.

**Decision.** Every run has a `run_id`; accounts, transfers and journal rows carry it in composite
primary keys, the Kafka key is `run_id:from_account`, reconciliation is per run. Runs share the
database, topic and consumer, so they compete for CPU and I/O.

**Consequences.** Runs are independent in correctness, not performance; deleting a run cascades.
After a pod kill every active run must reconcile, which makes the chaos test stronger.
