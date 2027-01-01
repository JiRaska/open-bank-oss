// SPDX-License-Identifier: Apache-2.0
import { NextRequest } from 'next/server'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { auth } from '@/auth'
import { POST as mcp } from '@/app/api/agent/admin-mcp/route'
import { POST as review } from '@/app/api/agent/operator-review/route'
import { STEP_UP_ACR } from '@/lib/auth/authContext'
import { ROLES } from '@/lib/auth/roles'
import { operatorCeiling } from '@/lib/agent/actions/delegation'
import { actionTools, dispatchAction, type Staff } from '@/lib/agent/actions/dispatcher'
import { makerRetries } from '@/lib/agent/actions/makerRetry'
import { checkedQueue } from '@/lib/agent/actions/pendingDecisions'

vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth: vi.fn() }))
vi.mock('@/lib/agent/actions/delegation', () => ({ operatorCeiling: vi.fn() }))
vi.mock('@/app/api/agent/obo-mcp/route', () => ({ POST: vi.fn() }))

const name = 'admin.form.retry.transaction.reverse'
const args = {
  approvalId: '4bf548dd-e049-49f4-a137-b66e6236f3a5', originalIdempotencyKey: 'd6d68212-b64a-4304-91f4-4b13aea8dfaa',
  transactionId: 'b6fcaeef-1840-4b82-9a28-c3cd92201a41', reason: 'Misallocated reference',
}
const send = vi.fn()
let staff: Staff
function input(body: unknown, channel = 'human') {
  return new NextRequest('https://example.test/api/agent/operator-review', {
    method: 'POST', headers: { 'content-type': 'application/json', 'sec-fetch-site': 'same-origin', 'x-openbank-review': channel },
    body: JSON.stringify(body),
  })
}

async function inspect() {
  const request = { name, arguments: args }
  const prep = await mcp(input({
    jsonrpc: '2.0', id: 8, method: 'tools/call', params: request,
  }, 'mcp'))
  const packet = await prep.json()
  expect(prep.status).toEqual(200)
  const info = packet.result.structuredContent
  expect(info.state).toBe('awaiting_human')
  expect(info).not.toHaveProperty('snapshot')
  expect(info).not.toHaveProperty('challenge')
  const base = { ...request, ticket: info.ticket }
  expect((await review(input({ ...base, confirmed: true }))).ok).toBe(false)
  const proof = await (await review(input({ ...base, inspect: true }))).json()
  expect(proof.snapshot.fields).toEqual(args)
  expect(proof.snapshot.evidence).toMatchObject({ makerRetry: true, executed: false, approvalId: args.approvalId })
  expect(send).not.toHaveBeenCalled()
  return { ...base, challenge: proof.challenge, confirmation: args.approvalId, confirmed: true }
}

beforeEach(() => {
  const globals = globalThis as typeof globalThis & { operatorDispositions?: Map<string, number> }
  globals.operatorDispositions?.clear()
  vi.stubEnv('OBO_MCP_ENABLED', 'true')
  vi.stubEnv('KUBERNETES_SERVICE_HOST', '')
  vi.stubEnv('SERVICES_HOST', 'localhost')
  staff = { id: 'maker', accessToken: crypto.randomUUID(), roles: [ROLES.ADMIN], acr: STEP_UP_ACR, authTime: Math.floor(Date.now() / 1000) }
  vi.mocked(auth).mockImplementation((async () => ({ user: staff })) as never)
  vi.mocked(operatorCeiling).mockResolvedValue({ id: 'active-session', roles: [ROLES.ADMIN] })
  vi.spyOn(console, 'info').mockImplementation(() => {})
  vi.stubGlobal('fetch', send)
  send.mockResolvedValue(Response.json({ customerName: 'hidden', pending: false }))
})

afterEach(() => {
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  vi.resetAllMocks()
})

it('links each independently approved action to exactly one manual maker tool', () => {
  expect(new Set(makerRetries.map(operation => operation.name)).size).toBe(17)
  const sources = new Set<string>()
  for (const command of makerRetries) {
    const action = command.name.slice('admin.form.retry.'.length)
    const domain = ['lending', 'balance', 'billing', 'consent', 'account', 'transaction', 'domestic-payment',
      'clearing', 'fx', 'ledger', 'swift', 'sepa-payment', 'sepa-instant'].find(source => checkedQueue(source, action))
    expect(domain, action).toBeTruthy()
    if (domain) sources.add(domain)
    expect(command.effect).toBe('submit')
    expect(command.retype).toBe('approvalId')
    expect(command.review).toBeDefined()
    for (const field of ['checker', 'roles', 'token', 'headers', 'url', 'method', 'approve', 'operatorId', 'reversedBy']) {
      expect(command.fields).not.toHaveProperty(field)
    }
  }
  expect(sources.size).toBe(13)
})

it('only dispatches after exact human confirmation and never sends an actor, role or second vote', async () => {
  const submission = await inspect()
  for (const invalid of [
    { ...submission, confirmation: args.transactionId },
    { ...submission, arguments: { ...args, reason: 'Modified' } },
    { ...submission, arguments: { ...args, approvalId: args.transactionId } },
    { ...submission, arguments: { ...args, originalIdempotencyKey: args.transactionId } },
    { ...submission, name: 'admin.form.retry.account.freeze' },
    { ...submission, arguments: { ...args, method: 'GET' } },
  ]) expect((await review(input(invalid))).ok).toBe(false)
  expect((await review(input(submission, 'mcp'))).ok).toBe(false)
  expect(send).not.toHaveBeenCalled()
  const receipt = await review(input(submission))
  expect(receipt.status).toBe(200)
  const result = await receipt.json()
  expect(result.result).toEqual({ approvalId: args.approvalId, action: 'transaction.reverse', httpStatus: 200 })
  expect(JSON.stringify(result)).not.toContain('hidden')
  expect((await review(input(submission))).status).toBe(409)
  expect(send).toHaveBeenCalledTimes(1)
  const [endpoint, init] = send.mock.calls[0]
  expect(new URL(endpoint).pathname).toBe('/api/v1/transactions/' + args.transactionId + '/reverse')
  expect(init.method).toBe('POST')
  expect(init.headers.get('X-Approval-Id')).toBe(args.approvalId)
  expect(init.headers.get('Authorization')).toBe('Bearer ' + staff.accessToken)
  expect(init.headers.get('Idempotency-Key')).toBe(init.headers.get('X-Request-Id'))
  expect(JSON.parse(init.body)).toEqual({ reason: args.reason, idempotencyKey: args.originalIdempotencyKey })
  expect(init.redirect).toBe('error')
})

it.each([202, 403, 409, 503])('does not repeat a native HTTP %d or report completion', async status => {
  send.mockResolvedValueOnce(Response.json({ status: 'EXECUTED', approvalId: args.approvalId }, { status }))
  const submission = await inspect()
  const response = await review(input(submission))
  if (status === 202) expect((await response.json()).state).toBe('accepted')
  else expect(response.status).toBe(status === 503 ? 502 : status)
  expect((await review(input(submission))).ok).toBe(false)
  expect(send).toHaveBeenCalledTimes(1)
})

it('requires the live staff grant, a fresh step-up and the original session at confirmation', async () => {
  expect(actionTools([ROLES.DEMO, ROLES.ADMIN]).some(item => item.name === name)).toBe(false)
  expect(actionTools([ROLES.COMPLIANCE]).some(item => item.name === name)).toBe(false)
  const submission = await inspect()
  const original = staff
  staff = { ...original, id: 'checker' }
  expect((await review(input(submission))).ok).toBe(false)
  staff = { ...original, authTime: 1 }
  expect((await review(input(submission))).ok).toBe(false)
  staff = { ...original, roles: [ROLES.DEMO, ROLES.ADMIN] }
  expect((await review(input(submission))).ok).toBe(false)
  staff = original
  vi.mocked(operatorCeiling).mockResolvedValue({ id: 'active-session', roles: [] })
  expect((await review(input(submission))).ok).toBe(false)
  expect(send).not.toHaveBeenCalled()
})

it('denies arbitrary transport fields and invalid approval identifiers before discovery', async () => {
  for (const arguments_ of [{ ...args, headers: {} }, { ...args, approvalId: '' }, { ...args, approve: true },
    { ...args, url: 'https://example.test' }, { ...args, actor: 'different' }]) {
    await expect(dispatchAction(input({}), staff, { name, arguments: arguments_ }, 'prepare')).rejects.toMatchObject({ status: 400 })
  }
  expect(send).not.toHaveBeenCalled()
})
