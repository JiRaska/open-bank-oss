// SPDX-License-Identifier: Apache-2.0
import React from 'react'
import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { AssignmentControl, DueDateBadge, applyQueueFilters, calendarCountdown, dueState } from '@/components/workqueue'

vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ language: 'en', t: (_cs: string, en: string) => en }) }))
afterEach(cleanup)

const NOW = new Date('2026-12-02T10:00:00Z')

describe('dueState', () => {
  it('classifies by calendar time when the server sent no business-day count', () => {
    expect(dueState({ dueAt: '2026-12-02T09:59:00Z' }, NOW)).toBe('overdue')
    expect(dueState({ dueAt: '2026-12-03T09:00:00Z' }, NOW)).toBe('due-soon')
    expect(dueState({ dueAt: '2026-12-05T10:00:00+01:00' }, NOW)).toBe('on-track')
  })
  it('trusts the server business-day count over calendar time (weekend/holiday aware)', () => {
    // Four calendar days away but only one working day left: due soon.
    expect(dueState({ dueAt: '2026-12-06T10:00:00Z', businessDaysRemaining: 1 }, NOW)).toBe('due-soon')
    // Less than a day away yet overdue still wins over any count.
    expect(dueState({ dueAt: '2026-12-01T10:00:00Z', businessDaysRemaining: 5 }, NOW)).toBe('overdue')
  })
  it('refuses a deadline without an offset instead of guessing the zone', () => {
    expect(dueState({ dueAt: '2026-12-05T10:00:00' }, NOW)).toBe('invalid')
    expect(dueState({ dueAt: 'tomorrow' }, NOW)).toBe('invalid')
  })
  it('counts down in whole units', () => {
    expect(calendarCountdown('2026-12-03T12:30:00Z', NOW)).toEqual({ overdue: false, days: 1, hours: 2, minutes: 30 })
    expect(calendarCountdown('2026-12-02T08:00:00Z', NOW).overdue).toBe(true)
  })
})

describe('DueDateBadge', () => {
  it('shows the server business-day count and an overdue state', () => {
    render(<DueDateBadge dueAt="2026-12-04T10:00:00Z" businessDaysRemaining={2} now={NOW} />)
    expect(screen.getByText('2 business days (2 d 0 h)')).toBeTruthy()
    cleanup()
    render(<DueDateBadge dueAt="2026-12-02T07:00:00Z" now={NOW} />)
    expect(screen.getByText('Overdue by 3 h 0 min')).toBeTruthy()
    cleanup()
    render(<DueDateBadge dueAt="bad" now={NOW} />)
    expect(screen.getByText('Deadline unknown')).toBeTruthy()
  })
})

describe('applyQueueFilters', () => {
  it('keeps everything with no selection and intersects selections', () => {
    const rows = [{ t: 'A', s: 'X' }, { t: 'B', s: 'X' }, { t: 'A', s: 'Y' }]
    const pick = (r: typeof rows[number], k: 't' | 's') => r[k]
    expect(applyQueueFilters(rows, {}, pick)).toHaveLength(3)
    expect(applyQueueFilters(rows, { t: 'A', s: '' }, pick)).toHaveLength(2)
    expect(applyQueueFilters(rows, { t: 'A', s: 'Y' }, pick)).toEqual([{ t: 'A', s: 'Y' }])
  })
})

describe('AssignmentControl', () => {
  it('submits only a changed assignee', () => {
    const onAssign = vi.fn()
    render(<AssignmentControl options={[{ value: 'A', label: 'Team A' }, { value: 'B', label: 'Team B' }]} current="A" onAssign={onAssign} />)
    const save = screen.getByRole('button', { name: 'Save assignment' }) as HTMLButtonElement
    expect(save.disabled).toBe(true)
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'B' } })
    fireEvent.click(save)
    expect(onAssign).toHaveBeenCalledWith('B')
  })
})
