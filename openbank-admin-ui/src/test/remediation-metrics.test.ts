// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { expect, it } from 'vitest'
import { CLOCKS, parseRemediationMetrics } from '@/lib/security/remediationMetrics'

const now = Date.parse('2026-12-20T20:00:00Z')
const empty = { sampleCount: 0, missingCount: 1, medianSeconds: null, p95Seconds: null, maxSeconds: null }
const window = Object.fromEntries(CLOCKS.map(clock => [clock, empty]))
const snapshot = { observedAt: new Date(now).toISOString(), '30d': window, '90d': window }
const measured = { sampleCount: 1, missingCount: 0, medianSeconds: 0, p95Seconds: 0, maxSeconds: 0 }

it('retains explicit missing samples and real measured zero', () => {
  const parsed = parseRemediationMetrics(JSON.stringify({ ...snapshot, '30d': { ...window, verify: measured } }), now)!
  expect(parsed['30d'].mitigate).toEqual(empty)
  expect(parsed['30d'].verify).toEqual(measured)
})

it('strips non-aggregate evidence and rejects contradictory samples', () => {
  const raw = { ...snapshot, scope: ['private'], '30d': { ...window, verify: { ...measured, targets: ['private'] } } }
  expect(JSON.stringify(parseRemediationMetrics(JSON.stringify(raw), now))).not.toContain('private')
  for (const invalid of [{ ...empty, medianSeconds: 0 }, { ...measured, p95Seconds: -1 }, { ...measured, medianSeconds: 2 }]) {
    expect(parseRemediationMetrics(JSON.stringify({ ...snapshot, '30d': { ...window, verify: invalid } }), now)).toBeNull()
  }
})

it('refuses missing, stale or future evidence', () => {
  for (const observedAt of [null, '2026-12-19T19:59:59Z', '2026-12-20T20:06:00Z']) {
    expect(parseRemediationMetrics(JSON.stringify({ ...snapshot, observedAt }), now)).toBeNull()
  }
  expect(parseRemediationMetrics('{}', now)).toBeNull()
  expect(parseRemediationMetrics(JSON.stringify({ ...snapshot, '30d': { detect: empty } }), now)).toBeNull()
})
