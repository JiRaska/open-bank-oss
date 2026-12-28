// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
vi.mock('@/auth', () => ({ auth: (handler: unknown) => handler }))
describe('API session expiry', () => {
  it.each([undefined, { user: { error: 'RefreshAccessTokenError' } }])('returns JSON 401 without redirecting POST for %j', async auth => {
    const { default: proxy } = await import('@/proxy')
    const request = new NextRequest('https://console.example/api/svc/communication-service/api/v2/personas/style-versions/draft/submit', { method: 'POST' })
    Object.assign(request, { auth })
    const response = await (proxy as unknown as (req: NextRequest) => Response)(request)
    expect(response.status).toBe(401)
    expect(response.headers.get('location')).toBeNull()
    expect(await response.json()).toEqual({ error: 'unauthorized' })
    expect(response.headers.get('Content-Security-Policy')).toContain("default-src 'self'")
  })
  it('still redirects an unauthenticated page to sign-in', async () => {
    const { default: proxy } = await import('@/proxy')
    const response = await (proxy as unknown as (req: NextRequest) => Response)(new NextRequest('https://console.example/communication'))
    expect(response.status).toBe(307)
    expect(response.headers.get('location')).toContain('/auth/login?callbackUrl=')
  })
})
