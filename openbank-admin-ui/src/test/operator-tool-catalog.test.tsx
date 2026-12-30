// SPDX-License-Identifier: Apache-2.0
import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { OperatorToolCatalog } from '@/components/agent/OperatorToolCatalog'

vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ t: (_cs: string, en: string) => en }) }))
afterEach(() => {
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
