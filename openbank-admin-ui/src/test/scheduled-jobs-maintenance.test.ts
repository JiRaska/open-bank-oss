// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { expect, it } from 'vitest'
import { assessWindow } from '@/lib/observability/maintenance'
import { attachCronEvidence } from '@/lib/observability/cronEvidence'
import { downstream } from '@/lib/observability/jobTraces'
import type { BankPlan } from '@/lib/observability/scheduledJobs'

const base: BankPlan = { file: 'demo', name: 'sync', owner: 'demo', namespace: 'bank',
  kind: 'CronJob', schedule: '*/15 * * * *', zone: 'UTC', paused: false }
const now = Date.parse('2027-01-01T10:00:00Z')

it('includes the start, excludes the end and distinguishes unknown schedules from paused jobs', () => {
  const report = assessWindow([base, { ...base, livePaused: true }, { ...base, kind: 'Temporal', schedule: '' }], now, 30, now)!
  expect(report.impacted).toHaveLength(1)
  expect(report.starts).toBe(2)
  expect(report.unknown).toHaveLength(1)
  expect(assessWindow([], NaN, 30, now)).toBeNull()
  expect(assessWindow([], now, 0, now)).toBeNull()
})

it('preserves multiple jobs per sample, scopes namespace and retains a running job under suspension', () => {
  const plan = { ...base }
  const sample = (job_name: string, value: number, namespace = 'bank') => ({
    metric: { namespace, owner_name: 'sync', job_name }, value: [now / 1000, String(value)] as [number, string],
  })
  attachCronEvidence([plan], {
    start: [sample('a', now / 1000 - 20), sample('b', now / 1000 - 10), sample('c', now / 1000 - 30, 'other')],
    active: [sample('b', 1)], failed: [sample('a', 1)],
    next: [sample('', now / 1000 + 60)], paused: [sample('', 1)],
  }, now)
  expect(plan.runs).toHaveLength(2)
  expect(plan.runs?.[1].failed).toBe(true)
  expect(plan.liveNext).toBeUndefined()
  expect(assessWindow([plan], now, 10, now)?.impacted[0].active).toBe(true)
})

it('follows observed parent links without inferring a relation from a concurrent sibling', () => {
  const span = (spanId: string, service: string, parentSpanId?: string) =>
    ({ spanId, parentSpanId, service, name: 'sync', startNano: 1, endNano: 2 })
  expect(downstream([span('a', 'demo'), span('b', 'worker', 'a'), span('c', 'store', 'b'),
    span('d', 'unrelated')], base)).toEqual(['demo → worker', 'worker → store'])
})

it('compares equally long prospective windows without suggesting retrospective moves', () => {
  const hourly = [{ ...base, schedule: '0 * * * *' }]
  expect(assessWindow(hourly, now, 15, now)?.alternative).toEqual({ from: now + 900000, starts: 0 })
  expect(assessWindow(hourly, now, 15, now + 1)?.alternative).toBeUndefined()
})

it('joins repeated journal samples, retains parent IDs and discards unrelated log content', async () => {
  const { records } = await import('@/lib/observability/runJournal')
  const id = '11111111-2222-4333-8444-555555555555'
  const parent = '22222222-3333-4444-8555-666666666666'
  const row = 'OBRUN1 T - SyncWorkflow ' + id + ' ' + parent
  const items = records([row + ' COMPLETED 0 100 200 0 END private', row + ' RUNNING 0 100 0 0 END',
    row.replace('SyncWorkflow', 'other') + ' FAILED 0 100 200 0 END'],
  [{ ...base, kind: 'Temporal', name: 'SyncWorkflow' }])
  expect(items).toEqual([{ id, parent, status: 'COMPLETED', name: 'SyncWorkflow', start: 100, end: 200, next: 0, scheduled: 0 }])
})
