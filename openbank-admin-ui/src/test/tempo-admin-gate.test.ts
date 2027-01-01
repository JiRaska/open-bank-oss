// SPDX-License-Identifier: Apache-2.0

import { beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'

const auth = vi.hoisted(() => vi.fn())
vi.mock('@/auth', () => ({ auth }))

describe('Tempo BFF gate', () => {
  beforeEach(() => {
    vi.resetModules()
  })

  it('denies demo sessions before querying Tempo', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    auth.mockResolvedValue({ user: { roles: ['ROLE_VIEWER', 'ROLE_DEMO'] } })
    const { GET } = await import('@/app/api/tempo/[...path]/route')
    const res = await GET(
      new NextRequest('https://example.test/api/tempo/api/search?limit=20'),
      { params: Promise.resolve({ path: ['api', 'search'] }) },
    )
    expect(res.status).toBe(403)
    expect(fetchMock).not.toHaveBeenCalled()
    vi.unstubAllGlobals()
  })

  it('lets an operator query Tempo', async () => {
    const fetchMock = vi.fn(async () => new Response('{"traces":[]}', { status: 200, headers: { 'Content-Type': 'application/json' } }))
    vi.stubGlobal('fetch', fetchMock)
    auth.mockResolvedValue({ user: { roles: ['ROLE_OPERATOR'] } })
    const { GET } = await import('@/app/api/tempo/[...path]/route')
    const res = await GET(
      new NextRequest('https://example.test/api/tempo/api/search?limit=20'),
      { params: Promise.resolve({ path: ['api', 'search'] }) },
    )
    expect(res.status).toBe(200)
    expect(fetchMock).toHaveBeenCalled()
    vi.unstubAllGlobals()
  })
})
