// SPDX-License-Identifier: Apache-2.0
// @vitest-environment node
import { NextRequest } from 'next/server'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { merchantForms } from '@/lib/agent/actions/merchantForms'
import { checkedArguments } from '@/lib/agent/actions/schema'
import { auth } from '@/auth'
import { POST as mcp } from '@/app/api/agent/admin-mcp/route'
import { POST as review } from '@/app/api/agent/operator-review/route'
import { STEP_UP_ACR } from '@/lib/auth/authContext'
import { operatorCeiling } from '@/lib/agent/actions/delegation'

vi.mock('@/auth', () => ({ auth: vi.fn() }))
vi.mock('@/lib/agent/actions/delegation', () => ({ operatorCeiling: vi.fn() }))

const upstream = vi.fn<typeof fetch>()
function request(path: string, body: unknown) {
  return new NextRequest('https://admin.test/api/agent/' + path, {
    method: 'POST', headers: { 'content-type': 'application/json', 'sec-fetch-site': 'same-origin',
      ...(path === 'operator-review' ? { 'x-openbank-review': 'human' } : {}) },
    body: JSON.stringify(body),
  })
}

beforeEach(() => {
  upstream.mockReset()
  vi.stubGlobal('fetch', upstream)
  vi.stubEnv('OBO_MCP_ENABLED', 'true')
  const user = { id: crypto.randomUUID(), accessToken: crypto.randomUUID(), roles: ['ROLE_OPERATOR'], acr: STEP_UP_ACR, authTime: Math.floor(Date.now() / 1000) }
  vi.mocked(auth).mockImplementation((async () => ({ user })) as never)
  vi.mocked(operatorCeiling).mockResolvedValue({ id: crypto.randomUUID(), roles: user.roles })
})

afterEach(() => {
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  vi.resetAllMocks()
})

const code = 'DEMOBAKERY'
const digest = '2'.repeat(64)
const merchant = {
  descriptorKey: code, cleanName: 'Demo Bakery', category: 'FOOD', geoPrecision: 'CITY',
  lat: 50, lon: 14, city: 'Prague', country: 'CZ', logoUrl: null, logoContentHash: null, updatedAt: '2026-03-03T12:34:56Z',
}
const revision2 = '2026-03-03T12:35:12Z'
const location = {
  descriptorKey: code, cityToken: 'BRNO', lat: 49, lon: 16.61, city: 'Brno', country: 'CZ', precision: 'CITY',
  terminalId: null, source: null, updatedAt: '2026-03-03T12:34:56Z',
}
const page = (rows: object[], total = rows.length) => Response.json({ data: rows, total })

function call(operation: string, args: Record<string, unknown> = {}) {
  return mcp(request('admin-mcp', {
    jsonrpc: '2.0', id: 21, method: 'tools/call',
    params: { name: 'admin.form.merchant.' + operation, arguments: args },
  }))
}

function pendingWrites() {
  return upstream.mock.calls.filter(([, options]) => options?.method !== 'GET')
}

async function list(row = merchant) {
  upstream.mockResolvedValueOnce(page([row]))
  const response = await call('list')
  expect(response.status).toBe(200)
  const { result } = (await response.json()).result.structuredContent
  return result.rows[0]
}

async function inspect(name: string, args: Record<string, unknown>) {
  const response = await call(name, args)
  expect(response.status).toBe(200)
  const { ticket, state } = (await response.json()).result.structuredContent
  expect(state).toBe('awaiting_human')
  const draft = { name: 'admin.form.merchant.' + name, arguments: args, ticket }
  const disposition = await review(request('operator-review', { ...draft, inspect: true }))
  expect(disposition.status).toBe(200)
  const evidence = await disposition.json()
  expect(evidence.snapshot.fields).toEqual(args)
  expect(pendingWrites()).toHaveLength(0)
  return { ...draft, challenge: evidence.challenge, confirmed: true, confirmation: args.descriptorKey }
}

describe('merchant enrichment operator boundary', () => {
  it('uses the screen grant and the narrower service role set; no checker or file/URL input', () => {
    expect(merchantForms).toHaveLength(9)
    for (const action of merchantForms) {
      expect(action.allowed!(['ROLE_ADMIN'])).toBe(true)
      expect(action.allowed!(['ROLE_OPERATOR'])).toBe(true)
      expect(action.allowed!(['ROLE_VIEWER'])).toBe(action.effect === 'read' && !/remove$/i.test(action.name))
      expect(action.allowed!(['ROLE_COMPLIANCE'])).toBe(false)
      expect(action.allowed!(['ROLE_PAYMENTS'])).toBe(false)
      expect(action.path).toBe('/merchants')
      expect(action.permission).toBe('transactions:view')
      if (action.effect !== 'read') expect(action.retype).toBe('descriptorKey')
      for (const field of ['checker', 'logoUrl', 'sourceUrl', 'file', 'userId', 'bankId', 'method', 'content', 'approvalId']) {
        expect(action.fields).not.toHaveProperty(field)
      }
    }
  })

  it('projects only bounded operator metadata, suppressing raw source URLs and terminal identifiers', async () => {
    const row = await list({ ...merchant, logoUrl: 'https://private.invalid/reference', internal: 'raw' } as unknown as typeof merchant)
    expect(row.revision).toMatch(/^[a-f0-9]{64}$/)
    expect(row).not.toHaveProperty('logoUrl')
    expect(row).not.toHaveProperty('internal')
    upstream.mockResolvedValueOnce(Response.json([{ ...location, terminalId: 'private-terminal', source: 'source-private' }]))
      .mockResolvedValueOnce(Response.json([{ descriptorKey: code, occurrences: 4, operator: 'private-staff' }]))
      .mockResolvedValueOnce(Response.json({ enabled: true, allowedHosts: ['private-host'] }))
    for (const [operation, args] of [
      ['locations', { descriptorKey: code }], ['unmatched', {}], ['logoSources', {}],
    ] as const) {
      const result = await call(operation, args)
      expect(result.status).toBe(200)
      expect(await result.text()).not.toContain('private')
    }
    expect(upstream.mock.calls.map(([url]) => new URL(String(url)).pathname)).toEqual([
      '/api/v1/merchants', '/api/v1/merchants/' + code + '/locations',
      '/api/v1/merchants/unmatched', '/api/v1/merchants/logo-sources',
    ])
  })

  it('does not silently normalize ambiguous paths, inject evidence or give exact precision to a plain location', async () => {
    const entry = { descriptorKey: code, expectedRevision: 'NEW', cleanName: 'Bakery' }
    for (const extra of [{ descriptorKey: '../admin' }, { descriptorKey: 'LOGO%2fDELETE' }, { cleanName: 'bad\u202e' }, { category: 'food' },
      { descriptorKey: '1234567890123456' }, { expectedRevision: 'invalid' }, { actor: 'other' },
      { sourceUrl: 'https://example.test/a' }, { lat: '42' }, { lat: '42', lon: '200' }]) {
      expect((await call('save', { ...entry, ...extra })).status).toBe(400)
    }
    const site = { descriptorKey: code, expectedRevision: 'NEW', cityToken: 'BRNO', lat: '49', lon: '16', precision: 'CITY' }
    for (const extra of [{ lat: '1e6' }, { lat: '' }, { precision: 'EXACT' }, { terminalId: 'spoof' }, { country: 'XXY' },
      { source: 'unchecked' }, { cityToken: 'a/b' }, { descriptorKey: 'ACME SRO' }]) {
      expect((await call('siteSave', { ...site, ...extra })).status).toBe(400)
    }
    expect(upstream).not.toHaveBeenCalled()
  })

  it('rejects stale/duplicate records and never uses an incomplete page as proof of absence', async () => {
    const tool = merchantForms.find(item => item.name.endsWith('.list'))!
    expect(checkedArguments(tool, { page: -1 })).toBe(false)
    expect(checkedArguments(tool, { page: 10, actor: 'operator' })).toBe(false)
    const old = await list()
    const command = { descriptorKey: code, expectedRevision: old.revision }
    upstream.mockResolvedValueOnce(page([{ ...merchant, updatedAt: revision2 }]))
      .mockResolvedValueOnce(page([merchant, merchant]))
      .mockResolvedValueOnce(page([], 301))
    expect((await call('remove', command)).status).toBe(409)
    expect((await call('remove', command)).ok).toBe(false)
    expect((await call('save', { ...command, expectedRevision: 'NEW', cleanName: merchant.cleanName })).ok).toBe(false)
    expect(pendingWrites()).toHaveLength(0)
  })

  it('binds the catalogue page for updates beyond the first window without treating it as proof of absence', async () => {
    upstream.mockResolvedValueOnce(page([merchant], 26))
    const result = await call('list', { page: 1 })
    const [row] = (await result.json()).result.structuredContent.result.rows
    const args = { descriptorKey: code, expectedRevision: row.revision, page: 1, cleanName: 'Other Bakery' }
    expect((await call('save', { ...args, expectedRevision: 'NEW' })).status).toBe(409)
    for (let i = 0; i < 4; i++) upstream.mockResolvedValueOnce(page([merchant], 26))
    const command = await inspect('save', args)
    upstream.mockResolvedValueOnce(Response.json({ ...merchant, cleanName: args.cleanName, category: null,
      city: null, country: null, lat: null, lon: null }))
    expect((await review(request('operator-review', command))).status).toBe(200)
    expect(pendingWrites()).toHaveLength(1)
    for (const [url] of upstream.mock.calls.slice(0, 5)) expect(new URL(String(url)).search).toBe('?page=1&size=25')
  })

  it('maps one new entry, including zero coordinates; reports no unverified target', async () => {
    const data = { descriptorKey: code, expectedRevision: 'NEW', cleanName: 'Demo Bakery', category: 'FOOD', lat: '0', lon: '0' }
    for (let i = 0; i < 4; i++) upstream.mockResolvedValueOnce(page([]))
    const command = await inspect('save', data)
    upstream.mockResolvedValueOnce(Response.json({ ...merchant, city: null, country: null, lat: 0, lon: 0 }, { status: 201 }))
    const result = await review(request('operator-review', command))
    expect(result.status).toBe(200)
    expect((await result.json()).result).toMatchObject({ descriptorKey: code, cleanName: merchant.cleanName })
    const [[url, options]] = pendingWrites()
    expect(new URL(String(url)).pathname).toBe('/api/v1/merchants/' + code)
    expect(options).toMatchObject({ method: 'PUT', redirect: 'error', cache: 'no-store' })
    expect(JSON.parse(String(options?.body))).toEqual({ cleanName: merchant.cleanName, category: 'FOOD', city: null, country: null, lat: 0, lon: 0 })
    expect(new Headers(options?.headers).get('idempotency-key')).toEqual(expect.any(String))
    expect((await review(request('operator-review', command))).status).toBe(409)
    expect(pendingWrites()).toHaveLength(1)
  })

  it('guards a full replacement against a changed version and protects stored provenance', async () => {
    const row = await list()
    const input = { descriptorKey: code, expectedRevision: row.revision, cleanName: 'New name' }
    upstream.mockResolvedValueOnce(page([merchant])).mockResolvedValueOnce(page([merchant]))
      .mockResolvedValueOnce(page([{ ...merchant, cleanName: 'competing update' }]))
    const command = await inspect('save', input)
    expect((await review(request('operator-review', command))).status).toBe(409)
    const linked = { ...merchant, logoUrl: 'https://private.invalid/trademark' }
    const source = await list(linked as unknown as typeof merchant)
    upstream.mockResolvedValueOnce(page([linked]))
    expect((await call('save', { ...input, expectedRevision: source.revision })).status).toBe(409)
    expect(pendingWrites()).toHaveLength(0)
  })

  it('refuses a cascade or logo revision mismatch and disallows an erased target with no revision', async () => {
    const row = await list()
    const command = { descriptorKey: code, expectedRevision: row.revision }
    upstream.mockResolvedValueOnce(page([merchant])).mockResolvedValueOnce(Response.json([location]))
    expect((await call('remove', command)).status).toBe(409)
    const withLogo = { ...merchant, logoContentHash: digest }
    const reference = await list(withLogo as unknown as typeof merchant)
    for (const action of ['remove', 'logoRemove']) {
      upstream.mockResolvedValueOnce(page([withLogo]))
      if (action === 'remove') upstream.mockResolvedValueOnce(Response.json([]))
      const args = { ...command, expectedRevision: reference.revision, ...(action === 'logoRemove' ? { contentHash: '0'.repeat(64) } : {}) }
      expect((await call(action, args)).status).toBe(409)
    }
    expect((await call('remove', { ...command, expectedRevision: 'NEW' })).status).toBe(400)
    expect(pendingWrites()).toHaveLength(0)
  })

  it('only reads dependencies even for an empty merchant with a matching revision', async () => {
    const row = await list()
    const command = { descriptorKey: code, expectedRevision: row.revision }
    upstream.mockResolvedValueOnce(page([merchant])).mockResolvedValueOnce(Response.json([]))
    const result = await call('remove', command)
    expect(result.status).toBe(200)
    const preview = (await result.json()).result.structuredContent
    expect(preview).toMatchObject({ state: 'read', result: { submission: 'BLOCKED', dependentSites: 0,
      before: { descriptorKey: code, revision: row.revision } } })
    expect(preview).not.toHaveProperty('ticket')
    expect(pendingWrites()).toHaveLength(0)
  })

  it.each(['siteRemove', 'logoRemove'])('only inspects %s without issuing a deletion ticket', async operation => {
    const row = { ...merchant, logoContentHash: operation === 'logoRemove' ? digest : null }
    const observed = await list(row as unknown as typeof merchant)
    const locations = operation === 'siteRemove' ? [location] : []
    const fields: Record<string, unknown> = { descriptorKey: code, expectedRevision: observed.revision }
    if (operation === 'siteRemove') {
      upstream.mockResolvedValueOnce(Response.json(locations))
      const sites = (await (await call('locations', { descriptorKey: code })).json()).result.structuredContent.result.sites
      fields.cityToken = location.cityToken
      fields.expectedRevision = sites[0].revision
    }
    if (operation === 'logoRemove') fields.contentHash = digest
    const tool = merchantForms.find(item => item.name.endsWith('.' + operation))!
    expect(tool.effect).toBe('read')
    expect(tool.review).toBeUndefined()
    expect(tool.retype).toBeUndefined()
    upstream.mockResolvedValueOnce(page([row]))
    if (operation === 'siteRemove') upstream.mockResolvedValueOnce(Response.json(locations))
    const result = await call(operation, fields)
    expect(result.status).toBe(200)
    const preview = (await result.json()).result.structuredContent
    expect(preview).toMatchObject({ state: 'read', result: { submission: 'BLOCKED', before: { revision: fields.expectedRevision } } })
    expect(preview).not.toHaveProperty('ticket')
    expect(pendingWrites()).toHaveLength(0)
  })

  it('writes only a typed site and verifies the returned point through the service list', async () => {
    for (let i = 0; i < 4; i++) {
      upstream.mockResolvedValueOnce(page([merchant])).mockResolvedValueOnce(Response.json([]))
    }
    const args = { descriptorKey: code, expectedRevision: 'NEW', cityToken: 'BRNO', lat: '49', lon: '16.61',
      city: 'Brno', country: 'CZ', precision: 'EXACT', terminalId: 'TERM-4' }
    const command = await inspect('siteSave', args)
    upstream.mockResolvedValueOnce(new Response(null, { status: 201 }))
      .mockResolvedValueOnce(Response.json([{ ...location, precision: 'EXACT', terminalId: 'TERM-4' }]))
    const response = await review(request('operator-review', command))
    expect(response.status).toBe(200)
    expect(JSON.stringify(await response.json())).not.toContain('TERM-4')
    const [[url, options]] = pendingWrites()
    expect(new URL(String(url)).pathname).toBe('/api/v1/merchants/' + code + '/locations/BRNO')
    expect(options?.method).toBe('PUT')
    expect(JSON.parse(String(options?.body))).toEqual({
      city: 'Brno', country: 'CZ', lat: 49, lon: 16.61, precision: 'EXACT', terminalId: 'TERM-4',
    })
  })

  it('preserves an opaque service refusal, with no retry on consumed review', async () => {
    for (let i = 0; i < 4; i++) upstream.mockResolvedValueOnce(page([]))
    const args = { descriptorKey: code, expectedRevision: 'NEW', cleanName: 'Sample staff label' }
    const command = await inspect('save', args)
    upstream.mockResolvedValueOnce(Response.json({ error: 'private upstream detail' }, { status: 403 }))
    const response = await review(request('operator-review', command))
    expect(response.status).toBe(403)
    expect(await response.text()).not.toContain('private upstream detail')
    expect((await review(request('operator-review', command))).status).toBe(409)
    expect(pendingWrites()).toHaveLength(1)
  })
})
