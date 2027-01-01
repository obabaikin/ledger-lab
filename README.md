# Ledger Lab

[![CI](https://github.com/obabaikin/ledger-lab/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/obabaikin/ledger-lab/actions/workflows/ci.yml)

**24/7:** an event-driven double-entry ledger under load, with chaos testing and hourly reconciliation.

**Live demo: [ledger-lab.de](https://ledger-lab.de)** — watch the bank; enter your email to get a link, then raise the
load or crash the ledger yourself.

One bank, 100,000 accounts, clients sending transfers day and night: 200 per second at night, 300 to 800 by day. Every
hour is closed and reconciled: the books, the bank's events and what the clients were told must agree to the cent,
through crashes, deploys and loads past the limit. The question: *how do you prove no money was lost or duplicated
while the system keeps moving and its consumers crash?* Work in progress: see the [Roadmap](#roadmap).

## What it does

- **One bank that never stops:** 100,000 accounts and a pool account; their sum never changes; the last 100 accounts
  are blocked, and 5 hot accounts receive about 30 % of all transfers ([ADR 0021](docs/adr/0021-one-bank-around-the-clock.md)).
- A **gateway** takes transfers with a client's idempotency key into a transactional outbox and publishes them to
  Kafka; retries never duplicate. Overloaded, it answers `503 busy` before writing anything.
- The **ledger** posts each transfer as a double entry in PostgreSQL, idempotently under at-least-once delivery. The
  money reaches the receiver's balance a moment later ([ADR 0018](docs/adr/0018-deferred-credits.md)).
- A **generator** plays the clients, each keeping a journal of what the bank told it: 200 transfers per second from
  midnight to 6:00 Berlin time, then a random walk between 300 and 800. Some transfers are **rejected** (insufficient
  funds, blocked account, daily limit), and rejections are reconciled too.
- **Visitors with an invite** raise the load to 900–2000 per second for up to 30 s, or crash every ledger instance as
  `kill -9` would. The next period must still balance.

## How it fits together

```mermaid
flowchart LR
    visitor([Visitor]) -->|HTTPS| control
    generator -->|transfers, statement| gateway
    gateway -->|outbox| transfers[[Kafka: transfers]]
    transfers --> ledger["ledger × 2"]
    ledger -->|outbox| results[[Kafka: transfer-results]]
    results --> gateway
    transfers --> reporting
    results --> reporting
    control -->|raise the load, client reconciliation| generator
    control -->|close a period, its summary| gateway
    control -->|period check, books, crash| ledger
    control -->|period numbers| reporting
    control -->|live metrics, minutes| prometheus[(Prometheus)]
```

Each service owns a schema in one PostgreSQL; `common` holds the bank's internal Kafka messages. Only control is
reachable from outside.

## A period and its verdict

Each hour is a period. A minute after it ends, control closes it at the gateway; after ten, it waits until every
accepted transfer is posted or rejected, then the ledger checks its books and the generator matches its clients'
journal against the gateway's statement, transfer by transfer ([ADR 0009](docs/adr/0009-closing-a-period-and-the-statement.md),
[ADR 0010](docs/adr/0010-client-reconciliation.md)). The verdict is `BALANCED` or `MISMATCH` with what disagrees; no
verdict within 40 minutes is `FAILED`, never green. The page shows the bank live from its own events
([ADR 0014](docs/adr/0014-the-control-page.md), [ADR 0015](docs/adr/0015-live-numbers-from-the-banks-events.md)).

## Service levels

| Objective | SLI | SLO over a calendar month |
|---|---|---|
| Availability | share of the clients' requests answered; `503 busy` is a failure | 99.9 % |
| Time to posting | share of transfers from acceptance to result within 3 s and 5 s | 99.9 % within 3 s, 99.95 % within 5 s |
| Correctness | share of periods `BALANCED` | 100 %, no budget |

Crashes from the page, loads above 1300 per second and announced maintenance stay out of the budget. Details:
[SLIs and SLOs](docs/guides/slo.md). A shared scheduler thread once held up the outbox publisher; on threads of their
own the time with p99 above 1 s fell from 18 % to none ([p99 analysis](docs/results/2026-11-14-p99-analysis.md)).

## Limits measured on the server

On one node with the whole bank and the load generator: **about 1600 transfers per second** in steps of 30 s without
a refusal, against 300–400 for the October version; every run `BALANCED`
([optimizations](docs/results/2026-11-06-optimizations.md)). Held for 5 minutes by day, it refuses at 1300
([comparison](docs/results/2026-11-10-kotlin-vs-java.md)). Measured with the runs of version 1.

## Stack

Java 25 · Spring Boot 4 · Apache Kafka · PostgreSQL · Flyway · Testcontainers · Micrometer / Prometheus ·
Alertmanager · Helm · Flux · k3s · cert-manager · Terraform (firewall, DNS); planned: Grafana. Ported from Kotlin in
v0.9.0, [measured side by side](docs/results/2026-11-10-kotlin-vs-java.md). Decisions with their trade-offs:
[docs/adr](docs/adr).

## Running locally

```bash
docker compose up -d                      # Postgres, Kafka, Prometheus :9090
./gradlew check                           # tests (Testcontainers), Error Prone, knip
./gradlew :ledger-service:bootRun         # :8080
./gradlew :gateway:bootRun                # :8081
./gradlew :generator:bootRun              # :8082, the clients start sending
./gradlew :reporting:bootRun              # :8084
./gradlew :control:bootRun                # :8083, the page (needs the other four)
curl -s localhost:8083/api/bank/periods   # the last periods with their verdicts
```

Needs JDK 25 and Docker. Invites, local Kubernetes and the server: [docs/guides/operations.md](docs/guides/operations.md).

## How it is tested

- **Real infrastructure:** integration tests against PostgreSQL and Kafka in Testcontainers, nothing mocked.
- **Contracts:** Kafka messages pinned field by field; each OpenAPI spec is in the repository and checked against the
  running service and its callers ([ADR 0011](docs/adr/0011-contract-boundaries.md)).
- **CI on every pull request:** tests, Error Prone, NullAway, knip, warnings as errors, a secret scan, Terraform,
  shellcheck, the chart's and the deploy scripts' tests.
- **End to end:** each commit of `main` is deployed in k3d through Flux over its parent under 300 transfers per second,
  then a ledger pod and the gateway are killed; every period must end `BALANCED`. Only then is it deployed.

## Deployment

- **Kubernetes:** one Helm chart for k3d and the server's single-node k3s (one VPS, 6 vCPU, 12 GB; Terraform only for
  firewall and DNS). Two ledger instances; the gateway is replaced without downtime
  ([ADR 0020](docs/adr/0020-gateway-deploys-without-downtime.md)). Every pod has a memory limit; all fits in 12 GB
  but for about 0.7 GB of limits while the gateway is replaced, watched by alerts.
- **Deploys** ([ADR 0024](docs/adr/0024-deploys-without-a-maintenance-window.md)): images per changed module on GHCR;
  CI moves a branch pointer that Flux follows, one service at a time; two minutes after a service's new pods are
  ready, a transfer over 5 s, a `503` or a pool timeout rolls it back and mails the operator.
- **Monitoring and security:** Prometheus and Alertmanager; HTTPS via cert-manager, rate limits, firewall, no root.

Details: [docs/guides/operations.md](docs/guides/operations.md#running-on-a-server).

## Failure model

| Failure | What happens | Why nothing is lost or doubled |
|---|---|---|
| The ledger crashes mid-posting | The transaction rolls back; Kafka redelivers | Offsets committed after the transaction ([ADR 0003](docs/adr/0003-idempotent-consumer-never-skips.md)) |
| Committed, not published to Kafka | The row stays unpublished; a publisher sends it after the restart | Row and outbox are one write ([ADR 0006](docs/adr/0006-gateway-idempotency-outbox-and-waiting.md)) |
| Kafka delivers twice | The second insert of `(accepted_at, transfer_id)` changes nothing | The key is the guard, not the broker |
| The client sends twice | The current state of the transfer; another payload under the key gets 422 | The idempotency key, held for 4 hours |

The trade-off: **accepted is not posted.** The client learns the outcome later; a crashed ledger delays postings,
never loses them.

## Scope and non-goals

Not a system of record: transfers are kept 4 hours after their period, balances reset daily. No reversals, schema
registry, push notifications, backups, failover or canary; one node, and Kafka and Postgres stop for their upgrade.

## Roadmap

| Goal | How it is checked | Status |
|---|---|---|
| Every period reconciles, crashes included | `BALANCED`; one hour at 300 TPS, ledger crashed twice (version 1) | done |
| Measured limits, the bottleneck explained | 200 TPS in October ([results](docs/results/2026-10-23-server-baseline.md)), about 1600 with batched writes; past it `503 busy`, no restart | done |
| A bank that runs around the clock | load day and night, hourly verdicts and service levels on the page | done |
| Gateway deploys without downtime | replaced at 400 TPS, `BALANCED` ([results](docs/results/2026-11-08-zero-downtime-deploy.md)) | done |
| Time to posting over a calendar month | 99.9 % within 3 s, 99.95 % within 5 s, loads past the limit left out | next |
| Deploys without a maintenance window | six merges in a row reached the server and the mail `OK` with no hand, release checks passed, 0 refused while the gateway was replaced ([operations](docs/guides/operations.md#deploys-through-flux)) | done |
| Dashboards; no refusals after a deploy; property-based tests of the invariants | Grafana; 0 refused; random event orders in CI | planned |

## Version 1: runs

Up to `v0.9.0` a visitor started a run of up to 30 s with its own accounts. One trial hour on the server at 300 TPS,
the ledger crashed twice, ended `BALANCED` with 1,079,295 transfers accepted. Its README: [docs/v1/README.md](docs/v1/README.md);
the code: tag [`v0.9.0`](https://github.com/obabaikin/ledger-lab/tree/v0.9.0).

Built by Oleksii Babaikin · [LinkedIn](https://www.linkedin.com/in/oleksii-babaikin)
