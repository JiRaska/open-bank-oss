// SPDX-License-Identifier: Apache-2.0
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { auth } from '@/auth'
import { identityActions } from '@/lib/agent/actions/identity'
import { checkedArguments } from '@/lib/agent/actions/schema'

vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth: vi.fn() }))

const caseId = '11111111-1111-4111-8111-111111111111'
const candidate = '22222222-2222-4222-8222-222222222222'
const firstAt = '2026-04-04T10:12:34.120Z'
const ctx = {
  userId: 'staff-id', roles: ['ROLE_OPERATOR'], signal: new AbortController().signal,
  request: new NextRequest('https://example.test/api/agent/mcp'), requestId: '33333333-3333-4333-8333-333333333333',
}
const accessToken = 'test.' + Buffer.from(JSON.stringify({ preferred_username: 'checker', sub: ctx.userId })).toString('base64url') + '.test'
const user = { id: ctx.userId, accessToken, roles: ctx.roles }
const opened = {
  id: caseId, status: 'OPEN', trigger: 'NAMESAKE_CANDIDATE', updatedAt: firstAt, candidatePartyIds: [candidate],
  applicant: { givenName: 'Sensitive', familyName: 'Sample', birthdate: '1997-01-02', nationalities: ['CZ'] }, firstNotes: 'Private',
}
const proposal = { caseId, verdict: 'LINK_TO_EXISTING', linkPartyId: candidate }
const awaiting = {
  ...opened, status: 'AWAITING_SECOND_APPROVAL', firstApprover: 'maker', firstAt,
  firstVerdict: proposal.verdict, firstLinkPartyId: candidate,
}
const confirm = { ...proposal, firstAt }
const comms = { ...ctx, roles: ['ROLE_ADMIN'] }
const pending = {
  id: caseId, status: 'PENDING', action: 'commstyle.publish', resourceId: candidate, makerId: 'maker',
  createdAt: firstAt, summary: 'Publish immutable style version 3', decidedBy: null,
}
const decision = { approvalId: caseId, approve: true }
const upstream = vi.fn<typeof fetch>()
function reply(...values: unknown[]) {
  for (const value of values) upstream.mockResolvedValueOnce(Response.json(value))
}
function action(suffix: string) {
  const found = identityActions.find(row => row.name === 'admin.approvals.' + suffix)
  if (!found) throw new Error(suffix)
  return found
}

beforeEach(() => {
  vi.mocked(auth).mockResolvedValue({ user } as never)
  vi.stubGlobal('fetch', upstream.mockReset())
})
afterEach(() => vi.unstubAllGlobals())

describe('identity verification', () => {
  const first = action('identityPropose')
  const second = action('identityConfirm')
  const reopen = action('identityReopen')

  it('limits the case list to active references and timestamps', async () => {
    reply([opened, { ...opened, id: candidate, status: 'DECIDED' }])
    const response = await action('identityCases').execute({}, ctx)
    expect(await response.json()).toEqual({ cases: [{ id: caseId, trigger: opened.trigger, status: 'OPEN', updatedAt: firstAt }] })
  })

  it('binds only a valid candidate to a link and rejects forged actor, verdict and status fields', () => {
    expect(first.validate!(proposal)).toBe(true)
    expect(first.validate!({ ...proposal, verdict: 'REJECT' })).toBe(false)
    expect(first.validate!({ verdict: proposal.verdict })).toBe(false)
    expect(checkedArguments(first, { ...proposal, firstApprover: 'maker' })).toBe(false)
    expect(checkedArguments(first, { ...proposal, verdict: 'MERGE' })).toBe(false)
    expect(checkedArguments(second, { ...confirm, status: 'OPEN' })).toBe(false)
    expect(checkedArguments(second, proposal)).toBe(false)
  })

  it('requires an open case, a selected candidate and a human review, then records exactly one first vote', async () => {
    reply(awaiting, { ...opened, candidatePartyIds: [] }, opened, opened, { ...awaiting, firstApprover: 'checker' })
    expect((await first.review!(proposal, ctx)).status).toBe(409)
    expect((await first.review!(proposal, ctx)).status).toBe(409)
    const preview = await first.review!(proposal, ctx)
    const reviewed = await preview.json()
    expect(reviewed).toMatchObject({ status: 'OPEN', candidates: [candidate] })
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
    const result = await first.execute(proposal, { ...ctx, reviewed })
    expect(await result.json()).toEqual({ id: caseId, status: awaiting.status, updatedAt: firstAt, firstAt, trigger: opened.trigger })
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/parties/cases/' + caseId + '/decision'),
      expect.objectContaining({ method: 'POST', body: JSON.stringify({ verdict: proposal.verdict, linkPartyId: candidate, notes: null }) }))
  })

  it.each([{ firstApprover: 'checker' }, { firstApprover: ctx.userId }])('refuses the same operator %o', async change => {
    reply({ ...awaiting, ...change })
    expect((await second.review!(confirm, ctx)).status).toBe(403)
    expect(upstream).toHaveBeenCalledTimes(1)
  })

  it.each([
    { firstAt: 'changed' }, { firstVerdict: 'REJECT' }, { firstLinkPartyId: caseId }, { status: 'DECIDED' }, { id: candidate },
  ])('refuses a stale or different first vote %o', async change => {
    reply({ ...awaiting, ...change })
    expect((await second.review!(confirm, ctx)).status).toBe(409)
    expect(upstream).toHaveBeenCalledTimes(1)
  })

  it('confirms independently and keeps the applicant and free-text notes in the native console', async () => {
    reply(awaiting, awaiting, { ...awaiting, status: 'DECIDED', secondApprover: 'checker', finalVerdict: confirm.verdict, finalLinkPartyId: candidate })
    const review = await second.review!(confirm, ctx)
    const reviewed = await review.json()
    expect(JSON.stringify(reviewed)).not.toMatch(/Sensitive|Private/)
    const result = await second.execute(confirm, { ...ctx, reviewed })
    expect((await result.json()).status).toBe('DECIDED')
  })

  it.each([{ firstApprover: 'other-maker' }, { firstVerdict: 'REJECT' }, { firstLinkPartyId: caseId }])(
    'rejects a receipt that changes the independently reviewed first vote %o', async change => {
      reply(awaiting, awaiting, {
        ...awaiting, status: 'DECIDED', secondApprover: 'checker', finalVerdict: confirm.verdict,
        finalLinkPartyId: candidate, ...change,
      })
      const reviewed = await (await second.review!(confirm, ctx)).json()
      expect((await second.execute(confirm, { ...ctx, reviewed })).status).toBe(502)
    })

  it.each([{ applicant: { ...opened.applicant, givenName: 'Changed' } }, { firstNotes: 'Corrected evidence' }])(
    'invalidates human review when the case evidence changes under the same timestamp %o', async change => {
      reply(awaiting, { ...awaiting, ...change })
      const reviewed = await (await second.review!(confirm, ctx)).json()
      expect((await second.execute(confirm, { ...ctx, reviewed })).status).toBe(409)
      expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
    })

  it('reopens only the live first vote and sends no operator override', async () => {
    reply(opened, awaiting, awaiting, opened)
    const args = { caseId, firstAt }
    expect((await reopen.review!(args, ctx)).status).toBe(409)
    const reviewed = await (await reopen.review!(args, ctx)).json()
    expect((await reopen.execute(args, { ...ctx, reviewed })).status).toBe(200)
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/parties/cases/' + caseId + '/reopen'),
      expect.objectContaining({ method: 'POST', body: undefined }))
  })
})

describe('communication approval', () => {
  const decide = action('communicationDecide')
  beforeEach(() => vi.mocked(auth).mockResolvedValue({ user: { ...user, roles: comms.roles } } as never))

  it('requires the current style checker role even when the session was eligible before prepare', async () => {
    vi.mocked(auth).mockResolvedValue({ user } as never)
    expect((await decide.review!(decision, comms)).status).toBe(403)
    expect((await decide.execute(decision, comms)).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
  })

  it.each([{ makerId: 'checker' }, { makerId: ctx.userId }, { makerId: null }, { status: 'APPROVED' },
    { action: 'other.publish' }, { createdAt: 'invalid' }, { summary: null }, { expired: true }, { resourceId: null }])(
    'blocks self approval, stale or incomplete evidence %o', async change => {
      reply([{ ...pending, ...change }])
      expect((await decide.review!(decision, comms)).ok).toBe(false)
      expect(upstream).toHaveBeenCalledTimes(1)
    })

  it.each([{ makerId: 'checker' }, { summary: 'Different draft' }, { resourceId: caseId }])(
    'blocks a different live maker or publication binding at disposition %o', async change => {
      reply([pending], [{ ...pending, ...change }])
      const reviewed = await (await decide.review!(decision, comms)).json()
      expect((await decide.execute(decision, { ...comms, reviewed })).ok).toBe(false)
      expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
    })

  it.each([true, false])('records one independent decision (%s) and leaves publication to the maker', async approve => {
    const status = approve ? 'APPROVED' : 'REJECTED'
    const args = { ...decision, approve }
    reply([pending], [pending], [pending], { ...pending, decidedBy: 'checker', status })
    expect(await (await action('communicationPending').execute({}, comms)).json())
      .toEqual({ approvals: [{ id: caseId, action: pending.action, createdAt: firstAt }] })
    const preview = await decide.review!(args, comms)
    const reviewed = await preview.json()
    expect(reviewed).toMatchObject({ resourceId: candidate, summary: pending.summary })
    expect(await (await decide.execute(args, { ...comms, reviewed })).json()).toEqual({ id: caseId, status, published: false })
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/communications/approvals/' + caseId),
      expect.objectContaining({ method: 'PATCH', body: JSON.stringify({ approve }) }))
    expect(upstream).toHaveBeenCalledTimes(4)
  })
})
