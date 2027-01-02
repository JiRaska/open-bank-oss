// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { fireEvent, render, screen } from '@testing-library/react'
import type { ReactNode } from 'react'
import { afterEach, expect, it, vi } from 'vitest'
import { calendarSlots } from '@/lib/observability/bankCalendar'
import { JobTimeline } from '@/app/observability/scheduled-jobs/JobTimeline'
import type { ScheduledJob } from '@/lib/observability/scheduledJobs'
import ScheduledJobsPage from '@/app/observability/scheduled-jobs/page'

const session = vi.hoisted(() => ({ user: { id: 'one', roles: ['ROLE_OPERATOR'] } }))
vi.mock('next-auth/react', () => ({ useSession: () => ({ status: 'authenticated', data: session }) }))
vi.mock('@/components/auth/AuthGuard', () => ({ AuthGuard: ({ children }: { children: ReactNode }) => children }))
vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ language: 'cs', t: (cs: string) => cs }) }))

afterEach(() => vi.unstubAllGlobals())

it('keeps available jobs visible, discloses attempts and refreshes the snapshot', async () => {
  const snapshot = {
    observedAt: '2026-03-01T04:00:00Z',
    sources: [
      { source: 'QUARKUS', state: 'empty', jobs: [] },
      { source: 'TEMPORAL', state: 'unconfigured', jobs: [] },
      { source: 'KUBERNETES', state: 'available', jobs: [{
        key: { source: 'KUBERNETES', owner: 'observability', name: 'probe' }, paused: true,
        attempts: [{ id: 'probe-1', outcome: 'FAILED' }],
      }] },
    ],
  }
  const get = vi.fn().mockResolvedValueOnce(Response.json(snapshot))
    .mockResolvedValueOnce(Response.json({ ...snapshot, observedAt: '2026-03-03T04:00:00Z', sources: [
      { source: 'KUBERNETES', state: 'unavailable', jobs: [] },
    ] }))
  vi.stubGlobal('fetch', get)
  render(<ScheduledJobsPage />)
  expect(await screen.findByRole('heading', { name: 'probe' })).toBeVisible()
  expect(screen.getByText('Zdroj není nastaven')).toBeVisible()
  expect(screen.getByText('Pozastaveno', { selector: 'dd' })).toBeVisible()
  fireEvent.click(screen.getByText(/Poslední běh/))
  expect(screen.getByText('probe-1')).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: /Obnovit/ }))
  expect(await screen.findByText('Zdroj je nedostupný')).toBeVisible()
  expect(screen.getByRole('heading', { name: 'probe' })).toBeVisible()
  expect(screen.queryByText(/P1/)).toBeNull()
  expect(screen.queryByText(/Po termínu/, { selector: 'small' })).toBeNull()
  fireEvent.change(screen.getByRole('combobox', { name: 'Doména' }), { target: { value: 'interest' } })
  expect(screen.queryByRole('heading', { name: 'probe' })).toBeNull()
  expect(get).toHaveBeenCalledTimes(2)
})

it('freezes overdue detection when the refresh has no fresh heartbeat', async () => {
  const section = { source: 'QUARKUS', state: 'available', jobs: [{
    key: { source: 'QUARKUS', name: 'fresh', owner: 'operator' },
    lastSuccessAt: '2026-03-01T04:00:00Z', expectedIntervalSeconds: 60, attempts: [],
  }] }
  vi.stubGlobal('fetch', vi.fn()
    .mockResolvedValueOnce(Response.json({ observedAt: '2026-03-01T04:00:01Z', sources: [section] }))
    .mockResolvedValueOnce(Response.json({ observedAt: '2026-03-01T12:00:00Z', sources: [
      { source: 'QUARKUS', state: 'unavailable', jobs: [] },
    ] })))
  render(<ScheduledJobsPage />)
  expect(await screen.findByRole('heading', { name: 'fresh' })).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: /Obnovit/ }))
  expect(await screen.findByText('Zdroj je nedostupný')).toBeVisible()
  expect(screen.queryByText(/P1/)).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: 'Po termínu' }))
  expect(screen.queryByRole('heading', { name: 'fresh' })).toBeNull()
})

const observedAt = Date.parse('2026-03-01T04:00:00Z')
const iso = (ms: number) => new Date(ms).toISOString()

function timelineJob(owner: string, start: number, end: number | null): ScheduledJob {
  return {
    key: { source: 'TEMPORAL', owner, name: 'probe' }, schedule: null, timeZone: null,
    paused: false, nextRunAt: null, lastSuccessAt: null,
    attempts: [{ id: owner, scheduledAt: null, startedAt: iso(start),
      finishedAt: end === null ? null : iso(end), outcome: end === null ? 'RUNNING' : 'SUCCEEDED' }],
  }
}

it('marks only the two overlapping rows when names repeat across owners and schedulers', () => {
  const running = timelineJob('first', observedAt - 2, null)
  const otherOwner = timelineJob('second', observedAt - 6, observedAt - 3)
  const otherSource = timelineJob('first', observedAt - 8, observedAt - 7)
  otherSource.key.source = 'KUBERNETES'
  const peer = timelineJob('peer', observedAt - 1, observedAt)
  peer.key.name = 'peer'
  const { container } = render(<JobTimeline jobs={[running, otherOwner, otherSource, peer]} now={observedAt} />)
  const marked = Array.from(container.querySelectorAll('a'))
    .filter(link => link.nextElementSibling?.querySelector('[title="Překryv"]'))
    .map(link => link.hash)
  expect(marked).toEqual(['#TEMPORAL-first-probe', '#TEMPORAL-peer-peer'])
  expect(screen.getByRole('listitem')).toHaveTextContent('TEMPORAL/first/probe × TEMPORAL/peer/peer')
  expect(screen.getByRole('listitem')).toHaveTextContent('1 ms')
})

it('excludes a finish at the left edge but keeps very short active runs at the snapshot', () => {
  const from = observedAt - 24 * 3600000
  render(<JobTimeline now={observedAt} jobs={[
    timelineJob('expired', from - 10, from),
    timelineJob('clipped', from - 10, from + 1),
    timelineJob('active', observedAt - 1, null),
    timelineJob('just-started', observedAt, null),
  ]} />)
  expect(screen.queryByTitle(/^expired ·/)).toBeNull()
  expect(screen.getByTitle(/^clipped ·/)).toBeVisible()
  expect(screen.getByTitle(/^active ·/)).toBeVisible()
  expect(screen.getByTitle(/^just-started ·/)).toBeVisible()
  expect(screen.queryByRole('listitem')).toBeNull()
})

it('renders only the two allowed domains and the requested review signal for support', async () => {
  const snapshot = {
    view: 'frontline', observedAt: '2026-03-01T04:00:00Z', sources: [],
    summaries: [{ domain: 'interest', state: 'review' }, { domain: 'channels', state: 'unknown' }],
  }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(Response.json(snapshot)))
  render(<ScheduledJobsPage />)
  expect(await screen.findByText(/Vyžaduje kontrolu/)).toBeVisible()
  expect(screen.queryByRole('combobox')).toBeNull()
  expect(screen.queryByRole('table')).toBeNull()
  expect(screen.queryByText(/P1|Nesoulad|Rozdíly|Temporal|Quarkus/)).toBeNull()
})

it('drops audit evidence when the subject or roles change in a visible tab', async () => {
  const snapshot = { view: 'audit', observedAt: '2026-03-01T04:00:00Z', sources: [], summaries: [] }
  const get = vi.fn()
    .mockResolvedValueOnce(Response.json(snapshot))
    .mockResolvedValueOnce(Response.json({ ...snapshot, audit: { checked: 4051, discrepancies: 11 } }))
    .mockResolvedValueOnce(Response.json(snapshot))
    .mockResolvedValueOnce(Response.json({ ...snapshot, audit: { checked: 4052, discrepancies: 22 } }))
    .mockResolvedValueOnce(Response.json({ ...snapshot, view: 'frontline' }))
  vi.stubGlobal('fetch', get)
  const previous = session.user
  try {
    session.user = { id: 'one', roles: ['ROLE_AUDITOR'] }
    const { rerender } = render(<ScheduledJobsPage />)
    const evidence = /Načíst počty/
    fireEvent.click(await screen.findByRole('button', { name: evidence }))
    expect(await screen.findByText(/4051/)).toBeVisible()
    session.user = { id: 'two', roles: ['ROLE_AUDITOR'] }
    rerender(<ScheduledJobsPage />)
    expect(screen.queryByText(/4051/)).toBeNull()
    fireEvent.click(await screen.findByRole('button', { name: evidence }))
    expect(await screen.findByText(/4052/)).toBeVisible()
    session.user = { id: 'two', roles: ['ROLE_VIEWER'] }
    rerender(<ScheduledJobsPage />)
    expect(screen.queryByText(/4052/)).toBeNull()
    expect(get.mock.calls.map(([url]) => url.includes('?'))).toEqual([false, true, false, true, false])
  } finally {
    session.user = previous
  }
})

it('steps through actual boundaries and resets the cursor on zoom', () => {
  render(<JobTimeline now={observedAt} jobs={[timelineJob('sample', observedAt - 3000, observedAt - 1000)]} />)
  const slider = screen.getByRole('slider')
  fireEvent.keyDown(slider, { key: 'ArrowLeft' })
  expect(slider).toHaveValue(String(observedAt - 1000))
  fireEvent.click(screen.getByRole('button', { name: 'Předchozí událost' }))
  expect(slider).toHaveValue(String(observedAt - 3000))
  expect(screen.getByRole('button', { name: /^probe ↗/ })).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: '1 h' }))
  expect(slider).toHaveValue(String(observedAt))
  expect(slider).toHaveAttribute('min', String(observedAt - 3600000))
})

it('distinguishes a paused plan and an unsupported rule from observed execution', () => {
  const plan = { name: 'sample', owner: 'demo', kind: 'CronJob' as const, file: 'sample.yaml',
    schedule: '5,20,35,50 * * * *', zone: 'UTC', paused: false }
  expect(calendarSlots(plan, observedAt)).toHaveLength(96)
  expect(calendarSlots({ ...plan, paused: true }, observedAt)).toEqual([])
  expect(calendarSlots({ ...plan, schedule: '0 0 1 * *' }, observedAt)).toBeNull()
  expect(calendarSlots({ ...plan, kind: 'ScheduledBackup', schedule: '0 0 5 * * *' }, observedAt))
    .toEqual([observedAt + 3600000])
})

it('opens a specific attempt with keyboard focus and no manual action for a passive job', () => {
  const job = timelineJob('history', observedAt - 3000, observedAt - 1000)
  const { container } = render(<JobTimeline jobs={[job]} now={observedAt} />)
  const dialog = container.querySelector('dialog')!
  dialog.showModal = () => dialog.setAttribute('open', '')
  fireEvent.click(screen.getByTitle(/^history ·/))
  expect(dialog).toHaveAttribute('open')
  expect(dialog).toHaveTextContent('history')
  expect(dialog).toHaveTextContent('UTC')
  expect(screen.queryByText(/Spustit kontrolu znovu/)).toBeNull()
})

it('projects Quartz defaults, named weekdays, monthly and instance-relative schedules', () => {
  const task = { name: 'task', file: 'scheduler', owner: 'demo', kind: 'Quarkus' as const,
    schedule: '30 0 6 ? * SUN', paused: false, zone: 'Europe/Prague' }
  expect(calendarSlots(task, observedAt)).toEqual([observedAt + 3630000])
  expect(calendarSlots({ ...task, schedule: '0 0 6 1 * ?' }, observedAt)).toEqual([observedAt + 3600000])
  expect(calendarSlots({ ...task, interval: true, schedule: '30s' }, observedAt)).toBeNull()
  expect(calendarSlots({ ...task, nextWindow: observedAt + 2000 }, observedAt)).toEqual([observedAt + 2000])
})

it('isolates history by namespace and service and discards ambiguous metrics', async () => {
  const { projectHistory } = await import('@/lib/observability/bankHistory')
  const base = { owner: 'demo', name: 'nightly', file: 'demo', schedule: '', paused: false, zone: null }
  const rows = projectHistory([
    { ...base, kind: 'CronJob', namespace: 'bank' },
    { ...base, kind: 'Temporal' },
    { ...base, kind: 'Quarkus', metric: 'calc' },
    { ...base, kind: 'Quarkus', metric: 'calc', name: 'other' },
  ], {
    start: [
      { metric: { namespace: 'other', owner_name: 'nightly' }, values: [[110000, '109999']] },
      { metric: { namespace: 'bank', owner_name: 'nightly' }, values: [[109000, '108000'], [110000, '108000']] },
    ],
    failure: [
      { metric: { workflow_type: 'nightly' }, values: [[109000, '0'], [110000, '1']] },
      { metric: { workflow: 'calc', service: 'demo' }, values: [[110000, '1']] },
    ],
  }, 110000)
  expect(rows.map(row => row.history)).toEqual([[{ signal: 'start', at: 108000000 }],
    [{ signal: 'failure', at: 110000000 }], undefined, undefined])
  expect(rows[0].missingHistory).toBe(true)
})

it('follows a workflow trigger across lanes and loads authorized campaign windows', async () => {
  const { BankCalendar } = await import('@/app/observability/scheduled-jobs/BankCalendar')
  const base = { owner: 'demo', file: 'test', schedule: '', paused: false, zone: null }
  render(<BankCalendar entries={[
    { ...base, kind: 'Quarkus', name: 'Sweep', target: 'Worker', schedule: '0 0 5 * * ?' },
    { ...base, kind: 'Temporal', name: 'Worker' },
    { ...base, kind: 'Temporal', name: 'Unrelated' },
  ]} now={observedAt} editable={false} />)
  fireEvent.click(screen.getAllByText('Sweep → Worker')[0])
  expect(screen.queryByText('Unrelated')).toBeNull()
  fireEvent.click(screen.getByText('demo/Worker ×'))
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({ state: 'ok', items: [
    { state: 'ACTIVE', entry: 'SCHEDULED', name: 'Launch', nextScheduledWindowAt: new Date(observedAt + 60000).toISOString() },
  ] })))
  fireEvent.click(screen.getByText('Načíst okna kampaní'))
  expect(await screen.findByText('Launch')).toBeTruthy()
})

it('opens observed Temporal runs and follows the parent without resubmitting the workflow', async () => {
  const { RunJournal } = await import('@/app/observability/scheduled-jobs/RunJournal')
  const parent = '11111111-2222-4333-8444-555555555555'
  const run = { name: 'Child', id: '22222222-2222-4333-8444-555555555555', status: 'COMPLETED', parent,
    start: observedAt, scheduled: 0, end: observedAt + 5000, next: 0 }
  const lookup = vi.fn().mockResolvedValueOnce(Response.json({ items: [run] }))
    .mockResolvedValueOnce(Response.json({ items: [{ ...run, name: 'Parent', id: parent, parent: undefined }] }))
  vi.stubGlobal('fetch', lookup)
  const onRecords = vi.fn()
  render(<RunJournal entry={{ kind: 'Temporal', name: 'Child', owner: 'demo', file: 'demo', schedule: '', paused: false, zone: null }}
    onRecords={onRecords} />)
  fireEvent.click(screen.getByText('Načíst běhy z provozních záznamů'))
  fireEvent.click(await screen.findByText(/Child · COMPLETED/))
  fireEvent.click(screen.getByText(/Rodič ·/))
  expect(await screen.findByText(/Parent · COMPLETED/)).toBeTruthy()
  expect(lookup.mock.calls[1][0]).toContain('related=' + parent)
  expect(onRecords).toHaveBeenCalledTimes(1)
})

it('renders the platform calendar and requires confirmation for an administrator comparison', async () => {
  const fetcher = vi.fn(async () => Response.json({
    view: 'platform', sources: [], summaries: [], calendar: [], canReconcile: true,
    observedAt: new Date(observedAt).toISOString(),
  }))
  vi.stubGlobal('fetch', fetcher)
  render(<ScheduledJobsPage />)
  fireEvent.click(await screen.findByText('Spustit kontrolu znovu'))
  expect(screen.getByText('Potvrdit spuštění')).toBeTruthy()
  expect(screen.getByText(/Celá banka/)).toBeTruthy()
  expect(fetcher).toHaveBeenCalledTimes(1)
})
