// SPDX-License-Identifier: Apache-2.0
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { pendingDecisions } from '@/lib/agent/actions/pendingDecisions'
import type { ActionContext } from '@/lib/agent/actions/contract'
import { checkedArguments } from '@/lib/agent/actions/schema'
import { ROLES } from '@/lib/auth/roles'

vi.mock('@/lib/discovery', () => ({ inCluster: () => false }))
vi.mock('@/lib/services/fleet', () => ({ getProxyAllowlist: () => ({
  'lending-service': { port: 8101 },
  'transaction-service': { port: 8102 },
  'domestic-payment': { port: 8103 },
  'clearing-service': { port: 8104 },
  'fx-service': { port: 8105 },
  'ledger-service': { port: 8106 },
  'swift-service': { port: 8107 },
  'sepa-payment': { port: 8108 },
  'sepa-instant': { port: 8109 },
  'account-service': { port: 8110 },
  'consent-service': { port: 8111 },
  'balance-service': { port: 8112 },
  'billing-service': { port: 8113 },
}) }))
vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth: vi.fn(async () => ({ user: {
  id: 'staff-42', roles: ['ROLE_ADMIN'], accessToken: 'staff-token',
} })) }))
vi.mock('@/lib/auth/principal', () => ({ principalNameFromToken: () => 'checker' }))

const id = '94e85d89-b04a-48a5-b473-ac21a1b96981'
const requestId = 'c2fbf88b-93d6-4d5b-bcd7-9952fb05a42f'
const instant = '2026-01-02T03:04:05Z'
const context: ActionContext = {
  userId: 'staff-42', roles: [ROLES.ADMIN], requestId,
  signal: new AbortController().signal, request: new NextRequest('https://example.test/api/agent/actions'),
}
const bindings = [
  ['lendingDisposition', 'lending', 'lending', 'lending.disburse'],
  ['lendingDisposition', 'lending', 'lending', 'lending.collateralRegister'],
  ['transactionDisposition', 'transaction', 'transactions', 'transaction.reverse'],
  ['domesticPaymentDisposition', 'domestic-payment', 'domestic-payments', 'domestic-payment.transitionStatus'],
  ['clearingDisposition', 'clearing', 'clearing', 'clearingBatch.settle'],
  ['fxDisposition', 'fx', 'fx', 'fx.convert'],
  ['ledgerDisposition', 'ledger', 'journals', 'ledger.reverse'],
  ['swiftDisposition', 'swift', 'swift', 'swift.send'],
  ['sepaPaymentDisposition', 'sepa-payment', 'sepa-payments', 'sepaPayment.transitionStatus'],
  ['sepaInstantDisposition', 'sepa-instant', 'sepa-instant', 'sctInstPayment.recall'],
  ['accountDisposition', 'account', 'accounts', 'account.freeze'],
  ['consentDisposition', 'consent', 'consents', 'consent.grant'],
  ['consentDisposition', 'consent', 'consents', 'consent.revoke'],
  ['balanceDisposition', 'balance', 'balances', 'balance.credit'],
  ['balanceDisposition', 'balance', 'balances', 'balance.debit'],
  ['billingDisposition', 'billing', 'fees', 'billing.post'],
  ['billingDisposition', 'billing', 'fees', 'billing.reverse'],
] as const

const upstream = vi.fn()
beforeEach(() => {
  upstream.mockReset()
  vi.stubGlobal('fetch', upstream)
})
afterEach(() => vi.unstubAllGlobals())

describe.each(bindings)('%s / %s / %s / %s', (suffix, domain, collection, action) => {
  const tool = pendingDecisions.find(candidate => candidate.name === 'admin.approvals.' + suffix)!
  const row = {
    id, domain, action, resourceId: requestId, status: 'PENDING', createdAt: instant, makerId: 'maker',
    makerActorKind: 'HUMAN', decidedBy: null,
    summary: 'action=' + action + ' endpoint=submit resource=' + requestId + ' args={"amount":"10.00"}',
  }
  const proof = { approval: row, requestFingerprint: 'a'.repeat(64), dispositionOnly: true }
  it.each([true, false])('records only the exact reviewed vote %s', async approve => {
    const input = { id, approve }
    expect(checkedArguments(tool, input)).toBe(true)
    expect(checkedArguments(tool, { ...input, checker: 'someone' })).toBe(false)
    const status = approve ? 'APPROVED' : 'REJECTED'
    upstream.mockResolvedValueOnce(Response.json(proof)).mockResolvedValueOnce(Response.json(proof))
      .mockResolvedValueOnce(Response.json({ ...row, decidedBy: 'checker', status }))
    const evidence = await tool.review!(input, context)
    expect(evidence.status).toBe(200)
    const reviewed = await evidence.json()
    expect(reviewed).toMatchObject({ executed: false, checkerOnly: true, approve })
    const response = await tool.execute(input, { ...context, reviewed })
    expect(response.status).toBe(200)
    expect(await response.json()).toMatchObject({ id, domain, status, executed: false, makerRetryRequired: approve })
    expect(upstream).toHaveBeenCalledTimes(3)
    const [url, options] = upstream.mock.calls[2]
    expect(url.endsWith('/api/v1/' + collection + '/approvals/' + id + '/review')).toBe(true)
    expect(options.method).toBe('PATCH')
    expect(JSON.parse(options.body)).toEqual({ approve, requestFingerprint: proof.requestFingerprint, action, createdAt: instant })
  })

  it('echoes minute-precision native OffsetDateTime evidence without normalising the binding', async () => {
    const input = { id, approve: true }
    const createdAt = '2026-06-22T10:20Z'
    const approval = { ...row, createdAt }
    upstream.mockResolvedValueOnce(Response.json({ ...proof, approval }))
      .mockResolvedValueOnce(Response.json({ ...proof, approval }))
      .mockResolvedValueOnce(Response.json({ ...approval, decidedBy: 'checker', status: 'APPROVED' }))
    const reviewed = await (await tool.review!(input, context)).json()
    expect((await tool.execute(input, { ...context, reviewed })).status).toBe(200)
    expect(JSON.parse(upstream.mock.calls[2][1].body).createdAt).toBe(createdAt)
  })

  it('rejects role loss, self-review, incomplete evidence and a replaced binding before PATCH', async () => {
    const input = { id, approve: true }
    expect((await tool.review!(input, { ...context, roles: [] })).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
    for (const change of [{ makerId: 'checker' }, { makerActorKind: 'UNKNOWN' }, { status: 'APPROVED' },
      { action: 'other' }, { domain: 'other' }, { summary: row.summary + '***' }]) {
      upstream.mockResolvedValueOnce(Response.json({ ...proof, approval: { ...row, ...change } }))
      expect((await tool.review!(input, context)).ok).toBe(false)
    }
    upstream.mockResolvedValueOnce(Response.json(proof))
    const reviewed = await (await tool.review!(input, context)).json()
    upstream.mockResolvedValueOnce(Response.json({ ...proof, requestFingerprint: 'b'.repeat(64) }))
    expect((await tool.execute(input, { ...context, reviewed })).status).toBe(409)
    expect(upstream.mock.calls.every(([, options]) => !options.method)).toBe(true)
  })
})
