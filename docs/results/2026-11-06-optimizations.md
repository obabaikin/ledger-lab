# From about 200 to about 1600 transfers per second (2026-11-06)

What limited the bank on one node, how it was found, what changed and what was rejected; the October version and the
current one measured side by side on the same server. The October limit: [server baseline](2026-10-23-server-baseline.md);
the decisions: [ADR 0018](../adr/0018-deferred-credits.md), [ADR 0019](../adr/0019-batched-writes-one-result-writer-load-shedding.md).

## Result

| | October version (`1082fb7`) | Current version (`453a540`) |
|---|---|---|
| Steps of 30 s without a refusal | below 300 TPS | up to 1600 TPS (two staircases of three) |
| Client p99 at 800 TPS | 69–93 s | 0.35–0.66 s |
| Accepted, not yet booked, at the end of 800 TPS | 25,030–42,931 | 127–162 |
| Where it breaks | 300–400 TPS | 2000 TPS: everything taken, but the bank falls behind |
| Reconciliation | every run `BALANCED` | every run `BALANCED` |

## Method

Both versions in turn on the baseline's node (6 vCPU, 12 GB, k3s, the bank and the load generator). A **staircase**:
one run of 30 s per step, the rate rising, after a warm-up; three staircases per version, every run reconciled. Not
the October method (two runs of 120 s per rate): the numbers compare the versions with each other. The current version
ran with a larger gateway (1568 MiB, G1, 40 connections) and 750 MiB per ledger instance.

## 200 to 800 transfers per second

`503 busy` per step, three staircases (run 1 / 2 / 3), and client p99:

| TPS | October: 503 | Current: 503 | October: p99 | Current: p99 |
|---|---|---|---|---|
| 200 | 25 / 0 / 4 | 0 / 0 / 0 | 30 / 0.32 / 2.3 s | 1.0 / 0.22 / 0.45 s |
| 300 | 47 / 5,651 / 0 | 0 / 0 / 0 | 169 / 179 / 75 s | 0.33 / 0.37 / 0.24 s |
| 400 | 310 / 9,823 / 5,711 | 0 / 0 / 0 | 166 / 172 / 162 s | 0.35 / 0.24 / 0.32 s |
| 500 | 5,864 / 9,712 / 8,412 | 0 / 0 / 0 | 148 / 149 / 157 s | 0.28 / 0.42 / 0.24 s |
| 600 | 9,723 / 10,860 / 11,274 | 0 / 0 / 0 | 131 / 122 / 136 s | 0.59 / 0.30 / 0.80 s |
| 700 | 11,009 / 9,712 / 11,258 | 0 / 0 / 0 | 104 / 96 / 115 s | 0.51 / 0.52 / 0.31 s |
| 800 | 10,533 / 10,790 / 10,769 | 0 / 0 / 0 | 81 / 69 / 93 s | 0.66 / 0.35 / 0.45 s |

## 1000 to 1600 transfers per second (current version)

| Insert admission | 1000 TPS | 1200 TPS | 1400 TPS | 1600 TPS |
|---|---|---|---|---|
| 200: `503` per run | 0 / 107 / 4 | 0 / 0 / 28 | 5,859 / 5,558 / 4,600 | 7,447 / 8,502 / 7,118 |
| 1000: `503` per run | 0 / 0 / 0 | 0 / 0 / 0 | 0 / 0 / 0 | 0 / 0 / about 1,300 |
| 1000: client p99, runs 1 and 2 | 1.3 s / 0.68 s | 0.57 s / 0.78 s | 1.3 s / 0.84 s | 1.4 s / 1.8 s |

At 2000 one run took 58,408 transfers, `BALANCED`, but the gateway-to-ledger p99 rose from 0.4 s to 8.2 s.

## How the bottlenecks were found

1. **Estimate first.** One `fdatasync` on the server's disk takes about 554 µs, so the write-ahead log flushes at most
   about 1,800 times a second; at three commits per transfer that caps the bank near 600 TPS. The fix had to cut
   commits per transfer.
2. **Where the time goes:** each staircase splits a transfer's latency by stage; the stage that grows first is next.
3. **What it waits for:** `pg_stat_activity` sampled twice a second, lock holders from `pg_blocking_pids`.
4. **CPU and memory:** `pidstat`, Java Flight Recorder, heap dumps, the services' metrics.
5. **Each fix in a probe branch**, measured alone and together; the kept ones were rewritten cleanly into the main line.

Not every estimate held: load shedding was expected to cap the gateway near 1400 TPS, and it took about 1600.

## What changed

- **Batched writes:** one Kafka poll is one ledger transaction, one poll of results one gateway update. The ledger's
  share of waits on the write-ahead log fell from 47 % to 6–10 %.
- **Deferred credits:** a batch locks only its senders; credits wait in a table until one applier adds them. Money
  reaches the receiver after p50 0.15 s, p99 0.65 s ([ADR 0018](../adr/0018-deferred-credits.md)).
- **One writer of a result:** gateway row-lock waits fell from 29–40 % to 1–18 %.
- **Batched acceptance** in the gateway, keys locked in one order to avoid deadlocks.
- **G1 and a larger heap for the gateway:** GC time from 30 % to 12 %, pauses from 0.57 s to 0.16 s.
- **Overload shed at the edge:** every overload series of the probe had ended in an `OutOfMemoryError` (about 120 KB
  per open submission). Now at most 1500 submissions are open, past which a request gets `503 busy` at once; no
  `OutOfMemoryError` since.
- **Connections:** at 1600 TPS no request waited for one; at most 13 of the gateway's 40 in use.

## Tried and rejected

- **18 Kafka partitions instead of 6:** the limit fell from 400–500 to below 300; more consumers met on the same accounts.
- **Group commit** (`commit_delay`): no clear gain, worse with eager settings.
- **Deferring only the busiest receivers' credits:** worse than deferring none; only deferring every credit kept up.
- **G1 for every service:** 77 collector threads on 6 cores, a gateway pause of 9.9 s, three pods restarted by liveness
  checks. A collector is chosen for the node, not for each service alone.

## Where the limit is now

The gateway spends 53–66 % of its waits flushing the write-ahead log, the ledger about a fifth on row locks; the
generator on the same node does not offer much more than 2000. Not measured: sustained rates by the October method and
the share of each change.
