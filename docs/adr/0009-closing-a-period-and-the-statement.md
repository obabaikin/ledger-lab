# ADR 0009: Closing a period and the statement

Status: accepted · Date: 2026-10-11

## Context

A client that stopped retrying needs another way to settle an unknown transfer (ADR 0006): the
statement, as with Stripe's reconciliation reports, Adyen's settlement details or camt.053. "Not in
the statement, so not booked" holds only if nothing can commit after it is read; the same gap makes
the drain check (applied = accepted) miss in-flight inserts. A transaction timeout does not close
it: it starts after the wait for a pooled connection and does not cover the commit.

## Decision

**Closing is a lock handover, not a timeout.** Every submission takes the run's advisory lock
shared, then checks in a separate statement (fresh READ COMMITTED snapshot) whether the period is
closed. `POST /internal/runs/{runId}/close` takes it exclusively, waits for holders to commit or roll
back, then records `closed_at = clock_timestamp()` and counts the run's transfers into `entry_count`
in the same statement, so every listed transfer was accepted before `closedAt` and none can follow.
Submissions queue behind a waiting close, so the wait is bounded by `gateway.close-lock-timeout`
(5 s): 503, the period stays open, the idempotent close is retried. Control closes the period once
the client is done, before draining. Advisory locks write nothing, unlike `FOR SHARE` on a run row
(multixact churn); the key is a 64-bit hash of the run id, and a collision only adds waiting.

**After the close** a new `transferId` gets 409 `period closed` ("not accepted, retrying will not
help") and no row; a known key is answered as before (state, or 422 for another payload).

**The statement exists only for a closed period.** `GET /v1/runs/{runId}/statement?after=&limit=`
lists every accepted transfer (accounts, amount, status, reject reason, bank timestamps) by
`(acceptedAt, transferId)`; before the close, 409 `period not closed`, since a keyset cursor on a
live table could skip a late row and a silently incomplete statement is worse than none. The cursor
is the previous page's last `transferId` (`next`, null on the last page, like Stripe's
`starting_after`; outside the run, 400); `limit` 1–1000, default 100. Every page carries
`entryCount`, counted at the close like camt.053/MT940 control totals, so a client proves it read
everything: no id twice, exactly `entryCount` lines. Statuses may still be `ACCEPTED`/`PUBLISHED`;
waiting for the drain is the caller's job.

**Rejected.** One answer for the whole statement: about 100 MB and a long timeout at 180 000
lines. A control sum of amounts: amounts do not change and the client compares every line
(ADR 0010). Running totals per page: count and repeated-id check already catch a lost page.

## Consequences

- Every unknown transfer settles: in the statement means accepted, absent means never accepted.
  The drain check becomes exact. The bank closes the period, so a run whose client is lost still
  reconciles.
- Per submission: one in-memory lock and one primary-key lookup on `run_periods`. `entryCount` is
  required, so the gateway is released before its clients (ADR 0011).
- Deleting a run removes its period; run ids are not reused, so nothing guards a later submission.
