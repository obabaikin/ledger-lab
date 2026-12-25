# ADR 0027: Service levels by calendar month

Status: accepted · Date: 2026-12-24 · Amends [ADR 0025](0025-availability-as-a-share-of-requests.md) and [ADR 0021](0021-one-bank-around-the-clock.md): the window of the SLOs

**Context.** The SLOs were judged over a rolling 30 days. That window never closes: no month has a result to report or
to compare with another, and yesterday's numbers cannot be read again.

**Decision.** Each SLO is judged over a UTC calendar month, from the hourly sums, which are never deleted. A month that
is over has the budget of what it judged. The month under way has the budget of the volume forecast for all of it from
its counted part, after the first 24 h; shares and failures are never forecast. The page shows any of the last 12 months
by its days, or all of them by the share of the budget used. Until its end a month is colored by its forecast budget,
then by its SLO alone.

**Consequences.** Months can be compared, and a finished one stays as it was. The budget is whole again on the 1st: a
bad 31st leaves the first view the next day, though not the month before. What is left of the budget moves with the
forecast, without a new failure too.

**Alternatives.** Rolling 30 days: no reset, but no result either. Both side by side: two different shares under one
name. The budget of the volume so far: one bad hour on the 2nd would show the month as lost.
