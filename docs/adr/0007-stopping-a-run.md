# ADR 0007: Stopping a run stops the clients, not the bank

Status: superseded by [ADR 0021](0021-one-bank-around-the-clock.md) · Date: 2026-10-09 · Updated: 2026-10-09 · Superseded: 2026-11-15

**Context.** An early stop cancelled everything at once: sent requests were counted as failed and
the "open requests" counter could stay above zero.

**Decision.**
- **A graceful stop**: `RUNNING → STOPPING → STOPPED`, no new transfers, retries or late duplicates;
  sent requests run until answered, up to a grace period of connect timeout + requested wait +
  request timeout + 1 s. `POST /internal/simulations/{id}/stop` answers 202 while stopping and 200
  with the final state once ended; `POST`, not `DELETE`, as the run stays readable.
- **Still open after the grace period means unknown.** A transfer ends acknowledged (any 2xx on any
  send, duplicates included), else unknown (any send may have arrived; a last-attempt 5xx or timeout,
  a stop included), else failed (4xx, or nothing reached the gateway), per ADR 0006. Duplicates count
  in `duplicatesSent`.
- **The bank keeps working**: accepted = published = applied after a stop too.

**Consequences.**
- `requested = acknowledged + failed + unknown` once nothing is in flight; acknowledged ≤ accepted
  ≤ acknowledged + unknown. A stopped run is shown stopped, not failed; control waits for any final
  state with a timeout.
- A stop takes up to 13 s by default (2 s connect, 5 s wait, 5 s request, 1 s). A run ending on its
  own waits for every open request (about 40 s over three attempts) and its pending duplicates.
