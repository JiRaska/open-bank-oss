// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

export const CLOCKS = ['detect', 'assess', 'mitigate', 'build', 'deploy', 'verify', 'repair'] as const
export const WINDOWS = ['30d', '90d'] as const
export type Clock = typeof CLOCKS[number]
export type Window = typeof WINDOWS[number]
export interface ClockStats {
  sampleCount: number
  missingCount: number
  medianSeconds: number | null
  p95Seconds: number | null
  maxSeconds: number | null
}
export type RemediationMetrics = Record<Window, Record<Clock, ClockStats>> & { observedAt: string }
const MAX_AGE_MS = 24 * 60 * 60 * 1000

const isCount = (n: unknown): n is number => Number.isSafeInteger(n) && (n as number) >= 0
const isSeconds = (n: unknown): n is number => typeof n === 'number' && Number.isFinite(n) && n >= 0

function parseStats(value: unknown): ClockStats | null {
  if (!value || typeof value !== 'object') return null
  const { sampleCount, missingCount, medianSeconds, p95Seconds, maxSeconds } = value as Partial<ClockStats>
  if (!isCount(sampleCount) || !isCount(missingCount)) return null
  if (sampleCount === 0) {
    if (medianSeconds !== null || p95Seconds !== null || maxSeconds !== null) return null
    return { sampleCount, missingCount, medianSeconds: null, p95Seconds: null, maxSeconds: null }
  }
  if (!isSeconds(medianSeconds) || !isSeconds(p95Seconds) || !isSeconds(maxSeconds)
    || medianSeconds > p95Seconds || p95Seconds > maxSeconds) return null
  // Return only aggregate fields, never input objects that might also contain scope identifiers.
  return { sampleCount, missingCount, medianSeconds, p95Seconds, maxSeconds }
}

function parseWindow(value: unknown): Record<Clock, ClockStats> | null {
  if (!value || typeof value !== 'object') return null
  const entries = CLOCKS.map(clock => [clock, parseStats((value as Partial<Record<Clock, unknown>>)[clock])] as const)
  if (entries.some(([, stats]) => stats === null)) return null
  return Object.fromEntries(entries) as Record<Clock, ClockStats>
}

/** Missing, malformed or stale evidence stays unknown; measured zero is retained. */
export function parseRemediationMetrics(raw: string, now = Date.now()): RemediationMetrics | null {
  try {
    const value = JSON.parse(raw) as Partial<RemediationMetrics>
    if (!value || typeof value.observedAt !== 'string') return null
    const age = now - Date.parse(value.observedAt)
    if (!(age >= -5 * 60 * 1000 && age <= MAX_AGE_MS)) return null
    const thirty = parseWindow(value['30d'])
    const ninety = parseWindow(value['90d'])
    return thirty && ninety ? { observedAt: value.observedAt, '30d': thirty, '90d': ninety } : null
  } catch {
    return null
  }
}
