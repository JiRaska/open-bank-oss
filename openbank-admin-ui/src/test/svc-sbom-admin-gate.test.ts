// SPDX-License-Identifier: Apache-2.0

import { beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'

const auth = vi.hoisted(() => vi.fn())
vi.mock('@/auth', () => ({ auth }))
vi.mock('@/lib/discovery', () => ({
  inCluster: () => false,
  resolveInClusterService: async () => ({ state: 'not_found' }),
}))

describe('generic BFF SBOM relay', () => {
  beforeEach(() => {
    vi.resetModules()
  })

  it('denies demo and operator sessions before fetching CycloneDX', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    const { GET } = await import('@/app/api/svc/[service]/[...path]/route')
    const req = new NextRequest('http://localhost/api/svc/ledger-service/q/openbank/sbom')
    const ctx = { params: Promise.resolve({ service: 'ledger-service', path: ['q', 'openbank', 'sbom'] }) }

    auth.mockResolvedValue({ user: { roles: ['ROLE_VIEWER', 'ROLE_DEMO'], accessToken: 'tok' } })
    expect((await GET(req, ctx)).status).toBe(403)
    auth.mockResolvedValue({ user: { roles: ['ROLE_OPERATOR'], accessToken: 'tok' } })
    expect((await GET(req, ctx)).status).toBe(403)
    expect(fetchMock).not.toHaveBeenCalled()
    vi.unstubAllGlobals()
  })
})
