// SPDX-License-Identifier: Apache-2.0
import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { OperatorToolCatalog } from '@/components/agent/OperatorToolCatalog'

vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ t: (_cs: string, en: string) => en }) }))
const operator = vi.hoisted(() => ({ id: 'alice', authTime: 1, roles: ['ROLE_OPERATOR'] }))
vi.mock('next-auth/react', () => ({ useSession: () => ({ status: 'authenticated', data: { user: operator } }) }))
afterEach(() => {
  operator.authTime = 1
  operator.id = 'alice'
  operator.roles = ['ROLE_OPERATOR']
  cleanup()
  vi.unstubAllGlobals()
})

function setup() {
  const request = vi.fn()
  vi.stubGlobal('fetch', request)
  render(<OperatorToolCatalog />)
  return request
}

const load = () => fireEvent.click(screen.getByRole('button'))
const list = (...names: string[]) => Response.json({
  jsonrpc: '2.0', id: 1, result: { tools: names.map(name => ({ name })) },
})

it('discovers only on demand and searches the OBO snapshot locally', async () => {
  const request = setup().mockResolvedValueOnce(list('get_balance', 'list_accounts'))
  expect(request).not.toHaveBeenCalled()
  load()
  await screen.findByText('get_balance')
  expect(request.mock.calls[0][0]).toBe('/api/agent/obo-mcp')
  expect(JSON.parse(request.mock.calls[0][1].body).method).toBe('tools/list')
  fireEvent.change(screen.getByRole('searchbox'), { target: { value: 'ACCOUNT' } })
  expect(screen.queryByText('get_balance')).toBeNull()
  expect(screen.getByText('list_accounts')).toBeTruthy()
  expect(request).toHaveBeenCalledTimes(1)
})

it.each([
  [404, {}, 'Operator channel unavailable.'],
  [403, {}, 'Could not load tools.'],
  [200, { error: { code: -32001 } }, 'Could not load tools.'],
  [200, { jsonrpc: '2.0', id: 1, result: { tools: [{}] } }, 'Could not load tools.'],
] as const)('clears stale names without fallback on %s', async (status, body, message) => {
  const request = setup().mockResolvedValueOnce(list('old')).mockResolvedValueOnce(Response.json(body, { status }))
  load()
  await screen.findByText('old')
  load()
  await screen.findByText(message)
  expect(screen.queryByText('old')).toBeNull()
  expect(request).toHaveBeenCalledTimes(2)
})

it('distinguishes an empty response from an unavailable channel', async () => {
  setup().mockResolvedValueOnce(list())
  load()
  await screen.findByText('The server returned no tools.')
})

it('prevents duplicate discovery and cancels pending work on unmount', () => {
  const request = setup().mockReturnValue(new Promise(() => {}))
  load()
  load()
  expect(request).toHaveBeenCalledTimes(1)
  const signal = request.mock.calls[0][1].signal
  expect(signal.aborted).toBe(false)
  cleanup()
  expect(signal.aborted).toBe(true)
})

const readTool = {
  name: 'list_transactions', annotations: { readOnlyHint: true },
  inputSchema: { type: 'object', properties: {
    accountRef: { type: 'string' }, limit: { type: 'integer', minimum: 1, maximum: 100 },
  }, required: ['accountRef'] },
}
const catalog = (...tools: unknown[]) => Response.json({ jsonrpc: '2.0', id: 1, result: { tools } })
const run = () => fireEvent.click(screen.getByRole('button', { name: 'Run query under my identity' }))

it('calls a reviewed tool explicitly with typed arguments and renders plain text', async () => {
  const request = setup().mockResolvedValueOnce(catalog(readTool)).mockResolvedValueOnce(Response.json({
    jsonrpc: '2.0', id: 2, result: { content: [{ type: 'text', text: '<b>balance</b>' }] },
  }))
  load()
  fireEvent.click(await screen.findByText('list_transactions'))
  const account = screen.getByLabelText('accountRef *')
  fireEvent.change(account, { target: { value: 'sample' } })
  const limit = screen.getByRole('spinbutton')
  fireEvent.change(limit, { target: { value: '101' } })
  run()
  expect(request).toHaveBeenCalledTimes(1)
  fireEvent.change(limit, { target: { value: '3' } })
  run()
  await screen.findByText('<b>balance</b>')
  expect(request.mock.calls[1][0]).toBe('/api/agent/obo-mcp')
  expect(JSON.parse(request.mock.calls[1][1].body)).toEqual({
    jsonrpc: '2.0', id: 2, method: 'tools/call',
    params: { name: 'list_transactions', arguments: { accountRef: 'sample', limit: 3 } },
  })
  fireEvent.change(account, { target: { value: 'another' } })
  expect(screen.queryByText('<b>balance</b>')).toBeNull()
})

it('keeps proposals, unknown tools and unsupported schemas discovery-only', async () => {
  setup().mockResolvedValueOnce(catalog(
    { ...readTool, name: 'propose_payment' }, { ...readTool, name: 'new_tool' },
    { ...readTool, annotations: { readOnlyHint: false } },
    { ...readTool, name: 'get_balance', inputSchema: { type: 'object', properties: { x: { type: 'array' } } } },
  ))
  load()
  await screen.findByText('new_tool')
  expect(screen.getAllByRole('button')).toHaveLength(1)
})

it.each([
  { id: 2, error: { message: 'private' } },
  { id: 2, result: { isError: true, content: [{ type: 'text', text: 'private' }] } },
  { id: 3, result: { content: [{ type: 'text', text: 'private' }] } },
])('fails closed without disclosing raw diagnostics or retrying', async body => {
  const request = setup().mockResolvedValueOnce(catalog({
    name: 'list_accounts', annotations: { readOnlyHint: true }, inputSchema: { type: 'object', properties: {} },
  })).mockResolvedValueOnce(Response.json({ jsonrpc: '2.0', ...body }))
  load()
  fireEvent.click(await screen.findByText('list_accounts'))
  run()
  await screen.findByRole('alert')
  expect(screen.queryByText('private')).toBeNull()
  expect(request).toHaveBeenCalledTimes(2)
})

it('drops the previous identity’s snapshot and aborts a pending call on operator switch', async () => {
  const request = vi.fn().mockResolvedValueOnce(catalog({
    name: 'list_accounts', annotations: { readOnlyHint: true }, inputSchema: { type: 'object', properties: {} },
  })).mockReturnValueOnce(new Promise(() => {}))
  vi.stubGlobal('fetch', request)
  const { rerender } = render(<OperatorToolCatalog />)
  load()
  fireEvent.click(await screen.findByText('list_accounts'))
  run()
  const signal = request.mock.calls[1][1].signal
  operator.id = 'bob'
  rerender(<OperatorToolCatalog />)
  expect(signal.aborted).toBe(true)
  expect(screen.queryByText('list_accounts')).toBeNull()
  expect(request).toHaveBeenCalledTimes(2)
})

it('cancels discovery when roles change for the same operator', () => {
  const request = vi.fn().mockReturnValue(new Promise(() => {}))
  vi.stubGlobal('fetch', request)
  const { rerender } = render(<OperatorToolCatalog />)
  load()
  operator.roles = ['ROLE_VIEWER']
  rerender(<OperatorToolCatalog />)
  expect(request.mock.calls[0][1].signal.aborted).toBe(true)
  expect(screen.queryByRole('button')).toBeNull()
})

it('offers a manual handoff only for an advertised payment proposal and never calls it', async () => {
  const request = setup().mockResolvedValueOnce(list('propose_payment'))
  expect(screen.queryByRole('link')).toBeNull()
  load()
  const link = await screen.findByRole('link', { name: 'Review existing proposals' })
  expect(link.getAttribute('href')).toBe('/approvals')
  expect(screen.getAllByRole('button')).toHaveLength(1)
  expect(request).toHaveBeenCalledTimes(1)
  fireEvent.change(screen.getByRole('searchbox'), { target: { value: 'another' } })
  expect(screen.queryByRole('link')).toBeNull()
})

it('requires fresh discovery after signing back in as the same user', async () => {
  const request = vi.fn().mockResolvedValueOnce(list('list_accounts'))
  vi.stubGlobal('fetch', request)
  const { rerender } = render(<OperatorToolCatalog />)
  load()
  await screen.findByText('list_accounts')
  operator.authTime += 1
  rerender(<OperatorToolCatalog />)
  expect(screen.queryByText('list_accounts')).toBeNull()
  expect(request).toHaveBeenCalledTimes(1)
})
