// SPDX-License-Identifier: Apache-2.0
import { NextRequest } from 'next/server'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { auth } from '@/auth'
import { operatorCeiling } from '@/lib/agent/actions/delegation'
import { POST as relay } from '@/app/api/agent/obo-mcp/route'
import { POST } from '@/app/api/agent/admin-mcp/route'

vi.mock('@/lib/agent/actions/delegation', () => ({ operatorCeiling: vi.fn() }))
vi.mock('@/auth', () => ({ auth: vi.fn() }))
vi.mock('@/app/api/agent/obo-mcp/route', () => ({ POST: vi.fn() }))

function session(...roles: string[]) {
  vi.mocked(auth).mockResolvedValue({ user: { accessToken: 'test', roles } } as never)
}

function request(name?: string, args: unknown = {}, site = 'same-origin') {
  return new NextRequest('https://example.test/api/agent/admin-mcp', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'sec-fetch-site': site },
    body: JSON.stringify({
      jsonrpc: '2.0', id: 1, method: name ? 'tools/call' : 'tools/list',
      params: name ? { name, arguments: args } : {},
    }),
  })
}

beforeEach(() => {
  vi.stubEnv('OBO_MCP_ENABLED', 'true')
  session('ROLE_ADMIN')
})
afterEach(() => {
  vi.resetAllMocks()
  vi.unstubAllEnvs()
})

it('requires a same-origin operator and the OBO feature flag', async () => {
  vi.stubEnv('OBO_MCP_ENABLED', 'false')
  expect((await POST(request())).status).toBe(404)
  vi.stubEnv('OBO_MCP_ENABLED', 'true')
  expect((await POST(request(undefined, {}, 'cross-site'))).status).toBe(403)
  vi.mocked(auth).mockResolvedValue(null as never)
  expect((await POST(request())).status).toBe(401)
  session('ROLE_VIEWER')
  expect((await POST(request())).status).toBe(403)
  session('ROLE_ADMIN', 'ROLE_DEMO')
  expect((await POST(request())).status).toBe(403)
  expect(relay).not.toHaveBeenCalled()
})

it('composes policy-filtered tools, preserving the delegated executor', async () => {
  vi.mocked(relay).mockResolvedValueOnce(Response.json({
    jsonrpc: '2.0', id: 1, result: { tools: [{ name: 'list_accounts' }] },
  }) as never)
  const list = await (await POST(request())).json()
  expect(list.result.tools.map((tool: {name: string}) => tool.name)).toEqual(expect.arrayContaining([
    'admin.ui.search', 'admin.ui.navigate', 'admin.aml.queue', 'admin.aml.case', 'admin.disputes.queue', 'list_accounts',
  ]))
  const req = request('list_accounts')
  vi.mocked(relay).mockResolvedValueOnce(new Response(null, { status: 403 }) as never)
  expect((await POST(req)).status).toBe(403)
  expect(relay).toHaveBeenLastCalledWith(req)
  expect((await req.json()).params.name).toBe('list_accounts')
})

it('reserves the local namespace and fails closed on upstream errors or collisions', async () => {
  vi.mocked(relay).mockResolvedValueOnce(new Response(null, { status: 503 }) as never)
  expect((await POST(request())).status).toBe(503)
  vi.mocked(relay).mockResolvedValueOnce(Response.json({
    jsonrpc: '2.0', id: 1, result: { tools: [{ name: 'admin.ui.navigate' }] },
  }) as never)
  expect((await POST(request())).status).toBe(502)
  expect((await POST(request('admin.unknown'))).status).toBe(400)
  expect(relay).toHaveBeenCalledTimes(2)
})

it('searches the palette and rechecks access before proposing a local link', async () => {
  const list = await (await POST(request('admin.ui.search', { query: 'ucty' }))).json()
  expect(list.result.structuredContent.destinations).toContainEqual(expect.objectContaining({ destination: '/accounts' }))
  const destination = '/observability'
  const result = await (await POST(request('admin.ui.navigate', { destination }))).json()
  expect(result.result.structuredContent.href).toBe(destination)
  session('ROLE_OPERATOR')
  expect((await POST(request('admin.ui.navigate', { destination: '/system/config' }))).status).toBe(400)
  expect(relay).not.toHaveBeenCalled()
})

it.each(['/tools/grafana', '//example.test', '/parties?secret=x', '/accounts/../aml', 'javascript:void(0)', '/api/agent/mcp'])(
  'refuses a non-catalog or external destination %s', async destination => {
    expect((await POST(request('admin.ui.navigate', { destination }))).status).toBe(400)
    expect(relay).not.toHaveBeenCalled()
  },
)

it('validates argument shape and handles typed workflow filters on the server', async () => {
  expect((await POST(request('admin.ui.search', { query: 'x', url: '/' }))).status).toBe(400)
  expect((await POST(request('admin.aml.queue', { oldestFirst: 'true' }))).status).toBe(400)
  const result = await (await POST(request('admin.aml.queue', { oldestFirst: true }))).json()
  expect(result.result.structuredContent.href).toBe('/aml?oldestFirst=true')
  expect(relay).not.toHaveBeenCalled()
})

const uuid = '11111111-2222-4333-8444-555555555555'

it.each([
  ['account', '/accounts/' + uuid],
  ['party', '/parties/' + uuid],
  ['card', '/cards/' + uuid],
  ['loan-application', '/lending/applications/' + uuid],
  ['sepa-payment', '/payments/' + uuid + '?type=SEPA'],
  ['domestic-payment', '/payments/' + uuid + '?type=DOMESTIC'],
  ['swift-message', '/swift/' + uuid],
  ['settlement', '/settlements/' + uuid],
  ['campaign', '/campaigns/' + uuid],
  ['treasury-deal', '/treasury/deals/' + uuid],
  ['factoring-invoice', '/factoring/invoices/' + uuid],
  ['pension-application', '/pension/applications/' + uuid],
  ['pension-contract', '/pension/contracts/' + uuid],
])('prepares the reviewed %s link without retrieving record data', async (entity, href) => {
  const response = await POST(request('admin.ui.record', { entity, id: uuid }))
  expect((await response.json()).result.structuredContent.href).toBe(href)
  expect(relay).not.toHaveBeenCalled()
})

it('filters record kinds at discovery and checks them again when called', async () => {
  session('ROLE_COMPLIANCE')
  vi.mocked(relay).mockResolvedValueOnce(Response.json({
    jsonrpc: '2.0', id: 1, result: { tools: [] },
  }) as never)
  const list = await (await POST(request())).json()
  const tool = list.result.tools.find((entry: { name: string }) => entry.name === 'admin.ui.record')
  expect(tool.inputSchema.properties.entity.enum).toContain('account')
  expect(tool.inputSchema.properties.entity.enum).not.toContain('card')
  expect((await POST(request('admin.ui.record', { entity: 'card', id: uuid }))).status).toBe(400)
  expect(relay).toHaveBeenCalledTimes(1)
})

it.each([
  { entity: 'account', id: uuid + '?view=anything' },
  { entity: 'card', id: uuid + '/..' },
  { entity: 'party', id: uuid + '%2f' },
  { entity: 'loan-application', id: 42 },
  { entity: '/accounts', id: uuid },
  { entity: 'domestic-payment', id: uuid, type: 'SEPA' },
])('rejects invalid record inputs %o', async args => {
  expect((await POST(request('admin.ui.record', args))).status).toBe(400)
  expect(relay).not.toHaveBeenCalled()
})

it('discovers and resolves creation forms without submitting any operation', async () => {
  const result = await (await POST(request('admin.ui.search', { query: 'open new account' }))).json()
  expect(result.result.structuredContent.destinations).toContainEqual(expect.objectContaining({ destination: '/accounts/new' }))
  const link = await (await POST(request('admin.ui.navigate', { destination: '/accounts/new' }))).json()
  expect(link.result.structuredContent.href).toBe('/accounts/new')
  expect(relay).not.toHaveBeenCalled()
})

it('requires the destination permission even for a visible parent', async () => {
  session('ROLE_COMPLIANCE')
  expect((await POST(request('admin.ui.navigate', { destination: '/accounts' }))).status).toBe(200)
  expect((await POST(request('admin.ui.navigate', { destination: '/accounts/new' }))).status).toBe(400)
  const result = await (await POST(request('admin.ui.search', { query: 'open new account' }))).json()
  expect(result.result.structuredContent.destinations).toEqual([])
  expect(relay).not.toHaveBeenCalled()
})

it('walks a finite operator catalog with bounded batches and no duplicate or external destination', async () => {
  const found = new Set<string>()
  let offset = 0
  for (let page = 0; page < 50; page++) {
    const reply = await (await POST(request('admin.ui.pages', { offset }))).json()
    const { destinations, nextOffset } = reply.result.structuredContent
    expect(destinations.length).toBeLessThanOrEqual(12)
    for (const { destination } of destinations) {
      expect(destination).toMatch(/^\/[a-zA-Z0-9_-]/)
      expect(found.has(destination)).toBe(false)
      found.add(destination)
    }
    if (nextOffset === null) break
    expect(nextOffset).toBeGreaterThan(offset)
    offset = nextOffset
  }
  expect(found.size).toBeGreaterThan(100)
  expect(found.has('/accounts')).toBe(true)
  for (const args of [{ offset: -1 }, { offset: 1.5 }, { offset: '12' }, { url: '/aml' }]) {
    expect((await POST(request('admin.ui.pages', args))).status).toBe(400)
  }
  expect(relay).not.toHaveBeenCalled()
})

it('intersects local discovery with the live session and an admitted upstream catalog', async () => {
  vi.mocked(auth).mockResolvedValue({ user: {
    id: 'human', roles: ['ROLE_ADMIN'], accessToken: 'staff',
  } } as never)
  const list = async (tools: unknown[]) => {
    vi.mocked(relay).mockResolvedValueOnce(Response.json({ jsonrpc: '2.0', id: 1, result: { tools } }) as never)
    const rpc = await (await POST(request())).json()
    return rpc.result.tools.filter((entry: { name: string }) => entry.name.startsWith('admin.bulk.'))
  }
  expect(await list([])).toHaveLength(0)
  vi.mocked(operatorCeiling).mockResolvedValueOnce({ id: 'session', roles: [] })
  expect(await list([{ name: 'read' }])).toHaveLength(0)
  vi.mocked(operatorCeiling).mockResolvedValueOnce({ id: 'session', roles: ['ROLE_ADMIN'] })
  expect((await list([{ name: 'read' }])).length).toBeGreaterThan(0)
})
