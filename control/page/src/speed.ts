import type { BankView } from './api/client'

type Clients = NonNullable<BankView['clients']>

export type Speed = { tps: number; pulse: boolean }

export const clientsSpeed = (clients: Clients | null): Speed | null =>
  clients === null ? null : clients.pulse ? { tps: clients.pulse.tps, pulse: true } : { tps: clients.targetTps, pulse: false }
