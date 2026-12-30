// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { fireEvent, render, screen } from '@testing-library/react'
import type { ReactNode } from 'react'
import { afterEach, expect, it, vi } from 'vitest'
import ScheduledJobsPage from '@/app/observability/scheduled-jobs/page'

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
