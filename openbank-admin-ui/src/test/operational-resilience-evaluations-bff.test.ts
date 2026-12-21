// SPDX-License-Identifier: Apache-2.0
import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', () => ({ auth: vi.fn(async () => ({ user: { accessToken: 'operator-token' } })) }))
vi.mock('@/lib/discovery', () => ({
  inCluster: vi.fn(() => true),
  resolveInClusterService: vi.fn(async () => ({ state: 'found', baseUrl: 'http://resilience' })),
}))

import { auth } from '@/auth'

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
})
