# ADR 0018: Deferred credits

Status: accepted · Date: 2026-11-05

## Context

Once the ledger posted a whole poll per transaction (ADR 0019), batches from different partitions
waited for each other on shared receivers. Measured on the server: locking receivers, deferring
credits only to marked busy receivers, deferring every credit; only the last kept up with the
gateway, and marking did worse than nothing.

## Decision

- **A batch locks only its senders.** Debit, checks, both journal rows and the transfer log commit
  together; the credit goes to `deferred_credits`, one row per receiver and batch.
- **One applier.** Every instance schedules it (`ledger.deferred-credits.apply-interval`, 250 ms);
  the holder of an advisory lock works, as two would lock the same receivers. It takes up to
  `ledger.deferred-credits.batch-size` rows (`DELETE … RETURNING`, oldest first, `SKIP LOCKED`),
  locks accounts in the senders' order and adds the sums; a crash leaves the rows.
- **Applied rows are deleted, not marked**: p99 4.8 against 10.6 ms, WAL 52 against 89 MB per two
  minutes, and no cleanup needed.
- **Reconciliation counts pending credits as balance** (ADR 0002); a run's deletion removes them
  before its accounts, the applier's order, so it does not deadlock.

## Semantics

A transfer is complete when posted; the credit's arrival is not part of it. Posting stays atomic,
double-entry and idempotent, no money is spent that is not there, reconciliation holds at any moment,
and no API shows a balance. But funds are checked without unapplied credits: a receiver paying right
after being paid may be rejected though the money is booked. Acceptable with simulated clients and a
fraction of a second's delay. **Revisit when** money must be instantly spendable (as in instant
payments), an API shows balances (then booked and available apart), or the delay nears seconds,
first seen in `ledger.credit.delay` (a p99 alert, e.g. above 2 s, is not set up yet).

## Consequences

Credit delay p50 0.15 s, p99 0.61–0.65 s at 1000–1600 TPS on the server. Receivers are locked only
by the applier, briefly. One applier caps throughput, far from its limit at about four rounds a
second; beyond it, split by account range, a lock per range.
