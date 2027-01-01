// SPDX-License-Identifier: Apache-2.0
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { auth } from '@/auth'
import { ROLES } from '@/lib/auth/roles'
import { dealActionUrl } from '@/components/treasury/api'
import { treasuryDecision as treasury } from '@/lib/agent/actions/treasuryReviews'
import { delegationDecision as lifecycle, delegationDecisionEnabled } from '@/lib/agent/actions/delegationDecision'
import type { ActionContext, OperatorAction } from '@/lib/agent/actions/contract'

vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth: vi.fn() }))
vi.mock('@/lib/auth/principal', () => ({ principalNameFromToken: () => 'checker' }))
const id = '1c2bc3f7-e82d-401b-8b12-e6255ae862d5'
const requestId = 'c22f424d-b3ae-423f-b268-c9e152dc7136'
const at = '2026-03-16T13:00:00Z'
const context: ActionContext = {
  userId: 'human-123', signal: new AbortController().signal, requestId,
  roles: [ROLES.OPERATOR, ROLES.TREASURY_APPROVER], request: new NextRequest('https://example.test/'),
}
const staff = { id: context.userId, roles: context.roles, accessToken: 'staff-token' }
const transition = { from: 'DRAFT', to: 'PENDING_APPROVAL', actor: 'submitter', actorType: 'HUMAN', at, note: null }
const pending = {
  dealId: id, reviewRevision: '18', product: 'MM_PLACEMENT', counterpartyId: 'SIMBK-A', currency: 'CZK',
  principal: '10000', rate: '3.10', dayCount: 'ACT/360', days: 30, interest: '25.83', tradeDate: '2026-03-16',
  valueDate: '2026-03-16', maturityDate: '2026-04-15', state: 'PENDING_APPROVAL',
  createdBy: 'creator', createdByType: 'HUMAN', submittedBy: 'submitter', approvedBy: null, rationale: null,
  createdAt: at, updatedAt: at, limitCheck: null, limitOverride: null, history: [transition], journals: [],
}
const terms = { id, approve: true }
const rejected = { id, approve: false, reason: 'Unconfirmed fixing' }
const vote = { ...transition, actor: 'checker', from: 'PENDING_APPROVAL' }
const booked = {
  ...pending, reviewRevision: '19', state: 'BOOKED', approvedBy: 'checker',
  history: [transition, { ...vote, to: 'BOOKED' }],
}
const returned = {
  ...pending, reviewRevision: '19', state: 'DRAFT', submittedBy: null,
  history: [transition, { ...vote, to: 'DRAFT', note: 'rejected: ' + rejected.reason }],
}
const on = { mutationsEnabled: true, reviewedDecision: true }
const proposal = {
  id, delegationId: requestId, operation: 'SUSPEND', proposedBy: 'maker', proposedAt: at, state: 'PROPOSED',
  makerVerified: true, expectedLifecycleRevision: 8, requestedReason: 'Downgrade grant', decidedBy: null, decidedAt: null, executedAt: null,
}
const choice = { approvalId: id, approve: true, reason: 'Verified exact mandate' }
const receipt = {
  ...proposal, state: 'EXECUTED', decidedBy: 'checker', decidedAt: at, decisionReason: choice.reason, executedAt: at,
}

const upstream = vi.fn()
function replies(...data: unknown[]) {
  for (const value of data) upstream.mockResolvedValueOnce(Response.json(value))
}
async function inspect(action: OperatorAction, args: Record<string, unknown>) {
  const snapshot = await action.review!(args, context)
  expect(snapshot.status).toBe(200)
  return { ...context, reviewed: await snapshot.json() }
}
beforeEach(() => {
  vi.mocked(auth).mockResolvedValue({ user: staff } as never)
  vi.stubGlobal('fetch', upstream.mockReset())
})
afterEach(() => vi.unstubAllGlobals())

describe('explicit treasury review', () => {
  it('uses the reviewed revision only for native dispositions', () => {
    expect(dealActionUrl(id, 'approve', '18')).toContain('/approve?reviewRevision=18')
    expect(dealActionUrl(id, 'reject', '18')).toContain('/reject?reviewRevision=18')
    expect(dealActionUrl(id, 'settle', '18')).not.toContain('reviewRevision')
    expect(dealActionUrl(id, 'approve')).not.toContain('reviewRevision')
  })

  it.each([[terms, booked], [rejected, returned]] as const)('binds %# to the reviewed row and verifies its receipt', async (args, receipt) => {
    replies(pending, pending, receipt)
    const snapshot = await inspect(treasury, args)
    expect(snapshot.reviewed).toMatchObject({ reviewRevision: '18', submittedBy: 'submitter', maker: 'submitter' })
    const response = await treasury.execute(args, snapshot)
    expect(await response.json()).toEqual({ id, state: receipt.state, reviewRevision: '19' })
    expect(upstream).toHaveBeenCalledTimes(3)
    const [url, options] = upstream.mock.calls[2]
    expect(String(url)).toContain('/deals/' + id + (args.approve ? '/approve' : '/reject') + '?reviewRevision=18')
    expect(options.method).toBe('POST')
    expect(options.headers.get('Idempotency-Key')).toBe(requestId)
    expect(options.body).toBe(args.approve ? undefined : JSON.stringify({ reason: rejected.reason }))
  })

  it.each([
    { reviewRevision: undefined }, { createdBy: 'checker' }, { submittedBy: context.userId },
    { state: 'BOOKED' }, { reviewRevision: '12/approve' }, { updatedAt: '' }, { dealId: requestId },
    { history: [{ ...transition, from: 'DRAFT', to: 'DRAFT', actor: 'checker' }, transition] },
    { limitOverride: { by: 'checker', reason: 'overrider', at, coversExposureUpTo: 10, limitAtOverride: 8 } },
  ])('refuses incomplete, non-independent or mismatched pending deals %j', async patch => {
    replies({ ...pending, ...patch })
    expect((await treasury.review!(terms, context)).ok).toBe(false)
    expect(upstream).toHaveBeenCalledOnce()
  })

  it('re-reads changes to terms and refuses old versions or unexpected receipts without retry', async () => {
    replies(pending, { ...pending, principal: '10001' }, pending, { ...booked, approvedBy: 'other' })
    const ticket = await inspect(treasury, terms)
    expect((await treasury.execute(terms, ticket)).status).toBe(409)
    expect(upstream).toHaveBeenCalledTimes(2)
    expect((await treasury.execute(terms, ticket)).status).toBe(502)
    expect(upstream).toHaveBeenCalledTimes(4)
  })

  it('denies a general admin lacking the desk checker role, self-assignment and missing rationale', async () => {
    expect(treasury.allowed!([ROLES.ADMIN])).toBe(false)
    expect(treasury.validate!({ ...terms, actor: 'other' })).toBe(false)
    expect(treasury.validate!({ ...terms, approve: false })).toBe(false)
    expect(treasury.validate!({ ...terms, reason: 'unexpected' })).toBe(false)
    expect((await treasury.review!(terms, { ...context, roles: [ROLES.ADMIN] })).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
  })
})

describe('dormant bank lifecycle disposition', () => {
  it.each([null, {}, { mutationsEnabled: true }, { ...on, mutationsEnabled: false }, { ...on, reviewedDecision: false }])(
    'keeps grants unchanged without a live reviewed opt-in %j', async info => {
      replies(info)
      expect((await lifecycle.review!(choice, context)).status).toBe(403)
      expect(upstream.mock.calls.map(([, options]) => options.method)).toEqual(['GET'])
    })

  it('does not infer feature admission on errors, invalid objects or cached permissions', async () => {
    upstream.mockRejectedValueOnce(new Error('missing service'))
    expect(await delegationDecisionEnabled('token', context.signal)).toBe(false)
    expect(await delegationDecisionEnabled('', context.signal)).toBe(false)
    vi.mocked(auth).mockResolvedValueOnce({ user: { ...staff, roles: [] } } as never)
    expect((await lifecycle.review!(choice, context)).status).toBe(403)
    expect(upstream).toHaveBeenCalledOnce()
  })

  it.each([true, false])('pins the authenticated checker and proposal revision for approve=%s', async approve => {
    const args = { ...choice, approve }
    const result = approve ? receipt : { ...receipt, state: 'REJECTED', executedAt: null }
    replies(on, proposal, on, proposal, result)
    const checked = await inspect(lifecycle, args)
    const response = await lifecycle.execute(args, checked)
    expect(await response.json()).toEqual({ approvalId: id, operation: 'SUSPEND', state: result.state })
    const [url, init] = upstream.mock.calls[4]
    expect(String(url)).toContain('/api/v1/delegations/approvals/' + id + '/decision')
    expect(init.method).toBe('POST')
    expect(JSON.parse(init.body)).toEqual({
      approve, reason: choice.reason, reviewed: { proposedBy: 'maker', expectedLifecycleRevision: 8 },
    })
  })

  it.each([{ makerVerified: false }, { makerVerified: undefined }, { proposedBy: 'checker' }, { expectedLifecycleRevision: null }, { operation: 'BULK_REVOKE' },
    { state: 'REJECTED' }, { requestedReason: 'Changed' }, { expectedLifecycleRevision: 9 }, { id: requestId }])(
    'refuses a stale, unbound, client-channel or self-proposed disposition %j', async patch => {
      replies(on, proposal, on, { ...proposal, ...patch })
      const reviewed = await inspect(lifecycle, choice)
      expect((await lifecycle.execute(choice, reviewed)).ok).toBe(false)
      expect(upstream.mock.calls.every(([, options]) => options.method === 'GET')).toBe(true)
    })

  it('rechecks the feature after preparation and rejects unbound actor injection', async () => {
    for (const extra of [{ proposedBy: 'other' }, { approvedBy: 'staff' }, { path: '/x' }, { reason: '   ' }]) {
      expect(lifecycle.validate!({ ...choice, ...extra })).toBe(false)
    }
    replies(on, proposal, { ...on, mutationsEnabled: false })
    const reviewed = await inspect(lifecycle, choice)
    expect((await lifecycle.execute(choice, reviewed)).status).toBe(403)
    expect(upstream).toHaveBeenCalledTimes(3)
  })

  it.each([{ state: 'PROPOSED' }, { decidedBy: 'other' }, { decidedBy: 'maker' }, { delegationId: id },
    { executedAt: null }, { decisionReason: 'different' }, { expectedLifecycleRevision: 3 }])(
    'treats a divergent service receipt as unknown %j', async patch => {
      replies(on, proposal, on, proposal, { ...receipt, ...patch })
      const reviewed = await inspect(lifecycle, choice)
      expect((await lifecycle.execute(choice, reviewed)).status).toBe(502)
      expect(upstream).toHaveBeenCalledTimes(5)
    })
})
