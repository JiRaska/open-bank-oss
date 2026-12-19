// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// @vitest-environment jsdom
import { readFileSync } from 'node:fs'
import { cleanup, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { VulnPostureBadge } from '@/components/layout/VulnPostureBadge'
import type { GroupPosture } from '@/lib/security/vulnZones'

vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ language: 'en', t: (_: string, en: string) => en }) }))
afterEach(() => { cleanup(); vi.unstubAllGlobals() })

const group = (critical: number, running = 1, unrated = 0): GroupPosture =>
  ({ counts: { critical, high: 0, medium: 0 }, kev: 0, bundled: 0, unrated, running, scanned: running })
const summary = (extra: object) => ({ state: 'ok', counts: { critical: 1, high: 0, medium: 0 }, unrated: 0, kev: { state: 'ok', count: 0 }, observedAt: null, coverage: null, ...extra })
const show = (body: object) => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => body }))
  render(<VulnPostureBadge canOpenDetail />)
}

it('a finding in a workload the map does not know stays in the top bar', async () => {
  show(summary({ zones: {
    measuredAt: '2026-12-18T00:00:00Z', audiences: [],
    zones: ['internet', 'staff', 'inside', 'vault'].map(id => ({ id, ...group(0) })), unplaced: { id: 'unplaced', ...group(1) },
  } }))
  const bar = await screen.findByTestId('vuln-zone-bar')
  expect(bar.querySelector('[data-zone="unplaced"]')?.textContent).toMatch(/Not placed.*C\s1/)
  // The totals are rendered beside the zones for screens the zones do not fit.
  expect(screen.getByTestId('vuln-posture-badge').textContent).toContain('C 1')
})

it('findings without a severity are shown and never read as all clear', async () => {
  show(summary({ counts: { critical: 0, high: 0, medium: 0 }, unrated: 4 }))
  const badge = await screen.findByTestId('vuln-posture-badge')
  expect(badge.textContent).toContain('? 4')
  expect(badge.querySelector('.lucide-shield-check')).toBeNull()
})

it('no screen width hides a number on its own', () => {
  const css = readFileSync('src/components/security/VulnZones.module.css', 'utf8')
  expect([...css.matchAll(/([^{};]+)\{[^{}]*display: none/g)].map(m => m[1].trim())).toEqual(['.narrow', '.wide'])
})
