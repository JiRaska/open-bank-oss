// SPDX-License-Identifier: Apache-2.0
import { NextRequest } from 'next/server'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', () => ({ auth: vi.fn() }))
import { auth } from '@/auth'

const applicationId = '10000000-0000-0000-0000-000000000001'
const briefId = '20000000-0000-0000-0000-000000000001'
function request(body: unknown) {
  return new NextRequest('http://localhost/api/agent/credit-officer', {
    method: 'POST', body: JSON.stringify(body), headers: { 'Content-Type': 'application/json' },
  })
}

describe('credit officer BFF', () => {
  beforeEach(() => {
    vi.resetModules()
    vi.mocked(auth).mockResolvedValue({ user: { accessToken: 'officer-token', roles: ['ROLE_CREDIT_RISK'] } } as never)
  })
  afterEach(() => vi.restoreAllMocks())

  it('refuses a demo session before any upstream call', async () => {
    vi.mocked(auth).mockResolvedValue({ user: { accessToken: 'demo-token', roles: ['ROLE_ADMIN', 'ROLE_DEMO'] } } as never)
    const fetcher = vi.fn()
    vi.stubGlobal('fetch', fetcher)
    const { GET } = await import('@/app/api/agent/credit-officer/route')
    expect((await GET(new NextRequest('http://localhost/api/agent/credit-officer'))).status).toBe(403)
    expect(fetcher).not.toHaveBeenCalled()
  })

  it('rejects a browser without a session before any upstream call', async () => {
    vi.mocked(auth).mockResolvedValue(null as never)
    const fetcher = vi.fn()
    vi.stubGlobal('fetch', fetcher)
    const { POST } = await import('@/app/api/agent/credit-officer/route')
    expect((await POST(request({ action: 'generate', applicationId }))).status).toBe(401)
    expect(fetcher).not.toHaveBeenCalled()
  })

  it('forwards the officer bearer only to the server selected workflow', async () => {
    const fetcher = vi.fn().mockResolvedValue(new Response(JSON.stringify({ id: briefId }), { status: 201 }))
    vi.stubGlobal('fetch', fetcher)
    const { POST } = await import('@/app/api/agent/credit-officer/route')
    const response = await POST(request({ action: 'generate', applicationId, model: 'gpt' }))
    expect(response.status).toBe(201)
    expect(fetcher).toHaveBeenCalledWith(`http://localhost:8109/agent/credit-officer/${applicationId}/briefs`, expect.objectContaining({
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: 'Bearer officer-token' },
      body: JSON.stringify({ model: 'gpt' }),
      cache: 'no-store',
    }))
  })

  it('preserves upstream model unavailable state', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(JSON.stringify({ error: 'credit officer model is unavailable' }), { status: 503 })))
    const { POST } = await import('@/app/api/agent/credit-officer/route')
    const response = await POST(request({ action: 'generate', applicationId }))
    expect(response.status).toBe(503)
    await expect(response.json()).resolves.toEqual({ error: 'model unavailable' })
  })

  it('restores the latest brief through the authorized application route', async () => {
    const fetcher = vi.fn().mockResolvedValue(new Response(JSON.stringify({ id: briefId })))
    vi.stubGlobal('fetch', fetcher)
    const { GET } = await import('@/app/api/agent/credit-officer/route')
    const response = await GET(new NextRequest(`http://localhost/api/agent/credit-officer?applicationId=${applicationId}`))
    expect(response.status).toBe(200)
    expect(fetcher).toHaveBeenCalledWith(
      `http://localhost:8109/agent/credit-officer/applications/${applicationId}/briefs/latest`,
      expect.objectContaining({ method: 'GET', headers: { Authorization: 'Bearer officer-token' } }),
    )
  })

  it('rejects an invalid application restoration id before any upstream call', async () => {
    const fetcher = vi.fn()
    vi.stubGlobal('fetch', fetcher)
    const { GET } = await import('@/app/api/agent/credit-officer/route')
    const response = await GET(new NextRequest('http://localhost/api/agent/credit-officer?applicationId=not-a-uuid'))
    expect(response.status).toBe(400)
    expect(fetcher).not.toHaveBeenCalled()
  })

  it('does not expose model credentials in the browser contract', async () => {
    const source = await import('node:fs/promises').then(fs => fs.readFile(`${process.cwd()}/src/app/api/agent/credit-officer/route.ts`, 'utf8'))
    expect(source).not.toContain('AGENT_MODEL_API_KEY')
    expect(source).not.toContain('OIDC_CLIENT_SECRET')
  })
})
