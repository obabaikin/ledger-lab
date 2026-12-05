# ADR 0012: Invites, quota and the run queue

Status: superseded by [ADR 0021](0021-one-bank-around-the-clock.md) · Date: 2026-10-12 · Superseded: 2026-11-15

## Context

Control is the only public service, on one node with the bank in 8 GB. Anyone with a link may
start a run, nobody may take the bank down, and the author wants to know which links were opened
without tracking people.

## Decision

- **Entry by invite**: a random token (`/?ref=<token>`) made by hand with expiry and quota (mailed:
  [ADR 0017](0017-invites-by-email.md)). `POST /api/sessions` opens a session; every invalid invite
  gets 403. The session id travels in the URL; foreign, missing and non-UUID runs are all 404.
- **Visits**: each opening of a known link counts in `invite_visits`; no IP, user agent or cookie.
- **Quota**: `quota` starts per hour per invite, in any state; over it 429 with `Retry-After`.
  A repeated `requestId` with the same body returns the same run free; another body is 422.
- **The queue**: 202 with the run `QUEUED`. Beyond `max-queued`, 429 without `Retry-After`; beyond
  `max-concurrent-starts` waiting for the lock, 503 `busy`. At most `max-active` runs at
  `max-total-tps` (1000 locally; 300 on the server, no run above 200,
  [results](../results/2026-10-23-server-baseline.md)), admitted oldest first while rates fit, so a
  large run never starves. Nothing is admitted until the ledger holds every partition (per
  Prometheus) and every gateway reports `gateway_warm_up_complete` (cut at 90 s; unscraped is cold):
  `waitingFor: WARM_UP`. Queued past `queue-timeout` is `EXPIRED`. The queue is the `runs` table;
  one advisory lock serialises starts and ticks.

## Considered and rejected

- **A session cookie**: nothing is stored in the browser by design. **An in-memory queue**: lost on restart.
- **The ledger's readiness probe as gate**: "ready" while any instance held a partition, and it
  pulled every instance from the Service during a rebalance.
- **A lower cap after a deploy**: 200 TPS still met 2,807 refusals in 3,391 transfers on a cold bank.
  **A fixed wait after start**: the JIT compiles what runs; an idle gateway stays cold.
- **Smaller runs overtaking**: a 1000 TPS run could wait forever. **Only disabling the button**: a
  network retry would start a second run. **Hashing tokens**: a leak only gives away a demo's quota.

## Consequences

- An admitted run is `CREATED` ([ADR 0013](0013-orchestrating-a-run-and-the-verdict.md)).
- An email scanner counts as a visit only if it runs the page's script.
