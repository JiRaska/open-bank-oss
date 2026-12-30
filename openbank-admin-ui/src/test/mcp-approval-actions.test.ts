// SPDX-License-Identifier: Apache-2.0
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { approvalActions } from '@/lib/agent/actions/approvals'
import type { ActionContext } from '@/lib/agent/actions/contract'
import { checkedArguments } from '@/lib/agent/actions/schema'
import { APPROVAL_DOMAINS } from '@/lib/approvals/evidence'
import { pendingApprovals } from '@/lib/approvals/pendingUpstream'
import { auth } from '@/auth'
import { ROLES } from '@/lib/auth/roles'

vi.mock('@/lib/discovery', () => ({ inCluster: () => false }))
vi.mock('@/lib/services/fleet', () => ({ getProxyAllowlist: () => ({
  'notification-service': { port: 8112 },
  'communication-service': { port: 8158 }, 'party-service': { port: 8111 },
  'factoring-service': { port: 8160 }, 'product-catalog': { port: 8104 },
}) }))
vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth: vi.fn(async () => ({ user: {
  id: 'staff-42', roles: ['ROLE_OPERATOR', 'ROLE_COMPLIANCE'], accessToken: 'staff-token',
} })) }))
vi.mock('@/lib/auth/principal', () => ({ principalNameFromToken: () => 'checker' }))
vi.mock('@/lib/governance/agentCharters', () => ({ loadAgentCharters: async () => ({ available: false }) }))
vi.mock('@/lib/approvals/pendingUpstream', () => ({ pendingApprovals: vi.fn() }))

const id = '94e85d89-b04a-48a5-b473-ac21a1b96981'
const requestId = 'c2fbf88b-93d6-4d5b-bcd7-9952fb05a42f'
const instant = '2026-01-02T03:04:05Z'
const context: ActionContext = {
  userId: 'staff-42', roles: [ROLES.OPERATOR, ROLES.COMPLIANCE], requestId,
  signal: new AbortController().signal, request: new NextRequest('https://example.test/api/agent/actions'),
}
const instruction = {
  id, makerId: 'maker', action: 'settlement.create', status: 'PENDING', createdAt: instant,
  summary: 'Service-bound instruction', decidedBy: null, decidedAt: null, expired: false,
}
const agent = {
  id, title: 'Review', rationale: 'Resolve the case', suggestedAction: 'case.review',
  proposedBy: 'maker', proposedAt: instant, state: 'PROPOSED', modelId: null,
  decidedAt: null, decidedBy: null, decisionReason: null,
}
const disposition = {
  proposalId: id, caseId: requestId, disposition: 'CLEAR', outcome: { code: 'FALSE_POSITIVE_EXPLAINED_ACTIVITY' },
  note: 'Checked source', state: 'PROPOSED', proposedBy: 'maker', proposedAt: instant, decidedBy: null, decidedAt: null,
}
const draft = {
  reportId: id, partyId: requestId, narrative: 'Sensitive report', state: 'DRAFT', movements: [],
  caseIds: [requestId], draftedBy: 'maker', draftedAt: instant, updatedAt: instant, approvedBy: null,
}
const tool = (suffix: string) => approvalActions.find(action => action.name === 'admin.approvals.' + suffix)!
const upstream = vi.fn()
const args = { id, domain: 'settlement', approve: true }
async function confirm(name: string, input: Record<string, unknown>, staff: ActionContext) {
  const action = tool(name)
  const proof = await action.review!(input, staff)
  expect(proof.ok).toBe(true)
  return action.execute(input, { ...staff, reviewed: await proof.json() })
}

const decision = { id, approve: false, reason: 'Reviewed the conflicting evidence' }
beforeEach(() => {
  upstream.mockReset()
  vi.stubGlobal('fetch', upstream)
})
afterEach(() => vi.unstubAllGlobals())

describe('MCP governed approvals', () => {
  it('only accepts the typed decision and immutable reference, with no identity, execution or route overrides', () => {
    const action = tool('operatorDecision')
    expect(checkedArguments(action, args)).toBe(true)
    for (const extra of [{ makerId: 'x' }, { decidedBy: 'x' }, { approve: 'true' }, { id: '../other' }, { domain: 'swift' }]) {
      expect(checkedArguments(action, { ...args, ...extra })).toBe(false)
    }
    for (const approval of approvalActions.filter(action => action.effect === 'decide')) expect(approval.review).toBeDefined()
  })

  it('binds native approval review to a unique case in the selected authorized source', async () => {
    const action = tool('nativeReview')
    const fields = { domain: 'settlement', id }
    const sources = Object.fromEntries(APPROVAL_DOMAINS.map(source => [source, 'ok']))
    const item = { id, domain: 'settlement', maker: 'other', resourceId: null, proposedAt: instant, action: 'settlement.create' }
    expect(action.handoff).toBe(true)
    for (const extra of [{ userId: 'other' }, { approve: true }, { href: '/admin' }, { id: './' }, { domain: 'other' }]) {
      expect(checkedArguments(action, { ...fields, ...extra })).toBe(false)
    }
    const requests = vi.mocked(pendingApprovals)
    const snapshot = (items: unknown[], state = 'ok') =>
      requests.mockResolvedValueOnce(Response.json({ sources: { ...sources, settlement: state }, items }) as never)
    snapshot([item, { ...item, domain: 'sca' }])
    const result = await (await action.review!(fields, context)).json()
    expect(result).toMatchObject({ href: '/approvals/settlement/' + id, maker: 'other', version: instant, status: 'PENDING' })
    snapshot([{ ...item, domain: 'sca' }])
    expect((await action.review!(fields, context)).status).toBe(409)
    snapshot([item], 'forbidden')
    expect((await action.review!(fields, context)).status).toBe(409)
    snapshot([{ ...item, maker: 'checker' }])
    expect((await action.review!(fields, context)).status).toBe(403)
    snapshot([{ ...item, maker: null }])
    expect((await action.review!(fields, context)).status).toBe(403)
    snapshot([item])
    const limited = await action.review!(fields, { ...context, roles: [ROLES.COMPLIANCE] })
    expect((await limited.json()).href).toBe('/approvals')
    expect((await action.review!(fields, { ...context, userId: 'other' })).status).toBe(403)
    expect((await action.execute(fields, context)).ok).toBe(false)
    expect(upstream).not.toHaveBeenCalled()
  })

  it('retains the 27 authority states while withholding narrative, maker, action and unavailable cases', async () => {
    const sources = Object.fromEntries(APPROVAL_DOMAINS.map(domain => [domain, domain === 'sca' ? 'forbidden' : 'ok']))
    const item = { id, domain: 'settlement', maker: 'private', resourceId: null, proposedAt: instant, action: 'private', summary: 'private' }
    vi.mocked(pendingApprovals).mockResolvedValueOnce(Response.json({ sources, items: [item, { ...item, domain: 'sca' }] }) as never)
    const result = await (await tool('inbox').execute({}, context)).json()
    expect(result.sources).toEqual(sources)
    expect(result.items).toHaveLength(1)
    expect(result.items[0].href).toEqual('/approvals/settlement/' + id)
    expect(JSON.stringify(result)).not.toContain('private')
  })

  it.each([
    { makerId: 'CHECKER' }, { makerId: context.userId }, { makerId: null }, { status: 'EXECUTED' },
    { expired: true }, { expiresAt: instant }, { decidedBy: 'other' }, { summary: '' }, { id: requestId },
  ])('blocks non-independent, stale or incomplete evidence %j before PATCH', async change => {
    upstream.mockResolvedValueOnce(Response.json({ ...instruction, ...change }))
    expect((await tool('operatorDecision').execute(args, context)).ok).toBe(false)
    expect(upstream).toHaveBeenCalledTimes(1)
    expect(upstream.mock.calls[0][1].method).toBe('GET')
  })

  it.each(['settlement', 'sca'])('re-reads %s with staff identity and sends only the audited choice', async domain => {
    const row = domain === 'sca' ? { ...instruction, action: 'device.revoke', resourceId: requestId } : instruction
    const action = tool('operatorDecision')
    const fields = { ...args, domain }
    upstream.mockResolvedValueOnce(Response.json(row)).mockResolvedValueOnce(Response.json(row))
      .mockResolvedValueOnce(Response.json({ ...row, status: 'APPROVED', decidedBy: 'checker', decidedAt: instant }))
    const reviewed = await (await action.review!(fields, context)).json()
    expect(reviewed).toMatchObject({ maker: 'maker', version: instant, target: { summary: row.summary } })
    expect(upstream).toHaveBeenCalledTimes(1)
    expect(await (await action.execute(fields, { ...context, reviewed })).json()).toEqual({ id, domain, status: 'APPROVED', executed: false })
    const [, init] = upstream.mock.calls[2]
    expect(init.method).toBe('PATCH')
    expect(JSON.parse(init.body)).toEqual({ approve: true })
    expect(init.headers).toMatchObject({ Authorization: 'Bearer staff-token', 'Idempotency-Key': requestId })
  })

  it('fails closed on a switched operator or changed request during human review', async () => {
    const action = tool('operatorDecision')
    upstream.mockResolvedValueOnce(Response.json(instruction)).mockResolvedValueOnce(Response.json(instruction))
      .mockResolvedValueOnce(Response.json({ ...instruction, status: 'REJECTED' }))
    expect((await action.review!(args, { ...context, userId: 'other' })).status).toBe(403)
    expect((await action.review!(args, context)).ok).toBe(true)
    expect((await action.execute(args, context)).status).toBe(409)
    expect(upstream.mock.calls.every(([, init]) => init.method === 'GET')).toBe(true)
  })

  it('records an independent agent rejection without executing or forwarding actor fields', async () => {
    upstream.mockResolvedValueOnce(Response.json([agent])).mockResolvedValueOnce(Response.json([agent]))
      .mockResolvedValueOnce(Response.json({ ...agent, state: 'REJECTED', decidedBy: 'checker', decidedAt: instant }))
    const receipt = await confirm('agentDecision', decision, context)
    expect(await receipt.json()).toEqual({ id, state: 'REJECTED', executed: false })
    const [, init] = upstream.mock.calls[2]
    expect(JSON.parse(init.body)).toEqual({ approve: false, reason: decision.reason })
    expect(init.headers).toMatchObject({ Authorization: 'Bearer staff-token', 'Idempotency-Key': requestId })
  })

  it('rejects self-signoff and missing reason before recording an agent decision', async () => {
    upstream.mockResolvedValueOnce(Response.json([{ ...agent, proposedBy: 'checker' }]))
    const action = tool('agentDecision')
    expect((await action.execute({ ...decision, reason: '  ' }, context)).status).toBe(400)
    expect((await action.execute(decision, context)).status).toBe(403)
    expect(upstream).toHaveBeenCalledTimes(1)
  })

  it('limits AML dispositions to compliance and sends a reasoned rejection to the exact proposal', async () => {
    const action = tool('amlDecision')
    expect(action.allowed!([ROLES.ADMIN])).toBe(false)
    expect((await action.execute(decision, { ...context, roles: [ROLES.OPERATOR] })).status).toBe(403)
    upstream.mockResolvedValueOnce(Response.json([disposition])).mockResolvedValueOnce(Response.json([disposition]))
      .mockResolvedValueOnce(Response.json({ ...disposition, state: 'REJECTED', decidedBy: 'checker', decidedAt: instant }))
    const response = await confirm('amlDecision', decision, context)
    expect(await response.json()).toEqual({ id, state: 'REJECTED' })
    const [url, init] = upstream.mock.calls[2]
    expect(url).toContain('/api/v1/aml/monitoring/disposition-proposals/' + id + '/decision')
    expect(JSON.parse(init.body)).toEqual({ approve: false, reason: decision.reason })
    expect(init.headers.get('Idempotency-Key')).toBe(requestId)
    expect(init.headers.get('Authorization')).toBe('Bearer staff-token')
  })

  it('prevents self-approval of both monitoring cases and STR drafts', async () => {
    upstream.mockResolvedValueOnce(Response.json([{ ...disposition, proposedBy: 'checker' }]))
      .mockResolvedValueOnce(Response.json({ ...draft, draftedBy: 'checker' }))
    expect((await tool('amlDecision').execute(decision, context)).status).toBe(403)
    expect((await tool('strApproval').execute({ id }, context)).status).toBe(403)
    expect(upstream.mock.calls.every(([, init]) => init.method === 'GET')).toBe(true)
  })

  it('shows complete draft evidence to the checker and records approval separately from filing', async () => {
    const action = tool('strApproval')
    upstream.mockResolvedValueOnce(Response.json(draft)).mockResolvedValueOnce(Response.json(draft))
      .mockResolvedValueOnce(Response.json({ ...draft, state: 'APPROVED', approvedBy: 'checker' }))
    const reviewed = await (await action.review!({ id }, context)).json()
    expect(reviewed).toMatchObject({ maker: 'maker', narrative: draft.narrative, caseIds: draft.caseIds })
    expect(await (await action.execute({ id }, { ...context, reviewed })).json()).toEqual({ id, state: 'APPROVED' })
    expect(upstream.mock.calls[2][0]).toContain('/api/v1/aml/reports/' + id + '/approval')
    expect(upstream.mock.calls[2][1].body).toBeUndefined()
  })
})

describe('Human financing and saved-revision approvals', () => {
  function scoped(role: string) {
    const current = { ...context, roles: [...context.roles, role] }
    vi.mocked(auth).mockResolvedValue({ user: {
      id: current.userId, roles: current.roles, accessToken: 'staff-token',
    } } as never)
    return current
  }
  const invoice = {
    id, facilityId: requestId, sellerId: 'company', debtorIco: '12345678', invoiceNumber: 'FIN-1',
    originalValue: '250.00', outstandingValue: '250.00', fundedAmount: '0.00', collectedAmount: '0.00',
    creditedAmount: '0.00', recourseAmount: '0.00', dueDate: '2027-01-02', status: 'VERIFIED', verifiedBy: 'verifier',
  }
  const limits = { facilityHeadroom: '300.00', debtorHeadroom: '250.00', eligibleAdvance: '200.00', availableAdvance: '200.00' }

  it('approves verified factoring evidence with the operator bearer and server idempotency key, without funding', async () => {
    const officer = scoped(ROLES.CREDIT_RISK)
    upstream.mockResolvedValueOnce(Response.json(invoice)).mockResolvedValueOnce(Response.json([]))
      .mockResolvedValueOnce(Response.json(limits))
      .mockResolvedValueOnce(Response.json(invoice)).mockResolvedValueOnce(Response.json([]))
      .mockResolvedValueOnce(Response.json(limits))
      .mockResolvedValueOnce(Response.json({ ...invoice, status: 'APPROVED', approvedBy: 'checker' }))
    const result = await confirm('invoiceApproval', { id }, officer)
    expect(await result.json()).toEqual({ id, state: 'APPROVED' })
    const [url, init] = upstream.mock.calls[6]
    expect(url).toContain('/api/v1/factoring/receivables/' + id + '/approval')
    expect(init.headers.get('Idempotency-Key')).toBe(requestId)
    expect(init.headers.get('Authorization')).toBe('Bearer staff-token')
    expect(upstream.mock.calls.filter(([, options]) => options.method === 'POST')).toHaveLength(1)
  })

  it('rejects unknown limits and a verifier acting as approver', async () => {
    const officer = scoped(ROLES.CREDIT_RISK)
    const action = tool('invoiceApproval')
    upstream.mockResolvedValueOnce(Response.json({ ...invoice, verifiedBy: 'checker' }))
      .mockResolvedValueOnce(Response.json(invoice)).mockResolvedValueOnce(Response.json([]))
      .mockResolvedValueOnce(Response.json({}, { status: 503 }))
    expect((await action.review!({ id }, officer)).status).toBe(403)
    expect((await action.execute({ id }, officer)).ok).toBe(false)
    expect(upstream.mock.calls.some(([, options]) => options.method === 'POST')).toBe(false)
  })

  const revision = {
    id, offeringId: requestId, makerId: 'author', state: 'DRAFT', revision: 3, effectiveFrom: instant,
    schemaRef: { id: 'policy-v1', version: 1 }, content: { attributes: { type: 'basic' }, behaviour: { limit: 1 } },
  }
  const policy = { roles: [{ code: 'LEGAL_COUNSEL' }, { code: 'PRODUCT_OWNER' }], requireEffectiveFrom: true, requiredAttributes: {} }
  const schema = { id: 'policy-v1', version: 1, approvalPolicy: policy }
  const fields = { offeringId: requestId, revisionId: id, reason: 'Reviewed the saved policy and terms' }
  const receipt = { role: 'LEGAL_COUNSEL', digest: 'c'.repeat(64), approvedAt: instant }

  it('refuses the draft author, reused role or a missing effective date before recording approval', async () => {
    const approver = scoped(ROLES.PENSION_LEGAL_APPROVER)
    const action = tool('revisionLegalApproval')
    upstream.mockResolvedValueOnce(Response.json({ ...revision, makerId: 'checker' }))
      .mockResolvedValueOnce(Response.json(revision)).mockResolvedValueOnce(Response.json(schema))
      .mockResolvedValueOnce(Response.json([receipt]))
      .mockResolvedValueOnce(Response.json({ ...revision, effectiveFrom: null })).mockResolvedValueOnce(Response.json(schema))
      .mockResolvedValueOnce(Response.json([]))
    expect((await action.execute(fields, approver)).status).toBe(403)
    expect((await action.execute(fields, approver)).status).toBe(409)
    expect((await action.execute(fields, approver)).status).toBe(409)
    expect(upstream.mock.calls.every(([, options]) => options.method === 'GET')).toBe(true)
  })

  it('refuses a replacement draft even if the new version is still eligible', async () => {
    const approver = scoped(ROLES.PENSION_LEGAL_APPROVER)
    upstream.mockResolvedValueOnce(Response.json(revision)).mockResolvedValueOnce(Response.json(schema))
      .mockResolvedValueOnce(Response.json([]))
      .mockResolvedValueOnce(Response.json({ ...revision, revision: 4 })).mockResolvedValueOnce(Response.json(schema))
      .mockResolvedValueOnce(Response.json([]))
    const result = await confirm('revisionLegalApproval', fields, approver)
    expect(result.status).toBe(409)
    expect(upstream.mock.calls.every(([, options]) => options.method === 'GET')).toBe(true)
  })

  it('holds the role constant and sends strong If-Match for the saved version', async () => {
    const approver = scoped(ROLES.PENSION_LEGAL_APPROVER)
    const action = tool('revisionLegalApproval')
    expect(checkedArguments(action, { ...fields, role: 'PRODUCT_OWNER' })).toBe(false)
    expect((await tool('revisionOwnerApproval').review!(fields, approver)).status).toBe(403)
    upstream.mockResolvedValueOnce(Response.json(revision)).mockResolvedValueOnce(Response.json(schema))
      .mockResolvedValueOnce(Response.json([])).mockResolvedValueOnce(Response.json(receipt))
    const reviewed = await (await action.review!(fields, approver)).json()
    upstream.mockReset()
    upstream.mockResolvedValueOnce(Response.json(revision)).mockResolvedValueOnce(Response.json(schema))
      .mockResolvedValueOnce(Response.json([])).mockResolvedValueOnce(Response.json(receipt))
    const result = await action.execute(fields, { ...approver, reviewed })
    expect(await result.json()).toMatchObject({ version: 3, role: receipt.role, digest: receipt.digest })
    const [url, init] = upstream.mock.calls[3]
    expect(url).toContain('/api/v2/offerings/' + requestId + '/revisions/' + id + '/approvals/LEGAL_COUNSEL')
    expect(init.headers.get('If-Match')).toBe('"3"')
    expect(init.headers.get('Idempotency-Key')).toBe(requestId)
    expect(JSON.parse(init.body)).toEqual({ reason: fields.reason })
  })
})

describe('Bound non-payment queues', () => {
  const request = {
    id, action: 'opsmessage.compose', domain: 'notification', status: 'PENDING', createdAt: instant, makerId: 'original',
    resourceId: requestId, summary: 'Service-bound screening review', makerActorKind: 'HUMAN', decidedBy: null,
  }
  it.each([
    { summary: null }, { summary: 'x'.repeat(1023) + '…' }, { makerId: 'checker' }, { makerActorKind: 'UNKNOWN' },
    { action: 'settlement.create' }, { domain: 'sanctions' }, { status: 'APPROVED' }, { decidedBy: 'other' },
  ])('refuses incomplete or mismatched approval bindings %j', async patch => {
    vi.mocked(auth).mockResolvedValue({ user: {
      id: context.userId, roles: context.roles, accessToken: 'staff-token',
    } } as never)
    upstream.mockResolvedValueOnce(Response.json([{ ...request, ...patch }]))
    const result = await tool('messageDecision').execute({ id, approve: true }, context)
    expect(result.ok).toBe(false)
    expect(upstream).toHaveBeenCalledTimes(1)
    expect(upstream.mock.calls[0][1].method).toBeUndefined()
  })

  it('reserves the money-path sanctions gate for native independent step-up', async () => {
    const action = tool('sanctionsReview')
    expect(action.handoff).toBe(true)
    upstream.mockResolvedValueOnce(Response.json([{ ...request, action: 'sanctions.clear', domain: 'sanctions' }]))
    expect((await (await action.review!({ id }, context)).json()).href).toContain('/sanctions?approvalId=' + id)
    expect((await action.execute({ id }, context)).ok).toBe(false)
    expect(upstream).toHaveBeenCalledTimes(1)
  })
  it.each([
    ['messageDecision', 'notification', 'notifications', 'opsmessage.compose'],
    ['styleDecision', 'communication', 'communications', 'commstyle.publish'],
    ['mergeDecision', 'party', 'parties', 'party.merge'],
  ])('reviews a service-bound %s and records exactly one independent disposition', async (name, domain, collection, action) => {
    const staff = { ...context, roles: [ROLES.ADMIN] }
    vi.mocked(auth).mockResolvedValue({ user: {
      id: staff.userId, roles: staff.roles, accessToken: 'staff-token',
    } } as never)
    const item = { ...request, domain, action }
    upstream.mockResolvedValueOnce(Response.json([item])).mockResolvedValueOnce(Response.json([item]))
      .mockResolvedValueOnce(Response.json({ ...item, status: 'REJECTED', decidedBy: 'checker' }))
    const fields = { id, approve: false }
    const review = tool(name)
    const reviewed = await (await review.review!(fields, staff)).json()
    expect(reviewed).toMatchObject({ maker: 'original', summary: item.summary })
    expect(await (await review.execute(fields, { ...staff, reviewed })).json()).toEqual({ id, domain, status: 'REJECTED', executed: false })
    const [url, options] = upstream.mock.calls[2]
    expect(url).toContain('/api/v1/' + collection + '/approvals/' + id)
    expect(options.method).toBe('PATCH')
    expect(options.headers.get('Idempotency-Key')).toBe(requestId)
    expect(JSON.parse(options.body)).toEqual({ approve: false })
  })
})
