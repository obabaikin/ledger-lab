# ADR 0001: JDBC instead of JPA for the ledger

Status: accepted · Date: 2026-10-07

**Context.** Four tables, a handful of statements, mostly row locks and arithmetic updates on hot
rows; correctness depends on the exact SQL and the lock order.

**Decision.** Spring's `JdbcClient` with hand-written SQL; no entities, no ORM session.

**Consequences.** Lock order, `FOR UPDATE` and `SET balance = balance - :amount` are visible in
review; no lazy loading, dirty checking or flush ordering under contention. Row mapping is
boilerplate, acceptable for four tables. Schema changes go through Flyway either way.
