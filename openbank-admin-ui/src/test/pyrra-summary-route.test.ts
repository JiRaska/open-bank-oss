// SPDX-License-Identifier: Apache-2.0

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const auth = vi.hoisted(() => vi.fn())
vi.mock('@/auth', () => ({ auth }))

const response = (rows: { slo: string; value: number }[]) => Response.json({
  status: 'success',
  data: { result: rows.map(row => ({ metric: { slo: row.slo }, value: [1_789_000_000, String(row.value)] })) },
})

describe('Pyrra evidence summary route', () => {
  beforeEach(() => {
    auth.mockResolvedValue({ user: { roles: ['ROLE_OPERATOR'] } })
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    delete process.env.PROMETHEUS_URL
  })

  it('denies demo sessions before querying Prometheus', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    auth.mockResolvedValue({ user: { roles: ['ROLE_VIEWER', 'ROLE_DEMO'] } })
    const { GET } = await import('@/app/api/pyrra/summary/route')
    expect((await GET()).status).toBe(403)
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('derives availability and remaining budget from Pyrra recording rules', async () => {
    process.env.PROMETHEUS_URL = 'https://prometheus.test'
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(response([{ slo: 'openbank-transaction-availability', value: 10_000 }]))
      .mockResolvedValueOnce(response([{ slo: 'openbank-transaction-availability', value: 2 }]))
    vi.stubGlobal('fetch', fetchMock)

    const { GET } = await import('@/app/api/pyrra/summary/route')
    const result = await GET()

    expect(result.status).toBe(200)
    const body = await result.json()
    expect(body).toMatchObject({ available: true, configured: 6, monitored: 1 })
    expect(body.objectives).toContainEqual(expect.objectContaining({
      name: 'openbank-transaction-availability',
      target: 0.999,
      window: '30d',
      availability: 0.9998,
      budgetRemaining: expect.closeTo(0.8, 10),
      requestCount: 10_000,
    }))
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(fetchMock.mock.calls.every(([url]) => String(url).startsWith('https://prometheus.test/api/v1/query'))).toBe(true)
    // #17923: the evidence must come from the sampling-independent Micrometer HTTP counter that
    // the availability SLOs read, never from Tempo span-metrics (scaled by the trace sampler).
    const queries = fetchMock.mock.calls.map(([url]) => new URL(String(url)).searchParams.get('query') ?? '')
    expect(queries.every(q => q.includes('openbank:http_server_requests:increase30d{'))).toBe(true)
    expect(queries.some(q => q.includes('traces_spanmetrics'))).toBe(false)
    expect(queries[1]).toContain('status=~"5.."')
  })

  it('treats absent error series as zero but does not call zero traffic healthy', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(response([
        { slo: 'openbank-ledger-availability', value: 2_500 },
        { slo: 'openbank-fraud-availability', value: 0 },
      ]))
      .mockResolvedValueOnce(response([]))
    vi.stubGlobal('fetch', fetchMock)
    const { GET } = await import('@/app/api/pyrra/summary/route')

    const result = await GET()
    const body = await result.json()
    expect(body.objectives).toContainEqual(expect.objectContaining({
      name: 'openbank-ledger-availability', availability: 1, budgetRemaining: 1,
    }))
    expect(body.objectives).toContainEqual(expect.objectContaining({
      name: 'openbank-fraud-availability', availability: null, budgetRemaining: null, requestCount: 0,
    }))
  })

  it('returns a typed failure instead of fabricating healthy evidence', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')))
    const { GET } = await import('@/app/api/pyrra/summary/route')

    const result = await GET()
    expect(result.status).toBe(502)
    await expect(result.json()).resolves.toMatchObject({ available: false, error: 'pyrra_evidence_unreachable', objectives: [] })
  })
})
