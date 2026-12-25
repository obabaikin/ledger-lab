import { fireEvent, render, screen, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { Availability, availabilityLevel, health, meetsTarget } from './Availability'
import { utcDayAndMonth } from './format'
import { bank, fakeControl } from './test/fakeControl'
import { en } from './texts/en'

const day = (daysBack: number) => `2026-11-${String(30 - daysBack).padStart(2, '0')}`
const FIRST = '1 Nov'
const LAST = '30 Nov'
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
  it('color the month under way green below half of the budget, yellow from half to 90 %, red above it', () => {
    expect(health(0.49)).toBe('ok')
    expect(health(0.5)).toBe('warn')
    expect(health(0.9)).toBe('warn')
    expect(health(0.91)).toBe('bad')
  })

  it('judge a month that is over by its SLO alone: 95 % of the budget used still meets it', () => {
    const slo = { ...bank().slo, ended: true }
    expect(availabilityLevel({ ...slo, share: 0.99905, budgetUsed: 0.95 })).toMatchObject({ state: 'ok', stateText: en.availability.outcome.ok })
    expect(availabilityLevel({ ...slo, share: 0.9989, budgetUsed: 1.1 })).toMatchObject({ state: 'bad', stateText: en.availability.outcome.bad })
  })

  it('keep the month under way green while its share is below the SLO but the forecast budget lasts', () => {
    expect(availabilityLevel({ ...bank().slo, share: 0.998, budgetUsed: 0.2 }).state).toBe('ok')
  })

  it('say the state in words next to the value', () => {
    const view = bank()
    render(
      <Availability
        bank={{
          ...view,
          slo: { ...view.slo, share: 0.9995, failed: 500, budgetUsed: 0.5 },
          posting: { ...view.posting, targets: [{ ...view.posting.targets[0]!, share: 0.94, budgetUsed: 1.2 }, view.posting.targets[1]!] },
        }}
      />,
    )

    expect(within(screen.getByTestId('slo-posting-0-value')).getByRole('img')).toHaveAccessibleName(en.availability.health.bad)
    expect(within(screen.getByTestId('slo-posting-1-value')).getByRole('img')).toHaveAccessibleName(en.availability.health.ok)
    expect(within(screen.getByTestId('slo-availability-value')).getByRole('img')).toHaveAccessibleName(en.availability.health.warn)
  })

  it('draw a bar for every day with a record and an empty slot for a day without, with the even pace at the budget over the days of the month', () => {
    const days = Array.from({ length: 30 }, (_, i) => ({ day: day(29 - i), count: i === 29 ? 3 : 1 }))
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, budget: 43, days } }} />)

    const card = within(screen.getByTestId('slo-availability'))
    const bars = card.getAllByTestId('day-bar')
    expect(bars).toHaveLength(30)
    expect(bars.at(-1)).toHaveAccessibleName(en.availability.failedRequestsOn(utcDayAndMonth(day(0)), '3'))
    expect(bars.at(-1)!.getAttribute('height')).toBe('40')
    expect(card.getByTestId('even-pace').getAttribute('y1')).toBe(String(40 - (43 / 30 / 3) * 40))
    expect(card.getByText(FIRST)).toBeInTheDocument()
    expect(card.getByText(LAST)).toBeInTheDocument()
  })

  it('leave a slot empty for a day without a record, bars the others in their place', () => {
    const view = bank()
    const target = view.posting.targets[0]!
    render(<Availability bank={{ ...view, posting: { ...view.posting, targets: [{ ...target, days: [{ day: day(10), count: 50 }, { day: day(0), count: 0 }] }, view.posting.targets[1]!] } }} />)

    const bars = within(screen.getByTestId('slo-posting-0')).getAllByTestId('day-bar')
    expect(bars).toHaveLength(2)
    expect(bars.map((b) => b.getAttribute('x'))).toEqual([String(19 * 12), String(29 * 12)])
    expect(bars[0]).toHaveAccessibleName(en.availability.slowTransfersOn(utcDayAndMonth(day(10)), '50'))
  })

  it('keep a day with a few slow transfers visible next to a large day, and a day without any as a thin line', () => {
    render(<Availability bank={withPostingDays([{ day: day(2), count: 1000 }, { day: day(1), count: 3 }, { day: day(0), count: 0 }])} />)

    const bars = within(screen.getByTestId('slo-posting-0')).getAllByTestId('day-bar')
    expect(bars.map((b) => b.getAttribute('height'))).toEqual(['40', '2', '1'])
    expect(bars.map((b) => b.classList.contains('zero'))).toEqual([false, false, true])
  })

  it('scale the bars to the largest day, drawing it full height while the even pace is above it', () => {
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, budget: 2_952_270, days: [{ day: day(1), count: 4_210 }, { day: day(0), count: 1_000 }] } }} />)

    const bars = within(screen.getByTestId('slo-availability')).getAllByTestId('day-bar')
    expect(bars.map((b) => b.getAttribute('height'))).toEqual(['40', String((1_000 / 4_210) * 40)])
  })

  it('give the even pace as a number a day instead of a line when it is above the largest day', () => {
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, budget: 2_952_270, days: [{ day: day(0), count: 4_210 }] } }} />)

    expect(within(screen.getByTestId('slo-availability')).queryByTestId('even-pace')).toBeNull()
    expect(dayCaps('slo-availability')).toBe(FIRST + en.availability.evenPaceAbove('98,409') + LAST)
  })

  it('draw the even pace as a line with its number a day and the line sign when it is within the scale', () => {
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, budget: 30, days: [{ day: day(0), count: 4 }] } }} />)

    expect(within(screen.getByTestId('slo-availability')).getByTestId('even-pace').getAttribute('y1')).toBe('30')
    expect(dayCaps('slo-availability')).toBe(FIRST + en.availability.evenPace('1') + LAST)
  })

  it('give the even pace as a number without a line when every day is zero', () => {
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, budget: 2_952_270, days: [{ day: day(1), count: 0 }, { day: day(0), count: 0 }] } }} />)

    const card = within(screen.getByTestId('slo-availability'))
    expect(card.queryByTestId('even-pace')).toBeNull()
    expect(card.getAllByTestId('day-bar').map((b) => b.getAttribute('height'))).toEqual(['1', '1'])
    expect(dayCaps('slo-availability')).toBe(FIRST + en.availability.evenPaceAbove('98,409') + LAST)
  })

  it('show the day under the mouse in place of the captions and highlight its bar', () => {
    render(<Availability bank={withPostingDays([{ day: day(1), count: 4_210 }, { day: day(0), count: 7 }])} />)

    fireEvent.mouseMove(chartOf('slo-posting-0'), { clientX: slotX(28) })

    expect(dayCaps('slo-posting-0')).toBe(en.availability.slowTransfersOn(utcDayAndMonth(day(1)), '4,210'))
    const bars = within(screen.getByTestId('slo-posting-0')).getAllByTestId('day-bar')
    expect(bars.map((b) => b.classList.contains('at'))).toEqual([true, false])
  })

  it('bring the captions back when the mouse leaves the chart', () => {
    render(<Availability bank={withPostingDays([{ day: day(0), count: 4_210 }])} />)
    const chart = chartOf('slo-posting-0')

    fireEvent.mouseMove(chart, { clientX: slotX(29) })
    fireEvent.mouseLeave(chart)

    expect(dayCaps('slo-posting-0')).toBe(FIRST + en.availability.evenPace('1,667') + LAST)
    expect(within(screen.getByTestId('slo-posting-0')).getByTestId('day-bar').classList.contains('at')).toBe(false)
  })

  it('keep the captions while the mouse is over a day without a record', () => {
    render(<Availability bank={withPostingDays([{ day: day(0), count: 4_210 }])} />)

    fireEvent.mouseMove(chartOf('slo-posting-0'), { clientX: slotX(10) })

    expect(dayCaps('slo-posting-0')).toBe(FIRST + en.availability.evenPace('1,667') + LAST)
  })

  it('show the touched day in place of the captions', () => {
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
      targets: view.posting.targets.map((target) => ({ ...target, within: 0, share: null, budget: null, budgetUsed: null, days: [] })),
    }
    render(<Availability bank={{ ...view, posting }} />)

    expect(screen.getByTestId('slo-posting-0-value')).toHaveTextContent(en.availability.notMeasured)
    expect(screen.queryByTestId('slo-posting-0-used')).toBeNull()
    expect(screen.getByTestId('slo-posting-0')).toHaveTextContent(en.availability.ofTransfers('95 %', en.availability.windowSince('17 Nov')))
    expect(screen.getByTestId('slo-availability')).toHaveTextContent(en.availability.ofRequests('99.9 %', 'Nov 2026'))
  })

  it('name a bar by its UTC day for a visitor west of UTC too', () => {
    vi.stubEnv('TZ', 'America/New_York')
    try {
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
    const slo = { ...bank().slo, ended: true }
    expect(availabilityLevel({ ...slo, share: atTarget, budgetUsed: 1 }).state).toBe('ok')
    expect(availabilityLevel({ ...slo, share: 0.9989, budgetUsed: 1.1 }).state).toBe('bad')
  })

  it('show availability as the share of requests answered, failed of allowed requests, failed requests by day, the requests left out and refused as busy', () => {
    const view = bank()
    const slo = { ...view.slo, since: '2026-11-29T15:00:00Z', judged: 2_500_000, failed: 1_200, budget: 2_500, share: 0.99952, budgetUsed: 0.48, planned: 40_000, outside: 7_500, busyShare: 0.0002, days: [{ day: day(1), count: 1_150 }, { day: day(0), count: 50 }] }
    render(<Availability bank={{ ...view, slo }} />)

    const card = within(screen.getByTestId('slo-availability'))
    expect(screen.getByTestId('slo-availability-value')).toHaveTextContent('99.9520 %')
    expect(screen.getByTestId('slo-availability')).toHaveTextContent(en.availability.ofRequests('99.9 %', en.availability.windowSince('29 Nov')))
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

    expect(screen.getByTestId('slo-availability')).toHaveTextContent(en.availability.ofRequests('99.9 %', 'Nov 2026'))
    expect(screen.getByTestId('slo-posting-0')).toHaveTextContent(en.availability.ofTransfers('95 %', 'Nov 2026'))
  })

  it('say availability is not measured before the first judged request, without a budget or a busy share', () => {
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, judged: 0, failed: 0, budget: 0, share: null, budgetUsed: null, busyShare: null } }} />)

    expect(screen.getByTestId('slo-availability-value')).toHaveTextContent(en.availability.notMeasured)
    expect(screen.queryByTestId('slo-availability-used')).toBeNull()
    expect(screen.queryByTestId('busy')).toBeNull()
  })

  it('give every month its own days: 28 slots in February 2027, 31 in December, the days to come empty', () => {
    const view = bank()
    const slotsOf = (month: string) => {
      const { unmount } = render(<Availability bank={{ ...view, slo: { ...view.slo, month, days: [{ day: `${month}-02`, count: 5 }] } }} />)
      const card = within(screen.getByTestId('slo-availability'))
      const slots = Number(screen.getByTestId('slo-availability').querySelector('svg')!.getAttribute('viewBox')!.split(' ')[2]) / 12
      expect(card.getAllByTestId('day-bar').map((b) => b.getAttribute('x'))).toEqual(['12'])
      unmount()
      return slots
    }
    expect(slotsOf('2027-02')).toBe(28)
    expect(slotsOf('2026-12')).toBe(31)
  })

  it('spread the even pace over the days counted when the month is counted from its 16th', () => {
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, since: '2026-11-16T00:00:00Z', budget: 15_000, days: [{ day: day(0), count: 1 }] } }} />)

    expect(dayCaps('slo-availability')).toBe(FIRST + en.availability.evenPaceAbove('1,000') + LAST)
  })

  it('say how much of the forecast budget is left while the month is under way, none below zero', () => {
    const view = bank()
    const left = (budgetUsed: number) => {
      const { unmount } = render(<Availability bank={{ ...view, slo: { ...view.slo, budgetUsed } }} />)
      const text = screen.getByTestId('slo-availability-budget').textContent
      unmount()
      return text
    }
    expect(left(0.024)).toBe(en.availability.budgetLeft('97.6 %'))
    expect(left(1.7)).toBe(en.availability.budgetLeft('0.0 %'))
  })

  it('show the share and the days without a budget in the first day of a month', () => {
    const view = bank()
    render(<Availability bank={{ ...view, slo: { ...view.slo, share: 0.9995, budget: null, budgetUsed: null, days: [{ day: day(29), count: 4 }] } }} />)

    expect(screen.getByTestId('slo-availability-value')).toHaveTextContent('99.9500 %')
    expect(screen.getByTestId('slo-availability-budget')).toHaveTextContent(en.availability.noForecast)
    expect(screen.queryByTestId('slo-availability-used')).toBeNull()
    expect(within(screen.getByTestId('slo-availability')).getAllByTestId('day-bar')).toHaveLength(1)
    expect(dayCaps('slo-availability')).toBe(FIRST + LAST)
  })
})

describe('the month menu', () => {
  const december = () => {
    const view = bank({ startedAt: '2026-10-15T23:11:42Z' })
    return { ...view, slo: { ...view.slo, month: '2026-12' }, posting: { ...view.posting, month: '2026-12' } }
  }
  const menu = () => screen.getByRole('combobox')

  it('list the month under way, the months before it back to the start of the bank, and the last 12 months', () => {
    render(<Availability bank={december()} />)

    expect(within(menu()).getAllByRole('option').map((o) => o.textContent)).toEqual(['Dec 2026', 'Nov 2026', 'Oct 2026', en.availability.lastMonths])
  })

  it('list no more than 12 months of a bank that is older', () => {
    render(<Availability bank={{ ...december(), startedAt: '2024-01-01T00:00:00Z' }} />)

    const months = within(menu()).getAllByRole('option').slice(0, -1).map((o) => o.textContent)
    expect(months).toHaveLength(12)
    expect(months.at(-1)).toBe('Jan 2026')
  })

  it('show a month that is over with its final budget used, and the month under way again when picked', async () => {
    const view = bank()
    const calls = fakeControl({
      'GET /api/bank/service-levels?month=2026-11': {
        status: 200,
        body: { slo: { ...view.slo, ended: true, share: 0.99975, failed: 250, budgetUsed: 0.25 }, posting: { ...view.posting, ended: true } },
      },
    })
    render(<Availability bank={december()} />)

    fireEvent.change(menu(), { target: { value: '2026-11' } })

    expect(await screen.findByTestId('slo-availability-budget')).toHaveTextContent(en.availability.budgetUsedOnceOver('25.0 %'))
    expect(screen.getByTestId('slo-availability-value')).toHaveTextContent('99.9750 %')
    expect(within(screen.getByTestId('slo-availability-value')).getByRole('img')).toHaveAccessibleName(en.availability.outcome.ok)
    expect(calls).toHaveLength(1)

    fireEvent.change(menu(), { target: { value: 'current' } })
    expect(screen.getByTestId('slo-availability-value')).toHaveTextContent('99.8300 %')
  })

  it('show the last 12 months as a bar of the budget used each, with how many months over kept the SLO', async () => {
    const level = (share: number, budgetUsed: number) => ({ share, budgetUsed })
    fakeControl({
      'GET /api/bank/service-levels/months': {
        status: 200,
        body: {
          months: [
            { month: '2026-10', ended: true, availability: level(0.9988, 1.2), posting: [level(1, 0), level(1, 0)] },
            { month: '2026-11', ended: true, availability: level(0.99975, 0.25), posting: [level(1, 0), level(1, 0)] },
            { month: '2026-12', ended: false, availability: level(0.9994, 0.6), posting: [level(1, 0), level(1, 0)] },
          ],
        },
      },
    })
    render(<Availability bank={december()} />)

    fireEvent.change(menu(), { target: { value: 'last-months' } })

    expect(await screen.findByTestId('slo-availability-value')).toHaveTextContent(en.availability.keptMonths('1', '2'))
    expect(screen.getByTestId('slo-posting-0-value')).toHaveTextContent(en.availability.keptMonths('2', '2'))
    const card = within(screen.getByTestId('slo-availability'))
    const bars = card.getAllByTestId('day-bar')
    expect(bars.map((b) => b.getAttribute('x'))).toEqual([String(9 * 12), String(10 * 12), String(11 * 12)])
    expect(bars[1]).toHaveAccessibleName(en.availability.monthUsed('Nov 2026', '25.0 %', '99.9750 %'))
    expect(Number(card.getByTestId('even-pace').getAttribute('y1'))).toBeCloseTo(40 - 40 / 1.2)
    expect(dayCaps('slo-availability')).toBe('Jan 2026' + en.availability.budgetByMonthWithLine + 'Dec 2026')
  })

  it('say so when a month cannot be read', async () => {
    fakeControl({})
    render(<Availability bank={december()} />)

    fireEvent.change(menu(), { target: { value: '2026-11' } })

    expect(await screen.findByText(en.availability.unavailable)).toBeInTheDocument()
  })
})
