# ADR 0003: Idempotent consumer that never skips a transfer

Status: accepted · Date: 2026-10-07 · Updated: 2026-11-05

**Context.** Kafka redelivers after a crash or rebalance; Spring Kafka's default handler retries a
failing record ten times, then skips it.

**Decision.** The ledger service, not the listener, owns the guard `(run_id, transfer_id)`: after
the batch locks its senders, logged transfers are looked up and rows go in with `ON CONFLICT DO
NOTHING`, so a race after a rebalance is safe too. Each poll is one transaction, offsets committed
after it (ADR 0019). Errors retry forever with a short back-off (a stalled ledger is acceptable, a
dropped transfer is not); only unparseable messages are logged and skipped.

**Consequences.** Duplicates show as `ledger.transfers{outcome="duplicate"}`, the chaos test's
evidence of redelivery. A persistent failure blocks the partition, visible as lag; no dead-letter
topic. The ledger must reject in code all the database would refuse (e.g. a non-positive amount):
a missing check is a stalled partition, not a 400.
