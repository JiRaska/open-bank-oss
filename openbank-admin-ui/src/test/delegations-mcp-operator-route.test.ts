// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4: the MCP operator BFF forwards only its closed route table, with validated
// parameters, rebuilt bodies and the operator's own bearer.

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', () => ({ auth: vi.fn() }))
import { auth } from '@/auth'

const OPERATOR = { user: { accessToken: 'operator-token', roles: ['ROLE_OPERATOR'] } }
const VIEWER = { user: { accessToken: 'viewer-token', roles: ['ROLE_AUDITOR'] } }
const ID = '11111111-1111-4111-8111-111111111111'

beforeEach(() => {
  vi.resetModules()
  vi.mocked(auth).mockResolvedValue(OPERATOR as never)
  global.fetch = vi.fn(async () => new Response(JSON.stringify({ ok: true }), { status: 200 })) as never
})
afterEach(() => vi.restoreAllMocks())

async function call(method: 'GET' | 'POST', path: string[], init: { query?: string; body?: unknown; headers?: Record<string, string> } = {}) {
  const mod = await import('@/app/api/delegations/mcp-channel/operator/[...path]/route')
  const req = new Request(`http://localhost/api/delegations/mcp-channel/operator/${path.join('/')}${init.query ?? ''}`, {
    method,
    headers: { 'content-type': 'application/json', ...(init.headers ?? {}) },
    body: init.body === undefined ? undefined : JSON.stringify(init.body),
  })
  return mod[method](req, { params: Promise.resolve({ path }) })
}

function upstream(): { url: string; init: RequestInit } {
  const [url, init] = vi.mocked(global.fetch).mock.calls[0] as [string, RequestInit]
  return { url: String(url), init }
}

describe('MCP operator BFF', () => {
  it('rejects an unauthenticated caller before anything else', async () => {
    vi.mocked(auth).mockResolvedValue(null as never)
    expect((await call('GET', ['clients'])).status).toBe(401)
    expect(global.fetch).not.toHaveBeenCalled()
  })

  it('a path outside the table never leaves the BFF', async () => {
    expect((await call('POST', ['grants', ID, 'suspend'], { body: { reasonCode: 'SUSPECTED_ABUSE' } })).status).toBe(404)
    expect((await call('GET', ['clients', 'extra'])).status).toBe(404)
    expect(global.fetch).not.toHaveBeenCalled()
  })

  it('a viewer without delegations:mcp-operate cannot suspend', async () => {
    vi.mocked(auth).mockResolvedValue(VIEWER as never)
    const res = await call('POST', ['clients', 'mcp-client-a', 'suspend'], { body: { reasonCode: 'SUSPECTED_ABUSE' } })
    expect(res.status).toBe(403)
    expect(global.fetch).not.toHaveBeenCalled()
  })

  it('forwards a suspend with only the reason code and the operator bearer', async () => {
    const res = await call('POST', ['clients', 'mcp-client-a', 'suspend'], { body: { reasonCode: 'SUSPECTED_ABUSE', note: 'free text' } })
    expect(res.status).toBe(200)
    const { url, init } = upstream()
    expect(url).toMatch(/\/api\/v1\/delegations\/mcp-operator\/clients\/mcp-client-a\/suspend$/)
    expect(init.method).toBe('POST')
    expect(init.body).toBe(JSON.stringify({ reasonCode: 'SUSPECTED_ABUSE' }))
    expect((init.headers as Record<string, string>).authorization).toBe('Bearer operator-token')
    expect((init.headers as Record<string, string>)['x-customer-party-id']).toBeUndefined()
  })

  it('refuses an unknown reason code', async () => {
    const res = await call('POST', ['connections', ID, 'revoke'], { body: { reasonCode: 'BECAUSE' } })
    expect(res.status).toBe(400)
    expect(global.fetch).not.toHaveBeenCalled()
  })

  it('a four-eyes proposal requires and forwards X-Request-ID', async () => {
    expect((await call('POST', ['clients', 'mcp-client-a', 'unsuspend-requests'], { body: { reasonCode: 'INCIDENT_RESOLVED' } })).status).toBe(400)
    await call('POST', ['clients', 'mcp-client-a', 'unsuspend-requests'], {
      body: { reasonCode: 'INCIDENT_RESOLVED' },
      headers: { 'x-request-id': 'req-1' },
    })
    expect((upstream().init.headers as Record<string, string>)['x-request-id']).toBe('req-1')
  })

  it('the party lookup is a POST body, forwarded upstream as GET, and only a UUID passes', async () => {
    expect((await call('POST', ['connections', 'lookup'], { body: { partyId: 'Jan Novak' } })).status).toBe(400)
    expect((await call('POST', ['connections', 'lookup'], { body: {} })).status).toBe(400)
    expect((await call('GET', ['connections'], { query: `?partyId=${ID}` })).status).toBe(404)
    expect(global.fetch).not.toHaveBeenCalled()
    await call('POST', ['connections', 'lookup'], { body: { partyId: ID, iban: 'CZ6508000000192000145399' } })
    const { url, init } = upstream()
    expect(url).toMatch(new RegExp(`/mcp-operator/connections\\?partyId=${ID}$`))
    expect(init.method).toBe('GET')
    expect(init.body).toBeUndefined()
  })

  it('an upstream refusal is relayed as a fixed code, never the upstream body', async () => {
    vi.mocked(global.fetch).mockResolvedValue(new Response(JSON.stringify({ message: 'cannot approve their own request', trace: 'x' }), { status: 403 }))
    const res = await call('POST', ['action-approvals', ID, 'decision'], { body: { approve: true, reason: 'ok' } })
    expect(res.status).toBe(403)
    expect(await res.json()).toEqual({ error: 'forbidden' })
  })

  it('an upstream 5xx becomes a 502 with no detail', async () => {
    vi.mocked(global.fetch).mockResolvedValue(new Response(JSON.stringify({ stack: 'java.lang.NullPointerException at ...' }), { status: 500 }))
    const res = await call('GET', ['clients'])
    expect(res.status).toBe(502)
    expect(await res.json()).toEqual({ error: 'upstream_error' })
  })

  it('a decision needs a boolean and a bounded reason', async () => {
    expect((await call('POST', ['action-approvals', ID, 'decision'], { body: { approve: 'yes', reason: 'ok' } })).status).toBe(400)
    expect((await call('POST', ['action-approvals', ID, 'decision'], { body: { approve: true, reason: ' ' } })).status).toBe(400)
    expect(global.fetch).not.toHaveBeenCalled()
  })

  it('an unreachable upstream is 502, not a thrown error', async () => {
    vi.mocked(global.fetch).mockRejectedValue(new Error('ECONNREFUSED'))
    expect((await call('GET', ['clients'])).status).toBe(502)
  })

  it('an unlisted 4xx keeps its status with a generic code; only a 5xx becomes 502', async () => {
    for (const status of [405, 413, 422, 429]) {
      vi.mocked(global.fetch).mockResolvedValueOnce(new Response(JSON.stringify({ detail: 'secret' }), { status }))
      const res = await call('GET', ['clients'])
      expect(res.status).toBe(status)
      expect(await res.json()).toEqual({ error: 'upstream_error' })
    }
  })

  it('an empty 2xx is passed through without inventing a body', async () => {
    vi.mocked(global.fetch).mockResolvedValueOnce(new Response(null, { status: 204 }))
    const noContent = await call('POST', ['clients', 'mcp-client-a', 'suspend'], { body: { reasonCode: 'SUSPECTED_ABUSE' } })
    expect(noContent.status).toBe(204)
    expect(await noContent.text()).toBe('')
    vi.mocked(global.fetch).mockResolvedValueOnce(new Response('', { status: 200 }))
    const empty = await call('GET', ['clients'])
    expect(empty.status).toBe(200)
    expect(await empty.json()).toEqual({})
  })
})

