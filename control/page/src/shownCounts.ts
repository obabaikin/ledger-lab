import type { BankView } from './api/client'

type BankCounts = { accepted: number; posted: number; rejected: number }

/**
 * Accepted, booked and rejected come from one snapshot of the projection, which may see a result before its acceptance:
 * accepted is at least what was booked or rejected, so in flight is never below 0.
 */
export function shownAccepted(t: BankCounts): number {
  return Math.max(t.accepted, t.posted + t.rejected)
}

/** The clients' count and the bank's come from different services read at different moments; a transfer is sent before it is accepted. */
function shownSent(sent: number | null, accepted: number): number | null {
  return sent === null ? null : Math.max(sent, accepted)
}

export function inFlight(t: BankCounts): number {
  return Math.max(0, t.accepted - t.posted - t.rejected)
}

export type BankCounters = { accepted: number; posted: number; rejected: number; movedCents: number; sent: number | null; refused: number | null }

export function bankCounters(bank: BankView): BankCounters {
  const t = bank.totals
  const accepted = shownAccepted(t)
  return {
    accepted,
    posted: t.posted,
    rejected: t.rejected,
    movedCents: t.postedAmountCents,
    sent: shownSent(bank.clients?.total?.sent ?? null, accepted),
    refused: bank.clients?.refused ?? null,
  }
}
