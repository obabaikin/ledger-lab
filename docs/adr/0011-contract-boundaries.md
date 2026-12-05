# ADR 0011: Contract boundaries: the bank's internal messages and its published API

Status: accepted · Date: 2026-10-11

## Context

With every wire type in `common`, used by the generator too, the client changed with the bank and
could never notice a bank change; and the gateway's strict reader skipped a result event with a
newer reject reason as unreadable, leaving the transfer `PUBLISHED` for good.

## Decision

- **Inside the bank, one shared contract.** `common` holds only `TransferCommand`,
  `TransferResultEvent`, `TransferOutcome`, `RejectReason`; one team releases both sides.
  `WireContractTest` spells out field names and enum values as literals.
- **Towards clients, a published API**: OpenAPI at `/v3/api-docs/bank`, kept in
  `gateway/openapi.json`, which a test compares with the running gateway, so every change is a diff.
- **Consumers know services only through specs.** The generator's own model (package `bank`) is
  checked by `BankContractTest` against `gateway/openapi.json` (paths, parameters, fields, required
  fields, exact statuses and reasons), a light consumer-side test without a broker. Control's
  `ServiceContractsTest` does the same against `ledger-service/openapi.json`,
  `generator/openapi.json` and `gateway/openapi-internal.json`, plus status codes and non-null fields.
- **A reader tolerates an unknown enum value where the message can still be applied, and says so.**

| Entry | Value it does not know | Result | Visible as |
|---|---|---|---|
| gateway reads a result event | reject reason | the outcome applies; the reason is stored as received; the API shows `null` until the gateway knows the value | warning, `gateway.results.unknown-reason` |
| gateway reads a result event | outcome | cannot be applied: the event is unreadable and skipped, like any unparseable message (ADR 0003) | error log |
| generator reads an answer | status | acknowledged without a status; the status code decides (ADR 0006) | warning, `generator.gateway.unreadable` |
| generator reads an answer | reject reason | the status is kept, the reason is `null` | warning, `generator.gateway.unreadable` |

The unknown reason is stored as text, not `null`: a `REJECTED` row requires one and a retried failed
write would stop the partition. A service reads its own database strictly, so a new value ships as
read first, write later, and a rollback below a reading version fails loudly.

## Consequences

A new reject reason ships ledger → gateway → generator; a new outcome needs the gateway first.
Tolerance hides no contract change: tests fail on renames, unknown values are logged and counted.
Production would add a schema registry, a contract broker and a dead-letter topic.
