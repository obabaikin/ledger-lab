# The gateway deploys without downtime (2026-11-08)

What a deploy without downtime needs on one node and the bank under load before and after. The decision:
[ADR 0020](../adr/0020-gateway-deploys-without-downtime.md); the earlier limits: [optimizations](2026-11-06-optimizations.md).

## Result

| | Before (`v0.6.0`) | Now |
|---|---|---|
| A deploy | every service stops; no transfer submitted for up to a minute | the gateway is replaced while it takes requests |
| The gateway replaced during a run | — | server, 400 TPS: 12,000 of 12,000 accepted; local, 500 TPS: 15,000 of 15,000; 0 refused, failed or unknown; `BALANCED` |
| Steps of 30 s without a refusal | up to 1300 TPS | up to 2000 TPS in the last staircase; earlier ones refused at 1200–1300 or from 1800 |
| Client p99, 1000–2000 TPS | 0.85–11.8 s | 0.32–2.1 s in the last staircase |
| Memory left under load | gateway 33–55 MiB, twice killed; generator killed at 1300–1600 TPS | gateway 199 MiB, generator 144 MiB |

## What it needs

- **Two gateways at once are safe:** a test runs two instances on one database and broker; a key sent to both is one
  transfer, every row is published once, and a waiting request is woken whichever instance recorded the result.
- **The old pod drains before it stops:** it waits 5 s for the Service to forget it, answers what it holds, then stops
  its Kafka listeners.
- **Room for the extra pod:** Postgres takes 150 connections (124 at the swap's peak); the ledger runs two instances,
  as the third added no throughput.

## Memory outside the heap

Two JVMs were killed by the kernel with half their heap free. The generator's HTTP client grew an unbounded pool to 821
platform threads; on virtual threads it keeps at most 117. In the gateway, Native Memory Tracking showed the JVM's own
memory outside the heap flat at about 290 MiB, while glibc's malloc grew with an arena per busy thread:

| Gateway, limit 1568 MiB | Peak | Left |
|---|---|---|
| Heap 1168 MiB | 1535 MiB | 33 MiB |
| Heap 1068 MiB | 1511 MiB | 57 MiB |
| Heap 1068 MiB, malloc with two arenas | 1465 MiB | 103 MiB |
| Heap 1018 MiB, two arenas | 1368 MiB | 199 MiB |

**The rule now:** heap = memory less a fixed reserve (550 MiB for the gateway, 450 for the generator), two malloc arenas.

## Runs of 5 minutes

| TPS | 503 | Failed | p50 ms | p99 ms |
|---|---|---|---|---|
| 1000 | 0 | 0 | 203 | 1,156 |
| 1300 | 0 | 0 | 194 | 888 |
| 1500 | 669 | 0 | 247 | 1,190 |
| 2000 | 12,141 | 427 | 889 | 49,587 |

Two gateways all the time would survive a crash of one, but on this node the second took about a core from the ledger
and Postgres; it waits for a second node. The node's CPU stayed the limit: 4.4–5.2 of 6 cores busy. Method: one VPS
(6 vCPU, 12 GB, k3s), staircases 1000–2000 TPS in steps of 100 after about 12 minutes of warm-up, the deploy a
`kubectl rollout restart` 10 s into the run.
