# ADR 0023: Cash pooling as internal postings

Status: accepted · Date: 2026-11-25

**Context.** 5 hot accounts receive about 30 % of payments ([ADR 0021](0021-one-bank-around-the-clock.md)); within
days the others would run dry. Banks level balances against a central account: cash pooling.

**Decision.**
- **Account 0, the pool**, holds €100 million; clients and gateway do not know it.
- **Two movements, both double entries**: each period the hot accounts' surplus goes to the pool; a round over all
  accounts levels each to its opening balance over 24 hours (at most 100 per transaction). Blocked accounts and
  shortfalls the pool cannot cover are skipped (`ledger.pool.skipped`); a late round goes on from now.
- **One instance, one pace**: an advisory lock and positions read from the database. Pool and batch are locked in
  account order, as transfer batches do, and credits apply at once ([ADR 0018](0018-deferred-credits.md)).
- **Internal**: a `POOL` row with two journal entries and no result event, invisible to gateway, reporting and
  clients; the period check counts it apart, and the sum of all accounts holds.

**Considered.** Pool transfers through the gateway: would count as client load and enter the statement the journal
must match. Resetting by `UPDATE`: money without journal entries; the books would not reconcile. Levelling every
account hourly: about 28 more postings a second for little surplus.

**Consequences.** The load never runs dry and rejections stay realistic; levelling races live payments and is
approximate, which is enough; the page shows pool postings apart.
