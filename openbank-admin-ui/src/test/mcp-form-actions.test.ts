// SPDX-License-Identifier: Apache-2.0
// @vitest-environment node
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { ROLES } from '@/lib/auth/roles'
import { formActions } from '@/lib/agent/actions/forms'
import { checkedArguments } from '@/lib/agent/actions/schema'
import type { ActionContext } from '@/lib/agent/actions/contract'

const session = vi.hoisted(() => ({ user: { id: 'operator', roles: ['ROLE_OPERATOR'], accessToken: 'test-session' } }))
vi.mock('@/auth', () => ({ auth: async () => session }))

const upstream = vi.fn<typeof fetch>()
const id = 'a4d93145-fecc-421e-87a2-0123456789ab'
const partyId = 'c1427f99-6ae5-4db4-b59c-0123456789ab'
const key = '2aa6b818-e534-4620-8011-0123456789ab'
const item = {
  id, partyId, status: 'READY', requestedOn: '2026-01-02', dueBy: '2026-01-10', operationalDueBy: '2026-01-09',
  courtNoticeRecordedBy: 'another-staff-member', courtNoticeVerification: 'VERIFIED', courtNoticeLate: false,
  withdrawalPending: false, establishedLate: false, courtNoticePayerAccount: 'sensitive-reference',
}

function context(roles: string[] = [ROLES.OPERATOR], site = 'same-origin'): ActionContext {
  session.user.roles = roles
  return {
    request: new NextRequest('https://admin.test/api/agent', {
      method: 'POST', headers: { 'sec-fetch-site': site, 'idempotency-key': id, authorization: 'untrusted' },
    }),
    userId: session.user.id, roles, requestId: key, signal: new AbortController().signal,
  }
}

function action(name: string) {
  const match = formActions.find(tool => tool.name === 'admin.form.' + name)
  if (!match) throw new Error('Missing tool ' + name)
  return match
}

function valid(name: string, args: Record<string, unknown>) {
  const tool = action(name)
  return checkedArguments(tool, args) && (!tool.validate || tool.validate(args))
}

beforeEach(() => {
  upstream.mockReset()
  vi.stubGlobal('fetch', upstream)
  vi.stubEnv('ACCOUNT_SERVICE_URL', 'https://account.test')
})
afterEach(() => {
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

describe('protected-account maker forms', () => {
  const intake = {
    partyId, debtorLegalName: 'Test Ž', requestedOn: '2026-01-02', declaredNoOtherProtectedAccount: true,
  }

  it('requires the declaration and rejects extra authority and invalid dates', () => {
    expect(valid('protected.request', intake)).toBe(true)
    for (const extra of [{ requestedOn: '2026-02-31' }, { approvedBy: id }, { declaredNoOtherProtectedAccount: false }]) {
      expect(valid('protected.request', { ...intake, ...extra })).toBe(false)
    }
  })

  it('uses the existing legal handler with a trusted key and minimizes returned data', async () => {
    upstream.mockResolvedValueOnce(Response.json({ ...item, status: 'AWAITING_COURT_NOTICE' }, { status: 201 }))
    const result = await action('protected.request').execute(intake, context())
    expect(result.status).toBe(201)
    expect(await result.json()).toEqual({ id, status: 'AWAITING_COURT_NOTICE', withdrawalPending: false })
    expect(upstream).toHaveBeenCalledOnce()
    const [url, options] = upstream.mock.calls[0]
    expect(String(url)).toBe('https://account.test/api/v1/protected-account-requests')
    expect(new Headers(options?.headers).get('idempotency-key')).toBe(key)
    expect(new Headers(options?.headers).get('authorization')).toBe('Bearer test-session')
    expect(JSON.parse(String(options?.body))).toEqual(intake)
  })

  it('denies a cross-origin commit or a revoked session role at the BFF', async () => {
    const tool = action('protected.request')
    expect((await tool.execute(intake, context([ROLES.OPERATOR], 'cross-site'))).ok).toBe(false)
    const ctx = context()
    session.user.roles = [ROLES.VIEWER]
    expect((await tool.execute(intake, ctx)).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
  })

  it('blocks the notice recorder, pending withdrawal and missing evidence before proposal', async () => {
    const ctx = context([ROLES.LEGAL_OFFICER])
    const tool = action('protected.propose')
    for (const update of [{ courtNoticeRecordedBy: ctx.userId }, { withdrawalPending: true },
      { courtNoticeRecordedBy: null }, { courtNoticeVerification: 'UNVERIFIED' }]) {
      upstream.mockResolvedValueOnce(Response.json({ ...item, ...update }))
      expect((await tool.review!({ requestId: id }, ctx)).ok).toBe(false)
    }
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('binds changed evidence to a different snapshot without disclosing account details', async () => {
    const ctx = context([ROLES.LEGAL_OFFICER])
    const tool = action('protected.propose')
    upstream.mockResolvedValueOnce(Response.json(item))
      .mockResolvedValueOnce(Response.json({ ...item, courtNoticeReference: 'other-evidence' }))
    const first = await (await tool.review!({ requestId: id }, ctx)).json()
    const second = await (await tool.review!({ requestId: id }, ctx)).json()
    expect(first.revision).toMatch(/^[a-f0-9]{64}$/)
    expect(first.revision).not.toEqual(second.revision)
    expect(JSON.stringify(first)).not.toContain('sensitive-reference')
  })

  it('never sends checker fields or approves the proposal', async () => {
    const ctx = context([ROLES.LEGAL_OFFICER])
    upstream.mockResolvedValueOnce(Response.json({ ...item, status: 'PENDING_APPROVAL' }))
    const response = await action('protected.propose').execute({ requestId: id }, ctx)
    expect(await response.json()).toEqual({ id, status: 'PENDING_APPROVAL', withdrawalPending: false })
    expect(String(upstream.mock.calls[0][0])).toBe('https://account.test/api/v1/protected-account-requests/' + id + '/proposal')
    expect(upstream.mock.calls[0][1]?.body).toBeUndefined()
  })

  it('rejects altered saved court evidence and withdrawals by the proposal maker', async () => {
    const ctx = context([ROLES.LEGAL_INTAKE])
    upstream.mockResolvedValueOnce(Response.json({ ...item, courtNoticeRecordedBy: ctx.userId, courtNoticeVerification: 'UNVERIFIED' }))
      .mockResolvedValueOnce(Response.json({ ...item, proposedBy: ctx.userId }))
    expect((await action('protected.notice').review!({ requestId: id, reference: 'replacement' }, ctx)).ok).toBe(false)
    expect((await action('protected.withdraw').review!({ requestId: id }, ctx)).status).toBe(403)
    expect(valid('protected.withdraw', { requestId: id, reason: 'Signed' })).toBe(false)
  })
})

describe('referral program drafts', () => {
  const draft = { name: 'test-draft', version: 3, rewardAmount: '15.40', currency: 'CZK', qualifyingEvent: 'account.opened' }
  it('rejects invalid amount precision, unsupported events and premature publication', () => {
    expect(valid('referral.draft', draft)).toBe(true)
    for (const extra of [{ rewardAmount: '0' }, { rewardAmount: '0.001' }, { qualifyingEvent: 'anything' },
      { version: 0 }, { name: 'BAD' }, { publish: true }]) expect(valid('referral.draft', { ...draft, ...extra })).toBe(false)
    expect(action('referral.draft').allowed!([ROLES.ADMIN])).toBe(false)
  })
  it('returns a draft reference without private upstream data', async () => {
    upstream.mockResolvedValueOnce(Response.json({ ...draft, id, status: 'DRAFT', extra: 'private' }, { status: 201 }))
    const result = await action('referral.draft').execute({ ...draft, attributionDate: '2026-12-30' }, context())
    expect(await result.json()).toEqual({ status: 'DRAFT', id })
    expect(JSON.parse(String(upstream.mock.calls[0][1]?.body))).toEqual({
      ...draft, rewardAmount: 15.4, attributionWindowEndsAt: '2026-12-30T23:59:59.000Z',
    })
  })
  it.each([[403, 403], [409, 409], [500, 502]])('conceals the upstream refusal on HTTP %i', async (source, status) => {
    upstream.mockResolvedValueOnce(Response.json({ error: 'private' }, { status: source }))
    const result = await action('referral.draft').execute(draft, context())
    expect(result.status).toBe(status)
    expect(await result.text()).not.toContain('private')
    expect(upstream).toHaveBeenCalledOnce()
  })
})

describe('native handoff', () => {
  it('validates payment amounts, access scope, and never executes the native operation', async () => {
    expect(valid('payment.review', { rail: 'sepa', amount: '1.50' })).toBe(true)
    expect(valid('payment.review', { rail: 'sepa', amount: '1e9' })).toBe(false)
    expect(valid('assignment.propose', { principalId: 'staff', caseId: id, purpose: 'AML_INVESTIGATION', rootRef: 'aml-case:' + key, hours: 2 })).toBe(false)
    for (const tool of formActions.filter(item => item.handoff)) {
      expect((await tool.execute({}, context())).ok).toBe(false)
    }
    expect(upstream).not.toHaveBeenCalled()
  })
})

describe('typed native form routing', () => {
  const grant = {
    bankId: id, establishmentId: partyId, offeringId: key, hostCountry: 'DE', mode: 'FOS',
    channel: 'BRANCH', customerSegment: 'retail', packSetDigest: 'a'.repeat(64), evidenceRef: 'evidence-test',
    effectiveFrom: '2030-01-02T00:00:00Z', effectiveUntil: '2031-02-01T00:00:00Z',
  }
  it('uses the passport form contract and requires UTC instants', async () => {
    expect(valid('grant.propose', grant)).toBe(true)
    for (const extra of [{ packSetDigest: 'bad' }, { effectiveFrom: '2033-01-01T00:00:00Z' },
      { effectiveUntil: '2031-02-01T00:00' }, { approved: true }]) expect(valid('grant.propose', { ...grant, ...extra })).toBe(false)
    expect(await (await action('grant.propose').review!(grant, context())).json()).toEqual({
      href: '/markets/grants/new', independentApproval: true,
    })
  })

  it('binds every access purpose to its approved root and a bounded lifetime', async () => {
    const assignment = action('assignment.propose')
    expect(assignment.allowed!([ROLES.OPERATOR])).toBe(false)
    expect(assignment.allowed!([ROLES.ADMIN])).toBe(true)
    for (const [purpose, rootRef] of [
      ['AML_INVESTIGATION', 'aml-case:' + id], ['AUTHORIZATION_REVIEW', 'delegation:' + key],
      ['PAYMENT_COMPLAINT', 'complaint:ref'], ['INCIDENT_IMPACT', 'incident:' + key],
    ]) {
      const fields = { principalId: 'staff', caseId: id, purpose, rootRef, hours: 2 }
      expect(valid('assignment.propose', fields), purpose).toBe(true)
      for (const extra of [{ rootRef: 'unknown:' + key }, { hours: 745 }, { makerId: 'other' }]) {
        expect(valid('assignment.propose', { ...fields, ...extra })).toBe(false)
      }
      expect(await (await assignment.review!(fields, context([ROLES.ADMIN]))).json()).toEqual({ href: '/audit', independentApproval: true })
    }
    expect(upstream).not.toHaveBeenCalled()
  })

  it.each([['domestic-standard', 'CZK'], ['domestic-instant', 'CZK'], ['sepa', 'EUR'], ['sct-inst', 'EUR']])(
    'checks %s without initiating payment or leaking instrument details', async (rail, currency) => {
      const args = { rail, amount: '1.50' }
      const payment = action('payment.review')
      expect(valid('payment.review', args)).toBe(true)
      expect(valid('payment.review', { ...args, signingCredential: 'disallowed' })).toBe(false)
      expect(await (await payment.review!(args, context())).json()).toEqual({ href: '/payments', currency })
      expect((await payment.execute(args, context())).ok).toBe(false)
      expect(upstream).not.toHaveBeenCalled()
    })
})
