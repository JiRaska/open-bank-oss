// SPDX-License-Identifier: Apache-2.0
// @vitest-environment node
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { ROLES } from '@/lib/auth/roles'
import { bankingActions } from '@/lib/agent/actions/banking'
import type { ActionContext } from '@/lib/agent/actions/contract'

const staff = vi.hoisted(() => ({ user: { id: 'checker', email: 'checker@example.test', accessToken: 'test', roles: [] as string[] } }))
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

describe('reviewed banking lifecycle submissions', () => {
  const audit = 'Reviewed case'
  const account = {
    id, accountNumber: 'private-ref', partyId: id, productId: id, currencyCode: 'CZK', accountType: 'CURRENT',
    openedAt: '2025-01-01T10:00:00Z', status: 'ACTIVE',
  }
  const card = {
    id, accountId: requestId, partyId: requestId, productCode: 'TEST', cardType: 'DEBIT', network: 'VISA',
    maskedPan: '**** **** **** 1234', cardholderName: 'Demo', embossedName: 'Demo', expiryDate: '01/30',
    dailyLimitMinorUnits: 1, monthlyLimitMinorUnits: 2, currency: 'CZK', createdAt: '2026-01-01T00:00:00Z', status: 'ACTIVE',
  }

  const approval = { status: 'PENDING_APPROVAL', approvalId: requestId }
  const revision = expect.stringMatching(/^[a-f0-9]{64}$/)

  it.each([
    ['account.freeze', 'ACTIVE', 'FROZEN'], ['account.unfreeze', 'FROZEN', 'ACTIVE'],
    ['account.close', 'ACTIVE', 'CLOSED'], ['account.close', 'DORMANT', 'CLOSED'],
    ['card.block', 'ACTIVE', 'BLOCKED'], ['card.cancel', 'BLOCKED', 'CANCELLED'],
  ] as const)('queues only the exact %s revision from %s, then binds the independent vote', async (name, status, target) => {
    const ctx = context([ROLES.ADMIN])
    const [entity, operation] = name.split('.')
    const action = 'operator.' + name
    const base = '/api/v1/' + entity + 's/' + id + '/lifecycle-proposals/' + operation
    const maker = tool(name)
    const checker = tool(name + '.decide')
    expect(maker.effect).toBe('propose')
    expect(checker.effect).toBe('decide')
    expect(maker.retype).toBe(entity + 'Id')
    expect(checker.retype).toBe(entity + 'Id')
    const args = { [entity + 'Id']: id, reason: audit }
    const state = { status, target, revision: '17' }
    const queued = { approvalId: requestId, status: 'PENDING' }
    upstream.mockResolvedValueOnce(Response.json({ ...state, private: 'discard' }))
      .mockResolvedValueOnce(Response.json(queued, { status: 202 }))
    const reviewed = await (await maker.review!(args, ctx)).json()
    expect(reviewed).toMatchObject({ resourceId: id, action, reason: audit, state })
    expect(reviewed.state).not.toHaveProperty('private')
    expect((await maker.execute(args, ctx)).status).toBe(403)
    expect((await maker.execute({ ...args, reason: 'Different' }, { ...ctx, reviewed })).status).toBe(403)
    expect(await (await maker.execute(args, { ...ctx, reviewed })).json()).toEqual(queued)
    expect(upstream.mock.calls.map(([url]) => new URL(String(url)).pathname)).toEqual([base + '/state', base])
    const post = upstream.mock.calls[1][1]
    expect(post?.method).toBe('POST')
    expect(JSON.parse(String(post?.body))).toEqual({ revision: '17', reason: audit })
    expect(new Headers(post?.headers).get('idempotency-key')).toBe(requestId)
    expect(new Headers(post?.headers).has('x-approval-id')).toBe(false)
    // A transport retry of the same reviewed ticket has the same server-selected key.
    upstream.mockResolvedValueOnce(Response.json(queued, { status: 202 }))
    const retry = await maker.execute(args, { ...ctx, reviewed })
    expect(await retry.json()).toEqual(queued)
    expect(upstream.mock.calls.at(-1)?.[1]?.body).toBe(post?.body)
    expect(new Headers(upstream.mock.calls.at(-1)?.[1]?.headers).get('idempotency-key')).toBe(requestId)
    for (const approve of [false, true]) {
      const evidence = { resourceId: id, action, approvalId: requestId, state, reason: audit, fingerprint: contentHash, makerId: id }
      const result = { approvalId: requestId, status: approve ? 'EXECUTED' : 'REJECTED' }
      const decision = { [entity + 'Id']: id, approvalId: requestId, approve }
      upstream.mockResolvedValueOnce(Response.json(evidence)).mockResolvedValueOnce(Response.json(result))
      const proof = await (await checker.review!(decision, ctx)).json()
      expect(proof).toMatchObject(evidence)
      expect((await checker.execute(decision, { ...ctx, reviewed })).status).toBe(403)
      expect(await (await checker.execute(decision, { ...ctx, reviewed: proof })).json()).toEqual(result)
      const [url, options] = upstream.mock.calls.at(-1)!
      expect(new URL(String(url)).pathname).toBe(base + '/' + requestId)
      expect(options?.method).toBe('PATCH')
      expect(JSON.parse(String(options?.body))).toEqual({ approve, fingerprint: contentHash })
    }
  })

  it('refuses mismatched, stale and unauthorized decisions without a direct fallback', async () => {
    const ctx = context([ROLES.OPERATOR])
    const decide = tool('card.block.decide')
    const args = { cardId: id, approvalId: requestId, approve: true }
    const reviewed = { resourceId: id, action: 'operator.card.block', approvalId: requestId,
      state: { status: 'ACTIVE', target: 'BLOCKED', revision: '17' }, reason: audit, fingerprint: contentHash, makerId: id }
    for (const replacement of [{ approvalId: id }, { action: 'operator.card.cancel' }, { resourceId: requestId }, { fingerprint: 'bad' }]) {
      upstream.mockResolvedValueOnce(Response.json({ ...reviewed, ...replacement }))
      expect((await decide.review!(args, ctx)).status).toBe(409)
    }
    expect((await decide.execute(args, { ...ctx, reviewed: { ...reviewed, makerId: ctx.userId } })).status).toBe(403)
    expect((await tool('account.close').review!({ accountId: id, reason: audit }, ctx)).status).toBe(403)
    expect((await tool('card.block').review!({ cardId: id, reason: ' ' }, ctx)).status).toBe(400)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
    upstream.mockResolvedValueOnce(Response.json({}, { status: 409 }))
      .mockResolvedValueOnce(Response.json({ approvalId: id, status: 'EXECUTED' }))
    expect((await decide.execute(args, { ...ctx, reviewed })).status).toBe(409)
    expect((await decide.execute(args, { ...ctx, reviewed })).status).toBe(502)
    expect(upstream.mock.calls.slice(4).map(([, options]) => options?.method)).toEqual(['PATCH', 'PATCH'])
  })

  it('lists only typed pending references from the card service', async () => {
    const row = { resourceId: id, approvalId: requestId, action: 'operator.card.block' }
    upstream.mockResolvedValueOnce(Response.json([{ ...row, reason: audit }]))
    const result = await tool('card.pending').execute({}, context([ROLES.OPERATOR]))
    expect(await result.json()).toEqual({ pending: [row], total: 1 })
    expect(upstream.mock.calls[0][1]?.method).toBe('GET')
  })

  it.each([
    ['activate', 'PENDING', 'ACTIVE', false],
    ['suspend', 'ACTIVE', 'SUSPENDED', false],
    ['resume', 'SUSPENDED', 'ACTIVE', false],
  ] as const)('reviews and executes the typed %s card transition', async (operation, status, target, reasonRequired) => {
    const ctx = context([ROLES.OPERATOR])
    const args = { cardId: id, ...(reasonRequired ? { reason: audit } : {}) }
    const transition = tool('card.' + operation)
    upstream.mockResolvedValueOnce(Response.json({ ...card, status }))
      .mockResolvedValueOnce(Response.json({ ...card, status: target }))
    const reviewed = await (await transition.review!(args, ctx)).json()
    expect(reviewed).toEqual({ href: '/cards/' + id, id, action: operation, status, target,
      reasonRequired, irreversible: reasonRequired, revision })
    expect(JSON.stringify(reviewed)).not.toContain(card.maskedPan)
    expect(await (await transition.execute(args, { ...ctx, reviewed })).json()).toEqual({ id, status: target })
    const [url, options] = upstream.mock.calls[1]
    expect(new URL(String(url)).pathname).toBe('/api/v1/cards/' + id + '/' + operation)
    expect(options?.method).toBe('POST')
    expect(options?.body).toBe(reasonRequired ? JSON.stringify({ reason: audit }) : undefined)
    const headers = new Headers(options?.headers)
    expect(headers.get('x-operator-id')).toBe('admin-ui:' + staff.user.email)
    expect(headers.get('idempotency-key')).toBe(requestId)
    expect(headers.get('x-request-id')).toBe(requestId)
    expect(headers.has('x-approval-id')).toBe(false)
    expect(headers.get('authorization')).toBe('Bearer ' + staff.user.accessToken)
    expect(upstream).toHaveBeenCalledTimes(2)
  })

  it('distinguishes a parked approval from a completed change and strips upstream fields', async () => {
    const ctx = context([ROLES.OPERATOR])
    const transition = tool('card.suspend')
    const args = { cardId: id }
    upstream.mockResolvedValueOnce(Response.json(card))
      .mockResolvedValueOnce(Response.json({ ...approval, actor: 'private' }, { status: 202 }))
    const reviewed = await (await transition.review!(args, ctx)).json()
    const result = await transition.execute(args, { ...ctx, reviewed })
    expect(result.status).toBe(202)
    expect(await result.json()).toEqual(approval)
    expect(upstream).toHaveBeenCalledTimes(2)
  })

  it('rejects invalid source states, mismatched identities and closed accounts', async () => {
    const ctx = context([ROLES.OPERATOR])
    for (const entity of [{ ...card, status: 'CANCELLED' }, { ...card, id: requestId }]) {
      upstream.mockResolvedValueOnce(Response.json(entity))
      expect((await tool('card.block').review!({ cardId: id, reason: audit }, ctx)).status).toBe(409)
    }
    for (const entity of [{ ...account, status: 'CLOSED' }, { ...account, id: requestId }]) {
      upstream.mockResolvedValueOnce(Response.json(entity))
      expect((await tool('account.freeze').review!({ accountId: id, reason: audit }, ctx)).status).toBe(409)
    }
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('invalidates changed evidence even if the state remained ACTIVE', async () => {
    const ctx = context([ROLES.OPERATOR])
    const transition = tool('card.suspend')
    upstream.mockResolvedValueOnce(Response.json(card))
      .mockResolvedValueOnce(Response.json({ ...card, updatedAt: '2026-02-01T10:00:00Z' }))
    const args = { cardId: id }
    const initial = await (await transition.review!(args, ctx)).json()
    const changed = await (await transition.review!(args, ctx)).json()
    expect(initial.revision).not.toEqual(changed.revision)
    expect((await transition.execute(args, ctx)).status).toBe(403)
    expect((await transition.execute(args, { ...ctx, reviewed: { ...changed, id: requestId } })).status).toBe(403)
    expect((await transition.execute({ cardId: id, reason: ' ' }, { ...ctx, reviewed: changed })).status).toBe(400)
    staff.user.roles = [ROLES.VIEWER]
    expect((await transition.execute(args, { ...ctx, reviewed: changed })).status).toBe(403)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('does not disclose ambiguous responses or retry a refusal', async () => {
    const ctx = context([ROLES.OPERATOR])
    const transition = tool('card.suspend')
    const args = { cardId: id }
    for (const [body, status, expected] of [
      [card, 200, 502], [{ ...card, id: requestId, status: 'SUSPENDED' }, 200, 502],
      [{ status: 'PENDING_APPROVAL' }, 202, 502], [{ error: 'private' }, 403, 403],
    ] as const) {
      upstream.mockResolvedValueOnce(Response.json(card)).mockResolvedValueOnce(Response.json(body, { status }))
      const reviewed = await (await transition.review!(args, ctx)).json()
      const result = await transition.execute(args, { ...ctx, reviewed })
      expect(result.status).toBe(expected)
      expect(await result.text()).not.toContain('private')
    }
    expect(upstream).toHaveBeenCalledTimes(8)
  })
})
