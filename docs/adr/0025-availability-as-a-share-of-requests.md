# ADR 0025: Availability as a share of requests

Status: accepted · Date: 2026-12-01 · Partly supersedes [ADR 0021](0021-one-bank-around-the-clock.md): how availability is measured

## Context

Availability was measured per minute ([ADR 0021](0021-one-bank-around-the-clock.md)): a minute was good if at least
99 % of the clients' requests got an answer, and the objective was 99.9 % of good minutes over 30 days, a budget of 43
bad minutes. A `503 busy` counted as an answer, as it tells the client to retry later.

The rule judged time, not clients. A pause of 2 s made a minute bad, and the same pause across :59 and :00 made two.
A failure of 0.5 % of the requests for a whole day stayed under the 1 % bound in every minute and used none of the
budget. The time to posting had already moved from minutes to a share of transfers for the same reason
([SLO guide](../guides/slo.md#time-to-posting)). Meanwhile a deploy's own check fails a service for a single `503`
([ADR 0024](0024-deploys-without-a-maintenance-window.md)), while the objective called the same answer good.

## Decision

**The SLI is the share of the clients' requests that got an answer**, over a rolling 30 days from the hour 30 days
back. The SLO stays 99.9 %; the budget is 0.1 % of the judged requests, rounded down, so it grows with the load.

- **The unit is a request, an attempt.** A retry is a request of its own minute.
- **An answer is `2xx` or `4xx`.** A `503 busy`, a `503` from an instance shutting down, another `5xx`, a timeout and a
  failed connection are failures. The generator keeps counting `total`, `errors` and `busy` per minute; control takes
  `errors + busy` as failed.
- **A minute left out takes out all its requests**, the answered ones too, as the time to posting takes out every
  transfer of such a minute. The minutes left out are the same as before: announced maintenance, a crash from the
  page and a load above the promised rate, unless a service restarts beyond what the event explains.
- **Expand, then contract.** The hourly sums get request counts. An hour summed up before has none and its minutes
  are gone; a later migration counts it from its own sums, the whole hour one way: planned if a minute of it was,
  else outside if a minute of it was, else judged. The page says since when the requests are counted. The old minute
  columns stay for an older control running beside the new one during a deploy, and are dropped later.

## Consequences

- The budget speaks in clients: on the server, 611,936,671 requests from 2026-11-15 to 2026-12-01 had 16,994 errors
  and 5,382 refusals as busy, 0.0037 % failed, about 3.7 % of the budget.
- A short stop costs what it cost the clients, not a whole minute; a long partial failure is no longer free.
- The objective and a deploy's check agree: a `503 busy` fails both.
- A retry after a failure weighs again, so a refusal that lasts fails more requests than one transfer.

## Alternatives

- **Bad minutes** (the rule before). Rejected: a threshold in time hides a partial failure and a pause counts by where
  it falls on the clock.
- **Bad seconds.** Rejected: a finer threshold is still a threshold, and at low load a second holds too few requests to
  judge, so its meaning changes with the load.
- **Uptime of the pods.** Rejected: a pod that runs but refuses or times out is up; it does not see what a client met.
