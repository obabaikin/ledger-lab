# ADR 0016: A reconciliation plan that does not depend on statistics

Status: accepted · Date: 2026-10-15

## Context

Runs share tables (ADR 0004), so a new `run_id` is estimated at one row, and check 3 of ADR 0002
(`LEFT JOIN … GROUP BY … HAVING`) became a nested loop matching on `run_id` only: each transfer read
the run's whole journal (check 4 likewise per account). On 10,605 transfers: 222,662,792 rows
filtered, 27 s of CPU, against 9.2 ms with fresh statistics; control's 5 s retries left up to 7
copies running.

## Decision

- Check 3 is a per-transfer `CROSS JOIN LATERAL` aggregate on the `(run_id, transfer_id)` index:
  20.5 ms with or without statistics. Check 4 likewise per account on `(run_id, account_no)`. The
  checks themselves do not change.
- Each query gets `SET LOCAL statement_timeout` per endpoint (updated 2026-12-04): a period's count
  110 s, below control's 2 min wait; the books 4 s, below its 5 s call timeout. A cancelled query
  answers `503 {"error": "database statement timeout"}`; control retries on the next tick.

## Alternatives

**An index**: already there; the planner used one column. **`ANALYZE` first**: about 45 + 9 ms
against 20 ms, writes from a read path, outside the snapshot. **pg_hint_plan**: hints break
silently on renames; not in `postgres:17-alpine`. **Caching**: any write to the run invalidates it.

## Consequences

With fresh statistics the lookup is slightly slower (15.7 ms against 9.2 ms). It is linear in a
run's transfers: revisit if runs reach hundreds of thousands (today about 30,000). A count may
outlast control's 2 min wait; control asks again later, deliberately not covered.
