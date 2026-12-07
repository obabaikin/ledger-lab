# ADR 0022: Partitions by period and a retention of 4 hours

Status: accepted · Date: 2026-11-25

## Context

The bank writes rows per transfer in every service without end ([ADR 0021](0021-one-bank-around-the-clock.md)), read
only within the hour after their period. Deleting rows costs as much WAL and vacuum as writing them, and a key cleanup
on the gateway's shared scheduler pushed p99 above 1 s ([p99 analysis](../results/2026-11-14-p99-analysis.md)).

## Decision

- **Every transfer table is partitioned by period and dropped whole** (gateway, ledger incl. `journal_entries`,
  reporting, generator). A per-minute task creates partitions 6 hours ahead (313 took 21 MB per connection and
  Postgres out of memory) and drops expired ones, each in its own transaction under a 2 s lock timeout. A `DEFAULT`
  partition catches strays, so a missing partition never stops the bank.
- **Each service maintains its partitions a set time after the hour** (gateway 45 min, ledger 48, reporting 51,
  generator 54), after a rollout and apart from each other. It counts from now less that offset: at least 5 h 06 min of
  partitions stay ahead, and rows drop after the retention plus the offset, so 4 hours are always kept.
- **4 hours, one setting** (`retentionHours`) for services, reconciliation and topics, capped at 600 MiB a partition.
- **The idempotency window is the retention**: keys live in an unpartitioned table (clients ask by key alone) and are
  deleted per minute, 10,000 per statement, avoiding a burst of 1.44 million.
- **The ledger does not book what is older than its partitions**, as its guard row is gone; it logs the transfer and
  counts it in `ledger.transfers.expired`.

## Considered

**Deleting by age**: the inserts' WAL and dead rows again, and long statements blocking inserts. **Keeping
everything**: four hours already take 9–12 GB of the 50 GiB volume by estimate. **Keys in the transfers'
partitions**: the key comes without the acceptance time, so every partition would be searched.

## Consequences

- Not a system of record: details are gone about 4 hours after the period; control keeps verdicts and reports.
- A transfer not booked before its partition drops never is (its period long `FAILED`); a stop over 4 hours marks the
  period `FAILED` (`DETAILS_EXPIRED`), so a long stop needs the retention raised first.
- A retry after 4 hours is a new transfer, as with any payment API whose keys expire.
