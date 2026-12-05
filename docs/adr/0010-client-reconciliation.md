# ADR 0010: Client reconciliation

Status: accepted · Date: 2026-10-11

## Context

Bank-side checks (ADR 0002) pass even if a client was told "accepted" for a transfer the bank lost,
or "refused" for one it kept. The generator's journal holds every send and answer (ADR 0007); the
closed period's statement lists all the bank accepted (ADR 0009). Matching them is what a merchant
does with a settlement report.

## Decision

`GET /internal/simulations/{runId}/reconciliation` pages through the statement via the generator's
model of the published API (ADR 0011) and matches each line with the journal by transfer id,
recording nothing. No discrepancy may be lost: each is resolved or listed by id, and any break makes
the report unbalanced.

| Break | Meaning |
|---|---|
| `notInJournal` | the bank has a transfer the client never sent |
| `acknowledgedNotInStatement` | the client was told 2xx, the bank has no such transfer |
| `failedButInStatement` | the client was told 4xx, yet the bank accepted the transfer |
| `payloadMismatch` | amount or accounts differ |
| `statusMismatch` | the client was told a final status (`POSTED`, `REJECTED`) the bank does not confirm, or another reject reason |

- Statuses known only as 202 or unreadable are not compared; a statement status the client cannot
  read keeps the report non-final; reasons are compared only when both sides read them. A final
  status is stored before it is answered, so a `statusMismatch` is never timing.
- Unknown transfers are settled, not breaks (`unknownResolved.accepted` / `.notAccepted`); with no
  breaks `rows = acceptedByJournal + unknownToClient`. Each category lists at most 1000 ids.
- Before the generator ends, 409 `run still active`; before the close, `period not closed`; unknown
  or released run, 404. The drain is not checked: `statementFinal` stays false until it ends, and
  control keeps only a verdict with `statementFinal` true.
- A failed page drops the call: gateway down or 5xx gives 503 (safe to repeat); an answer outside
  the contract, a repeated `next`, an id twice, a changing `entryCount` or a line count other than
  `entryCount` gives 502.

## Consequences

- A run is green only if the books balance and every client answer matches; counts alone would let
  a lost and an extra transfer cancel out. A duplicate send is one entry, one line.
- `generator.journal.retention` bounds how late reconciliation can run, unless control releases the
  journal after the verdict. With several banks, each statement would be matched separately.
