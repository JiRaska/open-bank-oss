// SPDX-License-Identifier: Apache-2.0
import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', () => ({ auth: vi.fn(async () => ({ user: { accessToken: 'operator-token', roles: ['ROLE_COMPLIANCE'] } })) }))
vi.mock('@/lib/discovery', () => ({
  inCluster: vi.fn(() => true),
  resolveInClusterService: vi.fn(async () => ({ state: 'found', baseUrl: 'http://resilience' })),
}))

import { auth } from '@/auth'
import { resolveInClusterService } from '@/lib/discovery'

const scope = { entityId: 'bank', establishmentId: 'branch', arrangementId: 'contract' }
const query = new URLSearchParams(scope)
const item = {
  id: '00000000-0000-4000-8000-000000000001', scope, snapshotId: 'snapshot', asOf: '2026-01-01T00:00:00Z',
  outcomes: [{ regimeId: 'test', snapshotId: 'snapshot', asOf: '2026-01-01T00:00:00Z', status: 'REVIEW_REQUIRED',
    reason: 'UNCERTAIN_FACTS', missingFacts: ['license'], conflictingFacts: [], sourceRevisionIds: [],
    applicableRequirementIds: [], requirementConflicts: [] }],
}

describe('operational resilience evaluations BFF', () => {
  beforeEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals() })

  it('reports an undiscovered service in the shape classifyBffFailure reads', async () => {
    const { GET } = await import('@/app/api/operational-resilience/evaluations/route')
    const get = () => GET(new Request(`http://localhost/api/operational-resilience/evaluations?${query}`))
    vi.mocked(resolveInClusterService).mockResolvedValueOnce({ state: 'not_found', coverage: 'complete' })
    const absent = await get()
    expect([absent.status, await absent.json()]).toEqual([404, { error: 'Unknown service: operational-resilience-service' }])
    vi.mocked(resolveInClusterService).mockResolvedValueOnce({ state: 'unknown', coverage: 'partial' })
    const unknown = await get()
    expect([unknown.status, await unknown.json()]).toEqual([503, { error: 'discovery_unavailable' }])
  })

  it('forwards only a validated scope and keeps the response within it', async () => {
    const fetcher = vi.fn(async () => new Response(JSON.stringify({ items: [item], nextCursor: null }), { status: 200 }))
    vi.stubGlobal('fetch', fetcher)
    const { GET } = await import('@/app/api/operational-resilience/evaluations/route')
    const response = await GET(new Request(`http://localhost/api/operational-resilience/evaluations?${query}`))
    expect(response.status).toBe(200)
    expect(await response.json()).toMatchObject({ items: [{ id: item.id, scope }] })
    expect(fetcher).toHaveBeenCalledWith(expect.stringContaining('/entities/bank/establishments/branch/arrangements/contract/'), expect.objectContaining({ headers: expect.objectContaining({ Authorization: 'Bearer operator-token' }) }))
  })

  it('rejects path traversal and cross-entity upstream records', async () => {
    const fetcher = vi.fn(async () => new Response(JSON.stringify({ items: [{ ...item, scope: { ...scope, entityId: 'other' } }], nextCursor: null })))
    vi.stubGlobal('fetch', fetcher)
    const { GET } = await import('@/app/api/operational-resilience/evaluations/route')
    const unsafe = new URLSearchParams({ ...scope, entityId: '..' })
    expect((await GET(new Request(`http://localhost/api/operational-resilience/evaluations?${unsafe}`))).status).toBe(400)
    expect(fetcher).not.toHaveBeenCalled()
    const blank = new URLSearchParams({ ...scope, entityId: '  ' })
    expect((await GET(new Request(`http://localhost/api/operational-resilience/evaluations?${blank}`))).status).toBe(400)
    expect(fetcher).not.toHaveBeenCalled()
    expect((await GET(new Request(`http://localhost/api/operational-resilience/evaluations?${query}`))).status).toBe(502)
  })

  it('requires a session and preserves upstream denial', async () => {
    vi.mocked(auth).mockResolvedValueOnce(null as never)
    const fetcher = vi.fn(async () => new Response('', { status: 403 }))
    vi.stubGlobal('fetch', fetcher)
    const { GET } = await import('@/app/api/operational-resilience/evaluations/route')
    expect((await GET(new Request(`http://localhost/api/operational-resilience/evaluations?${query}`))).status).toBe(401)
    expect(fetcher).not.toHaveBeenCalled()
    expect((await GET(new Request(`http://localhost/api/operational-resilience/evaluations?${query}`))).status).toBe(403)
  })
  it('rejects cross-origin evaluation and validates the returned snapshot', async () => {
    const fetcher = vi.fn(async () => new Response(JSON.stringify(item), { status: 200 }))
    vi.stubGlobal('fetch', fetcher)
    const { POST } = await import('@/app/api/operational-resilience/evaluations/route')
    const body = JSON.stringify({ snapshotId: 'snapshot' })
    const request = (site: string, value = body) => new Request(`http://localhost/api/operational-resilience/evaluations?${query}`, {
      method: 'POST', headers: { 'content-type': 'application/json', 'content-length': String(Buffer.byteLength(value)), 'sec-fetch-site': site }, body: value,
    })
    expect((await POST(request('cross-site'))).status).toBe(400)
    expect(fetcher).not.toHaveBeenCalled()
    const invalid = JSON.stringify({ snapshotId: 'snapshot', unexpected: true })
    expect((await POST(request('same-origin', invalid))).status).toBe(400)
    const oversized = new Request(`http://localhost/api/operational-resilience/evaluations?${query}`, {
      method: 'POST', headers: { 'content-type': 'application/json', 'content-length': '10', 'sec-fetch-site': 'same-origin' },
      body: 'x'.repeat(5000),
    })
    expect((await POST(oversized)).status).toBe(400)
    const response = await POST(request('same-origin'))
    expect(response.status).toBe(200)
    expect(fetcher).toHaveBeenCalledWith(expect.stringContaining('/regime-evaluations'), expect.objectContaining({ method: 'POST' }))
    const noLength = new Request(`http://localhost/api/operational-resilience/evaluations?${query}`, {
      method: 'POST', headers: { 'content-type': 'application/json', 'sec-fetch-site': 'same-origin' }, body,
    })
    expect((await POST(noLength)).status).toBe(200)
    fetcher.mockResolvedValueOnce(new Response(JSON.stringify({ ...item, snapshotId: 'other' }), { status: 200 }))
    expect((await POST(request('same-origin'))).status).toBe(502)
  })

})
