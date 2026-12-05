# ADR 0019: Batched writes, one result writer, load shedding

Status: accepted · Date: 2026-11-05

## Context

Each transfer cost several transactions; on six cores commits set the limit, and batching one stage
only moved the queue to the next. Above its limit the gateway took requests until open submissions
(about 120 KB each) filled its heap.

## Decision

- **The ledger posts a poll in one transaction** (`max.poll.records`, 100): senders locked in key
  order, recorded transfers looked up after the lock, each transfer the outcome it would have alone.
  A failure retries the poll; the idempotency key prevents double posting (ADR 0003, ADR 0018).
- **The gateway records a poll of results in one `UPDATE … FROM unnest`**, never moving a final row.
- **Only the recorder writes results**: a second writer and the batch waited for each other. A woken
  request rereads up to `gateway.wait-read.max-reads` (5) times, pauses doubling from
  `gateway.wait-read.first-pause` (25 ms), else 202.
- **Submissions are accepted in batches**: `gateway.accept.writers` (2) each take what gathered, up
  to `gateway.accept.batch-size` (200). A batch takes period locks in one order (ADR 0009) and inserts
  in key order (opposite orders deadlocked); each request gets its own answer. Only refused data is
  retried row by row; after `gateway.accept.answer-timeout` (5 s) the answer is 5xx.
- **Overload is shed at the edge**: beyond `gateway.inflight.max-concurrent` (2000) open submissions
  `503 busy` at once, below Tomcat's 3500 connections; the insert bound (ADR 0006) sits inside.

## Consequences

Commits stop setting the limit; `max.poll.records` trades throughput for sender lock time. The
client contract is unchanged. The open-submission limit sizes the heap: 1500 open in a database
stall took it from about 180 to 650 MB, about 0.3 MB each.
