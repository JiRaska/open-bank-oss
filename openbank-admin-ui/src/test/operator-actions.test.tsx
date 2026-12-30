// SPDX-License-Identifier: Apache-2.0
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { OperatorActions } from '@/components/agent/OperatorActions'

const session = vi.hoisted(() => ({ key: 'checker' }))
vi.mock('@/lib/agent/useOperatorScope', () => ({ useOperatorScope: () => session }))
vi.mock('next-auth/react', () => ({ signIn: vi.fn() }))
vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ t: (_cs: string, en: string) => en }) }))

afterEach(() => {
  cleanup()
  session.key = 'checker'
  vi.unstubAllGlobals()
})

function rpc(result: unknown) {
  return Response.json({ jsonrpc: '2.0', id: 1, result })
}

const name = 'admin.approvals.sample'
async function preview() {
  const request = vi.fn()
    .mockResolvedValueOnce(rpc({ tools: [{
      name, description: 'Decide independently', _meta: { path: '/approvals', effect: 'decide' },
      inputSchema: { properties: { reason: { description: 'Reason', type: 'string' } }, required: ['reason'] },
    }] }))
    .mockResolvedValueOnce(rpc({ structuredContent: {
      state: 'awaiting_human', ticket: 'ticket', requestId: 'ref', expiresAt: Date.now() + 90000,
    } }))
    .mockResolvedValueOnce(Response.json({ requestId: 'ref', challenge: 'nonce',
      snapshot: { tool: name, evidence: { version: 3 } } }))
  vi.stubGlobal('fetch', request)
  const view = render(<OperatorActions />)
  fireEvent.click(screen.getByText('Load available operations'))
  fireEvent.change(await screen.findByRole('combobox'), { target: { value: name } })
  fireEvent.change(screen.getByLabelText(/Reason/), { target: { value: 'reviewed' } })
  fireEvent.click(screen.getByText('Prepare for review'))
  await screen.findByText(/"version": 3/)
  return { request, view }
}

it('keeps the confirmation outside MCP and requires the human to check the displayed evidence', async () => {
  const { request } = await preview()
  const submit = screen.getByText('Record my decision') as HTMLButtonElement
  expect(submit.disabled).toBe(true)
  expect(request).toHaveBeenCalledTimes(3)
  expect(JSON.parse(request.mock.calls[2][1].body)).toEqual({ name, arguments: { reason: 'reviewed' }, ticket: 'ticket', inspect: true })
  request.mockResolvedValueOnce(Response.json({ state: 'completed' }))
  fireEvent.click(screen.getByRole('checkbox'))
  fireEvent.click(submit)
  await waitFor(() => expect(request).toHaveBeenCalledTimes(4))
  const [url, options] = request.mock.calls[3]
  expect(url).toBe('/api/agent/operator-review')
  expect(JSON.parse(options.body)).toEqual({ name, arguments: { reason: 'reviewed' }, ticket: 'ticket', challenge: 'nonce', confirmed: true })
  await screen.findByText(/completed/)
})

it('discards the displayed disposition on an edit and clears all fields on identity change', async () => {
  const { request, view } = await preview()
  fireEvent.change(screen.getByLabelText(/Reason/), { target: { value: 'changed' } })
  expect(screen.queryByRole('checkbox')).toBeNull()
  session.key = 'different'
  view.rerender(<OperatorActions />)
  expect(screen.queryByRole('combobox')).toBeNull()
  expect(screen.queryByLabelText(/Reason/)).toBeNull()
  expect(request).toHaveBeenCalledTimes(3)
})

it.each([
  ['/sanctions?approvalId=11111111-2222-4333-8444-555555555555#sanctions-approval-id', true],
  ['//example.test/other', false],
  ['/sanctions?approvalId=aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee#sanctions-approval-id', false],
] as const)('opens only the native checker route bound to the reviewed id (%s)', async (href, matches) => {
  const operation = 'admin.approvals.nativeReview'
  const fields = { domain: 'sanctions', id: '11111111-2222-4333-8444-555555555555' }
  const request = vi.fn()
    .mockResolvedValueOnce(rpc({ tools: [{
      name: operation, description: 'Open case', _meta: { path: '/approvals', effect: 'decide', handoff: true },
      inputSchema: { properties: {}, required: [] },
    }] }))
    .mockResolvedValueOnce(rpc({ structuredContent: {
      state: 'handoff', snapshot: { tool: operation, fields, evidence: { href } },
    } }))
  vi.stubGlobal('fetch', request)
  render(<OperatorActions />)
  fireEvent.click(screen.getByText('Load available operations'))
  fireEvent.change(await screen.findByRole('combobox'), { target: { value: operation } })
  fireEvent.click(screen.getByText('Check and prepare link'))
  await screen.findByText(/"handoff"/)
  expect(screen.getByRole('link').getAttribute('href')).toBe(matches ? href : '/approvals')
  expect(request).toHaveBeenCalledTimes(2)
  expect(screen.queryByRole('checkbox')).toBeNull()
})

it('keeps the original request reference for reconciliation after a lost response and never retries', async () => {
  const { request } = await preview()
  request.mockRejectedValueOnce(new Error('no response'))
  fireEvent.click(screen.getByRole('checkbox'))
  fireEvent.click(screen.getByText('Record my decision'))
  await screen.findByText(/Outcome unknown/)
  expect(screen.getByText('ref').tagName).toBe('CODE')
  expect(request).toHaveBeenCalledTimes(4)
  expect(screen.queryByRole('checkbox')).toBeNull()
})
