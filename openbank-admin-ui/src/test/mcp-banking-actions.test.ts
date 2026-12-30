// SPDX-License-Identifier: Apache-2.0
// @vitest-environment node
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { ROLES } from '@/lib/auth/roles'
import { bankingActions } from '@/lib/agent/actions/banking'
import type { ActionContext } from '@/lib/agent/actions/contract'

const staff = vi.hoisted(() => ({ user: { id: 'checker', accessToken: 'test', roles: [] as string[] } }))
vi.mock('@/auth', () => ({ auth: async () => staff }))

const upstream = vi.fn<typeof fetch>()
const id = 'a4d93145-fecc-421e-87a2-0123456789ab'
const requestId = 'c1427f99-6ae5-4db4-b59c-0123456789ab'
const contentHash = 'c'.repeat(64)
const decision = { id, contentHash, approve: true, reason: 'Reviewed source evidence' }
const effectiveFrom = '2030-01-02'
const policy = { tables: [{ name: 'sample', kind: 'ELIGIBILITY', version: 3, effectiveFrom, rules: [] }] }
const pack = {
  jurisdiction: 'CZ', productType: 'CONSUMER_CREDIT', version: 3, effectiveFrom, coolingOffDays: 14,
  aprDisclosure: { label: 'APR', locale: 'cs-CZ' }, terminationRules: { noticePeriodDays: 90, permittedGrounds: ['FRAUD'] },
}

function context(roles: string[] = [ROLES.CREDIT_RISK]): ActionContext {
  staff.user.roles = roles
  staff.user.accessToken = 'test.' + Buffer.from(JSON.stringify({ sub: 'checker', preferred_username: 'staff-name' })).toString('base64url') + '.test'
  return {
    request: new NextRequest('https://admin.test/api/agent', { method: 'POST' }),
    userId: 'checker', roles, requestId, signal: new AbortController().signal,
  }
}

function tool(name: string) {
  const match = bankingActions.find(a => a.name === 'admin.form.' + name)
  if (!match) throw new Error('Missing banking tool ' + name)
  return match
}

beforeEach(() => {
  upstream.mockReset()
  vi.stubGlobal('fetch', upstream)
})
afterEach(() => vi.unstubAllGlobals())

describe.each([
  { domain: 'policy', roles: [ROLES.CREDIT_RISK], body: policy,
    view: { policyJson: JSON.stringify(policy), revision: 3 } },
  { domain: 'compliance', roles: [ROLES.COMPLIANCE], body: pack,
    view: { pack, packVersion: 3, jurisdiction: pack.jurisdiction, productType: pack.productType } },
])('lending $domain', ({ domain, roles, body, view }) => {
  const proposal = { id, state: 'PROPOSED', proposedBy: 'maker', contentHash, effectiveFrom, ...view }
  const maker = tool('lending.' + domain + '.propose')
  const checker = tool('lending.' + domain + '.decide')
  const draft = { document: JSON.stringify(body) }

  it('only accepts a bounded declared document and a native staff role', async () => {
    expect(maker.validate!(draft)).toBe(true)
    expect(maker.validate!({ document: JSON.stringify({ ...body, makerId: 'checker' }) })).toBe(false)
    expect(maker.validate!({ document: '{"' })).toBe(false)
    expect((await maker.execute(draft, context([ROLES.OPERATOR]))).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
  })

  it('sends a maker-only proposal with the ticket key and checks its state', async () => {
    const ctx = context(roles)
    upstream.mockResolvedValueOnce(Response.json(proposal, { status: 201 }))
    const result = await maker.execute(draft, ctx)
    expect(await result.json()).toEqual({ id, state: 'PROPOSED', contentHash })
    const [url, options] = upstream.mock.calls[0]
    expect(String(url)).toMatch(/\/proposals$/)
    expect(new Headers(options?.headers).get('idempotency-key')).toBe(requestId)
    expect(JSON.parse(String(options?.body))).toEqual(body)
  })

  it('blocks both maker identities, a duplicate ID and stale evidence', async () => {
    const ctx = context(roles)
    for (const [rows, status] of [
      [[{ ...proposal, proposedBy: 'CHECKER ' }], 403], [[{ ...proposal, proposedBy: 'staff-name' }], 403],
      [[proposal, proposal], 409], [[{ ...proposal, state: 'EXECUTED' }], 409],
      [[{ ...proposal, contentHash: 'b'.repeat(64) }], 409], [[], 409],
    ] as const) {
      upstream.mockResolvedValueOnce(Response.json(rows))
      expect((await checker.review!(decision, ctx)).status).toBe(status)
    }
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it.each([true, false])('pins the exact evidence and verifies the service decision approve=%s', async approve => {
    const ctx = context(roles)
    const state = approve ? 'EXECUTED' : 'REJECTED'
    const args = { ...decision, approve }
    upstream.mockResolvedValueOnce(Response.json([proposal]))
      .mockResolvedValueOnce(Response.json({ ...proposal, state }))
    const evidence = await checker.review!(args, ctx)
    expect(await evidence.json()).toMatchObject({ id, contentHash, proposedBy: 'maker', state: 'PROPOSED' })
    expect(await (await checker.execute(args, ctx)).json()).toEqual({ id, state, contentHash })
    const [url, options] = upstream.mock.calls[1]
    expect(String(url)).toMatch('/proposals/' + id + '/decide')
    expect(JSON.parse(String(options?.body))).toEqual({ approve, reason: decision.reason })
    expect(new Headers(options?.headers).get('idempotency-key')).toBe(requestId)
  })

  it('refuses a session change or unrelated upstream acknowledgement', async () => {
    const ctx = context(roles)
    staff.user.roles = [ROLES.OPERATOR]
    expect((await checker.review!(decision, ctx)).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
    upstream.mockResolvedValueOnce(Response.json({ ...proposal, id: requestId, state: 'EXECUTED' }))
    expect((await checker.execute(decision, context(roles))).status).toBe(502)
  })
})

describe('native banking controls', () => {
  it.each([
    ['freeze', 'ACTIVE'], ['unfreeze', 'FROZEN'], ['close', 'ACTIVE'],
  ])('binds account %s to the verified detail page only', async (operation, status) => {
    const ctx = context([ROLES.ADMIN])
    const account = {
      id, accountNumber: 'private-ref', partyId: id, productId: id, currencyCode: 'CZK', accountType: 'CURRENT',
      openedAt: '2025-01-01T10:00:00Z', status,
    }
    const transition = tool('account.' + operation)
    upstream.mockResolvedValueOnce(Response.json(account)).mockResolvedValueOnce(Response.json({ ...account, status: 'CLOSED' }))
    expect(await (await transition.review!({ accountId: id }, ctx)).json()).toEqual({ href: '/accounts/' + id, status, reasonRequired: true })
    expect((await transition.review!({ accountId: id }, ctx)).status).toBe(409)
    expect((await transition.execute({ accountId: id }, ctx)).status).toBe(403)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it.each([
    ['activate', 'PENDING', 'ACTIVE', false],
    ['suspend', 'ACTIVE', 'SUSPENDED', false],
    ['resume', 'SUSPENDED', 'ACTIVE', false],
    ['block', 'ACTIVE', 'BLOCKED', true],
    ['cancel', 'BLOCKED', 'CANCELLED', true],
  ] as const)('checks card %s and omits cardholder and payment details', async (operation, status, target, reasonRequired) => {
    const ctx = context([ROLES.OPERATOR])
    const card = {
      id, accountId: requestId, partyId: requestId, productCode: 'TEST', cardType: 'DEBIT', network: 'VISA',
      maskedPan: '**** **** **** 1234', cardholderName: 'Demo', embossedName: 'Demo', expiryDate: '01/30',
      dailyLimitMinorUnits: 1, monthlyLimitMinorUnits: 2, currency: 'CZK', createdAt: '2026-01-01T00:00:00Z', status,
    }
    upstream.mockResolvedValueOnce(Response.json(card)).mockResolvedValueOnce(Response.json({ ...card, status: 'CANCELLED' }))
    const transition = tool('card.' + operation)
    expect(await (await transition.review!({ cardId: id }, ctx)).json()).toEqual({
      href: '/cards/' + id, status, target, reasonRequired,
    })
    expect((await transition.review!({ cardId: id }, ctx)).status).toBe(409)
    expect((await transition.execute({ cardId: id }, ctx)).status).toBe(403)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })
})
