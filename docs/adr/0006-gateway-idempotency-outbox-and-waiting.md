# ADR 0006: Gateway: idempotency key at the edge, table as outbox, optional waiting

Status: accepted · Date: 2026-10-07 · Updated: 2026-11-05

## Context

Clients retry, and a retry after a timeout must not create a second transfer. Clients want an
answer in one request, while the ledger is asynchronous behind Kafka.

## Decision

- **Idempotency key at the edge.** `transferId` is inserted with `ON CONFLICT DO NOTHING`; a repeat
  returns the existing state, another payload under it 422. The ledger's key is the second line.
- **The transfer row is the outbox.** Accepting commits the row (batched, ADR 0019) and answers 202
  before Kafka; publishers claim unpublished rows with `FOR UPDATE SKIP LOCKED`, send and mark in one
  transaction; a re-send after a crash is absorbed by the ledger. One event type and one row per
  request, whose lifecycle `ACCEPTED → PUBLISHED → POSTED | REJECTED` is the status clients ask for,
  so no separate outbox table. Marking never downgrades a final status.
- **Results come back over Kafka, the database answers.** A shared group records a poll's results in
  one update, the only writer. A per-instance anonymous group (random id, no offset commits, so a
  restart starts at the latest result) wakes waiting requests, which reread their row a few times
  and answer 202 if the result is not committed yet (ADR 0019): Kafka and the database commit
  separately, so an event alone proves nothing. A final status is never followed by an older one.
- **Waiting is a convenience.** `POST /v1/transfers?wait=PT5S` (capped by `gateway.max-wait`) holds
  the request until the result: 200, or 202 on expiry, never an error. Virtual threads make open
  waits cheap; the core stays asynchronous, as instant-payment front ends on asynchronous ledgers.

| Response | The transfer is | The client |
|---|---|---|
| 200 | accepted and final: `POSTED`, or `REJECTED` with `rejectReason` (null only for a reason newer than the gateway, ADR 0011) | is done |
| 202 | accepted, not final yet: `ACCEPTED` or `PUBLISHED`; `Retry-After` hints when to ask | learns the result later |
| 400, 404 | not accepted: invalid request, unknown or missing API version | fixes the request; a retry gets the same answer |
| 422 | not accepted: the `transferId` was already used with another payload | has a bug; a key is never reused |
| 409 | not accepted: the run's period is closed (ADR 0009) | stops; the statement settles what is still unknown |
| 503 with error `busy` | not accepted: too many transfers in progress, refused before anything is written | retries with the same `transferId` after `Retry-After`; gives up as failed, or as unknown if an earlier attempt may have arrived |
| any other 5xx | unknown: it may already be committed | retries with the same `transferId` and payload |
| no answer (timeout, connection lost after sending) | unknown | same as 5xx |
| connection not established | not received | retries |

A transfer is its key, one per intent to pay. A same-key retry is always safe and settles "unknown";
a `GET` 404 does not, the closed period's statement does (ADR 0009). A client giving up reports
"unknown", never "failed", which invites a new key and a double payment. After commit the gateway
answers 2xx only; 5xx still means unknown (a lost commit acknowledgement, a proxy). Refusal under
load comes before the database: beyond `gateway.inflight.max-concurrent` open submissions 503
`busy` at once, beyond `gateway.admission.max-concurrent` inserting after `gateway.admission.wait`
(ADR 0019); the error, not the code, marks it. Unbounded, a slow database filled the heap at 300 TPS.

## Consequences

- Four counts for reconciliation: acknowledged, accepted, published, applied; latency uses the
  database clock. A missed wake-up only means 202 and a later `GET`.
- The generator gives up after three attempts: acknowledged ≤ accepted ≤ acknowledged + unknown.
- The client API is versioned in the first path segment; internal endpoints are not.
