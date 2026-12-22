# ADR 0026: Idempotency keys in a hash index

Status: withdrawn 2026-12-22, the primary key is back · Date: 2026-12-20 · Amends [ADR 0006](0006-gateway-idempotency-outbox-and-waiting.md): how a key is kept unique

**Context.** Every accepted transfer takes its key in `transfer_keys` (ADR 0006), kept for the idempotency window
([ADR 0022](0022-partitions-and-retention.md)): about 10 million random UUIDs at production load. Their primary-key
B-tree was 383 MB, against 512 MB of `shared_buffers` for the whole bank on one 12 GB server; with 1,024 MB since
2026-12-20 it still took 426 MiB, 42 % of them. Random keys reach every page of it: all of it competes with the other
tables for the buffers, each checkpoint finds nearly all of it dirty and writes it again, and the first change of a
page after a checkpoint puts the whole page into the WAL, which every commit of the bank waits to flush.

**Decision.** The key is unique through `EXCLUDE USING hash (transfer_id WITH =)` instead of the primary key: 256 MB
for the same 10 million keys; at 1.08 million keys on a local cluster, 44 MB with 33 MiB of it in the buffers against
53 MB and 52 MiB. Postgres allows no `ON CONFLICT … DO UPDATE` on an exclusion constraint, so accepting a batch first
deletes its keys older than the window, then inserts with `ON CONFLICT DO NOTHING`, in one transaction and in key order
as before. The migration swaps the constraints in one statement; on 10 million keys under load on a local
cluster it held the table's lock for 21.1 s, during which accepting waits. So it is applied before the merge, by
`infra/server/gateway-migrate.sh`, in an announced maintenance window with the load generator stopped: a release
check judges a deploy by the load, and without load it judges nothing. The running gateway's code works on the new
schema unchanged; the generator is started again, and Flux deploys the new gateway under load as usual, its Flyway
finding the schema up to date.

**Consequences.** A third less memory, checkpoint writes and full-page WAL for the keys; the gateway's WAL fell by
a fifth on a local cluster. A second row for a key fails with `23P01` instead of `23505`; both
are integrity violations, which the batcher already writes again one by one (ADR 0019). Two batches at the edge of the
window, where a key has expired for one and not for the other, can still deadlock between the delete and the insert,
which key order does not prevent: Postgres fails one of them with `40P01`, and the batcher writes that batch once
more; a second deadlock in a row fails the batch. A hash index serves only equality: keys are looked up by id alone,
and the cleanup goes by `accepted_at`, which keeps its B-tree.

**Alternatives.** Keep the B-tree and give Postgres more memory: done as well (`shared_buffers` 1,024 MB, 2026-12-20);
it keeps the B-tree cached but writes it as much. Partition the keys by time: a lookup by id alone would read every
partition. Revisit: return to the primary key once writing the WAL no longer holds commits up (a faster disk).

**Withdrawn, 2026-12-22.** After 17 hours in production the hash index took 388 MB for 8.6 million keys, no less than
the B-tree's 383 MB: the memory it was chosen for was not saved. The new primary key's index is built with
`CREATE UNIQUE INDEX CONCURRENTLY` while the bank works, and the migration only swaps the constraints, so it needs no
maintenance window. A database without that index builds it inside the migration, under the lock.
