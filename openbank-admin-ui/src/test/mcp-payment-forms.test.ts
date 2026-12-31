// SPDX-License-Identifier: Apache-2.0
// @vitest-environment node
import { NextRequest } from 'next/server'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { auth } from '@/auth'
import { approvalActions } from '@/lib/agent/actions/approvals'
import { pendingApprovals } from '@/lib/approvals/pendingUpstream'
import { APPROVAL_DOMAINS } from '@/lib/approvals/evidence'
import { POST as mcp } from '@/app/api/agent/admin-mcp/route'
import { POST as review } from '@/app/api/agent/operator-review/route'
import { STEP_UP_ACR } from '@/lib/auth/authContext'
import { operatorCeiling } from '@/lib/agent/actions/delegation'

vi.mock('@/lib/auth/principal', () => ({ principalNameFromToken: () => 'checker' }))
vi.mock('@/lib/approvals/pendingUpstream', async original => ({
  ...await original<typeof import('@/lib/approvals/pendingUpstream')>(), pendingApprovals: vi.fn(),
}))
vi.mock('@/auth', () => ({ auth: vi.fn() }))
vi.mock('@/lib/agent/actions/delegation', () => ({ operatorCeiling: vi.fn() }))

const upstream = vi.fn<typeof fetch>()
function request(path: string, body: unknown) {
  return new NextRequest('https://admin.test/api/agent/' + path, {
    method: 'POST', headers: { 'content-type': 'application/json', 'sec-fetch-site': 'same-origin',
      ...(path === 'operator-review' ? { 'x-openbank-review': 'human' } : {}) },
    body: JSON.stringify(body),
  })
}

let staffId: string
beforeEach(() => {
  staffId = crypto.randomUUID()
  upstream.mockReset()
  vi.mocked(pendingApprovals).mockReset()
  vi.stubGlobal('fetch', upstream)
  vi.stubEnv('OBO_MCP_ENABLED', 'true')
  const user = { id: staffId, accessToken: crypto.randomUUID(), roles: ['ROLE_OPERATOR'], acr: STEP_UP_ACR, authTime: Math.floor(Date.now() / 1000) }
  vi.mocked(auth).mockImplementation((async () => ({ user })) as never)
  vi.mocked(operatorCeiling).mockResolvedValue({ id: crypto.randomUUID(), roles: user.roles })
})

afterEach(() => {
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  vi.resetAllMocks()
})

const debtorAccountId = 'c1427f99-6ae5-4db4-b59c-0123456789ab'
const id = 'a4d93145-fecc-421e-87a2-0123456789ab'
const payer = { amount: '12.30', debtorAccountId, debtorName: 'Sample Payer', creditorName: 'Sample Beneficiary' }
const local = {
  ...payer, rail: 'domestic-standard', debtorAccountNumber: '19', debtorBankCode: '0800',
  creditorAccountNumber: '27', creditorBankCode: '0800', transferScope: 'INTERNAL_CLIENT', variableSymbol: '00123',
}
const euro = {
  ...payer, rail: 'sct-inst', debtorIban: 'DE89370400440532013000', creditorIban: 'GB82WEST12345698765432',
  creditorBic: 'DEUTDEFF', remittanceInfo: 'Reviewed order',
}
const orderCalls = () => upstream.mock.calls.filter(([url]) => String(url).endsWith('-payments'))
function evidence(status = 'match', offset = 0) {
  return Response.json({ status, verifiedAt: new Date(Date.now() - offset).toISOString() })
}

type Input = Record<string, unknown>
async function propose(action: string, args: Input) {
  return mcp(request('admin-mcp', {
    jsonrpc: '2.0', method: 'tools/call', id: 21, params: { name: 'admin.form.payment.' + action, arguments: args },
  }))
}

async function inspected(action: string, args: Input) {
  const response = await propose(action, args)
  expect(response.status).toBe(200)
  const { result: { structuredContent: prepared } } = await response.json()
  expect(prepared.state).toBe('awaiting_human')
  expect(prepared).not.toHaveProperty('challenge')
  expect(prepared).not.toHaveProperty('snapshot')
  expect(JSON.stringify(prepared)).not.toContain(payer.creditorName)
  const draft = { name: 'admin.form.payment.' + action, arguments: args, ticket: prepared.ticket }
  const check = await review(request('operator-review', { ...draft, inspect: true }))
  expect(check.status).toBe(200)
  const proof = await check.json()
  expect(proof.snapshot.fields).toEqual(args)
  expect(proof.snapshot.evidence).toMatchObject({
    submission: 'BLOCKED', rail: args.rail, amount: args.amount, currency: action === 'domestic' ? 'CZK' : 'EUR',
    verificationOfPayee: action === 'domestic' ? 'DOMESTIC' : 'match',
  })
  expect(orderCalls()).toHaveLength(0)
  return { requestId: prepared.requestId, commit: { ...draft, confirmed: true, confirmation: args.amount, challenge: proof.challenge } }
}

describe('staff payment instructions: live evidence, native review and authority', () => {
  it.each([
    ['domestic-standard', 'CZK'], ['domestic-instant', 'CZK'], ['sepa', 'EUR'], ['sct-inst', 'EUR'],
  ])('only checks %s arithmetic and scheme, with no service call', async (rail, currency) => {
    const response = await propose('review', { rail, amount: '1.50' })
    expect(response.status).toBe(200)
    const result = (await response.json()).result.structuredContent
    expect(result).toMatchObject({ state: 'read', result: { rail, amount: '1.50', currency, status: 'AMOUNT_CHECKED' } })
    expect(upstream).not.toHaveBeenCalled()
  })

  it('rejects smuggled authority, ambiguous amounts, incorrect bank checksums and invented VoP', async () => {
    for (const extra of [{ approvalId: id }, { idempotencyKey: id }, { initiationOrigin: {} }, { actor: 'checker' },
      { confirmed: true }, { amount: '1e10' }, { amount: '1.345' }, { amount: '0' }, { amount: '2500000.01' },
      { creditorAccountNumber: '20' }, { debtorBankCode: '8' }, { creditorName: 'a\u202eb' },
      { rail: 'sepa' }, { currency: 'EUR' }, { priority: 'URGENT' }]) {
      expect((await propose('domestic', { ...local, ...extra })).status).toBe(400)
    }
    for (const extra of [{ creditorIban: 'GB82INVALID' }, { creditorIban: euro.debtorIban },
      { vop: 'match' }, { signingCredential: 'forbidden' }, { exempt: true }, { SCA: false }]) {
      expect((await propose('sepa', { ...euro, ...extra })).status).toBe(400)
    }
    expect(upstream).not.toHaveBeenCalled()
  })

  const pending = {
    approvalId: id, orderDigest: 'a'.repeat(64), released: false, action: 'operator.domestic-payment.create', state: 'PENDING',
  }

  it.each([
    ['domestic', local], ['domestic', { ...local, rail: 'domestic-instant' }],
    ['sepa', euro], ['sepa', { ...euro, rail: 'sepa' }],
  ] as const)('parks %s only after human review and never calls the execution route', async (action, args) => {
    const target = action === 'domestic' ? pending.action : 'operator.sepaPayment.create'
    if (action === 'sepa') {
      upstream.mockResolvedValueOnce(evidence('match', 1000)).mockResolvedValueOnce(evidence('match', 500))
        .mockResolvedValueOnce(evidence('match'))
    }
    const { commit, requestId } = await inspected(action, args)
    upstream.mockResolvedValueOnce(Response.json({ ...pending, action: target }, { status: 202 }))
    const result = await review(request('operator-review', commit))
    expect(result.status).toBe(200)
    expect(await result.json()).toMatchObject({ state: 'accepted', result: { ...pending, action: target } })
    expect((await review(request('operator-review', commit))).status).toBe(409)
    expect(orderCalls()).toHaveLength(0)
    expect(upstream).toHaveBeenCalledTimes(action === 'sepa' ? 4 : 1)
    const [url, options] = upstream.mock.calls.at(-1)!
    expect(new URL(String(url)).pathname).toBe('/api/v1/' + action + '-payments/operator-proposals')
    expect(new Headers(options?.headers).get('idempotency-key')).toBe(requestId)
    expect(options?.method).toBe('POST')
    const { rail, ...expected } = args
    expect(JSON.parse(String(options?.body))).toEqual({
      ...expected, ...(action === 'domestic' ? { currency: 'CZK', priority: rail === 'domestic-instant' ? 'INSTANT' : 'STANDARD' }
        : { currency: 'EUR', type: rail === 'sct-inst' ? 'SCT_INST' : 'SCT' }),
    })
  })

  it.each([{ released: true }, { state: 'APPROVED' }, { state: 'ACCEPTED' }, { approvalId: 'private' },
    { action: 'operator.sepaPayment.create' }, { orderDigest: null }])('refuses a non-pending maker receipt %j', async patch => {
    const { commit } = await inspected('domestic', local)
    upstream.mockResolvedValueOnce(Response.json({ ...pending, ...patch }, { status: 202 }))
    expect((await review(request('operator-review', commit))).status).toBe(502)
    expect(upstream).toHaveBeenCalledTimes(1)
    expect(orderCalls()).toHaveLength(0)
  })

  it.each([
    ['domestic-payment', 'operator.domestic-payment.create', 'admin.approvals.paymentDomesticDecision'],
    ['sepa-payment', 'operator.sepaPayment.create', 'admin.approvals.paymentSepaDecision'],
  ])('links only the eligible checker in the %s queue, without copying private order fields or a vote', async (domain, action, name) => {
    const native = approvalActions.find(tool => tool.name === 'admin.approvals.nativeReview')!
    const ctx = {
      userId: staffId, requestId: crypto.randomUUID(), signal: new AbortController().signal,
      request: request('admin-mcp', {}), roles: ['ROLE_OPERATOR', 'ROLE_PAYMENTS'],
    }
    const row = { id, domain, action, resourceId: null, maker: 'independent-maker', proposedAt: new Date().toISOString() }
    const sources = Object.fromEntries(APPROVAL_DOMAINS.map(item => [item, 'ok']))
    const lookup = (item: object) => vi.mocked(pendingApprovals).mockResolvedValueOnce(Response.json({ sources, items: [item] }) as never)
    lookup(row)
    const result = await native.execute({ id, domain }, ctx)
    expect(result.status).toBe(200)
    const live = await result.json()
    expect(live.decisions).toEqual([{ name, fields: { approvalId: id }, binding: expect.any(String) }])
    expect(live).not.toHaveProperty('maker')
    expect(live).not.toHaveProperty('summary')
    lookup(row)
    expect(await (await native.execute({ id, domain }, { ...ctx, roles: ['ROLE_OPERATOR'] })).json()).toMatchObject({ decisions: [] })
    lookup({ ...row, maker: 'checker' })
    expect((await native.execute({ id, domain }, ctx)).status).toBe(403)
    lookup({ ...row, action: domain === 'sepa-payment' ? pending.action : 'operator.sepaPayment.create' })
    expect(await (await native.execute({ id, domain }, ctx)).json()).toMatchObject({ decisions: [] })
    expect(upstream).not.toHaveBeenCalled()
  })

  it.each([true, false])('allows a different eligible person to record one unsigned decision %s', async approve => {
    const user = { id: staffId, accessToken: crypto.randomUUID(), roles: ['ROLE_OPERATOR', 'ROLE_PAYMENTS'],
      acr: STEP_UP_ACR, authTime: Math.floor(Date.now() / 1000) }
    vi.mocked(auth).mockImplementation((async () => ({ user })) as never)
    vi.mocked(operatorCeiling).mockResolvedValue({ id: crypto.randomUUID(), roles: user.roles })
    const name = 'admin.approvals.paymentDomesticDecision'
    const args = { ...local, approvalId: id, approve }
    const summary = { ...pending, state: approve ? 'AWAITING_SIGNATURE' : 'REJECTED' }
    for (let i = 0; i < 3; i++) upstream.mockResolvedValueOnce(Response.json(pending))
    upstream.mockResolvedValueOnce(Response.json(summary))
    const result = await mcp(request('admin-mcp', {
      jsonrpc: '2.0', method: 'tools/call', id: 21, params: { name, arguments: args },
    }))
    expect(result.status).toBe(200)
    const prepared = (await result.json()).result.structuredContent
    expect(prepared).not.toHaveProperty('challenge')
    const draft = { name, arguments: args, ticket: prepared.ticket }
    const displayed = await review(request('operator-review', { ...draft, inspect: true }))
    const proof = await displayed.json()
    expect(proof.snapshot.evidence).toMatchObject({ ...pending, approve, amount: args.amount })
    expect(proof.snapshot.fields).toEqual(args)
    const resultOfReview = await review(request('operator-review', {
      ...draft, confirmed: true, confirmation: args.amount, challenge: proof.challenge,
    }))
    expect(await resultOfReview.json()).toMatchObject({ state: 'completed', result: summary })
    expect(upstream.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
    const [url, options] = upstream.mock.calls.at(-1)!
    expect(new Headers(options?.headers).get('idempotency-key')).toBe(prepared.requestId)
    expect(new URL(String(url)).pathname).toBe('/api/v1/domestic-payments/operator-proposals/' + id + '/decision')
    const { rail, ...expected } = local
    expect(rail).toBe('domestic-standard')
    expect(JSON.parse(String(options?.body))).toEqual({ approve, order: { ...expected, priority: 'STANDARD', currency: 'CZK' } })
    expect(orderCalls()).toHaveLength(0)
  })

  it('requires the amount to be typed again on the human surface before disposition', async () => {
    const { commit } = await inspected('domestic', local)
    const { confirmation, ...unchecked } = commit
    expect(confirmation).toBe(local.amount)
    expect((await review(request('operator-review', unchecked))).status).toBe(403)
    expect((await review(request('operator-review', { ...commit, confirmation: '12.3' }))).status).toBe(403)
    expect((await review(request('operator-review', { ...commit, confirmation: '120.30' }))).status).toBe(403)
    expect((await propose('domestic', { ...local, confirmation })).status).toBe(400)
    expect(upstream).not.toHaveBeenCalled()
  })

  it('refuses a staff session whose fresh step-up expired between inspection and submission', async () => {
    const { commit } = await inspected('domestic', local)
    const user = { id: staffId, roles: ['ROLE_OPERATOR'], accessToken: crypto.randomUUID(), acr: STEP_UP_ACR, authTime: 1 }
    vi.mocked(auth).mockImplementation((async () => ({ user })) as never)
    expect((await review(request('operator-review', commit))).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
  })

  it('coalesces repeated preparations and rejects an edited amount or a model decision', async () => {
    const { commit } = await inspected('domestic', local)
    const again = (await (await propose('domestic', local)).json()).result.structuredContent
    expect(again.ticket).toBe(commit.ticket)
    expect((await propose('domestic', { ...local, confirmed: true, challenge: commit.challenge, ticket: commit.ticket })).ok).toBe(false)
    expect((await review(request('operator-review', { ...commit, arguments: { ...local, amount: '1.01' } }))).status).toBe(409)
    expect(upstream).not.toHaveBeenCalled()
  })

  it('checks the live name verdict again and denies a changed payee match', async () => {
    upstream.mockResolvedValueOnce(evidence()).mockResolvedValueOnce(evidence()).mockResolvedValueOnce(evidence('no_match'))
    const { commit } = await inspected('sepa', euro)
    expect((await review(request('operator-review', commit))).status).toBe(409)
    expect(orderCalls()).toHaveLength(0)
  })

  it('refuses invalid VoP evidence or a denied VoP lookup', async () => {
    for (const verdict of [evidence('no_match'), Response.json({ status: 'match' }), Response.json({ reason: 'sensitive' }, { status: 403 })]) {
      upstream.mockResolvedValueOnce(verdict)
      const response = await propose('sepa', euro)
      expect(response.ok).toBe(false)
      expect(await response.text()).not.toContain('sensitive')
    }
    expect(orderCalls()).toHaveLength(0)
  })
})
