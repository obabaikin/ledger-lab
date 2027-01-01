export const NO_DATA = '—'
export const MS_PER_SECOND = 1000

export const count = (n: number) => Math.round(n).toLocaleString('en-US')

export const euros = (cents: number) =>
  '€' + (cents / 100).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

export const shown = (n: number | null | undefined, as: (n: number) => string = count) => (n == null ? NO_DATA : as(n))

const HOURS_AND_MINUTES: Intl.DateTimeFormatOptions = { hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }

export const hoursMinutes = (iso: string) => new Date(iso).toLocaleTimeString('en-GB', HOURS_AND_MINUTES)

export const clock = (iso: string) => new Date(iso).toLocaleTimeString('en-GB', { ...HOURS_AND_MINUTES, second: '2-digit' })

export const dayAndMonth = (iso: string) => new Date(iso).toLocaleDateString('en-GB', { day: 'numeric', month: 'short' })

/** A UTC day as the API names it (2026-11-30), not moved into the visitor's time zone. */
export const utcDayAndMonth = (day: string) => new Date(day).toLocaleDateString('en-GB', { day: 'numeric', month: 'short', timeZone: 'UTC' })

/** A UTC calendar month as the API names it (2026-11). */
export const monthAndYear = (month: string) => new Date(month).toLocaleDateString('en-GB', { month: 'short', year: 'numeric', timeZone: 'UTC' })

export const percent = (share: number, digits: number) => `${(share * 100).toFixed(digits)} %`

const FLOAT_ERROR_DIGITS = 6
/** With the digits the share has: a target of 99.95 % rounded to fewer would read as 100 %. */
export const percentExact = (share: number) => `${Number((share * 100).toFixed(FLOAT_ERROR_DIGITS))} %`

const PERCENT = 100
/** In steps of the last digit shown: absorbs a float error such as 1 - 3234 / 60000 = 0.94609999…, yet far below one request in 76 million. */
const FLOOR_TOLERANCE = 1e-6

/** Rounded down, so a share below 1 never shows as 100 %. */
export const percentDown = (share: number, digits: number) => {
  const scale = PERCENT * 10 ** digits
  return `${(Math.floor(share * scale + FLOOR_TOLERANCE) / 10 ** digits).toFixed(digits)} %`
}

export const rate = (tps: number) => String(Math.round(tps))
