import { useCallback, useState } from 'react'
import { api, type BankView, type MonthLevels, type ServiceLevels } from './api/client'
import { REPOSITORY_URL } from './Diagram'
import { count, dayAndMonth, hoursMinutes, monthAndYear, MS_PER_SECOND, percent, percentDown, utcDayAndMonth } from './format'
import type { Section } from './sections'
import { t } from './texts'
import { usePolling } from './usePolling'

const VALUE_DIGITS = 4
const AVAILABILITY_TARGET_DIGITS = 1
const POSTING_TARGET_DIGITS = 0
const BUSY_DIGITS = 2
const BUDGET_DIGITS = 1
const WARN_FROM = 0.5
const BAD_ABOVE = 0.9
const WHOLE_BUDGET = 1
const BAR_WIDTH = 10
const BAR_GAP = 2
const BARS_HEIGHT = 40
const MIN_BAR_HEIGHT = 2
const ZERO_HEIGHT = 1
const MONTHS_LISTED = 12
const LEVELS_POLL_MS = 60_000
const CURRENT = 'current'
const LAST_MONTHS = 'last-months'
const SLO: Section = 'slo'
const SLO_URL = `${REPOSITORY_URL}/blob/main/docs/guides/slo.md`

type Health = keyof typeof t.availability.health
type Slo = BankView['slo']
type Day = Slo['days'][number]
type Posting = BankView['posting']
type Target = Posting['targets'][number]

export const health = (used: number): Health => (used > BAD_ABOVE ? 'bad' : used >= WARN_FROM ? 'warn' : 'ok')

export type Level = { value: string | null; used: number | null; state: Health | null; stateText: string | null }

export const meetsTarget = (share: number, target: number) => share >= target

function level(share: number | null, used: number | null, target: number, ended: boolean): Level {
  if (share === null) return { value: null, used, state: null, stateText: null }
  const value = percentDown(share, VALUE_DIGITS)
  if (used !== null && !ended) return { value, used, state: health(used), stateText: t.availability.health[health(used)] }
  const outcome = meetsTarget(share, target) ? 'ok' : 'bad'
  return { value, used, state: outcome, stateText: (ended ? t.availability.outcome : t.availability.health)[outcome] }
}

export const availabilityLevel = (slo: Slo): Level => level(slo.share, slo.budgetUsed, slo.target, slo.ended)

export const postingLevel = (posting: Posting, target: Target): Level => level(target.share, target.budgetUsed, target.target, posting.ended)

const twoDigits = (n: number) => String(n).padStart(2, '0')

const daysIn = (month: string) => {
  const first = new Date(month)
  return new Date(Date.UTC(first.getUTCFullYear(), first.getUTCMonth() + 1, 0)).getUTCDate()
}

const monthsBack = (month: string, back: number) => {
  const first = new Date(month)
  return new Date(Date.UTC(first.getUTCFullYear(), first.getUTCMonth() - back, 1)).toISOString().slice(0, 'yyyy-mm'.length)
}

type Slot = { key: string; value: number; label: string } | null
type Mark = { value: number; within: string; above: string }

function Bars(props: { slots: Slot[]; mark: Mark | null; from: string; to: string; state: Health }) {
  const { slots, mark } = props
  const [at, setAt] = useState<number | null>(null)
  const top = Math.max(0, ...slots.map((slot) => slot?.value ?? 0))
  const markInScale = mark !== null && mark.value <= top
  const width = slots.length * (BAR_WIDTH + BAR_GAP)
  const y = (value: number) => BARS_HEIGHT - (top === 0 ? 0 : (value / top) * BARS_HEIGHT)
  const barTop = (value: number) => (value > 0 ? Math.min(y(value), BARS_HEIGHT - MIN_BAR_HEIGHT) : BARS_HEIGHT - ZERO_HEIGHT)
  const slotAt = (svg: SVGSVGElement, clientX: number) => {
    const box = svg.getBoundingClientRect()
    return Math.floor(((clientX - box.left) / Math.max(box.width, 1)) * slots.length)
  }
  const atLabel = at === null ? null : slots[at]?.label ?? null
  const className = (slot: { value: number }, i: number) => [slot.value === 0 && 'zero', i === at && 'at'].filter(Boolean).join(' ') || undefined
  return (
    <div className={`dayBars ${props.state}`}>
      <svg
        viewBox={`0 0 ${width} ${BARS_HEIGHT}`}
        preserveAspectRatio="none"
        onMouseMove={(e) => setAt(slotAt(e.currentTarget, e.clientX))}
        onMouseLeave={() => setAt(null)}
        onTouchStart={(e) => {
          const touch = e.touches[0]
          if (touch) setAt(slotAt(e.currentTarget, touch.clientX))
        }}
      >
        {slots.map((slot, i) =>
          slot === null ? null : (
            <rect
              key={slot.key}
              data-testid="day-bar"
              className={className(slot, i)}
              x={i * (BAR_WIDTH + BAR_GAP)}
              y={barTop(slot.value)}
              width={BAR_WIDTH}
              height={BARS_HEIGHT - barTop(slot.value)}
              aria-label={slot.label}
            >
              <title>{slot.label}</title>
            </rect>
          ),
        )}
        {markInScale && <line data-testid="even-pace" className="evenPace" x1={0} x2={width} y1={y(mark.value)} y2={y(mark.value)} />}
      </svg>
      <p className="cap dayCaps" data-testid="day-caps">
        {atLabel === null ? (
          <>
            <span>{props.from}</span>
            {mark && <span>{markInScale ? mark.within : mark.above}</span>}
            <span>{props.to}</span>
          </>
        ) : (
          <span>{atLabel}</span>
        )}
      </p>
    </div>
  )
}

type Window = { month: string; ended: boolean; since: string | null }

function DayBars(props: { days: Day[]; window: Window; budget: number | null; label: (date: string, count: string) => string; state: Health }) {
  const { month, since } = props.window
  const length = daysIn(month)
  const byDay = new Map(props.days.map((d) => [d.day, d.count]))
  const dayOf = (n: number) => `${month}-${twoDigits(n)}`
  const slots = Array.from({ length }, (_, i): Slot => {
    const day = dayOf(i + 1)
    const value = byDay.get(day)
    return value === undefined ? null : { key: day, value, label: props.label(utcDayAndMonth(day), count(value)) }
  })
  const counted = length - (since === null ? 0 : new Date(since).getUTCDate() - 1)
  const even = props.budget === null ? null : props.budget / counted
  const mark = even === null ? null : { value: even, within: t.availability.evenPace(count(even)), above: t.availability.evenPaceAbove(count(even)) }
  return <Bars slots={slots} mark={mark} from={utcDayAndMonth(dayOf(1))} to={utcDayAndMonth(dayOf(length))} state={props.state} />
}

type CardProps = {
  testId: string
  title: string
  level: Level
  sub: string
  usedText: (budget: string) => string
  days: Day[]
  window: Window
  budget: number | null
  dayLabel: (date: string, count: string) => string
}

const budgetText = (used: number, ended: boolean) =>
  ended ? t.availability.budgetUsedOnceOver(percent(used, BUDGET_DIGITS)) : t.availability.budgetLeft(percentDown(Math.max(0, WHOLE_BUDGET - used), BUDGET_DIGITS))

function Card(p: CardProps) {
  const { value, used, state, stateText } = p.level
  return (
    <div className="sloCard" data-testid={p.testId}>
      <h4>{p.title}</h4>
      <p className="sloValue" data-testid={`${p.testId}-value`}>
        {state && stateText && <span className={`dot ${state}`} role="img" aria-label={stateText} />}
        {value ?? t.availability.notMeasured}
      </p>
      <p className="cap">{p.sub}</p>
      {used !== null && state && p.budget !== null && (
        <>
          <div className="budgetRow">
            <div className="budgetBar" role="meter" aria-label={t.availability.budgetUsed} aria-valuemin={0} aria-valuemax={1} aria-valuenow={Math.min(used, WHOLE_BUDGET)}>
              <i className={state} style={{ width: `${Math.min(used, WHOLE_BUDGET) * 100}%` }} />
            </div>
            <span className="used" data-testid={`${p.testId}-used`}>{p.usedText(count(p.budget))}</span>
          </div>
          <p className="cap" data-testid={`${p.testId}-budget`}>{budgetText(used, p.window.ended)}</p>
        </>
      )}
      {state && p.budget === null && <p className="cap" data-testid={`${p.testId}-budget`}>{t.availability.noForecast}</p>}
      {state && <DayBars days={p.days} window={p.window} budget={p.budget} label={p.dayLabel} state={state} />}
    </div>
  )
}

const windowText = ({ month, since }: Window) =>
  since === null ? monthAndYear(month) : t.availability.windowSince(utcDayAndMonth(since))

const postingTestId = (index: number) => `slo-posting-${index}`
const postingTitle = (target: Target) => t.availability.postingTitle(target.thresholdMs / MS_PER_SECOND)
const availabilityGoal = (slo: Slo) => percent(slo.target, AVAILABILITY_TARGET_DIGITS)
const postingGoal = (target: Target) => percent(target.target, POSTING_TARGET_DIGITS)

function MonthCards({ slo, posting }: ServiceLevels) {
  return (
    <>
      <div className="sloCards">
        <Card
          testId="slo-availability"
          title={t.availability.availabilityTitle}
          level={availabilityLevel(slo)}
          sub={t.availability.ofRequests(availabilityGoal(slo), windowText(slo))}
          usedText={(budget) => t.availability.usedRequests(count(slo.failed), budget)}
          days={slo.days}
          window={slo}
          budget={slo.budget}
          dayLabel={t.availability.failedRequestsOn}
        />
        {posting.targets.map((target, index) => (
          <Card
            key={target.thresholdMs}
            testId={postingTestId(index)}
            title={postingTitle(target)}
            level={postingLevel(posting, target)}
            sub={t.availability.ofTransfers(postingGoal(target), windowText(posting))}
            usedText={(budget) => t.availability.usedTransfers(count(posting.judged - target.within), budget)}
            days={target.days}
            window={posting}
            budget={target.budget}
            dayLabel={t.availability.slowTransfersOn}
          />
        ))}
      </div>
      <p className="hint sloFoot">
        <span data-testid="availability-split">{t.availability.availabilitySplit(count(slo.planned), count(slo.outside))}</span>
        {slo.busyShare !== null && <span data-testid="busy">{t.availability.busy(percent(slo.busyShare, BUSY_DIGITS))}</span>}
        <span data-testid="posting-split">{t.availability.postingSplit(count(posting.planned), count(posting.outside))}</span>
      </p>
    </>
  )
}

type MonthLevel = MonthLevels['availability']

function MonthsCard(props: { testId: string; title: string; goal: string; current: string; months: { month: string; ended: boolean; level: MonthLevel | undefined }[] }) {
  const byMonth = new Map(props.months.map((m) => [m.month, m.level]))
  const ended = props.months.flatMap((m) => (m.ended && m.level?.budgetUsed != null ? [m.level.budgetUsed] : []))
  const kept = ended.filter((used) => used <= WHOLE_BUDGET).length
  const slots = Array.from({ length: MONTHS_LISTED }, (_, i): Slot => {
    const month = monthsBack(props.current, MONTHS_LISTED - 1 - i)
    const found = byMonth.get(month)
    if (found?.budgetUsed == null || found.share === null) return null
    const label = t.availability.monthUsed(monthAndYear(month), percent(found.budgetUsed, BUDGET_DIGITS), percentDown(found.share, VALUE_DIGITS))
    return { key: month, value: found.budgetUsed, label }
  })
  const state = kept === ended.length ? 'ok' : 'bad'
  return (
    <div className="sloCard" data-testid={props.testId}>
      <h4>{props.title}</h4>
      <p className="sloValue" data-testid={`${props.testId}-value`}>
        {ended.length > 0 && <span className={`dot ${state}`} role="img" aria-label={t.availability.outcome[state]} />}
        {ended.length === 0 ? t.availability.notMeasured : t.availability.keptMonths(count(kept), count(ended.length))}
      </p>
      <p className="cap">{t.availability.ofMonths(props.goal)}</p>
      <Bars
        slots={slots}
        mark={{ value: WHOLE_BUDGET, within: t.availability.budgetByMonthWithLine, above: t.availability.budgetByMonth }}
        from={monthAndYear(monthsBack(props.current, MONTHS_LISTED - 1))}
        to={monthAndYear(props.current)}
        state={state}
      />
    </div>
  )
}

function useLevels<T>(read: () => Promise<T>): { view: T | null; lost: boolean } {
  const [view, setView] = useState<T | null>(null)
  const [lost, setLost] = useState(false)
  const poll = useCallback(async () => {
    try {
      setView(await read())
      setLost(false)
    } catch {
      setLost(true)
    }
  }, [read])
  usePolling(poll, LEVELS_POLL_MS, true)
  return { view, lost }
}

const Unavailable = () => <p className="hint">{t.availability.unavailable}</p>

function PastMonth({ month }: { month: string }) {
  const { view, lost } = useLevels(useCallback(() => api.serviceLevels(month), [month]))
  return (
    <>
      {lost && <Unavailable />}
      {view && <MonthCards {...view} />}
    </>
  )
}

function LastMonths({ slo, posting }: ServiceLevels) {
  const { view, lost } = useLevels(api.months)
  const of = (pick: (m: MonthLevels) => MonthLevel | undefined) => view?.months.map((m) => ({ month: m.month, ended: m.ended, level: pick(m) })) ?? []
  return (
    <>
      {lost && <Unavailable />}
      {view && (
        <div className="sloCards">
          <MonthsCard testId="slo-availability" title={t.availability.availabilityTitle} goal={availabilityGoal(slo)} current={slo.month} months={of((m) => m.availability)} />
          {posting.targets.map((target, index) => (
            <MonthsCard key={target.thresholdMs} testId={postingTestId(index)} title={postingTitle(target)} goal={postingGoal(target)} current={slo.month} months={of((m) => m.posting[index])} />
          ))}
        </div>
      )}
    </>
  )
}

function pastMonths(startedAt: string | null, current: string): string[] {
  if (startedAt === null) return []
  const first = monthsBack(startedAt, 0)
  return Array.from({ length: MONTHS_LISTED - 1 }, (_, i) => monthsBack(current, i + 1)).filter((month) => month >= first)
}

export function Availability({ bank }: { bank: BankView }) {
  const { slo, posting, maintenance } = bank
  const [picked, setPicked] = useState(CURRENT)
  return (
    <section className="card" id={SLO} aria-label={t.availability.heading}>
      <h2>{t.availability.heading}</h2>
      <p className="question">{t.availability.question}</p>
      <label className="rangePicker">
        {t.availability.monthLabel}{' '}
        <select value={picked} onChange={(e) => setPicked(e.target.value)}>
          <option value={CURRENT}>{monthAndYear(slo.month)}</option>
          {pastMonths(bank.startedAt, slo.month).map((month) => (
            <option key={month} value={month}>
              {monthAndYear(month)}
            </option>
          ))}
          <option value={LAST_MONTHS}>{t.availability.lastMonths}</option>
        </select>
      </label>
      {picked === CURRENT ? (
        <MonthCards slo={slo} posting={posting} />
      ) : picked === LAST_MONTHS ? (
        <LastMonths slo={slo} posting={posting} />
      ) : (
        <PastMonth key={picked} month={picked} />
      )}
      <p className="hint sloFoot">
        <span data-testid="maintenance">
          {maintenance === null
            ? t.availability.noUpdate
            : t.availability.update(dayAndMonth(maintenance.from), hoursMinutes(maintenance.from), hoursMinutes(maintenance.to))}
        </span>
      </p>
      <details className="hint">
        <summary>{t.availability.ruleSummary}</summary>
        <p>
          {t.availability.sliIntro} {t.availability.rule}{' '}
          <a href={SLO_URL} target="_blank" rel="noopener">
            {t.availability.howMeasured}
          </a>
        </p>
      </details>
    </section>
  )
}
