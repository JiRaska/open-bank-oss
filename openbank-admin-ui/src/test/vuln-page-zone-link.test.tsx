// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// @vitest-environment jsdom
import { render, screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import VulnerabilitiesPage from '@/app/security/vulnerabilities/page'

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
