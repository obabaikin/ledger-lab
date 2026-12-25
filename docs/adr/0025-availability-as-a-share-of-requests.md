# ADR 0025: Availability as a share of requests

Status: accepted · Date: 2026-12-01 · Partly supersedes [ADR 0021](0021-one-bank-around-the-clock.md): how availability is measured · Partly superseded by [ADR 0027](0027-service-levels-by-calendar-month.md): the window

**Context.** Availability counted good minutes (99 % answered, `503 busy` included). That judged time, not clients: a
2 s pause across :59/:00 cost two minutes, a day of 0.5 % failures nothing, and a deploy's check failed on a `503`
the objective called good ([ADR 0024](0024-deploys-without-a-maintenance-window.md); time to posting had moved the
same way, [SLO guide](../guides/slo.md#time-to-posting)).

**Decision.** The SLI is the share of requests (attempts) answered `2xx` or `4xx` over a rolling 30 days; the SLO stays
99.9 %, the budget 0.1 % of judged requests. Any `503`, other `5xx`, timeout or failed connection fails. Excluded
minutes drop all their requests. Expand, then contract: hourly sums gain request counts, older hours are migrated
whole (planned, else outside, else judged), and the old minute columns stay for an older control during a deploy.

**Consequences.** The budget speaks in clients: 611,936,671 requests from 2026-11-15 to 2026-12-01 had 0.0037 %
failed, 3.7 % of the budget. A short stop costs what clients met, a long partial failure is no longer free, the deploy
check agrees, and a retry weighs again.

**Alternatives.** Bad minutes: a time threshold hides partial failures and depends on the clock. Bad seconds: still a
threshold, and at low load a second holds too few requests. Pod uptime: a pod that refuses or times out is up.
