// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// @vitest-environment jsdom
import { cleanup, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { HOLE_BUDGET, VulnZoneMap, planHoles } from '@/components/security/VulnZones'
import { hiddenHoles, holePlan } from '@/lib/security/vulnZoneScene'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import type { GroupPosture, ZonePosture, ZoneSummary } from '@/lib/security/vulnZones'

vi.mock('next/link', () => ({ default: ({ children }: { children: React.ReactNode }) => children }))
afterEach(cleanup)

const group = (over: Partial<GroupPosture> = {}): GroupPosture => ({
  counts: { critical: 0, high: 0, medium: 0 }, kev: 0, bundled: 0, unrated: 0, running: 2, scanned: 2, fullScanComplete: true, ...over,
})
const zone = (id: ZonePosture['id'], over: Partial<GroupPosture> = {}): ZonePosture => ({ id, ...group(over) })
const summary = (zones: ZonePosture[], unplaced: ZonePosture | null = null): ZoneSummary => ({
  measuredAt: '2026-12-18T15:00:00Z', audiences: [], unplaced,
  zones: zones.length === 4 ? zones : [
    zone('internet', { counts: { critical: 2, high: 1, medium: 0 }, kev: 1 }),
    zone('staff'),
    zone('inside', { counts: { critical: 0, high: 0, medium: 3 } }),
    zone('vault', { running: 1, scanned: 0 }),
  ],
})

it('draws one well per finding while they fit, and never invents a well for a clean or unchecked room', () => {
  expect(planHoles(group({ counts: { critical: 2, high: 1, medium: 3 } })).holes).toHaveLength(6)
  expect(planHoles(group()).holes).toEqual([])
  expect(planHoles(group({ running: 2, scanned: 1 })).holes).toEqual([])
})

it('keeps every present severity on the floor when the room is too full to draw each finding', () => {
  const plan = planHoles(group({ counts: { critical: 1, high: 2, medium: 40 }, unrated: 3, kev: 1 }))
  expect(plan.holes).toHaveLength(HOLE_BUDGET)
  expect(plan.hidden).toBe(1 + 2 + 40 + 3 - HOLE_BUDGET)
  expect(new Set(plan.holes.map(h => h.kind))).toEqual(new Set(['critical', 'high', 'medium', 'unrated']))
  expect(plan.holes.every(h => !h.kev)).toBe(true)
  const tight = planHoles(group({ counts: { critical: 2, high: 2, medium: 12 }, unrated: 1 }))
  expect(tight.holes).toHaveLength(HOLE_BUDGET)
  expect(new Set(tight.holes.map(h => h.kind))).toEqual(new Set(['critical', 'high', 'medium', 'unrated']))
})

it('keeps every present severity when the small unplaced door can draw only six holes', () => {
  const z = group({ counts: { critical: 2, high: 2, medium: 2 }, unrated: 1 })
  const holes = holePlan(z, 6)
  expect(holes).toHaveLength(6)
  expect(new Set(holes.map(h => h.kind))).toEqual(new Set(['critical', 'high', 'medium', 'unrated']))
  expect(hiddenHoles(z, 6)).toBe(1)
})

it('keeps the KEV count on an unrated door without ringing a hole it cannot identify', () => {
  const plan = planHoles(group({ unrated: 2, kev: 1 }))
  expect(plan.holes).toHaveLength(2)
  expect(plan.holes.every(h => !h.kev)).toBe(true)
  render(<LanguageProvider initialLanguage="en"><VulnZoneMap
    summary={summary([
      zone('internet', { unrated: 2, kev: 1 }),
      zone('staff'),
      zone('inside'),
      zone('vault'),
    ])}
    act={null} selected={null} onSelect={() => {}} /></LanguageProvider>)
  const door = screen.getByTestId('vuln-zone-map').querySelector('[data-zone="internet"]')!
  expect(door.textContent).toMatch(/2 unrated/)
  expect(door.textContent).toMatch(/KEV\s*1/)
  expect(door.querySelector('[data-kev="true"]')).toBeNull()
  expect(screen.getByTestId('vuln-zone-map').querySelector('button[data-zone="internet"]')?.textContent).toMatch(/KEV\s*1/)
})

it('prints the live counts in each room and does not call an unscanned vault clean', () => {
  render(<LanguageProvider initialLanguage="en"><VulnZoneMap summary={summary([])} act={null} selected={null} onSelect={() => {}} /></LanguageProvider>)
  const map = screen.getByTestId('vuln-zone-map')
  const counter = map.querySelector('[data-zone="internet"]')!
  expect(counter.textContent).toMatch(/C\s*2/)
  expect(counter.textContent).toMatch(/H\s*1/)
  expect(counter.querySelectorAll('[data-kind="critical"]')).toHaveLength(2)
  expect(counter.textContent).toMatch(/KEV\s*1/)
  expect(counter.querySelector('[data-kev="true"]')).toBeNull()
  expect(map.querySelector('[data-zone="staff"]')?.textContent).toMatch(/no findings/)
  expect(map.querySelector('[data-zone="vault"]')?.getAttribute('data-state')).toBe('unchecked')
  expect(map.querySelector('[data-zone="vault"]')?.textContent).toMatch(/\? 0 of 1/)
  expect(map.querySelector('[data-zone="vault"] [data-kind]')).toBeNull()
})

it('keeps unplaced findings on the map instead of dropping them from the floor plan', () => {
  render(<LanguageProvider initialLanguage="en"><VulnZoneMap
    summary={summary([], zone('unplaced', { counts: { critical: 1, high: 0, medium: 0 } }))}
    act={null} selected={null} onSelect={() => {}} /></LanguageProvider>)
  expect(screen.getByTestId('vuln-zone-map').querySelector('[data-zone="unplaced"]')?.textContent).toMatch(/C\s*1/)
})

it('does not drop an unplaced finding that does not fit on the small door', () => {
  render(<LanguageProvider initialLanguage="en"><VulnZoneMap
    summary={summary([], zone('unplaced', { counts: { critical: 1, high: 2, medium: 4 } }))}
    act={null} selected={null} onSelect={() => {}} /></LanguageProvider>)
  const door = screen.getByTestId('vuln-zone-map').querySelector('[data-zone="unplaced"]')!
  expect(door.querySelectorAll('[data-kind]')).toHaveLength(6)
  expect(door.textContent).toMatch(/\+1/)
})

it('keeps unrated findings visible on the unplaced door', () => {
  render(<LanguageProvider initialLanguage="en"><VulnZoneMap
    summary={summary([], zone('unplaced', { counts: { critical: 2, high: 2, medium: 2 }, unrated: 1 }))}
    act={null} selected={null} onSelect={() => {}} /></LanguageProvider>)
  const door = screen.getByTestId('vuln-zone-map').querySelector('[data-zone="unplaced"]')!
  expect(door.textContent).toMatch(/1 unrated/)
  expect(door.querySelector('[data-kind="unrated"]')).not.toBeNull()
  expect(door.textContent).toMatch(/\+1/)
})

it('marks overflow and selected detail as lower bounds after a partial scan', () => {
  render(<LanguageProvider initialLanguage="en"><VulnZoneMap
    summary={summary([
      zone('internet', { counts: { critical: 2, high: 4, medium: 6 }, unrated: 1, running: 4, scanned: 3 }),
      zone('staff'),
      zone('inside'),
      zone('vault'),
    ])}
    act={null} selected="internet" onSelect={() => {}} /></LanguageProvider>)
  const map = screen.getByTestId('vuln-zone-map')
  expect(map.querySelector('[data-zone="internet"]')?.textContent).toMatch(/\+≥/)
  expect(map.querySelector('[role="status"]')?.textContent).toMatch(/Unrated: ≥1/)
  expect(map.textContent).toMatch(/≥1 unrated/)
  expect(map.querySelector('[role="status"]')?.textContent).toMatch(/Checked 3 of 4/)
  expect(map.textContent).toMatch(/partial scan marks them as lower bounds/)
})

it('keeps unrated findings on a door that already has rated counts', () => {
  render(<LanguageProvider initialLanguage="en"><VulnZoneMap
    summary={summary([
      zone('internet', { counts: { critical: 1, high: 0, medium: 0 }, unrated: 2 }),
      zone('staff'),
      zone('inside'),
      zone('vault'),
    ])}
    act={null} selected={null} onSelect={() => {}} /></LanguageProvider>)
  expect(screen.getByTestId('vuln-zone-map').querySelector('[data-zone="internet"]')?.textContent).toMatch(/2 unrated/)
})

it('names the attacker class that could exploit each boundary, without calling the map an incident', () => {
  render(<LanguageProvider initialLanguage="en"><VulnZoneMap summary={summary([])} act={null} selected={null} onSelect={() => {}} /></LanguageProvider>)
  const map = screen.getByTestId('vuln-zone-map')
  expect(map.querySelector('[data-zone="internet"]')?.textContent).toMatch(/No auth/)
  expect(map.querySelector('[data-zone="staff"]')?.textContent).toMatch(/Session/)
  expect(map.querySelector('[data-zone="inside"]')?.textContent).toMatch(/Lateral/)
  expect(map.querySelector('[data-zone="vault"]')?.textContent).toMatch(/Target/)
  expect(map.textContent).toMatch(/Threat model: Unauthenticated/)
  expect(map.querySelector('[data-zone="internet"]')?.getAttribute('data-stance')).toBe('try')
  expect(map.querySelector('[data-zone="staff"]')?.getAttribute('data-stance')).toBe('wait')
  expect(map.querySelector('[data-zone="vault"]')?.getAttribute('data-stance')).toBe('wait')
  expect(map.querySelector('[data-cast]')).toBeNull()
  expect(map.querySelector('[data-testid="vuln-zone-scene"] image[href="/lion-quest/game_lion_f01.webp"]')).toBeNull()
  expect(map.textContent).toMatch(/does not represent an incident in progress/)
  expect(map.textContent).toMatch(/A hole does not say which finding is already exploited/)
  expect(map.querySelector('.swatchKev, [class*="swatchKev"]')).toBeNull()
  expect(map.textContent).not.toMatch(/Pickpocket|Vampire|Show the way|Lion Quest/)
  expect(map.querySelector('[data-door="vault"]')?.textContent).toMatch(/Vault door/)
  expect(map.querySelector('[data-zone="internet"] [data-kind]')).not.toBeNull()
  for (const id of ['internet', 'staff', 'inside', 'vault']) {
    const door = map.querySelector(`[data-zone="${id}"] > rect`)!
    const figure = map.querySelector(`[data-attacker-figure="${id}"] image`)!
    const hole = map.querySelector(`[data-zone="${id}"] [data-kind]`)
    expect(Number(figure.getAttribute('x')) + Number(figure.getAttribute('width'))).toBeLessThanOrEqual(Number(door.getAttribute('x')))
    if (hole) {
      const cx = Number(hole.querySelector('circle')?.getAttribute('cx'))
      expect(cx).toBeGreaterThan(Number(door.getAttribute('x')))
      expect(cx).toBeLessThan(Number(door.getAttribute('x')) + Number(door.getAttribute('width')))
    }
  }
})

it('does not present a clean zone or unbounded count when workload reports are complete but full scan scope is not', () => {
  render(<LanguageProvider initialLanguage="en"><VulnZoneMap
    summary={summary([zone('internet', { counts: { critical: 5, high: 0, medium: 0 }, fullScanComplete: false }),
      zone('staff', { fullScanComplete: false }), zone('inside'), zone('vault')])}
    act={null} selected="staff" onSelect={() => {}} /></LanguageProvider>)
  const map = screen.getByTestId('vuln-zone-map')
  expect(map.querySelector('[data-zone="internet"]')?.textContent).toContain('C ≥5')
  expect(map.querySelector('[data-zone="staff"]')?.getAttribute('data-state')).toBe('unchecked')
  expect(map.querySelector('[data-zone="staff"]')?.textContent).toContain('? full scan')
  expect(map.querySelector('[data-zone="inside"]')?.getAttribute('data-state')).toBe('clean')
})
