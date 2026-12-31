// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Integration tests for the OBO MCP relay (/api/agent/obo-mcp, ADR-0224 D4 + D2) —
// mocked Keycloak token endpoint + mcp-service session lifecycle + session.

import { NextRequest } from 'next/server'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', () => ({
  auth: vi.fn(),
}))

import { auth } from '@/auth'

const SESSION = { user: { accessToken: 'operator-subject-token', roles: ['ROLE_OPERATOR'] } }
const RPC = { jsonrpc: '2.0', id: 1, method: 'tools/list', params: {} }
const EXPIRED_FUTURE_S = 600
const TEST_JTI = 'jti-under-test-123'

function fakeOboToken(): string {
  const payload = Buffer.from(
    JSON.stringify({ exp: Math.floor(Date.now() / 1000) + EXPIRED_FUTURE_S, jti: TEST_JTI }),
  ).toString('base64url')
  return `hdr.${payload}.sig`
}

function req(): NextRequest {
  return new NextRequest('http://localhost/api/agent/obo-mcp', {
    method: 'POST',
    body: JSON.stringify(RPC),
  })
}

// create session → exchange → bind → relay
function fetchMockSequence(token = fakeOboToken()): ReturnType<typeof vi.fn> {
  const mock = vi.fn()
  mock.mockResolvedValueOnce(
    new Response(JSON.stringify({ id: 'sess-1' }), { status: 201 }),
  )
  mock.mockResolvedValueOnce(
    new Response(JSON.stringify({ access_token: token, token_type: 'Bearer' }), { status: 200 }),
  )
  mock.mockResolvedValueOnce(
    new Response(JSON.stringify({ id: 'sess-1', jti: TEST_JTI }), { status: 200 }),
  )
  mock.mockResolvedValueOnce(
    new Response(JSON.stringify({ jsonrpc: '2.0', id: 1, result: { tools: [] } }), { status: 200 }),
  )
  return mock
}

async function route(): Promise<typeof import('@/app/api/agent/obo-mcp/route')> {
  return import('@/app/api/agent/obo-mcp/route')
}

describe('obo-mcp relay (ADR-0224 D4 + D2)', () => {
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('OBO_MCP_ENABLED', 'true')
    vi.stubEnv('KEYCLOAK_CLIENT_SECRET', 'test-secret')
    vi.mocked(auth).mockResolvedValue(SESSION as never)
  })
  afterEach(() => {
    vi.unstubAllEnvs()
    vi.restoreAllMocks()
  })

  it('rechecks the live delegation on every action even with a cached exchange', async () => {
    // Assert the token actually issued, even when review crosses a one-second JWT boundary.
    const issued = fakeOboToken()
    const fetches = fetchMockSequence(issued)
    const session = { id: 'sess-1', clientId: 'admin-ui', roles: SESSION.user.roles }
    vi.stubGlobal('fetch', fetches)
    await (await route()).POST(req())
    const { operatorCeiling } = await import('@/lib/agent/actions/delegation')
    const check = () => operatorCeiling(SESSION.user.accessToken, 'checker', SESSION.user.roles, AbortSignal.timeout(2000))
    fetches.mockResolvedValueOnce(Response.json(session))
    expect(await check()).toEqual({ id: session.id, roles: session.roles })
    const [url, init] = fetches.mock.calls[4]
    expect(url).toContain('/api/v1/mcp/sessions/current')
    expect(new Headers(init.headers).get('authorization')).toBe('Bearer ' + issued)
    for (const change of [{ id: 'other' }, { clientId: 'other' }, { roles: '[]' }, { roles: [false] }]) {
      fetches.mockResolvedValueOnce(Response.json({ ...session, ...change }))
      expect(await check()).toBeNull()
    }
    fetches.mockResolvedValueOnce(Response.json({ ...session, roles: ['ROLE_ADMIN'] }))
    expect(await check()).toEqual({ id: session.id, roles: [] })
    fetches.mockResolvedValueOnce(new Response(null, { status: 403 }))
    expect(await check()).toBeNull()
    expect(fetches).toHaveBeenCalledTimes(11)
  })

  it('discovers passport operations only within both staff grants and the fresh domain ceiling', async () => {
    const { operatorCeiling } = await import('@/lib/agent/actions/delegation')
    const { visibleActions } = await import('@/lib/agent/actions/dispatcher')
    const { ROLES } = await import('@/lib/auth/roles')
    const author = ROLES.CATALOG_AUTHOR
    const publish = ROLES.CATALOG_PUBLISH
    const extra = ['CATALOG_SCOPE_OTHER', ROLES.CATALOG_READ, 'PENSION_FAKE_APPROVER']
    const staff = [ROLES.OPERATOR, author, publish, ...extra]
    vi.mocked(auth).mockResolvedValue({ user: { ...SESSION.user, roles: staff } } as never)
    const fetches = fetchMockSequence()
    vi.stubGlobal('fetch', fetches)
    await (await route()).POST(req())
    expect(JSON.parse(String(fetches.mock.calls[0][1].body)).roleCeiling).toEqual([ROLES.OPERATOR, author, publish])
    const check = async (held: string[], live: string[]) => {
      fetches.mockResolvedValueOnce(Response.json({ id: 'sess-1', clientId: 'admin-ui', roles: live }))
      const ceiling = await operatorCeiling(SESSION.user.accessToken, 'operator', held, AbortSignal.timeout(2000))
      expect(ceiling).not.toBeNull()
      const roles = ceiling!.roles
      const names = visibleActions(roles).map(action => action.name).filter(name => name.startsWith('admin.form.grant.')).sort()
      return { roles, names }
    }
    expect(await check(staff, [ROLES.OPERATOR, author, ...extra])).toEqual({
      roles: [ROLES.OPERATOR, author], names: ['admin.form.grant.propose'],
    })
    expect(await check(staff, [ROLES.OPERATOR, publish])).toEqual({
      roles: [ROLES.OPERATOR, publish], names: ['admin.form.grant.approve', 'admin.form.grant.revoke'],
    })
    expect(await check(staff, [ROLES.OPERATOR])).toEqual({ roles: [ROLES.OPERATOR], names: [] })
    expect(await check([ROLES.OPERATOR], staff)).toEqual({ roles: [ROLES.OPERATOR], names: [] })
    expect((await check(staff, [author, publish])).names).toEqual([])
    for (const [office, grant] of [
      ['ROLE_PENSION_LEGAL_COUNSEL', ROLES.PENSION_LEGAL_APPROVER],
      ['ROLE_PENSION_PRODUCT_OWNER', ROLES.PENSION_PRODUCT_OWNER],
    ]) {
      const both = [ROLES.OPERATOR, office, grant]
      const scopeOnly = [ROLES.OPERATOR, grant]
      const officeOnly = [ROLES.OPERATOR, office]
      expect((await check(both, both)).roles).toEqual(both)
      for (const narrowed of [scopeOnly, officeOnly]) {
        expect((await check(both, narrowed)).roles).not.toContain(grant)
        expect((await check(narrowed, both)).roles).not.toContain(grant)
      }
    }
  })

  it('404s when the flag is off — the chain is inert by default', async () => {
    vi.stubEnv('OBO_MCP_ENABLED', 'false')
    const res = await (await route()).POST(req())
    expect(res.status).toBe(404)
  })

  it('401s without an operator session — never an unauthenticated relay', async () => {
    vi.mocked(auth).mockResolvedValue(null as never)
    const res = await (await route()).POST(req())
    expect(res.status).toBe(401)
  })

  it('drives the full D2 flow: session create → exchange → jti bind → relay with the OBO bearer', async () => {
    const mock = fetchMockSequence()
    vi.stubGlobal('fetch', mock)

    const res = await (await route()).POST(req())
    expect(res.status).toBe(200)

    const [createUrl, createInit] = mock.mock.calls[0] as [string, RequestInit]
    expect(createUrl).toContain('/api/v1/mcp/sessions')
    expect(JSON.parse(createInit.body as string)).toMatchObject({
      clientId: 'admin-ui',
      roleCeiling: ['ROLE_OPERATOR'],
    })
    expect((createInit.headers as Record<string, string>).authorization).toBe('Bearer operator-subject-token')

    const [exchangeUrl, exchangeInit] = mock.mock.calls[1] as [string, RequestInit]
    expect(exchangeUrl).toContain('/realms/openbank/protocol/openid-connect/token')
    expect((exchangeInit.body as URLSearchParams).get('audience')).toBe('openbank-mcp-service')

    const [bindUrl, bindInit] = mock.mock.calls[2] as [string, RequestInit]
    expect(bindUrl).toContain('/api/v1/mcp/sessions/sess-1/bind')
    expect(JSON.parse(bindInit.body as string)).toEqual({ jti: TEST_JTI })

    const [mcpUrl, mcpInit] = mock.mock.calls[3] as [string, RequestInit]
    expect(mcpUrl).toContain('/mcp')
    expect((mcpInit.headers as Record<string, string>).Authorization).toMatch(/^Bearer hdr\./)
  })

  it('caches the exchanged token — a second call skips session, exchange and bind', async () => {
    const mock = fetchMockSequence()
    vi.stubGlobal('fetch', mock)

    const { POST } = await route()
    await POST(req())
    mock.mockResolvedValueOnce(
      new Response(JSON.stringify({ jsonrpc: '2.0', id: 1, result: { tools: [] } }), { status: 200 }),
    )
    await POST(req())

    const lifecycleCalls = mock.mock.calls.filter(([url]) =>
      String(url).includes('openid-connect/token') || String(url).includes('/api/v1/mcp/sessions'),
    )
    expect(lifecycleCalls).toHaveLength(3)
  })

  it('502s when the session create fails — no partial flow reaches the relay', async () => {
    const mock = vi.fn().mockResolvedValueOnce(
      new Response(JSON.stringify({ error: 'forbidden' }), { status: 403 }),
    )
    vi.stubGlobal('fetch', mock)

    const res = await (await route()).POST(req())
    expect(res.status).toBe(502)
    expect(mock).toHaveBeenCalledTimes(1)
  })

  it('502s when the exchange fails — the operator never sees a relayed error as success', async () => {
    const mock = vi.fn()
    mock.mockResolvedValueOnce(new Response(JSON.stringify({ id: 'sess-1' }), { status: 201 }))
    mock.mockResolvedValueOnce(
      new Response(JSON.stringify({ error: 'access_denied' }), { status: 400 }),
    )
    vi.stubGlobal('fetch', mock)

    const res = await (await route()).POST(req())
    expect(res.status).toBe(502)
  })
})

describe('operator relay resource limits', () => {
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('OBO_MCP_ENABLED', 'true')
    vi.mocked(auth).mockResolvedValue(SESSION as never)
  })
  afterEach(() => {
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
    vi.restoreAllMocks()
  })

  it('uses a single deadline across exchange, binding and relay', async () => {
    const { POST } = await route()
    const fetches = fetchMockSequence()
    vi.stubGlobal('fetch', fetches)
    const timeout = vi.spyOn(AbortSignal, 'timeout')
    expect((await POST(req())).status).toBe(200)
    expect(timeout).toHaveBeenCalledWith(10_000)
    const signals = fetches.mock.calls.map(([, options]) => options.signal)
    expect(signals).toHaveLength(4)
    expect(signals[0]).toBeDefined()
    expect(new Set(signals).size).toBe(1)
  })

  it('evicts the oldest live entry when the cache is full', async () => {
    const { POST } = await route()
    const token = fakeOboToken()
    let exchanges = 0
    vi.stubGlobal('fetch', async (url: string) => {
      if (url.endsWith('/token')) {
        exchanges++
        return Response.json({ access_token: token })
      }
      return Response.json({ id: 'sess' })
    })
    async function relay(id: number) {
      vi.mocked(auth).mockResolvedValue({ user: { ...SESSION.user, accessToken: 'subject-' + id } } as never)
      expect((await POST(req())).status).toBe(200)
    }
    for (let i = 0; i <= 1000; i++) await relay(i)
    await relay(1000)
    expect(exchanges).toBe(1001)
    await relay(0)
    expect(exchanges).toBe(1002)
  }, 30000)
})
