// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0399 D3: the generic /api/svc proxy turns an upstream step-up demand into ONE typed 403
// envelope (never a 500, never the upstream body) and leaves an ordinary 403 untouched.
import { NextRequest } from 'next/server'
import { beforeEach, describe, expect, it, vi } from 'vitest'

const auth = vi.fn()
vi.mock('@/auth', () => ({ auth }))
vi.mock('@/lib/discovery', () => ({ inCluster: () => false, discoverServices: vi.fn() }))

const ctx = { params: Promise.resolve({ service: 'treasury-service', path: ['api', 'v1', 'treasury', 'deals'] }) }
const post = () => new NextRequest('http://localhost/api/svc/treasury-service/api/v1/treasury/deals', { method: 'POST', body: '{}' })

describe('/api/svc proxy — step-up mapping', () => {
  beforeEach(() => {
    vi.resetModules()
    vi.unstubAllGlobals()
    delete process.env.STEP_UP_MAX_AGE_SECONDS
    auth.mockResolvedValue({ user: { accessToken: 't' } })
  })

  it('maps an upstream STEP_UP_REQUIRED body to the typed envelope, with the runtime max age', async () => {
    process.env.STEP_UP_MAX_AGE_SECONDS = '120'
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(JSON.stringify({ code: 'STEP_UP_REQUIRED', message: 'internal detail' }), { status: 403, headers: { 'content-type': 'application/json' } })))
    const { POST } = await import('@/app/api/svc/[service]/[...path]/route')
    const res = await POST(post(), ctx)
    expect(res.status).toBe(403)
    expect(await res.json()).toEqual({ error: 'step_up_required', acrValues: 'passkey-stepup', maxAge: 120 })
  })

  it('passes an ordinary 403 through unchanged', async () => {
    const body = JSON.stringify({ code: 'FORBIDDEN', message: 'Forbidden' })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(body, { status: 403, headers: { 'content-type': 'application/json' } })))
    const { POST } = await import('@/app/api/svc/[service]/[...path]/route')
    const res = await POST(post(), ctx)
    expect(res.status).toBe(403)
    expect(await res.text()).toBe(body)
  })
})
