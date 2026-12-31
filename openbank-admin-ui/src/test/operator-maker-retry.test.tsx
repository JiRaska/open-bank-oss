// SPDX-License-Identifier: Apache-2.0
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { OperatorActions } from '@/components/agent/OperatorActions'

const session = vi.hoisted(() => ({ key: 'maker' }))
vi.mock('@/lib/agent/useOperatorScope', () => ({ useOperatorScope: () => session }))
vi.mock('next-auth/react', () => ({ signIn: vi.fn() }))
vi.mock('@/lib/i18n/LanguageContext', () => ({ useLanguage: () => ({ t: (_cs: string, en: string) => en }) }))

afterEach(() => {
  cleanup()
  session.key = 'maker'
  vi.unstubAllGlobals()
})

const name = 'admin.form.retry.transaction.reverse'
const args = {
  approvalId: '4bf548dd-e049-49f4-a137-b66e6236f3a5',
  originalIdempotencyKey: 'd6d68212-b64a-4304-91f4-4b13aea8dfaa',
  transactionId: 'b6fcaeef-1840-4b82-9a28-c3cd92201a41',
  reason: 'Misallocated reference',
}
const requestId = 'c0d3a812-ffcc-4efa-b2cc-ff2aa4cc3384'
const action = 'transaction.reverse'
const ticket = 'pending-ticket'
const challenge = 'inspection-challenge'

function rpc(result: unknown) {
  return Response.json({ jsonrpc: '2.0', id: 1, result })
}

async function prepare() {
  const request = vi.fn()
    .mockResolvedValueOnce(rpc({ tools: [{
      name, description: 'Original maker only.', _meta: { path: '/system/agent', effect: 'submit', retype: 'approvalId' },
      inputSchema: { properties: Object.fromEntries(Object.keys(args).map(key => [
        key, { type: 'string', description: key, ...(key.endsWith('Id') && { format: 'uuid' }) },
      ])), required: Object.keys(args) },
    }] }))
    .mockResolvedValueOnce(rpc({ structuredContent: {
      state: 'awaiting_human', requestId, ticket, expiresAt: Date.now() + 90000,
    } }))
    .mockResolvedValueOnce(Response.json({
      requestId, challenge, snapshot: { tool: name, fields: args, evidence: { makerRetry: true, executed: false, action } },
    }))
  vi.stubGlobal('fetch', request)
  const view = render(<OperatorActions />)
  fireEvent.click(screen.getByText('Load available operations'))
  const group = await screen.findByRole('group', { name: 'Resubmit after approval' })
  const option = within(group).getByRole('option', { name: action }) as HTMLOptionElement
  expect(option.value).toBe(name)
  fireEvent.change(screen.getByRole('combobox'), { target: { value: option.value } })
  for (const [field, value] of Object.entries(args)) {
    fireEvent.change(screen.getByLabelText(new RegExp('^' + field)), { target: { value } })
  }
  fireEvent.click(screen.getByText('Prepare for review'))
  const input = await screen.findByLabelText(/Retype the approval ID/)
  expect(request).toHaveBeenCalledTimes(3)
  expect(JSON.parse(request.mock.calls[1][1].body).params).toEqual({ name, arguments: args })
  expect(JSON.parse(request.mock.calls[2][1].body)).toEqual({ name, arguments: args, ticket, inspect: true })
  expect(view.container.textContent).not.toContain(ticket)
  expect(view.container.textContent).not.toContain(challenge)
  return { request, input, view }
}

it.each([
  [202, /accepted.*202/i],
  [403, /permission|forbidden|denied|authorized|eligib/i],
  [409, /expired|consumed|reconcil|pending|approval/i],
  [502, /unknown|reconcile/i],
  [0, /unknown|reconcile/i],
] as const)('submits once through human review and explains result %d without a replay', async (status, message) => {
  const { request, input, view } = await prepare()
  const submit = screen.getByText('Submit approved command once') as HTMLButtonElement
  fireEvent.change(input, { target: { value: args.originalIdempotencyKey } })
  fireEvent.click(screen.getByRole('checkbox'))
  expect(submit.disabled).toBe(true)
  fireEvent.change(input, { target: { value: args.approvalId } })
  expect(submit.disabled).toBe(true)
  expect(request).toHaveBeenCalledTimes(3)
  fireEvent.click(screen.getByRole('checkbox'))
  if (status === 202) {
    // The operator route wraps upstream 202 as HTTP 200 with a typed pending receipt.
    request.mockResolvedValueOnce(Response.json({ state: 'accepted', requestId,
      result: { action, approvalId: args.approvalId, httpStatus: 202 } }))
  } else if (status) {
    request.mockResolvedValueOnce(Response.json({ error: status === 502 ? 'outcome_unknown' : 'domain_refused' }, { status }))
  } else {
    request.mockRejectedValueOnce(new Error('Uncertain upstream result'))
  }
  fireEvent.click(submit)
  const feedback = status === 202 ? await screen.findByText(/202/, { selector: 'p[role="status"]' }) : await screen.findByRole('alert')
  expect(feedback.textContent).toMatch(message)
  expect(screen.getByText(requestId).tagName).toBe('CODE')
  expect(screen.queryByRole('checkbox')).toBeNull()
  expect(view.container.textContent).not.toContain('completed')
  expect(view.container.textContent).not.toContain('Uncertain upstream result')
  view.rerender(<OperatorActions />)
  expect(request).toHaveBeenCalledTimes(4)
  const [route, call] = request.mock.calls[3]
  expect(route).toBe('/api/agent/operator-review')
  expect(call.headers['X-OpenBank-Review']).toBe('human')
  expect(JSON.parse(call.body)).toEqual({
    name, arguments: args, ticket, challenge, confirmation: args.approvalId, confirmed: true,
  })
})

it('erases the paused command, consent and original binding when the operator changes', async () => {
  const { view, input, request } = await prepare()
  fireEvent.change(input, { target: { value: args.approvalId } })
  fireEvent.click(screen.getByRole('checkbox'))
  session.key = 'different-person'
  view.rerender(<OperatorActions />)
  expect(screen.queryByText('Submit approved command once')).toBeNull()
  expect(screen.queryByRole('checkbox')).toBeNull()
  expect(screen.queryByRole('combobox')).toBeNull()
  expect(view.container.textContent).not.toContain(args.approvalId)
  expect(view.container.textContent).not.toContain(args.reason)
  expect(request).toHaveBeenCalledTimes(3)
})
