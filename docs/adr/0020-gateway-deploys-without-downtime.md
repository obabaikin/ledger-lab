# ADR 0020: The gateway deploys without downtime

Status: accepted · Date: 2026-11-08 · Partly superseded by [ADR 0024](0024-deploys-without-a-maintenance-window.md):
the other services no longer stop on a deploy

**Context.** A deploy stopped every service for up to a minute. The gateway goes first: its client API is stable.
Measurements: [results](../results/2026-11-08-zero-downtime-deploy.md).

**Decision.**
- **The new pod serves before the old one stops** (one surge pod, none unavailable). The old pod waits 5 s for the
  Service to drop it, answers what it holds (at most 10 s), stops its Kafka listeners last, and is gone within 40 s.
- **Two gateways at once are safe** by ADR 0006 (one row per key, one publisher per row, one recorder per partition);
  a test runs two instances on the same containers.
- **Resources for the swap**: Postgres 150 connections; two ledger instances, not three (a third used about 120m CPU
  at 1300 TPS); each heap is its memory less a fixed reserve (gateway 550 MiB, generator 450 MiB) with two malloc
  arenas, as a share-based heap left a 1024Mi pod 25 MiB off-heap and was OOM-killed.

**Considered: two gateways all the time.** It would survive a crash, but on one node the second replica took about a
core, and CPU is the limit from about 1300 TPS. Revisit with a second node.

**Consequences.** A crash of the one gateway still stops submissions until it restarts; a deploy does not.
