# ADR 0021: One bank around the clock

Status: accepted · Date: 2026-11-15 · Supersedes [ADR 0004](0004-run-isolation.md), [ADR 0007](0007-stopping-a-run.md), [ADR 0012](0012-invites-quota-and-the-run-queue.md), [ADR 0013](0013-orchestrating-a-run-and-the-verdict.md) · Partly superseded by [ADR 0024](0024-deploys-without-a-maintenance-window.md): what stops for a deploy, and by [ADR 0025](0025-availability-as-a-share-of-requests.md): how availability is measured, and by [ADR 0027](0027-service-levels-by-calendar-month.md): the window of the SLOs, and by [ADR 0028](0028-posting-targets-from-measured-months.md): the targets of the time to posting

## Context

Version 1 was 30-second runs with a verdict each and an idle bank between them. Uptime, error budgets, deploys and
reconciling the past while money keeps moving need a bank that never stops.

## Decision

- **One bank, a load that follows the day**: 100,000 accounts of €10,000 (the last 100 blocked) and a €100 million
  pool. 200 TPS from midnight to 6:00 Berlin time, then a time-seeded random walk between 300 and 800, back to 200 by
  midnight. Visitors may raise the load to 900–2000 TPS for 10–30 s, one at a time, and crash the ledger every 90 s.
- **Hourly periods instead of runs**, by the gateway's acceptance time: closed a minute after the end, drained, then
  the ledger's books and the clients' journal against the statement are checked
  ([ADR 0009](0009-closing-a-period-and-the-statement.md), [ADR 0010](0010-client-reconciliation.md)).
- **A verdict per period**: `BALANCED`, or `MISMATCH` naming what disagrees; none within 40 minutes is `FAILED`,
  never green. The closing is the same per-second tick from a table, paused inside a declared maintenance window.
- **Bounded data**: 4 hours of rows and messages ([ADR 0022](0022-partitions-and-retention.md)), balances levelled by
  cash pooling ([ADR 0023](0023-cash-pooling.md)).
- **Service levels instead of a run's verdict**: availability 99.9 %, time to posting 95 % within 3 s and 99 % within
  5 s, over 30 days, with error budgets; page crashes, excess load and declared maintenance excluded
  ([the SLO guide](../guides/slo.md)).

## Consequences

- No queue, run or quota; a verdict about 15 minutes after a period, from the period's own rows.
- Deploys happen while clients send: the gateway swaps without downtime
  ([ADR 0020](0020-gateway-deploys-without-downtime.md)), the others stop briefly, against the budget.
- Version 1 needs a fresh install ([operations](../guides/operations.md#moving-from-runs-to-one-bank)).
- Crashes mid-flight with no money lost or doubled are proved every hour on a bank running for days.
