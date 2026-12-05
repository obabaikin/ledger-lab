# Server baseline: how much load one node takes (2026-10-23)

Measured on the live server through the public API, the bank's own report and Prometheus.

**Node:** one VPS, 6 vCPU (AMD EPYC, 2.0 GHz), 11,960 MB RAM, k3s, the whole bank (3 ledger instances) and the load
generator on it. **Disk** (`fio`, random 4k writes with an `fsync` each): 536 IOPS, `fsync` p50 1.4 ms, p99 7.7 ms.

**Method:** a rate is **sustained** when two runs of 120 s on a warm bank both end `BALANCED` with no `503 busy`, no
unknown outcome, the last transfer booked within 10 s of the clients stopping, and client p99 at most 2 s.

## Results

| TPS | Run | Refused | Gave up | Client p50 / p99 | Drain | Node CPU mean / max | Postgres commits/s | Sustained |
|---|---|---|---|---|---|---|---|---|
| 100 | 1 | 0 | 0 | 0.12 / 0.42 s | 8.5 s | 64 / 86 % | 502 | yes |
| 100 | 2 | 0 | 0 | 0.11 / 0.39 s | 2.3 s | 55 / 67 % | 437 | |
| 200 | 1 | 0 | 0 | 0.14 / 0.93 s | 6.1 s | 68 / 81 % | 710 | **yes** |
| 200 | 2 | 0 | 0 | 0.14 / 0.73 s | 9.2 s | 68 / 82 % | 707 | |
| 250 | 1 | 0 | 0 | 0.12 / 0.47 s | 2.9 s | 70 / 82 % | 864 | no |
| 250 | 2 | 71 | 0 | 0.14 / 1.8 s | 4.3 s | 74 / 84 % | 900 | |
| 300 | 1 | 769 | 66 | 0.17 / 6.1 s | 7.3 s | 75 / 89 % | 943 | no |
| 300 | 2 | 0 | 0 | 0.14 / 1.4 s | 3.7 s | 74 / 85 % | 1,011 | |
| 400 | 1 | 210 | 0 | 2.3 / 5.1 s | 24 s | 78 / 89 % | 1,110 | no |
| 400 | 2 | 126 | 0 | 0.40 / 4.9 s | 20 s | 77 / 88 % | 1,127 | |
| 500 | 1 | 2,398 | 258 | 2.7 / 5.0 s | 61 s | 77 / 89 % | 1,097 | no |
| 500 | 2 | 14,495 | 6,730 | 1.8 / 7.3 s | 37 s | 80 / 92 % | 1,091 | |

**The sustained maximum is 200 transfers per second.** Every run, the failed ones included, ended `BALANCED`, and no
pod restarted: refusing is how the bank stays correct under overload.

## Where the limit is

- **The node's CPU:** 55–64 % at 100 TPS, 80 % at 500 with peaks of 92 %; no steal, I/O wait 2–9 %.
- **PostgreSQL is the largest consumer**, 0.8–1.7 of the 6 cores; all pods together 3.0 cores at 100 TPS, 4.2 at 500.
- **Commits stop growing at about 1,100 per second**; extra load turns into refusals and latency.

A crash of every ledger instance at 150 TPS: ready again after 20.5 s, the 2,956 transfers in flight drained 47 s
after the crash, nothing refused or lost, `BALANCED`.

## Right after a deploy

At first a run started right after a deploy met thousands of refusals at 200–300 TPS (all `BALANCED`): the JVMs start
cold on the same six cores, and the gateway's warm-up did not finish its rounds. Now the gateway takes traffic after
5 s, goes on warming up behind that, and control admits no run until it is done. 200 TPS for 20 s after a restart of
the gateway:

| Warm-up rounds | Queued | Refused of 4,000 |
|---|---|---|
| 2,000 | 3 s | 692 |
| 4,000 | 1 s / 3 s | 0 / 257 |
| 5,000 | 13 s / 6 s | 0 / 0 |
| 10,000 | 13 s / 24 s | 0 / 0 |
| 6,000 (after the deploy of 2026-10-24) | 9 s / 10 s | 1 / 0 |

The server is set to 6,000, one step above the 5,000 measured. After a full deploy a run still met 2,890–2,917
refusals: every JVM compiles cold beside PostgreSQL, and the node ran at 92–97 %. A restart of the ledger alone, as by
the chaos button, needs nothing: Kafka holds the transfers.

## Memory by pod

The highest working set during the series, against the pod's limit; the node used 5.2–6.4 GB of 11.96, no swap.

| Pod | Peak / limit, MiB |
|---|---|
| PostgreSQL | 729 / 768 (95 %) |
| Kafka | 922 / 1,268 (73 %) |
| gateway | 763 / 1,068 (71 %) |
| generator | 538 / 1,280 (42 %) |
| ledger, each | up to 380 / 512 (74 %) |
| control, reporting | 342, 332 / 448 |
| Prometheus | 81 / 512 |
| Traefik (k3s) | 112 / 256 |
| metrics server, CoreDNS (k3s) | 71, 63, no limit |

**What followed:** rates on the page of up to 200 TPS per run and 300 for all runs together; PostgreSQL's limit raised
from 768 to 912 MiB, a quarter above its peak, as every other limit already was.
