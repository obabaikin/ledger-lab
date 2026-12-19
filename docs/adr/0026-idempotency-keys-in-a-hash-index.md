# ADR 0026: Idempotency keys in a hash index

Status: accepted · Date: 2026-12-19 · Amends [ADR 0006](0006-gateway-idempotency-outbox-and-waiting.md): how a key is kept unique

**Context.** Every accepted transfer takes its key in `transfer_keys` (ADR 0006), kept for the idempotency window
([ADR 0022](0022-partitions-and-retention.md)): about 10 million random UUIDs at production load. Their primary-key
B-tree was 383 MB, against 512 MB of `shared_buffers` for the whole bank on one 12 GB server. Random keys reach every
page of it, so all of it competes with the other tables for the buffers.

**Decision.** The key is unique through `EXCLUDE USING hash (transfer_id WITH =)` instead of the primary key: 256 MB
for the same 10 million keys. Postgres allows no `ON CONFLICT … DO UPDATE` on an exclusion constraint, so accepting a
batch first deletes its keys older than the window, then inserts with `ON CONFLICT DO NOTHING`, in one transaction and
in key order as before. The migration swaps the constraints in one statement; on 10 million keys under load on a local
cluster it held the table's lock for 21.1 s, during which accepting waits.

**Consequences.** A third less memory for the keys. A second row for a key fails with `23P01` instead of `23505`; both
are integrity violations, which the batcher already writes again one by one (ADR 0019). A hash index serves only
equality: keys are looked up by id alone, and the cleanup goes by `accepted_at`, which keeps its B-tree.

**Alternatives.** Keep the B-tree and give Postgres more memory: the server has none to spare (sum of limits in the
operations guide). Partition the keys by time: a lookup by id alone would read every partition. Revisit: return to
the primary key once the server has memory for the B-tree in `shared_buffers`.
