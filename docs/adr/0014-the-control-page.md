# ADR 0014: The control page

Status: accepted · Date: 2026-10-16

## Context

A visitor with an invite starts a run and watches it through the bank to a verdict. The page knows
the system only through control's API; live numbers come from three sources of different exactness
(ADR 0015) and only the report's books are exact. A number or relation the source does not give
misleads the reader the page is for.

## Decision

- **Polling, one request at a time**, once a second, skipping a tick while a call waits, stopping
  when nothing is in progress; buttons ask at once. Without control, "connection lost, retrying" and
  the last numbers stay. State lives in the browser only.
- **Types from the spec** `control/openapi.json`, checked against control, which writes every field,
  nulls too: all fields required, nullability in the type.
- **Each number from its source**: clients (busy refusals included) from the generator; accepted,
  booked, rejected from reporting (a lower bound until the drain); instances from Prometheus. No live
  relation between clients and bank; money equalities only from the report's books.
- **Display rule.** Unread is "—", never 0; accepted, booked, rejected and in flight from one
  snapshot, in flight never below 0; counters never extrapolate or count down; a second without
  results breaks the latency line ("gateway - ledger": acceptance to booking). A crash band ends at
  the first second the ledger books again.
- **Four phases** (Queued, Clients sending, Bank finishing, Verdict) and **a layout that does not
  move**: the diagram from the start, charts with the first run, buttons in place.
- **Always fresh.** Scripts are hashed and the jar stamps files 1980, so static files go with
  `Cache-Control: no-cache` and no `Last-Modified`. The page shows its SemVer tag with commits since
  (`v0.4.0+11`); commit and build time are in `/actuator/info`.
- **One unfinished run per session**: another start is 409, under the queue lock, so two tabs make
  one run. A queued run cannot be cancelled; it starts or expires.
- **No secure context needed**: `requestId` comes from `crypto.getRandomValues`, not `crypto.randomUUID`.
- **Buttons act only when they can**, held back with the reason (or control's crash countdown).

## Considered and rejected

- **Server-sent events or WebSockets**: numbers change once a second on control's tick; a stream
  adds a connection, not freshness.
- **Cancelling a queued run**: a state racing admission for a run waiting at most `queue-timeout`.
  **Several runs per session**: shared TPS cap, two live runs on one page.
- **Extrapolating counters**: numbers no source gave, bookings during a crash that never happened.

## Consequences

Live numbers trail control's tick by about a second, itself behind the bank. A mistaken queued run
must start, finish or expire. After a control restart live numbers are "—" until its first tick.
