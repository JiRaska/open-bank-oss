// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { attention, category, clipAttempt, durationMs, jobFlags, overlaps } from '@/lib/observability/jobTimeline'
import type { ScheduledJob } from '@/lib/observability/scheduledJobs'
import { auth } from '@/auth'
import { GET } from '@/app/api/observability/scheduled-jobs/route'
import { readScheduledJobSources } from '@/lib/observability/scheduledJobReaders'
import { pathAllowedByRoles } from '@/lib/auth/roles'

vi.mock('@/lib/discovery', () => ({ resolveInClusterService: async () => ({
  state: 'found', service: { scaledToZero: false }, baseUrl: 'https://example.test',
}) }))
vi.mock('@/auth', () => ({ auth: vi.fn() }))

const fetchSource = vi.fn()
const read = () => readScheduledJobSources(AbortSignal.timeout(6000))
const vector = (result: unknown[]) => Response.json({ status: 'success', data: { result } })
const start = '2026-03-01T04:00:00.000Z'
const end = '2026-03-01T04:01:00.000Z'
const sample = (metric: Record<string, string>, value: number) => ({ metric, value: [1, String(value)] })

beforeEach(() => {
  vi.stubGlobal('fetch', fetchSource.mockReset().mockImplementation(() => vector([])))
  vi.stubEnv('OPENBANK_SCHEDULED_JOBS_TEMPORAL_URL', 'https://example.test')
  vi.stubEnv('OPENBANK_SCHEDULED_JOBS_TEMPORAL_NAMESPACE', 'checks')
  vi.stubEnv('OPENBANK_SCHEDULED_JOBS_TEMPORAL_SCHEDULE', undefined)
})

afterEach(() => {
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

describe('scheduled jobs', () => {
  it.each([
    [null, 401], [[], 403], [['ROLE_DEMO', 'ROLE_ADMIN'], 403], [['ROLE_VIEWER'], 403],
  ] as const)('rejects %j before querying sources', async (roles, status) => {
    vi.mocked(auth).mockResolvedValue((roles ? { user: { roles } } : null) as never)
    expect((await GET()).status).toBe(status)
    expect(fetchSource).not.toHaveBeenCalled()
  })

  it('isolates an outage and disables caching', async () => {
    expect(pathAllowedByRoles('/observability/scheduled-jobs', ['ROLE_DEMO'])).toBe(false)
    vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_OPERATOR'] } } as never)
    fetchSource.mockImplementation((url: string) => url.includes('/workflows?')
      ? new Response('upstream detail', { status: 503 }) : vector([]))
    const response = await GET()
    expect(response.headers.get('Cache-Control')).toContain('no-store')
    expect((await response.json()).sources).toEqual([
      { source: 'QUARKUS', state: 'empty', jobs: [] },
      { source: 'KUBERNETES', state: 'empty', jobs: [] },
      { source: 'TEMPORAL', state: 'unavailable', jobs: [] },
    ])
  })

  it('preserves a missing success and joins owned jobs by ID even when vectors differ', async () => {
    vi.stubEnv('OPENBANK_SCHEDULED_JOBS_TEMPORAL_URL', undefined)
    const cron = { namespace: 'observability', cronjob: 'journey-public-edge' }
    const first = { job_name: 'first' }
    const second = { job_name: 'second' }
    fetchSource.mockImplementation((url: string) => {
      const query = new URL(url).searchParams.get('query')!
      if (query.includes('workflow_success_recorded') && !query.includes('timestamp')) {
        return vector([sample({ service: 'analytics-sink', workflow: 'analytics-reconciliation' }, 0)])
      }
      if (query.includes('kube_cronjob_info')) return vector([sample({ ...cron, schedule: '*/5 * * * *' }, 1)])
      if (query.includes('spec_suspend')) return vector([sample(cron, 1)])
      if (query.includes('next_schedule_time')) return vector([sample(cron, 100)])
      if (!query.includes('kube_job_owner')) return vector([])
      if (query.includes('start_time')) return vector([sample(first, 1), sample(second, 2)])
      if (query.includes('kube_job_failed')) return vector([sample(second, 1)])
      if (query.includes('kube_job_complete')) return vector([sample(first, 1)])
      return vector([])
    })
    const [quarkus, kubernetes, temporal] = await read()
    expect(quarkus.jobs[0]).toMatchObject({ lastSuccessAt: null, attempts: [] })
    expect(kubernetes.jobs[0]).toMatchObject({ paused: true, nextRunAt: null, attempts: [
      { id: 'second', outcome: 'FAILED', finishedAt: null }, { id: 'first', outcome: 'SUCCEEDED' },
    ] })
    expect(temporal.state).toBe('unconfigured')
  })

  it('excludes manual executions and keeps a running check distinct from the previous success', async () => {
    const run = (id: string, status: string) => ({
      execution: { workflowId: id, runId: id }, type: { name: 'LivenessCheckWorkflow' },
      startTime: status === 'RUNNING' ? end : start, closeTime: status === 'RUNNING' ? undefined : end,
      status: 'WORKFLOW_EXECUTION_STATUS_' + status,
    })
    fetchSource.mockImplementation((url: string) => url.includes('/workflows?') ? Response.json({ executions: [
      run('liveness-check-123', 'FAILED'), run('liveness-check-scheduled-2026-03-01', 'COMPLETED'),
      run('liveness-check-scheduled-2026-03-02', 'RUNNING'),
    ] }) : vector([]))
    expect((await read())[2].jobs[0]).toMatchObject({ lastSuccessAt: end, attempts: [
      { outcome: 'RUNNING', finishedAt: null }, { outcome: 'SUCCEEDED', finishedAt: end },
    ] })
  })

  it('does not infer completion from a native schedule dispatch', async () => {
    vi.stubEnv('OPENBANK_SCHEDULED_JOBS_TEMPORAL_SCHEDULE', 'daily')
    fetchSource.mockImplementation((url: string) => url.includes('/schedules/') ? Response.json({
      schedule: { spec: {}, state: { paused: true } },
      info: { futureActionTimes: [end], recentActions: [{ startWorkflowResult: { runId: 'native' }, actualTime: start }] },
    }) : vector([]))
    expect((await read())[2].jobs[0]).toMatchObject({ nextRunAt: null, lastSuccessAt: null,
      attempts: [{ id: 'native', outcome: 'UNKNOWN' }] })
  })
})

function fixture(name: string, startMs: number, endMs: number | null): ScheduledJob {
  return {
    key: { source: 'QUARKUS', owner: 'test', name }, schedule: null, timeZone: null,
    paused: false, nextRunAt: null, lastSuccessAt: end,
    attempts: [{ id: name, scheduledAt: null, startedAt: new Date(startMs).toISOString(),
      finishedAt: endMs === null ? null : new Date(endMs).toISOString(), outcome: 'SUCCEEDED' }],
  }
}

it('uses actual intervals, excluding touching boundaries and incomplete history', () => {
  const a = fixture('a', 100, 160)
  const b = fixture('b', 140, 180)
  const c = fixture('c', 180, 200)
  const unknown = fixture('unknown', 145, null)
  expect(durationMs(a.attempts[0])).toBe(60)
  expect(durationMs(unknown.attempts[0])).toBeNull()
  expect(overlaps([a, b, c, unknown], 0, 300)).toEqual([{ start: 140, end: 160, keys: [a.key, b.key] }])
})

it('classifies by scheduler and name and escalates failed work above routine tasks', () => {
  const accrual = fixture('interest-accrual', 1, 2)
  expect(category(accrual.key)).toEqual({ domain: 'interest', impact: 'direct' })
  expect(category({ ...accrual.key, source: 'TEMPORAL' }).impact).toBe('unknown')
  expect(attention(accrual, 300)).toBe(2)
  accrual.attempts[0].outcome = 'FAILED'
  expect(attention(accrual, 300)).toBe(1)
})

it('keeps half-open timeline marks and distinguishes matching names across owners', () => {
  const first = fixture('probe', 1, 150)
  const other = fixture('probe', 1, 150)
  other.key = { source: 'TEMPORAL', owner: 'operator', name: 'probe' }
  const adjacent = fixture('probe', 150, 200)
  adjacent.key = { source: 'KUBERNETES', owner: 'observability', name: 'probe' }
  expect(clipAttempt(first.attempts[0], 150, 200)).toBeNull()
  expect(clipAttempt(first.attempts[0], 100, 200)).toEqual({ start: 100, end: 150 })
  expect(overlaps([first, other, adjacent], 0, 300)[0].keys).not.toContain(adjacent.key)
})

it('projects completed reconciliation with drift separately from technical failure', async () => {
  vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_ADMIN'], accessToken: 'test' } } as never)
  fetchSource.mockImplementation((url: string) => {
    if (url.endsWith('/reconciliation/last')) return Response.json({
      trigger: 'scheduled', startedAt: start, finishedAt: end, aggregatesChecked: 20, driftCount: 2, status: 'DRIFT',
    })
    if (url.includes('success_recorded')) return vector([
      sample({ service: 'analytics-sink', workflow: 'analytics-reconciliation' }, 1),
    ])
    return vector([])
  })
  const job = (await (await GET()).json()).sources[0].jobs[0]
  expect(job.attempts[0]).toMatchObject({ outcome: 'SUCCEEDED', result: { status: 'DRIFT' } })
  expect(jobFlags(job, 0)).toMatchObject({ failed: false, drift: true })
  expect(attention(job, 0)).toBe(1)
})
