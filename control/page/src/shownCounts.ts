import type { BankView } from './api/client'

type BankCounts = { accepted: number; posted: number; rejected: number }

/** One snapshot may see a result before its acceptance, so in flight is kept at 0 or above. */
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
