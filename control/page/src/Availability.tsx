import { useState } from 'react'
import type { BankView } from './api/client'
import { REPOSITORY_URL } from './Diagram'
import { count, dayAndMonth, hoursMinutes, MS_PER_SECOND, percent, percentDown, utcDayAndMonth } from './format'
import type { Section } from './sections'
import { t } from './texts'

const VALUE_DIGITS = 4
const AVAILABILITY_TARGET_DIGITS = 1
const POSTING_TARGET_DIGITS = 0
const BUSY_DIGITS = 2
const WARN_FROM = 0.5
const BAD_ABOVE = 0.9
const MS_PER_DAY = 86_400_000
const BAR_WIDTH = 10
const BAR_GAP = 2
const BARS_HEIGHT = 40
const MIN_BAR_HEIGHT = 2
const SLO: Section = 'slo'
const SLO_URL = `${REPOSITORY_URL}/blob/main/docs/guides/slo.md`

export type Health = keyof typeof t.availability.health
type Slo = BankView['slo']
type Day = Slo['days'][number]
type Posting = BankView['posting']
type Target = Posting['targets'][number]

export const health = (used: number, missed: boolean): Health =>
  missed || used > BAD_ABOVE ? 'bad' : used >= WARN_FROM ? 'warn' : 'ok'

export type Level = { value: string | null; used: number | null; state: Health | null }

const level = (share: number | null, used: number | null, missed: boolean): Level => ({
  value: share === null ? null : percentDown(share, VALUE_DIGITS),
  used,
  state: used === null ? null : health(used, missed),
})

export const meetsTarget = (share: number, target: number) => share >= target

const missed = (share: number | null, target: number) => share !== null && !meetsTarget(share, target)

export const availabilityLevel = (slo: Slo): Level => level(slo.share, slo.budgetUsed, missed(slo.share, slo.target))

export const postingLevel = (target: Target): Level => level(target.share, target.budgetUsed, missed(target.share, target.target))

const isoDay = (ms: number) => new Date(ms).toISOString().slice(0, 10)

function DayBars(props: { days: Day[]; windowDays: number; budget: number; label: (date: string, count: string) => string; now: number; state: Health }) {
  const { days, windowDays, budget } = props
  const [at, setAt] = useState<number | null>(null)
  const even = budget / windowDays
  const top = Math.max(0, ...days.map((d) => d.count))
  const evenInScale = even <= top
  const byDay = new Map(days.map((d) => [d.day, d.count]))
  const today = Math.floor(props.now / MS_PER_DAY) * MS_PER_DAY
  const width = windowDays * (BAR_WIDTH + BAR_GAP)
  const y = (value: number) => BARS_HEIGHT - (top === 0 ? 0 : (value / top) * BARS_HEIGHT)
  const barTop = (value: number) => (value > 0 ? Math.min(y(value), BARS_HEIGHT - MIN_BAR_HEIGHT) : y(value))
  const slots = Array.from({ length: windowDays }, (_, i) => {
    const day = isoDay(today - (windowDays - 1 - i) * MS_PER_DAY)
    const value = byDay.get(day)
    return value === undefined ? null : { day, value, label: props.label(utcDayAndMonth(day), count(value)) }
  })
  const slotAt = (svg: SVGSVGElement, clientX: number) => {
    const box = svg.getBoundingClientRect()
    return Math.floor(((clientX - box.left) / Math.max(box.width, 1)) * windowDays)
  }
  const atLabel = at === null ? null : slots[at]?.label ?? null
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
              key={slot.day}
              data-testid="day-bar"
              className={i === at ? 'at' : undefined}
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
        {evenInScale && <line data-testid="even-pace" className="evenPace" x1={0} x2={width} y1={y(even)} y2={y(even)} />}
      </svg>
      <p className="cap dayCaps" data-testid="day-caps">
        {atLabel === null ? (
          <>
            <span>{t.availability.daysAgo(windowDays)}</span>
            <span>{(evenInScale ? t.availability.evenPace : t.availability.evenPaceAbove)(count(Math.round(even)))}</span>
            <span>{t.availability.today}</span>
          </>
        ) : (
          <span>{atLabel}</span>
        )}
      </p>
    </div>
  )
}

type CardProps = {
  testId: string
  title: string
  level: Level
  sub: string
  usedText: string
  days: Day[]
  windowDays: number
  budget: number
  dayLabel: (date: string, count: string) => string
}

function Card(p: CardProps) {
  const { value, used, state } = p.level
  return (
    <div className="sloCard" data-testid={p.testId}>
      <h4>{p.title}</h4>
      <p className="sloValue" data-testid={`${p.testId}-value`}>
        {state && <span className={`dot ${state}`} role="img" aria-label={t.availability.health[state]} />}
        {value ?? t.availability.notMeasured}
      </p>
      <p className="cap">{p.sub}</p>
      {used !== null && state && (
        <>
          <div className="budgetRow">
            <div className="budgetBar" role="meter" aria-label={t.availability.budgetUsed} aria-valuemin={0} aria-valuemax={1} aria-valuenow={Math.min(used, 1)}>
              <i className={state} style={{ width: `${Math.min(used, 1) * 100}%` }} />
            </div>
            <span className="used" data-testid={`${p.testId}-used`}>{p.usedText}</span>
          </div>
          <p className="cap">{t.availability.budgetUsed}</p>
          <DayBars days={p.days} windowDays={p.windowDays} budget={p.budget} label={p.dayLabel} now={Date.now()} state={state} />
        </>
      )}
    </div>
  )
}

const sloWindow = (level: { since: string | null; windowDays: number }) =>
  level.since === null ? t.availability.windowDays(level.windowDays) : t.availability.windowSince(dayAndMonth(level.since))

function postingCards(posting: Posting) {
  return posting.targets.map((target, index) => {
    const goal = percent(target.target, POSTING_TARGET_DIGITS)
    const budget = posting.judged * (1 - target.target)
    return (
      <Card
        key={target.thresholdMs}
        testId={`slo-posting-${index}`}
        title={t.availability.postingTitle(target.thresholdMs / MS_PER_SECOND)}
        level={postingLevel(target)}
        sub={t.availability.ofTransfers(goal, sloWindow(posting))}
        usedText={t.availability.usedTransfers(count(posting.judged - target.within), count(Math.floor(budget)))}
        days={target.days}
        windowDays={posting.windowDays}
        budget={budget}
        dayLabel={t.availability.slowTransfersOn}
      />
    )
  })
}

export function Availability({ bank }: { bank: BankView }) {
  const { slo, posting, maintenance } = bank
  return (
    <section className="card" id={SLO} aria-label={t.availability.heading}>
      <h2>{t.availability.heading}</h2>
      <p className="question">{t.availability.question}</p>
      <div className="sloCards">
        <Card
          testId="slo-availability"
          title={t.availability.availabilityTitle}
          level={availabilityLevel(slo)}
          sub={t.availability.ofRequests(percent(slo.target, AVAILABILITY_TARGET_DIGITS), sloWindow(slo))}
          usedText={t.availability.usedRequests(count(slo.failed), count(slo.budget))}
          days={slo.days}
          windowDays={slo.windowDays}
          budget={slo.budget}
          dayLabel={t.availability.failedRequestsOn}
        />
        {postingCards(posting)}
      </div>
      <p className="hint sloFoot">
        <span data-testid="availability-split">{t.availability.availabilitySplit(count(slo.planned), count(slo.outside))}</span>
        {slo.busyShare !== null && <span data-testid="busy">{t.availability.busy(percent(slo.busyShare, BUSY_DIGITS))}</span>}
        <span data-testid="posting-split">{t.availability.postingSplit(count(posting.planned), count(posting.outside))}</span>
        <span data-testid="maintenance">
          {maintenance === null
            ? t.availability.noUpdate
            : t.availability.update(dayAndMonth(maintenance.from), hoursMinutes(maintenance.from), hoursMinutes(maintenance.to))}
        </span>
      </p>
      <details className="hint">
        <summary>{t.availability.ruleSummary}</summary>
        <p>
          {t.availability.sliIntro(slo.windowDays)} {t.availability.rule}{' '}
          <a href={SLO_URL} target="_blank" rel="noopener">
            {t.availability.howMeasured}
          </a>
        </p>
      </details>
    </section>
  )
}
