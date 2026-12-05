# Kotlin, Java 21 and Java 25 (2026-11-10)

The whole project was ported from Kotlin to Java 21 with the same API, schema, messages, configuration and tests,
then moved to Java 25, and the versions were measured side by side on the same server. The question: with virtual
threads, records and sealed types in Java, what is Kotlin's advantage worth now?

**In short:** under load the three versions cannot be told apart. What decides a run at the limit is the server, a
shared VPS whose disk and CPU vary through the day, not the language.

## Result

| | Kotlin (`v0.8.0`) | Java |
|---|---|---|
| Lines of main code / tests | 7,895 / 9,537 | 11,404 / 11,642 (+44 % / +22 %) |
| Test cases | 451 | 468; every earlier test kept under the same name |
| Static checks | detekt | Error Prone and NullAway in the compiler, warnings are errors |
| Clean build, warm daemon | 4.0–4.5 s | 13.5–13.8 s (Java 25): the checkers run in every compilation |
| Service jars | 36–60 MB | 29–54 MB |
| Spring start, gateway / ledger | 21.7 s / 20.1 s | 18.9 s / 17.3 s (Java 21) |
| Memory outside the heap | generator 115, gateway 148, ledger 303 MiB | 90, 129, 272 MiB (Java 21): 8–20 % less |
| Allocation rate at 1500 TPS | gateway 80, ledger 71 MiB/s | 84, 71 MiB/s: the same |
| Generator threads | 98 | 24 (Java 21) |

## Runs in turn: 5 minutes at 1500 TPS, by day

Two generators took turns against one bank, the order swapped every round; then the bank was replaced.

| Bank | Generator | Runs | 503 in all | Runs without a 503 | p99, s, best to worst |
|---|---|---|---|---|---|
| Kotlin | Kotlin | 4 | 8,976 | 0 | 2.7–12.6 |
| Kotlin | Java 21 | 4 | 10,089 | 1 | 1.8–35.6 |
| Java 21 | Kotlin | 4 | 6,497 | 0 | 3.6–17.8 |
| Java 21 | Java 21 | 4 | 10,986 | 1 | 1.4–6.7 |
| Java 21 | Java 21 | 3 | 15,309 | 0 | 3.9–7.1 |
| Java 21 | Java 25 | 3 | 665 | 1 | 1.6–9.0 |

- The Kotlin and the Java bank refused 17,765 and 17,483 requests in eight runs each.
- The spread between two runs of one variant is tens of times the difference between variants.
- A run follows the database: with a WAL fsync stall of 10 s in the 300, p99 was 1.4–3.5 s for either language; with
  22–28 s, both fell apart.

## The whole project, by day

Four Java blocks (21, 25, 25, 21) and one Kotlin block, each with staircases of 30 s steps from 1000 to 2000 TPS and
runs of 5 minutes at 1300 and 1500 TPS:

- The ranges overlap at every rate; each version has both the best and a bad block. Every staircase run reconciled,
  55 of 55.
- Steps of 30 s pass without a refusal up to 1500 TPS in every block; of twelve runs of 5 minutes two passed. A WAL
  stall is rare in 30 s and comes several times in 5 minutes. At 1300 TPS five of the six 5-minute runs refused.

A first night series, run one version after another, seemed to show Java doing worse; runs taken in turn did not
confirm it. On a shared server, runs taken one after another compare the hours, not the versions.

## What limits the server

- At 1500 TPS it uses 5.2–5.8 of its 6 cores; the five JVM services about 2.3, the rest Postgres, Kafka and the system.
- After warm-up the JIT takes about 1 % of the services' CPU; in the first three minutes after a rollout more than
  half of the gateway's and the ledger's.
- Postgres runs checkpoints back to back, and the stalls are backends waiting for one WAL fsync.

**Method:** one VPS (6 vCPU, 12 GB, k3s) with the bank, the generator and monitoring; the same limits and settings for
every version. A WAL stall is a second in which 8 or more backends waited on `LWLock:WALWrite`.
