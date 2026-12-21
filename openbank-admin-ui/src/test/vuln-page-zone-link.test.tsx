// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import VulnerabilitiesPage from '@/app/security/vulnerabilities/page'

afterEach(() => { cleanup(); vi.unstubAllGlobals() })

vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ language: 'en', t: (_: string, en: string) => en }) }))
vi.mock('@/components/auth/AuthGuard', () => ({ AuthGuard: ({ children }: { children: React.ReactNode }) => children }))
vi.mock('next/navigation', () => ({
  usePathname: () => '/security/vulnerabilities', useRouter: () => ({ replace: vi.fn() }), useSearchParams: () => new URLSearchParams('zone=vault'),
}))

it('a link to a zone does not empty the list when there is no zone map', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => ({
    summary: { state: 'ok', counts: { critical: 1, high: 0, medium: 0 }, unrated: 0, kev: { state: 'ok', count: 0 }, suppressedByVex: 0 },
    findings: [{ vulnId: 'CVE-1', severity: 'critical', kev: false, title: null, fixedVersions: [], images: ['i'], workloads: ['w'], vex: null, impact: null, zones: [] }],
    truncated: false, impactAt: null, impactCounts: null, zones: null, actByZone: null,
  }) }))
  render(<VulnerabilitiesPage />)
  expect(await screen.findByText('CVE-1')).toBeTruthy()
})

it('lists an unrated finding in the selected zone instead of opening an empty table', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => ({
    summary: { state: 'ok', counts: { critical: 0, high: 0, medium: 0 }, unrated: 1, kev: { state: 'ok', count: 0 }, suppressedByVex: 0 },
    findings: [{ vulnId: 'CVE-U', severity: 'medium', unrated: true, kev: false, title: null, fixedVersions: [], images: ['i'], workloads: ['w'], vex: null, impact: null, zones: ['vault'] }],
    truncated: false, impactAt: null, impactCounts: null,
    zones: { measuredAt: '2026-12-18T15:00:00Z', audiences: [], unplaced: null, zones: [
      { id: 'internet', counts: { critical: 0, high: 0, medium: 0 }, kev: 0, bundled: 0, unrated: 0, running: 1, scanned: 1 },
      { id: 'staff', counts: { critical: 0, high: 0, medium: 0 }, kev: 0, bundled: 0, unrated: 0, running: 1, scanned: 1 },
      { id: 'inside', counts: { critical: 0, high: 0, medium: 0 }, kev: 0, bundled: 0, unrated: 0, running: 1, scanned: 1 },
      { id: 'vault', counts: { critical: 0, high: 0, medium: 0 }, kev: 0, bundled: 0, unrated: 1, running: 1, scanned: 1 },
    ] },
    actByZone: null,
  }) }))
  render(<VulnerabilitiesPage />)
  expect(await screen.findByText('CVE-U')).toBeTruthy()
  expect(screen.getAllByText('Unrated').length).toBeGreaterThan(0)
  expect(screen.queryByText('medium')).toBeNull()
})

it('renders evidenced remediation times and changes the period without fabricating missing times', async () => {
  const { CLOCKS } = await import('@/lib/security/remediationMetrics')
  const empty = { sampleCount: 0, missingCount: 1, medianSeconds: null, p95Seconds: null, maxSeconds: null }
  const clockWindow = Object.fromEntries(CLOCKS.map(clock => [clock, empty]))
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => ({
    summary: { state: 'ok', counts: { critical: 0, high: 0, medium: 0 }, unrated: 0, kev: { state: 'ok', count: 0 }, suppressedByVex: 0 },
    findings: [], truncated: false, impactAt: null, impactCounts: null, zones: null, actByZone: null,
    digestCoverage: { running: 10, scanned: 8, unknownDigest: 1, complete: false, observedAt: '2026-12-20T20:00:00Z' },
    exactScanCoverage: { running: 10, scanned: 2, unknownIdentity: 1, complete: false, cacheAvailable: true,
      oldestReportAt: null, oldestDatabaseUpdatedAt: null, observedAt: '2026-12-20T20:00:00Z' },
    remediation: { observedAt: '2026-12-20T20:00:00Z',
      '30d': { ...clockWindow, verify: { sampleCount: 1, missingCount: 0, medianSeconds: 4, p95Seconds: 4, maxSeconds: 4 } },
      '90d': clockWindow },
  }) }))
  render(<VulnerabilitiesPage />)
  const region = await screen.findByRole('region', { name: 'Remediation times' })
  const panel = within(region)
  expect(screen.getByText('Exact digest report coverage')).toBeTruthy()
  expect(screen.getByText('8/10')).toBeTruthy()
  expect(screen.getByText('Full image and Java scan coverage')).toBeTruthy()
  expect(screen.getByText('2/10')).toBeTruthy()
  expect(panel.getAllByText('4 s')).toHaveLength(3)
  expect(panel.getAllByText('Not measured').length).toBeGreaterThan(0)
  fireEvent.change(panel.getByLabelText('Period'), { target: { value: '90d' } })
  expect(panel.queryByText('4 s')).toBeNull()
})

it.each([false, true])('uses full digest and platform evidence for the public and total count bounds (%s)', async complete => {
  const observedAt = '2026-12-20T20:00:00Z'
  const coverage = { running: 2, scanned: complete ? 2 : 1, complete, observedAt }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => ({
    summary: { state: 'ok', counts: { critical: 5, high: 0, medium: 0 }, unrated: 0, kev: { state: 'ok', count: 0 }, suppressedByVex: 0, coverage: { running: 2, scanned: 2 } },
    findings: [], truncated: false, impactAt: null, impactCounts: null, actByZone: null,
    zones: { measuredAt: observedAt, audiences: [], unplaced: null,
      zones: ['internet', 'staff', 'inside', 'vault'].map(id => ({
        id, counts: { critical: id === 'internet' ? 5 : 0, high: 0, medium: 0 },
        kev: 0, bundled: 0, unrated: 0, running: 1, scanned: 1, fullScanComplete: complete,
      })),
    },
    digestCoverage: { ...coverage, unknownDigest: 0 },
    exactScanCoverage: { ...coverage, unknownIdentity: 0, cacheAvailable: true,
      oldestReportAt: complete ? observedAt : null, oldestDatabaseUpdatedAt: complete ? observedAt : null,
    },
  }) }))
  render(<VulnerabilitiesPage />)
  const region = await screen.findByRole('region', { name: 'Internet exposure' })
  expect(within(region).getByText(complete ? '5' : '≥5')).toBeTruthy()
  expect(screen.queryByTestId('posture-scan-scope-partial') !== null).toBe(!complete)
  expect(screen.getAllByText(complete ? '5' : '≥5').length).toBeGreaterThanOrEqual(2)
})
