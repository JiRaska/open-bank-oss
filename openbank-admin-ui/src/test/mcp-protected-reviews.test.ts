// SPDX-License-Identifier: Apache-2.0
// @vitest-environment node
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { ROLES } from '@/lib/auth/roles'
import { protectedReviews } from '@/lib/agent/actions/protectedReviews'
import { checkedArguments } from '@/lib/agent/actions/schema'
import type { ActionContext } from '@/lib/agent/actions/contract'

const session = vi.hoisted(() => ({ user: { id: 'staff-id', roles: ['ROLE_OPERATOR', 'ROLE_LEGAL_APPROVER'], accessToken: 'staff-token' } }))
vi.mock('@/auth', () => ({ auth: async () => session }))
vi.mock('@/lib/auth/principal', () => ({ principalNameFromToken: () => 'checker' }))

const upstream = vi.fn<typeof fetch>()
const id = 'a4d93145-fecc-421e-87a2-0123456789ab'
const partyId = 'c1427f99-6ae5-4db4-b59c-0123456789ab'
const key = '2aa6b818-e534-4620-8011-0123456789ab'
const proposal = protectedReviews.find(action => action.name.endsWith('protectedDecision'))!
const withdrawal = protectedReviews.find(action => action.name.endsWith('withdrawalDecision'))!
const fields = { requestId: id, approve: true }
const context: ActionContext = {
  userId: session.user.id, roles: [ROLES.OPERATOR, ROLES.LEGAL_APPROVER], requestId: key,
  signal: new AbortController().signal,
  request: new NextRequest('https://admin.test/api/agent/operator-review', {
    method: 'POST', headers: { 'sec-fetch-site': 'same-origin', authorization: 'untrusted', 'idempotency-key': id },
  }),
}
const pending = {
  id, partyId, status: 'PENDING_APPROVAL', requestedOn: '2026-01-02', dueBy: '2026-01-10', operationalDueBy: '2026-01-09',
  courtNoticeRecordedBy: 'recorder', courtNoticeVerification: 'VERIFIED', courtNoticeLate: false, establishedLate: false,
  courtNoticeReference: 'NOTICE-1', courtNoticeReceivedOn: '2026-01-03', courtNoticeSourceMessageId: 'message-1',
  courtNoticePayerAccount: 'sensitive-reference', proposedBy: 'proposer', approvedBy: null, withdrawalPending: false,
}
const requested = {
  ...pending, withdrawalPending: true, withdrawalRequestedBy: 'recorder-2',
  withdrawalReason: 'Signed request', withdrawalDocumentReference: 'DOC-1',
}
function replies(...rows: object[]) {
  for (const row of rows) upstream.mockResolvedValueOnce(Response.json(row))
}
beforeEach(() => {
  upstream.mockReset()
  vi.stubGlobal('fetch', upstream)
  vi.stubEnv('ACCOUNT_SERVICE_URL', 'https://account.test')
})
afterEach(() => { vi.unstubAllGlobals(); vi.unstubAllEnvs() })

describe('Protected account independent disposition', () => {
  it.each([proposal, withdrawal])('requires human-only confirmation of the live document for $name', async action => {
    expect(action.retypeEvidence).toBe('evidenceReference')
    expect(checkedArguments(action, { ...fields, evidenceReference: 'NOTICE-1' })).toBe(false)
    expect(checkedArguments(action, { ...fields, confirmation: 'DOC-1' })).toBe(false)
    const signed = action === withdrawal
    const row = signed ? requested : pending
    const field = signed ? 'withdrawalDocumentReference' : 'courtNoticeReference'
    replies(row, { ...row, [field]: 'REPLACED' })
    const reviewed = await (await action.review!(fields, context)).json()
    expect(reviewed.evidenceReference).toBe(signed ? 'DOC-1' : 'NOTICE-1')
    expect((await action.execute(fields, { ...context, reviewed })).status).toBe(409)
    expect(upstream).toHaveBeenCalledTimes(2)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it.each(['', ' REF', 'REF ', 'REF\n1', 'REF\u202e1', 'X'.repeat(129)])(
    'blocks an ambiguous or unconfirmable reference %j for both evidence sources', async invalid => {
      replies({ ...pending, courtNoticeReference: invalid }, { ...requested, withdrawalDocumentReference: invalid })
      expect((await proposal.review!(fields, context)).status).toBe(409)
      expect((await withdrawal.review!(fields, context)).status).toBe(409)
      expect(upstream).toHaveBeenCalledTimes(2)
    })

  it('reserves the decision for staff with the legal approval role and does not accept a caller-supplied identity', async () => {
    expect(checkedArguments(proposal, { ...fields, approvedBy: 'checker' })).toBe(false)
    expect(proposal.validate!({ ...fields, approve: false })).toBe(false)
    expect(proposal.validate!({ ...fields, reason: 'unexpected' })).toBe(false)
    expect((await proposal.review!(fields, { ...context, roles: [ROLES.OPERATOR] })).status).toBe(403)
    expect((await proposal.review!(fields, { ...context, userId: 'another' })).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
  })

  it.each([
    { proposedBy: 'checker' }, { courtNoticeRecordedBy: 'CHECKER' }, { courtNoticeRecordedBy: 'staff-id' },
    { proposedBy: 'recorder' }, { proposedBy: null }, { courtNoticeVerification: 'UNVERIFIED' },
    { courtNoticeSourceMessageId: null }, { withdrawalPending: true }, { status: 'OPENING', approvedBy: 'checker' },
  ])('blocks opening for incomplete evidence or a conflicting approver %j', async patch => {
    replies({ ...pending, ...patch })
    expect((await proposal.review!(fields, context)).ok).toBe(false)
    expect(upstream).toHaveBeenCalledTimes(1)
  })

  it('binds even masked accounts to the human disposition and refuses a changed reference', async () => {
    replies(pending, { ...pending, courtNoticePayerAccount: 'updated-reference' })
    const reviewed = await (await proposal.review!(fields, context)).json()
    expect(reviewed).toMatchObject({ maker: 'proposer', evidenceReference: 'NOTICE-1', requiresDocumentReview: true })
    expect(JSON.stringify(reviewed)).not.toContain('sensitive-reference')
    expect((await proposal.execute(fields, { ...context, reviewed })).status).toBe(409)
    expect(upstream).toHaveBeenCalledTimes(2)
  })

  it.each([
    [true, 'proposal/approve', { status: 'ESTABLISHED', approvedBy: 'checker', accountId: key }],
    [false, 'proposal/reject', { status: 'READY', proposedBy: null, lastRejectionBy: 'checker', lastRejectionReason: 'Check the notice' }],
  ] as const)('records %s through the existing legal handler with the server request key', async (approve, suffix, updated) => {
    const input = approve ? fields : { ...fields, approve, reason: 'Check the notice' }
    replies(pending, pending, { ...pending, ...updated })
    const reviewed = await (await proposal.review!(input, context)).json()
    const result = await proposal.execute(input, { ...context, reviewed })
    expect(await result.json()).toEqual({ id, status: updated.status, withdrawalPending: false })
    const [url, options] = upstream.mock.calls[2]
    expect(String(url)).toBe('https://account.test/api/v1/protected-account-requests/' + id + '/' + suffix)
    expect(new Headers(options?.headers).get('authorization')).toBe('Bearer staff-token')
    expect(new Headers(options?.headers).get('idempotency-key')).toBe(key)
    if (!approve) expect(JSON.parse(String(options?.body))).toEqual({ reason: 'Check the notice' })
  })

  it.each([true, false])('records an independent withdrawal decision (%s) and checks the resulting state', async approve => {
    const input = { ...fields, approve }
    const updated = approve ? { status: 'WITHDRAWN', withdrawalConfirmedBy: 'checker' } : { withdrawalRequestedBy: null }
    replies(requested, requested, { ...requested, ...updated, withdrawalPending: false })
    const reviewed = await (await withdrawal.review!(input, context)).json()
    expect(reviewed).toMatchObject({ maker: 'recorder-2', evidenceReference: 'DOC-1' })
    const response = await withdrawal.execute(input, { ...context, reviewed })
    expect(await response.json()).toEqual({ id, status: approve ? 'WITHDRAWN' : pending.status, withdrawalPending: false })
    expect(String(upstream.mock.calls[2][0])).toContain(approve ? '/withdrawal/confirm' : '/withdrawal/decline')
  })

  it.each([{ proposedBy: 'checker' }, { courtNoticeRecordedBy: 'checker' }, { withdrawalRequestedBy: 'checker' },
    { withdrawalRequestedBy: null }, { withdrawalDocumentReference: null }, { withdrawalReason: null }])(
    'blocks all withdrawal maker roles and incomplete evidence %j', async change => {
      replies({ ...requested, ...change })
      expect((await withdrawal.review!(fields, context)).ok).toBe(false)
      expect(upstream).toHaveBeenCalledOnce()
    })
})
