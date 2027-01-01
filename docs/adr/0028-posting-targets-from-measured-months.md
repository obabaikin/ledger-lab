# ADR 0028: Posting targets from measured months

Status: accepted · Date: 2027-01-01 · Amends [ADR 0021](0021-one-bank-around-the-clock.md): the targets of the time to posting

**Context.** The targets, 95 % within 3 s and 99 % within 5 s, were set before the bank had run a month. On 22 and
23 December 2026 the server's disk was about ten times slower and most of the month's slow transfers fell on these two
days; the month still used 0.7 % and 0.9 % of its budgets. An objective that such days do not touch says nothing.

**Decision.** 99.9 % within 3 s and 99.95 % within 5 s. Availability stays at 99.9 %.

| Budget used | November, old → new | December, old → new |
|---|---|---|
| Within 3 s | 0.01 % → 0.5 % | 0.7 % → 33 % |
| Within 5 s | 0.003 % → 0.05 % | 0.9 % → 17 % |

**Consequences.** Both months still meet their SLOs, and the bad one stands out. The targets are a setting, not stored
with a month, so the months before are judged by the new ones too. Two months are little to choose by: look again after
March 2027.

**Alternatives.** 99.95 % within 3 s: December would have used 67 %: one more such day, and the month is lost. 99.99 % within 5 s:
87 %. Alerting on the speed of the disk alone: it names one cause, not what the clients got.
