# ADR 0002: Double-entry journal with independent reconciliation

Status: accepted · Date: 2026-10-07 · Updated: 2026-11-05

**Context.** `SUM(balance)` before and after a run shows money was conserved, not that each
transfer was applied exactly once.

**Decision.** A posted transfer writes a debit and a credit journal row summing to zero, in the
transaction that debits the sender; the credit reaches the receiver via `deferred_credits`
(ADR 0018), so a checked balance is `balance_cents` plus unapplied credits. Rejected transfers stay
in the transfer log with a reason and no journal rows. Reconciliation runs in one `REPEATABLE READ`
snapshot: (1) total balance equals total opening balance; (2) the journal sums to zero; (3) every
posted transfer has exactly the debit and credit its log entry implies (accounts, amount), rejected
ones none, checked per transfer, as a run-level count passes when one posting has three rows and
another one; (4) per account, opening balance plus journal movements equals balance.

**Consequences.** A lost transfer, double posting or partial write breaks at least one check.
Journal rows double the writes per transfer, the price of an audit trail. The checks run during a
run and stay cheap only while their plans ignore the new run's statistics (ADR 0016).
