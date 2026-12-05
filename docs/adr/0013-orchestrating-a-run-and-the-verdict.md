# ADR 0013: Orchestrating a run and the verdict

Status: superseded by [ADR 0021](0021-one-bank-around-the-clock.md) · Date: 2026-10-12 · Superseded: 2026-11-15

## Context

An admitted run ([ADR 0012](0012-invites-quota-and-the-run-queue.md)) needs accounts, clients, a
closed period, a drained bank and two reconciliations, in order ([ADR 0009](0009-closing-a-period-and-the-statement.md),
[ADR 0010](0010-client-reconciliation.md)). Any service, control included, may be slow, restart or
vanish; nobody may wait forever, and the result must not look better than what was proven.

## Decision

- **A tick, not a thread per run.** Every second control moves each `CREATED`, `RUNNING` or
  `DRAINING` run one step, only from the state it read in `runs`; a restart resumes with stored
  timers. An unreadable answer counts as none, retried within the phase's deadline.
- **Setup.** If the generator already runs the clients, the run is `RUNNING` (no replay). Else open
  the accounts (100 of 1 000 000 €, 2 blocked, daily limit 200 000 €; 201 and 409 mean opened) and
  start the generator; a generator that later forgets the run restarted, and the client is lost. A
  400 fails the run (`setup rejected`); otherwise retry until 30 s (`setup timed out`, with a stop).
- **Running.** Stop: 202 while `RUNNING`, 409 `run not started` before, 200 after. On `FINISHED`,
  `STOPPED` or a forgotten run it drains; clients active 60 s past the duration are stopped.
- **Draining.** Close the period, then wait for `gateway.posted + gateway.rejected = gateway.accepted
  = ledger.posted + ledger.rejected`; give up after 60 s without progress (above a killed ledger's
  45 s to regain partitions) or 3 minutes; a silent bank fails the run (`bank unavailable`).
- **The verdict**, from the client reconciliation (asked again while 409 `run still active`):
  - `BREAKS`: books unbalanced; gateway and ledger differ after a finished drain; either counts more
    than accepted; or journal and statement disagree;
  - else `INCOMPLETE` with reasons (`drain timed out: ledger applied X, gateway results Z, of Y`,
    `client lost`, `client reconciliation failed: ...`, `client reconciliation unavailable`,
    `statement not final`);
  - else `BALANCED`, the only green.

  No verdict means `FAILED`; otherwise `RECONCILED`. The report adds the bank's p50/p99 latency
  (409 `report not ready` before). Ledger and gateway data is deleted 24 h after a run ends.
- **Chaos.** `POST /api/sessions/{sessionId}/chaos` calls every ledger's `POST /actuator/crash`,
  which halts the JVM without shutdown hooks, as `kill -9` (a pod delete sends SIGTERM and shuts down
  cleanly). 409 without a running run, 429 within a minute of the last crash, 503 if no instance
  answered, 501 where switched off (the default outside the chart). Reports list crashes.

## Considered and rejected

- **A coroutine per run**: lost on restart; recovery needs the tick's steps anyway.
- **Drain until applied = accepted**: the gateway may lack results, so the statement is not final.
  **Only a fixed drain timeout**: cuts off a slow healthy bank; the stall limit follows progress.
- **Drain timeout as a break**: a lost message and a slow bank look alike; incomplete is neither.
- **Checks that add nothing**: client-side inequalities (matching by id covers them), `accepted =
  published` (follows from the drain), the account count. **A CronJob publishing "run expired"**:
  buys nothing over two HTTP calls.

## Consequences

A message lost between gateway and ledger shows as incomplete with counts, not a break with ids.
The generator relies on the ledger numbering accounts; a real client would read them from the API.
Journals are kept 10 minutes, so many short runs can fill the generator's memory. Live numbers came
later ([ADR 0015](0015-live-numbers-from-the-banks-events.md)).
