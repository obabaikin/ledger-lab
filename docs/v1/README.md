> Archived README of version 1 (runs), as of the release [`v0.9.0`](https://github.com/obabaikin/ledger-lab/tree/v0.9.0); the system it describes is replaced by one bank that runs around the clock. Current README: [../../README.md](../../README.md).

# Ledger Lab, version 1: runs

An event-driven double-entry ledger under load, with chaos testing and three-way reconciliation. A visitor picks a
transaction rate, runs it for up to half a minute, kills the ledger mid-run, and watches the books still balance.

## What it does

- A **gateway** takes transfers with a client's idempotency key into a transactional outbox and publishes them to
  Kafka; retries never duplicate. Overloaded, it answers `503 busy` before writing anything.
- The **ledger** posts each transfer as a double entry in PostgreSQL, idempotently under at-least-once delivery. The
  money reaches the receiver's balance a moment after the posting (p99 0.65 s).
- A **generator** plays the bank's clients at 100 to 2000 transactions per second, in steps of 100.
- Every run gets its own **isolated set of accounts**, so several people can run experiments at once.
- **Reconciliation** cross-checks what the clients were told, what the gateway accepted, what Kafka carried and what
  the ledger posted, and inside the ledger the balances, the journal and the transfer log.
- A **chaos button** crashes every ledger instance mid-run, as `kill -9` would. Reconciliation must still pass.

## How it fits together

```mermaid
flowchart LR
    visitor([Visitor]) -->|HTTPS| control
    control -->|start, stop, client reconciliation| generator
    generator -->|transfers, statement| gateway
    gateway -->|outbox| transfers[[Kafka: transfers]]
    transfers --> ledger["ledger × 2"]
    ledger -->|outbox| results[[Kafka: transfer-results]]
    results --> gateway
    transfers --> reporting
    results --> reporting
    control -->|accounts, reconciliation, crash| ledger
    control -->|run summary| gateway
    control -->|run numbers| reporting
    control -->|live metrics| prometheus[(Prometheus)]
```

Gateway, ledger, reporting and control each own a schema in one PostgreSQL; the generator keeps its journal in memory.

## A run and its verdict

A run goes through four phases: queued, clients sending, bank finishing, verdict. The page shows it live, every number
from a named source ([ADR 0014](../adr/0014-the-control-page.md),
[ADR 0015](../adr/0015-live-numbers-from-the-banks-events.md)). The report is `BALANCED`, `BREAKS` or `INCOMPLETE`
with the reasons, and only `BALANCED` is green ([ADR 0013](../adr/0013-orchestrating-a-run-and-the-verdict.md)).

### One hour on the server

300 transfers per second for one hour, on 6 vCPU with the bank capped at 8 GB and the load generator beside it; the
ledger ran three instances, each crashed twice. Of 1,080,000 transfers sent, the gateway accepted 1,079,295; the ledger
booked 1,068,504 and rejected 10,791 by its rules. `BALANCED`: none lost or doubled, the total unchanged.

- 2,895 transfers met a `503 busy` at least once; the client gave up on 703 after three, and the statement confirms
  none of them was booked.
- The gateway-to-ledger p99 of 25.9 s is the crashes: transfers waited in Kafka. The median is 0.12 s.

![The run page after the hour: the way through the bank, transfers per second and the time from the gateway to the ledger](../images/soak-1h-run.png)

![The verdict of the hour: every accounting invariant checked after the run](../images/soak-1h-verdict.png)

## Limits measured on the server

About **1600 transfers per second** in steps of 30 s without a refusal, against 300–400 for the October version;
every run `BALANCED` ([optimizations](../results/2026-11-06-optimizations.md)). Held for 5 minutes by day, refusals
start at 1300 ([comparison](../results/2026-11-10-kotlin-vs-java.md)). On the demo at most three runs at once,
together at most 2000 ([ADR 0012](../adr/0012-invites-quota-and-the-run-queue.md)).

## Running locally

Requires JDK 25 and Docker.

```bash
docker compose up -d                      # Postgres, Kafka and its topics, Prometheus :9090
./gradlew check                           # tests (Testcontainers), Error Prone, knip
./gradlew :ledger-service:bootRun         # :8080
./gradlew :gateway:bootRun                # :8081
./gradlew :generator:bootRun              # :8082
./gradlew :reporting:bootRun              # :8084
./gradlew :control:bootRun                # :8083 (needs the other four)
```

A run through control, once an [invite](../guides/operations.md#invites) exists:

```bash
SESSION=$(curl -s -X POST localhost:8083/api/sessions -H 'content-type: application/json' \
  -d '{"token":"<invite token>"}' | jq -r .sessionId)
RUN=$(curl -s -X POST localhost:8083/api/sessions/$SESSION/runs -H 'content-type: application/json' \
  -d "{\"requestId\":\"$(uuidgen)\",\"tps\":100,\"durationSeconds\":10}" | jq -r .runId)
curl -s localhost:8083/api/sessions/$SESSION/runs/$RUN/report   # the verdict and what it rests on
```

The same steps against the services' internal APIs: [run-by-hand.md](run-by-hand.md).

## Deployment

One Helm chart in k3d and on the server's single-node k3s (one VPS, 6 vCPU, 12 GB). The gateway is replaced without
downtime ([ADR 0020](../adr/0020-gateway-deploys-without-downtime.md)); the other services stop for a deploy. Only a
release reaches the server, deployed by hand with `deploy.sh`, refused while runs are in progress.

## Failure model

| Failure | What happens | Why nothing is lost or doubled |
|---|---|---|
| The ledger crashes mid-posting | The transaction rolls back; Kafka redelivers | Offsets committed after the transaction ([ADR 0003](../adr/0003-idempotent-consumer-never-skips.md)) |
| Committed, not published to Kafka | The row stays unpublished; a publisher sends it after the restart | Row and outbox are one write ([ADR 0006](../adr/0006-gateway-idempotency-outbox-and-waiting.md)) |
| Kafka delivers twice | The second insert of `(run_id, transfer_id)` changes nothing | The key is the guard, not the broker |
| The client sends twice | The current state of the transfer; another payload under the key gets 422 | The client's idempotency key |

**Accepted is not posted:** the client learns the outcome later; a crashed ledger delays postings, never loses them.

## Scope and non-goals

A run is a disposable experiment, deleted after a day. No reversals, schema registry, continuous deployment, failover,
backups or push notifications.

Built by Oleksii Babaikin · [LinkedIn](https://www.linkedin.com/in/oleksii-babaikin)
