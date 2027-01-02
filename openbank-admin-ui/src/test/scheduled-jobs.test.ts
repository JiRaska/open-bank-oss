// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { attention, category, clipAttempt, durationMs, overlaps, retainSnapshots } from '@/lib/observability/jobTimeline'
import type { ScheduledJob } from '@/lib/observability/scheduledJobs'
import { auth } from '@/auth'
import { GET, POST } from '@/app/api/observability/scheduled-jobs/route'
import { readJobSnapshot } from '@/lib/observability/scheduledJobReaders'

vi.mock('@/lib/discovery', () => ({ resolveInClusterService: async () => ({
  state: 'found', service: { scaledToZero: false }, baseUrl: 'https://example.test',
}) }))
vi.mock('@/auth', () => ({ auth: vi.fn() }))

const request = (query = '') => GET(new Request('https://example.test/api/observability/scheduled-jobs' + query))
const fetchSource = vi.fn()
const read = async () => (await readJobSnapshot()).sources
const vector = (result: unknown[]) => Response.json({ status: 'success', data: { result } })
const start = '2026-03-01T04:00:00.000Z'
const end = '2026-03-01T04:01:00.000Z'
const sample = (metric: Record<string, string>, value: number) => ({ metric, value: [1, String(value)] })

let epoch = Date.now()
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] })
  // Each test starts beyond both readers’ TTLs, including staggered recovery.
  epoch += 240_000
  vi.setSystemTime(epoch)
  vi.stubGlobal('fetch', fetchSource.mockReset().mockImplementation(() => vector([])))
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

describe('scheduled jobs', () => {
  it.each([
    [['ROLE_DEMO', 'ROLE_OPERATOR'], 403], [['ROLE_API', 'ROLE_OPERATOR'], 403], [null, 401], [[], 403], [['ROLE_DEMO', 'ROLE_ADMIN'], 403], [['ROLE_PAYMENTS'], 403],
  ] as const)('rejects %j before querying sources', async (roles, status) => {
    vi.mocked(auth).mockResolvedValue((roles ? { user: { roles, accessToken: 'test' } } : null) as never)
    expect((await request()).status).toBe(status)
    expect(fetchSource).not.toHaveBeenCalled()
  })

  it('denies access before fetching telemetry when the policy is unavailable or malformed', async () => {
    vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_OPERATOR'], accessToken: 'test' } } as never)
    fetchSource.mockResolvedValue(Response.json({ result: 'constructor' }))
    const response = await request()
    expect(response.status).toBe(503)
    expect(response.headers.get('Cache-Control')).toContain('no-store')
    expect(fetchSource).toHaveBeenCalledTimes(1)
  })

  it.each([
    [1800, 'ok'], [1801, 'review'], [86400, 'review'], [null, 'unknown'], [-30, 'unknown'],
  ] as const)('projects the CronJob success budget without retained runs (age %s)', async (age, state) => {
    const cron = { namespace: 'observability', cronjob: 'journey-public-edge' }
    vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_VIEWER'], accessToken: 'test' } } as never)
    fetchSource.mockImplementation((url: string) => {
      if (url.includes('/v1/data/')) return Response.json({ result: 'frontline' })
      const query = new URL(url).searchParams.get('query')!
      if (query.includes('kube_cronjob_info')) return vector([sample({ ...cron, schedule: '*/5 * * * *' }, 1)])
      if (query.includes('spec_suspend')) return vector([sample(cron, 0)])
      if (query.includes('last_successful_time') && age !== null) return vector([sample(cron, Date.now() / 1000 - age)])
      return vector([])
    })
    const summary = await (await request()).json()
    expect(summary.summaries).toContainEqual({ domain: 'channels', state })
    expect(summary.sources).toEqual([])
    expect(fetchSource).toHaveBeenCalledTimes(13) // Policy and the two existing batches.
  })

  it('preserves a missing success and joins owned jobs by ID even when vectors differ', async () => {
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
    expect(temporal.state).toBe('empty')
  })

  it.each([
    { failing: 'owners', at15: [6, 9], at30: [9, 9], at60: [9, 18] },
    { failing: 'kubernetes', at15: [3, 18], at30: [3, 27], at60: [6, 27] },
  ])('retries only $failing while preserving the other deadline and coalescing recovery', async ({
    failing, at15, at30, at60,
  }) => {
    let down = true
    const calls = { owners: 0, kubernetes: 0 }
    fetchSource.mockImplementation((url: string) => {
      const query = new URL(url).searchParams.get('query')!
      const group = query.includes('kube_') ? 'kubernetes' : 'owners'
      calls[group]++
      if (down && group === failing) return new Response(null, { status: 503 })
      return vector([])
    })
    async function burst(seconds: number, expected: number[]) {
      vi.setSystemTime(epoch + seconds * 1000)
      const responses = await Promise.all(Array.from({ length: 60 }, read))
      expect([calls.owners, calls.kubernetes]).toEqual(expected)
      const ownerState = down && failing === 'owners' ? 'unavailable' : 'empty'
      const kubeState = down && failing === 'kubernetes' ? 'unavailable' : 'empty'
      for (const sources of responses) expect(sources.map(s => s.state)).toEqual([ownerState, kubeState, ownerState])
    }
    await burst(0, [3, 9])
    await burst(14, [3, 9])
    await burst(15, at15)
    down = false
    await burst(30, at30)
    await burst(59, at30)
    await burst(60, at60)
    await burst(89, at60)
    await burst(90, failing === 'owners' ? [12, 18] : [6, 36])
  })

  it('starts the healthy TTL on completion even while the other reader is still in flight', async () => {
    let release!: () => void
    const blocked = new Promise<void>(resolve => { release = resolve })
    const signals = new Set<AbortSignal>()
    fetchSource.mockImplementation(async (url: string, init: RequestInit) => {
      signals.add(init.signal!)
      if (!new URL(url).searchParams.get('query')!.includes('kube_')) await blocked
      return vector([])
    })
    const first = readJobSnapshot()
    // Let the CronJob vector finish before the delayed owner signals arrive.
    await new Promise(resolve => setTimeout(resolve, 0))
    vi.setSystemTime(epoch + 4000)
    release()
    expect(signals.size).toBe(2)
    const previous = await first
    expect(fetchSource).toHaveBeenCalledTimes(12)
    expect(previous.sources[1].observedAt).toBe(new Date(epoch).toISOString())
    expect(previous.sources[0].observedAt).toBe(new Date(epoch + 4000).toISOString())
    vi.setSystemTime(epoch + 60000)
    const current = await readJobSnapshot()
    expect(fetchSource).toHaveBeenCalledTimes(21)
    expect(current.sources[0].observedAt).toBe(previous.sources[0].observedAt)
    expect(current.sources[1].observedAt).toBe(new Date(epoch + 60000).toISOString())
    const last = { ...current, view: 'operations' as const }
    last.sources[0] = { ...last.sources[0], jobs: [fixture('cached', 100, 160)] }
    const unavailable = { ...last, sources: [{ source: 'QUARKUS' as const, state: 'unavailable' as const, jobs: [] }] }
    expect(retainSnapshots(unavailable, last).sources[0].lastObservedAt).toBe(previous.sources[0].observedAt)
  })

  it('coalesces reads and never contacts the Temporal API, even with legacy configuration', async () => {
    vi.stubEnv('OPENBANK_SCHEDULED_JOBS_TEMPORAL_URL', 'https://example.test')
    fetchSource.mockImplementation((url: string) => {
      const query = new URL(url).searchParams.get('query')!
      if (query.includes('success_recorded') && !query.includes('timestamp')) return vector([
        sample({ service: 'control-liveness-sentinel', workflow: 'liveness-sentinel-check' }, 1),
        sample({ service: 'other', workflow: 'liveness-sentinel-check' }, 1),
      ])
      return vector([])
    })
    const responses = await Promise.all(Array.from({ length: 60 }, read))
    expect(responses[0][2].jobs).toMatchObject([{ attempts: [], key: { source: 'TEMPORAL' } }])
    const count = fetchSource.mock.calls.length
    expect(count).toBe(12)
    const queries = fetchSource.mock.calls.map(([url]) => new URL(url).searchParams.get('query'))
    for (const metric of ['kube_job_failed', 'kube_job_complete']) {
      expect(queries.some(query => query?.includes(`${metric}{namespace="observability",condition="true"}`))).toBe(true)
    }
    expect(fetchSource.mock.calls.every(([url]) => url.includes('/api/v1/query?'))).toBe(true)
    vi.setSystemTime(Date.now() + 59999)
    await read()
    expect(fetchSource).toHaveBeenCalledTimes(count)
    vi.setSystemTime(Date.now() + 1)
    await read()
    expect(fetchSource).toHaveBeenCalledTimes(count * 2)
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

it.each([
  { age: 43200, interval: 3600, reportAge: 43200, expected: 'review' },
  { age: 43200, interval: 3600, reportAge: 30, expected: 'review' },
  { age: null, interval: 3600, reportAge: 30, expected: 'unknown' },
  { age: 30, interval: null, reportAge: 30, expected: 'unknown' },
  { age: 30, interval: 3600, reportAge: 43200, expected: 'unknown' },
  { age: 30, interval: 3600, reportAge: 30, expected: 'ok' },
])('keeps schedule freshness independent of IN_SYNC evidence ($age, $interval, $reportAge)', async ({
  age, interval, reportAge, expected,
}) => {
  const labels = { service: 'analytics-sink', workflow: 'analytics-reconciliation' }
  const now = Date.now()
  const finish = now - reportAge * 1000
  vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_AUDITOR'], accessToken: 'test' } } as never)
  fetchSource.mockImplementation((url: string) => {
    if (url.includes('/v1/data/')) return Response.json({ result: 'audit' })
    if (url.endsWith('/reconciliation/last')) return Response.json({
      trigger: 'scheduled', startedAt: new Date(finish - 1000), finishedAt: new Date(finish),
      aggregatesChecked: 20, driftCount: 0, status: 'IN_SYNC',
    })
    if (url.includes('expected_interval_seconds')) return vector(interval ? [sample(labels, interval)] : [])
    if (url.includes('timestamp')) return vector(age === null ? [] : [sample(labels, now / 1000 - age)])
    if (url.includes('success_recorded')) return vector([sample(labels, 1)])
    return vector([])
  })
  const before = await (await request()).json()
  const audit = await (await request('?evidence=analytics')).json()
  expect(before.summaries).toContainEqual({ domain: 'analytics', state: age === 43200 ? 'review' : 'unknown' })
  expect(audit.audit).toEqual({ checked: 20, discrepancies: 0 })
  expect(audit.summaries).toContainEqual({ domain: 'analytics', state: expected })
  expect((await (await request()).json()).summaries).toEqual(before.summaries)
})

it('never reuses audit data for the first line or sends their token to the owner', async () => {
  let decision = 'audit'
  let calls = 0
  fetchSource.mockImplementation((url: string) => {
    if (url.includes('/v1/data/')) return Response.json({ result: decision })
    if (url.endsWith('/reconciliation/last')) {
      calls++
      return Response.json({
        trigger: 'scheduled', startedAt: start, finishedAt: end, aggregatesChecked: 20,
        driftCount: 2, status: 'DRIFT', privateEvidence: 'withhold',
      })
    }
    if (url.includes('success_recorded')) return vector([
      sample({ service: 'analytics-sink', workflow: 'analytics-reconciliation' }, 1),
      sample({ service: 'interest-service', workflow: 'interest-accrual' }, 1),
    ])
    return vector([])
  })
  const readAs = async (role: string, view: string) => {
    decision = view
    vi.mocked(auth).mockResolvedValue({ user: { roles: [role], accessToken: 'test' } } as never)
    return (await request(view === 'audit' ? '?evidence=analytics' : '')).json()
  }
  const audit = await readAs('ROLE_AUDITOR', 'audit')
  expect(audit.audit).toEqual({ checked: 20, discrepancies: 2 })
  expect(audit.summaries).toContainEqual({ domain: 'analytics', state: 'review' })
  expect(audit.sources).toEqual([])
  expect(JSON.stringify(audit)).not.toContain('withhold')
  const front = await readAs('ROLE_VIEWER', 'frontline')
  expect(front.sources).toEqual([])
  expect(front.summaries.map((item: {domain: string}) => item.domain)).toEqual(['interest', 'channels'])
  expect(JSON.stringify(front)).not.toMatch(/analytics|audit|controls|DRIFT|discrepancies|\.test|attempts|checked|owner/)
  const operator = await readAs('ROLE_OPERATOR', 'operations')
  expect(operator.sources[0].jobs[0].attempts).toEqual([])
  expect(operator.audit).toBeUndefined()
  expect(calls).toBe(1)
})

it('requires a current session and authorizes the evidence read separately from the page', async () => {
  vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_OPERATOR'], accessToken: 'test', error: 'expired' } } as never)
  expect((await request()).status).toBe(401)
  expect(fetchSource).not.toHaveBeenCalled()
  vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_OPERATOR'], accessToken: 'test' } } as never)
  fetchSource.mockResolvedValue(Response.json({ result: 'operations' }))
  expect((await request('?evidence=analytics')).status).toBe(403)
  expect(fetchSource).toHaveBeenCalledTimes(1)
})

it('rechecks the policy for every request, even on a warm snapshot', async () => {
  vi.mocked(auth).mockResolvedValue({ user: { accessToken: 'test', roles: ['ROLE_OPERATOR'] } } as never)
  let decisions = 0
  fetchSource.mockImplementation((url: string) => {
    if (url.includes('/v1/data/')) return Response.json({ result: ++decisions === 1 ? 'operations' : 'deny' })
    return vector([])
  })
  expect((await request()).status).toBe(200)
  const denied = await request('?role=ROLE_ADMIN')
  expect(denied.status).toBe(403)
  expect(await denied.json()).toEqual({ error: 'forbidden' })
  expect(decisions).toBe(2)
})

const rerun = (site = 'same-origin') => POST(new Request('https://example.test/api/observability/scheduled-jobs', {
  method: 'POST', headers: { 'Sec-Fetch-Site': site, 'X-Job-Action': 'reconcile', 'Content-Type': 'application/json' },
}))

it('requires admin and a fresh platform decision before any manual comparison', async () => {
  vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_OPERATOR'], accessToken: 'test' } } as never)
  expect((await rerun()).status).toBe(403)
  vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_ADMIN'], accessToken: 'test' } } as never)
  expect((await rerun('cross-site')).status).toBe(400)
  expect(fetchSource).not.toHaveBeenCalled()
  fetchSource.mockResolvedValueOnce(Response.json({ result: 'audit' }))
  expect((await rerun()).status).toBe(403)
  expect(fetchSource).toHaveBeenCalledTimes(1)
})

it('only forwards a fixed manual comparison and projects the outcome', async () => {
  vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_ADMIN'], accessToken: 'test' } } as never)
  fetchSource.mockResolvedValueOnce(Response.json({ result: 'platform' }))
    .mockResolvedValueOnce(Response.json({ trigger: 'manual', status: 'DRIFT', internal: 'omitted' }))
  const response = await rerun()
  expect(await response.json()).toEqual({ status: 'DRIFT' })
  expect(fetchSource).toHaveBeenLastCalledWith('https://example.test/api/v1/analytics/reconciliation/run',
    expect.objectContaining({ method: 'POST', redirect: 'error' }))
})

it('denies the audit projection before any run journal lookup', async () => {
  vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_OPERATOR'], accessToken: 'test' } } as never)
  fetchSource.mockResolvedValueOnce(Response.json({ result: 'audit' }))
  const response = await request('?journal=Sweep&kind=Temporal&owner=demo')
  expect(response.status).toBe(403)
  expect(fetchSource).toHaveBeenCalledTimes(1)
})

it.each(['audit', 'oversight', 'deny', 'operations'])('rejects admin manual comparison outside platform (%s)', async result => {
  vi.mocked(auth).mockResolvedValue({ user: { roles: ['ROLE_ADMIN', 'ROLE_AUDITOR'], accessToken: 'test' } } as never)
  fetchSource.mockResolvedValueOnce(Response.json({ result }))
  expect((await rerun()).status).toBe(403)
  expect(fetchSource).toHaveBeenCalledTimes(1)
})
