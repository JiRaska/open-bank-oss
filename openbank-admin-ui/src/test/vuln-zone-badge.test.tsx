// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// @vitest-environment jsdom
import { cleanup, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { VulnPostureBadge } from '@/components/layout/VulnPostureBadge'
import type { GroupPosture } from '@/lib/security/vulnZones'

vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ language: 'en', t: (_: string, en: string) => en }) }))
afterEach(() => { cleanup(); vi.unstubAllGlobals() })

const group = (critical: number, running = 1, unrated = 0): GroupPosture =>
  ({ counts: { critical, high: 0, medium: 0 }, kev: 0, bundled: 0, unrated, running, scanned: running })
const summary = (extra: object) => ({ state: 'ok', counts: { critical: 30, high: 0, medium: 0 }, unrated: 0, kev: { state: 'ok', count: 0 }, observedAt: null, coverage: null, ...extra })
const show = (body: object) => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => body }))
  render(<VulnPostureBadge canOpenDetail />)
}

it('only public findings appear in the header and open the public detail', async () => {
  show(summary({ zones: {
    measuredAt: '2026-12-18T00:00:00Z', audiences: [],
    zones: ['internet', 'staff', 'inside', 'vault'].map(id => ({ id, ...group(id === 'internet' ? 5 : 99) })), unplaced: { id: 'unplaced', ...group(1) },
  } }))
  const badge = await screen.findByTestId('vuln-posture-badge')
  expect(badge.textContent).toContain('C ≥5')
  expect(badge.textContent).not.toContain('99')
  expect(badge.getAttribute('href')).toBe('/security/vulnerabilities?zone=internet')
  expect(screen.queryByTestId('vuln-zone-bar')).toBeNull()
})

it('missing zone data stays unknown instead of falling back to fleet totals', async () => {
  show(summary({}))
  expect((await screen.findByTestId('vuln-posture-badge')).textContent).toContain('Public: unknown')
})

it('partial public coverage is a lower bound with a warning', async () => {
  show(summary({ state: 'partial', coverage: { running: 5, scanned: 4 }, zones: {
    measuredAt: '2026-12-18T00:00:00Z', audiences: [],
    zones: ['internet', 'staff', 'inside', 'vault'].map(id => ({ id, ...group(0, id === 'internet' ? 2 : 1), scanned: 1 })), unplaced: null,
  } }))
  const badge = await screen.findByTestId('vuln-posture-badge')
  expect(badge.textContent).toContain('C ≥0')
  expect(badge.getAttribute('title')).toContain('Incomplete coverage')
  expect(badge.querySelector('.lucide-triangle-alert')).not.toBeNull()
})

it.each([false, true, undefined])('marks the public count according to full scan evidence (%s)', async fullScanComplete => {
  show(summary({ zones: {
    measuredAt: '2026-12-18T00:00:00Z', audiences: [],
    zones: ['internet', 'staff', 'inside', 'vault'].map(id => ({
      id, ...group(id === 'internet' ? 5 : 99), fullScanComplete,
    })), unplaced: null,
  } }))
  const badge = await screen.findByTestId('vuln-posture-badge')
  expect(badge.textContent).toContain(fullScanComplete === true ? 'C 5' : 'C ≥5')
  expect(badge.querySelector('.lucide-triangle-alert') !== null).toBe(fullScanComplete !== true)
})
