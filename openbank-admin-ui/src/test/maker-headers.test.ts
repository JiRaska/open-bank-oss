// SPDX-License-Identifier: Apache-2.0
import { NextRequest } from 'next/server'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { auth } from '@/auth'
import { POST as mcp } from '@/app/api/agent/admin-mcp/route'
import { POST as review } from '@/app/api/agent/operator-review/route'
import { STEP_UP_ACR } from '@/lib/auth/authContext'
import { ROLES } from '@/lib/auth/roles'
import { operatorCeiling } from '@/lib/agent/actions/delegation'

vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth: vi.fn() }))
vi.mock('@/lib/agent/actions/delegation', () => ({ operatorCeiling: vi.fn() }))
vi.mock('@/app/api/agent/obo-mcp/route', () => ({ POST: vi.fn() }))

const partyId = 'c0d3a812-ffcc-4efa-b2cc-ff2aa4cc3384'
const target = '79dca137-fab1-408b-8cd2-90250203ab28'
const swift = {
  idempotencyKey: 'pay-2024-001', messageType: 'MT103', senderBic: 'KOMBCZPP', receiverBic: 'DEUTDEDBXXX',
  transactionReference: 'ORDER-1', valueDate: '2028-02-29', currency: 'CZK', amountMinorUnits: '9007199254740993',
  orderingCustomerAccountId: target, beneficiaryAccount: 'ABCD123456', beneficiaryName: 'Sample company',
}
const grant = {
  partyId, granteeId: 'approved-tpp', granteeName: 'Sample grantee', granteeType: 'TPP',
  scopes: ['ACCOUNTS_READ'], validTo: '2098-01-01T10:00:00Z', accountIbans: ['DE89370400440532013000'],
}
const send = vi.fn()

function post(body: unknown, channel = 'human') {
  return new NextRequest('https://example.test/api/agent/operator-review', {
    method: 'POST', headers: { 'content-type': 'application/json', 'sec-fetch-site': 'same-origin', 'x-openbank-review': channel },
    body: JSON.stringify(body),
  })
}

beforeEach(() => {
  vi.stubEnv('OBO_MCP_ENABLED', 'true')
  vi.stubEnv('KUBERNETES_SERVICE_HOST', '')
  vi.stubEnv('SERVICES_HOST', 'localhost')
  const user = { id: 'maker', accessToken: crypto.randomUUID(), roles: [ROLES.ADMIN],
    acr: STEP_UP_ACR, authTime: Math.floor(Date.now() / 1000) }
  vi.mocked(auth).mockImplementation((async () => ({ user })) as never)
  vi.mocked(operatorCeiling).mockResolvedValue({ id: 'active-session', roles: [ROLES.ADMIN] })
  vi.spyOn(console, 'info').mockImplementation(() => {})
  vi.stubGlobal('fetch', send)
  send.mockResolvedValueOnce(Response.json({ response: 'private native data' }))
})

afterEach(() => {
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  vi.resetAllMocks()
})

// Only the final service transport is mocked. The HTTP routes use the live tool
// registry, typed validators, human review and service-specific fetch wrapper.
async function submit(action: string, fields: Record<string, unknown>, path: string) {
  const approvalId = crypto.randomUUID()
  const operation = { name: 'admin.form.retry.' + action, arguments: { ...fields, approvalId } }
  const prep = await mcp(post({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: operation }, 'mcp'))
  expect(prep.status).toBe(200)
  const { ticket, requestId, state } = (await prep.json()).result.structuredContent
  expect(state).toBe('awaiting_human')
  const draft = { ...operation, ticket }
  const inspect = await review(post({ ...draft, inspect: true }))
  expect(inspect.status).toBe(200)
  const proof = await inspect.json()
  expect(proof.snapshot.fields).toEqual(operation.arguments)
  expect(send).not.toHaveBeenCalled()
  const receipt = await review(post({ ...draft, challenge: proof.challenge, confirmation: approvalId, confirmed: true }))
  expect(receipt.status).toBe(200)
  expect((await receipt.json()).result).toEqual({ approvalId, action, httpStatus: 200 })
  expect(send).toHaveBeenCalledOnce()
  const [url, options] = send.mock.calls[0]
  expect(new URL(url).pathname).toBe(path)
  expect(options.method).toBe('POST')
  expect(options.redirect).toBe('error')
  const headers = new Headers(options.headers)
  expect(headers.get('X-Approval-Id')).toBe(approvalId)
  expect(headers.get('Content-Type')).toBe('application/json')
  return { headers, body: JSON.parse(options.body), requestId }
}

it.each([
  { originalRequestId: 'request:a/001', tppTransactionId: 'third-party-b' },
  { originalRequestId: 'request:a/001' },
  { tppTransactionId: 'third-party-b' },
  {},
])('keeps the original consent header and DTO key independent %j', async refs => {
  const { body, headers } = await submit('consent.grant', { ...grant, ...refs }, '/api/v1/consents')
  expect(headers.get('X-Request-ID')).toEqual('originalRequestId' in refs ? refs.originalRequestId : null)
  expect(body).toEqual({ ...grant, ...('tppTransactionId' in refs && { tppTransactionId: refs.tppTransactionId }) })
  expect(headers.has('X-Customer-Party-Id')).toBe(false)
})

it.each([true, false])('keeps SWIFT customer context in its separate native header (present %s)', async present => {
  const { body, headers } = await submit('swift.send', { ...swift, ...(present && { orderingPartyId: partyId }) }, '/api/v1/swift')
  expect(headers.get('X-Customer-Party-Id')).toBe(present ? partyId : null)
  expect(body).toEqual({ ...swift, valueDate: '20280229' })
})

it('preserves the approved FX key as Idempotency-Key separately from the fresh request reference', async () => {
  const originalIdempotencyKey = 'payment:batch-2027.1/02'
  const native = { partyId, fromCurrency: 'EUR', toCurrency: 'CZK', fromAmountMinorUnits: '12345' }
  const { headers, body, requestId } = await submit('fx.convert', { ...native, originalIdempotencyKey }, '/api/v1/fx/convert')
  expect(headers.get('Idempotency-Key')).toBe(originalIdempotencyKey)
  expect(headers.get('X-Request-Id')).toBe(requestId)
  expect(headers.has('X-Customer-Party-Id')).toBe(false)
  expect(body).toEqual({ ...native, fromAmountMinorUnits: 12345 })
})
