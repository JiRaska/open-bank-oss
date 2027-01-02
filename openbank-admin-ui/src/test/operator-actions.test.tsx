// SPDX-License-Identifier: Apache-2.0
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { OperatorActions, QueueReview } from '@/components/agent/OperatorActions'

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
async function preview(retype?: string, retypeEvidence?: string, previewOnly = false) {
  const request = vi.fn()
    .mockResolvedValueOnce(rpc({ tools: [{
      name, description: 'Decide independently', _meta: { path: '/approvals', effect: 'decide', retype, retypeEvidence, previewOnly },
      inputSchema: { properties: { reason: { description: 'Reason', type: 'string' } }, required: ['reason'] },
    }] }))
    .mockResolvedValueOnce(rpc({ structuredContent: {
      state: 'awaiting_human', ticket: 'ticket', requestId: 'ref', expiresAt: Date.now() + 90000,
    } }))
    .mockResolvedValueOnce(Response.json({ requestId: 'ref', challenge: 'nonce',
      snapshot: { tool: name, fields: { reason: 'reviewed' }, evidence: { version: 3, evidenceReference: 'doc-87' } } }))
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
  ['sanctions', '11111111-2222-4333-8444-555555555555', 'admin.approvals.sanctionsReview'],
  ['audience', 'winter-24@1', 'admin.approvals.audienceDecision'],
])('offers only the exact visible %s target and leaves disposition empty', async (domain, id, decision) => {
  const operation = 'admin.approvals.nativeReview'
  const fields = { domain, id }
  const request = vi.fn()
    .mockResolvedValueOnce(rpc({ tools: [{
      name: operation, description: 'Read evidence', _meta: { path: '/approvals', effect: 'read' },
      inputSchema: { properties: {
        id: { type: 'string', description: 'Pending ID' },
        domain: { type: 'string', description: 'Queue' },
      }, required: ['id', 'domain'] },
    }, {
      name: decision, description: 'Independent check', _meta: { path: '/sanctions', effect: 'decide' },
      inputSchema: { properties: {
        id: { type: 'string', format: domain === 'audience' ? undefined : 'uuid', description: 'Pending ID' },
        approve: { type: 'boolean', description: 'Disposition' },
      }, required: ['id', 'approve'] },
    }] }))
    .mockResolvedValueOnce(rpc({ structuredContent: { state: 'read', result: {
      ...fields, status: 'PENDING', decisions: [
        { name: 'admin.approvals.other', fields: { id: fields.id }, binding: 'ineligible' },
        { name: decision, fields: { id: fields.id, approve: true }, binding: 'forged' },
        { name: decision, fields: { id: 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee' }, binding: 'swapped' },
        { name: decision, fields: { id: fields.id }, binding: 'immutable item' },
      ],
    } } }))
  vi.stubGlobal('fetch', request)
  render(<OperatorActions />)
  fireEvent.click(screen.getByText('Load available operations'))
  fireEvent.change(await screen.findByRole('combobox'), { target: { value: operation } })
  fireEvent.change(screen.getByLabelText(/Pending ID/), { target: { value: fields.id } })
  fireEvent.change(screen.getByLabelText(/Queue/), { target: { value: fields.domain } })
  fireEvent.click(screen.getByText('Read'))
  const targets = await screen.findAllByRole('button', { name: /Prepare decision/ })
  expect(targets.length).toBe(1)
  fireEvent.click(targets[0])
  expect((screen.getByLabelText(/Pending ID/) as HTMLInputElement).value).toBe(fields.id)
  expect((screen.getByLabelText(/Disposition/) as HTMLSelectElement).value).toBe('')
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

it('keeps target re-entry in the governed panel and never accepts the checkbox alone', async () => {
  const { request } = await preview('reason')
  const button = screen.getByText('Record my decision') as HTMLButtonElement
  const confirm = screen.getByLabelText(/Retype the target identifier/)
  fireEvent.change(confirm, { target: { value: 'elsewhere' } })
  fireEvent.click(screen.getByRole('checkbox'))
  expect(button.disabled).toBe(true)
  expect(request).toHaveBeenCalledTimes(3)
  fireEvent.change(confirm, { target: { value: 'reviewed' } })
  expect(button.disabled).toBe(true)
  fireEvent.click(screen.getByRole('checkbox'))
  request.mockResolvedValueOnce(Response.json({ state: 'completed' }))
  fireEvent.click(button)
  await screen.findByText(/completed/)
  expect(JSON.parse(request.mock.calls[3][1].body).confirmation).toBe('reviewed')
  expect(request.mock.calls[3][0]).toBe('/api/agent/operator-review')
})

it('requires the document reference from the review evidence', async () => {
  await preview(undefined, 'evidenceReference')
  const button = screen.getByText('Record my decision') as HTMLButtonElement
  const confirm = screen.getByLabelText(/Retype the exact document reference/)
  fireEvent.change(confirm, { target: { value: 'reviewed' } })
  fireEvent.click(screen.getByRole('checkbox'))
  expect(button.disabled).toBe(true)
  fireEvent.change(confirm, { target: { value: 'doc-87' } })
  fireEvent.click(screen.getByRole('checkbox'))
  expect(button.disabled).toBe(false)
})

it('ends an inspection-only draft without showing a disposition or calling commit', async () => {
  const { request } = await preview(undefined, undefined, true)
  expect(screen.queryByRole('checkbox')).toBeNull()
  expect(screen.queryByText('Record my decision')).toBeNull()
  fireEvent.click(screen.getByText('Close draft'))
  expect(request).toHaveBeenCalledTimes(3)
  expect(screen.queryByText('Close draft')).toBeNull()
})

it.each([
  ['admin.form.card.pending', 'admin.form.card.block.decide', 'operator.card.block'],
  ['admin.form.card.pending', 'admin.form.card.cancel.decide', 'operator.card.cancel'],
])('opens the exact checked card in %s → %s without preselecting a vote', async (inbox, name, action) => {
  const resourceId = 'c20277a3-08db-49c7-8fa4-b48afd958864'
  const approvalId = '624a1f2c-26e7-432e-9271-134489ff0f58'
  const uuid = { type: 'string', format: 'uuid' }
  const request = vi.fn().mockResolvedValueOnce(rpc({ tools: [
    { name: inbox, description: 'Cards', _meta: { path: '/cards', effect: 'read' }, inputSchema: { properties: {}, required: [] } },
    { name, description: 'Review card', _meta: { path: '/cards', effect: 'decide' }, inputSchema: {
      properties: { approvalId: { ...uuid, description: 'Approval' }, cardId: { ...uuid, description: 'Card UUID' },
        approve: { type: 'boolean', description: 'Choice' } }, required: ['approvalId', 'cardId', 'approve'],
    } },
  ] })).mockResolvedValueOnce(rpc({ structuredContent: { state: 'read', result: { pending: [
    { action, resourceId, approvalId, approve: true }, { action: 'other', resourceId, approvalId },
  ] } } }))
  vi.stubGlobal('fetch', request)
  render(<OperatorActions />)
  fireEvent.click(screen.getByText('Load available operations'))
  fireEvent.change(await screen.findByRole('combobox'), { target: { value: inbox } })
  fireEvent.click(screen.getByText('Read'))
  fireEvent.click(await screen.findByRole('button', { name: /Prepare decision/ }))
  expect((screen.getByLabelText(/Card UUID/) as HTMLInputElement).value).toBe(resourceId)
  expect((screen.getByLabelText(/Approval/) as HTMLInputElement).value).toBe(approvalId)
  expect((screen.getByLabelText(/Choice/) as HTMLSelectElement).value).toBe('')
  expect(request).toHaveBeenCalledTimes(2)
})

it('carries only a checked rail and amount into a visible unsigned order without sending it', async () => {
  const name = 'admin.form.payment.review'
  const amount = { type: 'string', description: 'Amount' }
  const rail = { type: 'string', description: 'Rail', enum: ['sepa'] }
  const inputSchema = { properties: { amount, rail }, required: ['rail', 'amount'] }
  const request = vi.fn().mockResolvedValueOnce(rpc({ tools: [
    { name, description: 'Quote', _meta: { path: '/payments', effect: 'read' }, inputSchema },
    { name: 'admin.form.payment.sepa', description: 'Unsigned', _meta: { path: '/payments', effect: 'propose' }, inputSchema },
  ] })).mockResolvedValueOnce(rpc({ structuredContent: { state: 'read', result: {
    rail: 'sepa', amount: '17.00', withinConsoleLimit: true, approve: true,
  } } }))
  vi.stubGlobal('fetch', request)
  render(<OperatorActions />)
  fireEvent.click(screen.getByText('Load available operations'))
  fireEvent.change(await screen.findByRole('combobox'), { target: { value: name } })
  fireEvent.change(screen.getByLabelText(/Amount/), { target: { value: '17.00' } })
  fireEvent.change(screen.getByLabelText(/Rail/), { target: { value: 'sepa' } })
  fireEvent.click(screen.getByText('Read'))
  fireEvent.click(await screen.findByRole('button', { name: /Fill payment order/ }))
  expect((screen.getByLabelText(/Amount/) as HTMLInputElement).value).toBe('17.00')
  expect((screen.getByLabelText(/Rail/) as HTMLSelectElement).value).toBe('sepa')
  expect(request).toHaveBeenCalledTimes(2)
})

const queueId = '11111111-2222-4333-8444-555555555555'

function inspectQueue(domain: string, key: string, name: string, result: object) {
  const request = vi.fn()
    .mockResolvedValueOnce(rpc({ tools: [{
      name: 'admin.approvals.nativeReview', description: 'Resolve one case', _meta: { path: '/approvals', effect: 'read' },
      inputSchema: { properties: {
        id: { type: 'string', description: 'Pending ID' },
        domain: { type: 'string', enum: [domain], description: 'Queue' },
      }, required: ['id', 'domain'] },
    }, {
      name, description: 'Check the evidence', _meta: { path: '/approvals', effect: 'decide' },
      inputSchema: { properties: {
        [key]: { type: 'string', format: 'uuid', description: 'Pending ID' },
        approve: { type: 'boolean', description: 'Disposition' },
      }, required: [key, 'approve'] },
    }] }))
    .mockResolvedValueOnce(rpc({ structuredContent: { state: 'read', result: {
      domain, id: queueId, status: 'PENDING', decisions: [
        { name, fields: { [key]: queueId }, binding: 'Server-verified reference' },
      ], ...result,
    } } }))
  vi.stubGlobal('fetch', request)
  const view = render(<QueueReview domain={domain} id={queueId} />)
  fireEvent.click(screen.getByText('Check eligibility for independent review'))
  return { request, view }
}

it.each([
  ['delegation', 'approvalId', 'admin.approvals.delegationDecision', 'Approval immediately'],
  ['billing', 'id', 'admin.approvals.billingDisposition', 'After approval, the original maker'],
])('re-reads %s from the shared queue, locks the reference and never preselects a vote', async (domain, key, name, note) => {
  const { request, view } = inspectQueue(domain, key, name, {})
  await screen.findByText(new RegExp(note))
  expect(JSON.parse(request.mock.calls[1][1].body).params).toEqual({ name: 'admin.approvals.nativeReview', arguments: { id: queueId, domain } })
  expect(screen.getByText(queueId).tagName).toBe('CODE')
  expect((screen.getByLabelText(/Disposition/) as HTMLSelectElement).value).toBe('')
  expect(request).toHaveBeenCalledTimes(2)
  session.key = 'other-checker'
  view.rerender(<QueueReview domain={domain} id={queueId} />)
  expect(screen.queryByText(queueId)).toBeNull()
  expect(screen.queryByRole('combobox')).toBeNull()
})

it.each([{ domain: 'account' }, { id: 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee' }, { status: 'EXECUTED' }, { decisions: [] }])(
  'leaves a changed or ineligible delegation read-only %j', async patch => {
    const { request } = inspectQueue('delegation', 'approvalId', 'admin.approvals.delegationDecision', patch)
    await screen.findByText(/Decision unavailable/)
    expect(screen.queryByRole('combobox')).toBeNull()
    expect(request).toHaveBeenCalledTimes(2)
  },
)
