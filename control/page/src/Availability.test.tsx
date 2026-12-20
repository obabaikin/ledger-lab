import { fireEvent, render, screen, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { Availability, availabilityLevel, health, meetsTarget } from './Availability'
import { dayAndMonth, utcDayAndMonth } from './format'
import { bank } from './test/fakeControl'
import { en } from './texts/en'

const NOW = Date.parse('2026-11-30T15:00:00Z')
const day = (daysBack: number) => new Date(Date.parse('2026-11-30T00:00:00Z') - daysBack * 86_400_000).toISOString().slice(0, 10)
const CHART_WIDTH = 300
const slotX = (slot: number) => (slot + 0.5) * (CHART_WIDTH / 30)

const chartOf = (testId: string) => {
  const svg = screen.getByTestId(testId).querySelector('svg')!
  vi.spyOn(svg, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 0, CHART_WIDTH, 40))
  return svg
}
const dayCaps = (testId: string) => within(screen.getByTestId(testId)).getByTestId('day-caps').textContent

const withPostingDays = (days: { day: string; count: number }[]) => {
  const view = bank()
  return { ...view, posting: { ...view.posting, targets: [{ ...view.posting.targets[0]!, days }, view.posting.targets[1]!] } }
}

describe('service levels', () => {
  it('color a level green below half of the budget, yellow from half to 90 %, red above it or with the SLO missed', () => {
    expect(health(0.49, false)).toBe('ok')
    expect(health(0.5, false)).toBe('warn')
    expect(health(0.9, false)).toBe('warn')
    expect(health(0.91, false)).toBe('bad')
    expect(health(0.1, true)).toBe('bad')
  })

  it('say the state in words next to the value', () => {
    const view = bank()
    render(
      <Availability
        bank={{
          ...view,
          slo: { ...view.slo, share: 0.9995, failed: 500, budgetUsed: 0.5 },
          posting: { ...view.posting, targets: [{ ...view.posting.targets[0]!, share: 0.94, budgetUsed: 0.1 }, view.posting.targets[1]!] },
        }}
      />,
    )

    expect(within(screen.getByTestId('slo-posting-0-value')).getByRole('img')).toHaveAccessibleName(en.availability.health.bad)
    expect(within(screen.getByTestId('slo-posting-1-value')).getByRole('img')).toHaveAccessibleName(en.availability.health.ok)
    expect(within(screen.getByTestId('slo-availability-value')).getByRole('img')).toHaveAccessibleName(en.availability.health.warn)
  })

  it('draw a bar for every day with a record and an empty slot for a day without, with the even pace at the budget over 30 days', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    const days = Array.from({ length: 30 }, (_, i) => ({ day: day(29 - i), count: i === 29 ? 3 : 1 }))
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, budget: 43, days } }} />)

    const card = within(screen.getByTestId('slo-availability'))
    const bars = card.getAllByTestId('day-bar')
    expect(bars).toHaveLength(30)
    expect(bars.at(-1)).toHaveAccessibleName(en.availability.failedRequestsOn(utcDayAndMonth(day(0)), '3'))
    expect(bars.at(-1)!.getAttribute('height')).toBe('40')
    expect(card.getByTestId('even-pace').getAttribute('y1')).toBe(String(40 - (43 / 30 / 3) * 40))
    expect(card.getByText(en.availability.daysAgo(30))).toBeInTheDocument()
  })

  it('leave a slot empty for a day without a record, bars the others in their place', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    const view = bank()
    const target = view.posting.targets[0]!
    render(<Availability bank={{ ...view, posting: { ...view.posting, targets: [{ ...target, days: [{ day: day(10), count: 50 }, { day: day(0), count: 0 }] }, view.posting.targets[1]!] } }} />)

    const bars = within(screen.getByTestId('slo-posting-0')).getAllByTestId('day-bar')
    expect(bars).toHaveLength(2)
    expect(bars.map((b) => b.getAttribute('x'))).toEqual([String(19 * 12), String(29 * 12)])
    expect(bars[0]).toHaveAccessibleName(en.availability.slowTransfersOn(utcDayAndMonth(day(10)), '50'))
  })

  it('keep a day with a few slow transfers visible next to a large day, and a day without any flat', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    render(<Availability bank={withPostingDays([{ day: day(2), count: 1000 }, { day: day(1), count: 3 }, { day: day(0), count: 0 }])} />)

    const bars = within(screen.getByTestId('slo-posting-0')).getAllByTestId('day-bar')
    expect(bars.map((b) => b.getAttribute('height'))).toEqual(['40', '2', '0'])
  })

  it('scale the bars to the largest day, drawing it full height while the even pace is above it', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, budget: 2_952_270, days: [{ day: day(1), count: 4_210 }, { day: day(0), count: 1_000 }] } }} />)

    const bars = within(screen.getByTestId('slo-availability')).getAllByTestId('day-bar')
    expect(bars.map((b) => b.getAttribute('height'))).toEqual(['40', String((1_000 / 4_210) * 40)])
  })

  it('give the even pace as a number a day instead of a line when it is above the largest day', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, budget: 2_952_270, days: [{ day: day(0), count: 4_210 }] } }} />)

    expect(within(screen.getByTestId('slo-availability')).queryByTestId('even-pace')).toBeNull()
    expect(dayCaps('slo-availability')).toBe(en.availability.daysAgo(30) + en.availability.evenPaceAbove('98,409') + en.availability.today)
  })

  it('draw the even pace as a line with its number a day and the line sign when it is within the scale', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, budget: 30, days: [{ day: day(0), count: 4 }] } }} />)

    expect(within(screen.getByTestId('slo-availability')).getByTestId('even-pace').getAttribute('y1')).toBe('30')
    expect(dayCaps('slo-availability')).toBe(en.availability.daysAgo(30) + en.availability.evenPace('1') + en.availability.today)
  })

  it('give the even pace as a number without a line when every day is zero', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, budget: 2_952_270, days: [{ day: day(1), count: 0 }, { day: day(0), count: 0 }] } }} />)

    const card = within(screen.getByTestId('slo-availability'))
    expect(card.queryByTestId('even-pace')).toBeNull()
    expect(card.getAllByTestId('day-bar').map((b) => b.getAttribute('height'))).toEqual(['0', '0'])
    expect(dayCaps('slo-availability')).toBe(en.availability.daysAgo(30) + en.availability.evenPaceAbove('98,409') + en.availability.today)
  })

  it('show the day under the mouse in place of the captions and highlight its bar', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    render(<Availability bank={withPostingDays([{ day: day(1), count: 4_210 }, { day: day(0), count: 7 }])} />)

    fireEvent.mouseMove(chartOf('slo-posting-0'), { clientX: slotX(28) })

    expect(dayCaps('slo-posting-0')).toBe(en.availability.slowTransfersOn(utcDayAndMonth(day(1)), '4,210'))
    const bars = within(screen.getByTestId('slo-posting-0')).getAllByTestId('day-bar')
    expect(bars.map((b) => b.classList.contains('at'))).toEqual([true, false])
  })

  it('bring the captions back when the mouse leaves the chart', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    render(<Availability bank={withPostingDays([{ day: day(0), count: 4_210 }])} />)
    const chart = chartOf('slo-posting-0')

    fireEvent.mouseMove(chart, { clientX: slotX(29) })
    fireEvent.mouseLeave(chart)

    expect(dayCaps('slo-posting-0')).toBe(en.availability.daysAgo(30) + en.availability.evenPace('1,667') + en.availability.today)
    expect(within(screen.getByTestId('slo-posting-0')).getByTestId('day-bar').classList.contains('at')).toBe(false)
  })

  it('keep the captions while the mouse is over a day without a record', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    render(<Availability bank={withPostingDays([{ day: day(0), count: 4_210 }])} />)

    fireEvent.mouseMove(chartOf('slo-posting-0'), { clientX: slotX(10) })

    expect(dayCaps('slo-posting-0')).toBe(en.availability.daysAgo(30) + en.availability.evenPace('1,667') + en.availability.today)
  })

  it('show the touched day in place of the captions', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    render(<Availability bank={withPostingDays([{ day: day(1), count: 4_210 }, { day: day(0), count: 7 }])} />)

    fireEvent.touchStart(chartOf('slo-posting-0'), { touches: [{ clientX: slotX(29) }] })

    expect(dayCaps('slo-posting-0')).toBe(en.availability.slowTransfersOn(utcDayAndMonth(day(0)), '7'))
  })

  it('say not measured before the first judged transfer, without a budget, and since when transfers are counted while the window is short', () => {
    const view = bank()
    const posting = {
      ...view.posting,
      since: '2026-11-17T03:00:00Z',
      judged: 0,
      targets: view.posting.targets.map((target) => ({ ...target, within: 0, share: null, budgetUsed: null, days: [] })),
    }
    render(<Availability bank={{ ...view, posting }} />)

    expect(screen.getByTestId('slo-posting-0-value')).toHaveTextContent(en.availability.notMeasured)
    expect(screen.queryByTestId('slo-posting-0-used')).toBeNull()
    expect(screen.getByTestId('slo-posting-0')).toHaveTextContent(en.availability.ofTransfers('95 %', en.availability.windowSince(dayAndMonth('2026-11-17T03:00:00Z'))))
    expect(screen.getByTestId('slo-availability')).toHaveTextContent(en.availability.ofRequests('99.9 %', en.availability.windowDays(30)))
    expect(screen.queryByText(/Transfers counted since/)).toBeNull()
  })

  it('name a bar by its UTC day for a visitor west of UTC too', () => {
    vi.stubEnv('TZ', 'America/New_York')
    try {
      vi.spyOn(Date, 'now').mockReturnValue(NOW)
      const view = bank()
      render(<Availability bank={{ ...view, slo: { ...view.slo, days: [{ day: '2026-11-30', count: 2 }] } }} />)

      expect(within(screen.getByTestId('slo-availability')).getByTestId('day-bar')).toHaveAccessibleName(en.availability.failedRequestsOn('30 Nov', '2'))
    } finally {
      vi.unstubAllEnvs()
    }
  })

  it('show slow of allowed transfers, fill the budget bar to its share and cap it at the whole bar when the SLO is missed', () => {
    const view = bank()
    render(<Availability bank={{ ...view, posting: { ...view.posting, targets: [{ ...view.posting.targets[0]!, within: 940_000, share: 0.94, budgetUsed: 1.2 }, view.posting.targets[1]!] } }} />)

    expect(screen.getByTestId('slo-posting-0-used')).toHaveTextContent(en.availability.usedTransfers('60,000', '50,000'))
    expect(screen.getByTestId('slo-posting-1-used')).toHaveTextContent(en.availability.usedTransfers('200', '10,000'))
    expect(within(screen.getByTestId('slo-posting-0')).getByRole('meter')).toHaveAttribute('aria-valuenow', '1')
  })

  it('meet the availability SLO with exactly 99.90 % of requests answered, miss it below', () => {
    const target = 0.999
    const atTarget = (1_000_000 - 1_000) / 1_000_000
    expect(meetsTarget(atTarget, target)).toBe(true)
    expect(meetsTarget((1_000_000 - 1_001) / 1_000_000, target)).toBe(false)
    const slo = bank().slo
    expect(availabilityLevel({ ...slo, share: atTarget, budgetUsed: 0.4 }).state).toBe('ok')
    expect(availabilityLevel({ ...slo, share: 0.9989, budgetUsed: 0.4 }).state).toBe('bad')
  })

  it('show availability as the share of requests answered, failed of allowed requests, failed requests by day, the requests left out and refused as busy', () => {
    vi.spyOn(Date, 'now').mockReturnValue(NOW)
    const view = bank()
    const slo = { ...view.slo, since: '2026-11-29T15:00:00Z', judged: 2_500_000, failed: 1_200, budget: 2_500, share: 0.99952, budgetUsed: 0.48, planned: 40_000, outside: 7_500, busyShare: 0.0002, days: [{ day: day(1), count: 1_150 }, { day: day(0), count: 50 }] }
    render(<Availability bank={{ ...view, slo }} />)

    const card = within(screen.getByTestId('slo-availability'))
    expect(screen.getByTestId('slo-availability-value')).toHaveTextContent('99.9520 %')
    expect(screen.getByTestId('slo-availability')).toHaveTextContent(en.availability.ofRequests('99.9 %', en.availability.windowSince(dayAndMonth('2026-11-29T15:00:00Z'))))
    expect(screen.getByTestId('slo-availability-used')).toHaveTextContent(en.availability.usedRequests('1,200', '2,500'))
    expect(card.getByRole('meter')).toHaveAttribute('aria-valuenow', '0.48')
    expect(card.getAllByTestId('day-bar').map((b) => b.getAttribute('aria-label'))).toEqual([
      en.availability.failedRequestsOn(utcDayAndMonth(day(1)), '1,150'),
      en.availability.failedRequestsOn(utcDayAndMonth(day(0)), '50'),
    ])
    expect(screen.getByTestId('availability-split')).toHaveTextContent(en.availability.availabilitySplit('40,000', '7,500'))
    expect(screen.getByTestId('busy')).toHaveTextContent(en.availability.busy('0.02 %'))
  })

  const answered = (failed: number, judged: number) => 1 - failed / judged
  const availabilityShown = (share: number) => {
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, share } }} />)
    return screen.getByTestId('slo-availability-value')
  }

  it('show availability to four decimals rounded down: 145 failed of 76,353,659 requests is 99.9998 %', () => {
    expect(availabilityShown(answered(145, 76_353_659))).toHaveTextContent('99.9998 %')
  })

  it('show one failed request of 76 million as 99.9999 %, never as 100.0000 %', () => {
    expect(availabilityShown(answered(1, 76_000_000))).toHaveTextContent('99.9999 %')
  })

  it('show 100.0000 % with no failed request', () => {
    expect(availabilityShown(answered(0, 76_000_000))).toHaveTextContent('100.0000 %')
  })

  it('show a share of 0.9999 as 99.9900 %', () => {
    expect(availabilityShown(0.9999)).toHaveTextContent('99.9900 %')
  })

  it('show a share that is a float error below 94.61 % as 94.6100 %, not one step lower', () => {
    expect(answered(3_234, 60_000)).toBeLessThan(0.9461)
    expect(availabilityShown(answered(3_234, 60_000))).toHaveTextContent('94.6100 %')
  })

  it('show posting within 3 s to four decimals rounded down too', () => {
    const view = bank()
    render(<Availability bank={{ ...view, posting: { ...view.posting, targets: [{ ...view.posting.targets[0]!, share: answered(1, 76_000_000) }, view.posting.targets[1]!] } }} />)

    expect(screen.getByTestId('slo-posting-0-value')).toHaveTextContent('99.9999 %')
  })

  it('state the targets with their own digits, not four rounded down', () => {
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, target: 0.999 } }} />)

    expect(screen.getByTestId('slo-availability')).toHaveTextContent(en.availability.ofRequests('99.9 %', en.availability.windowDays(30)))
    expect(screen.getByTestId('slo-posting-0')).toHaveTextContent(en.availability.ofTransfers('95 %', en.availability.windowDays(30)))
  })

  it('say availability is not measured before the first judged request, without a budget or a busy share', () => {
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, judged: 0, failed: 0, budget: 0, share: null, budgetUsed: null, busyShare: null } }} />)

    expect(screen.getByTestId('slo-availability-value')).toHaveTextContent(en.availability.notMeasured)
    expect(screen.queryByTestId('slo-availability-used')).toBeNull()
    expect(screen.queryByTestId('busy')).toBeNull()
  })
})
