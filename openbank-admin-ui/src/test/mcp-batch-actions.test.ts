// SPDX-License-Identifier: Apache-2.0
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { auth } from '@/auth'
import { batchActions } from '@/lib/agent/actions/batch'
import { checkedArguments } from '@/lib/agent/actions/schema'
import { REASON_CODES } from '@/lib/delegations/mcpOperator'

vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth: vi.fn() }))

const campaignId = '11111111-1111-4111-8111-111111111111'
const runId = '22222222-2222-4222-8222-222222222222'
const updatedAt = '2026-04-04T10:12:34.120Z'
const ctx = {
  userId: 'staff-id', roles: ['ROLE_OPERATOR'], signal: new AbortController().signal,
  request: new NextRequest('https://example.test/api/agent/mcp'), requestId: '33333333-3333-4333-8333-333333333333',
}
const accessToken = 'test.' + Buffer.from(JSON.stringify({ preferred_username: 'checker', sub: ctx.userId })).toString('base64url') + '.test'
const user = { id: ctx.userId, accessToken, roles: ctx.roles }
const campaign = {
  id: campaignId, createdBy: 'creator', approvedBy: 'reviewer', updatedAt, state: 'ACTIVE',
  segmentRef: { name: 'customers', version: 3 },
}
const run = {
  id: runId, campaignId, state: 'HELD', admitted: 8, failures: 1, audienceCount: 20, snapshotAt: updatedAt,
  updatedAt, createdBy: 'maker', lastError: 'private detail', cursor: 'party',
}
const client = {
  clientId: 'integration-1', activeConnections: 2, activeGrants: 10, connectedParties: 2,
  suspensionRevision: 3, suspensionState: 'SUSPENDED', suspensionReasonCode: 'private detail',
}
const proposal = { clientId: client.clientId, reasonCode: REASON_CODES[0] }
const item = {
  ...proposal, id: runId, proposedBy: 'maker', operation: 'BULK_REVOKE', state: 'PROPOSED', decisionReason: 'private detail',
}
const decision = { approvalId: runId, approve: true, reason: 'Reviewed incident' }
const upstream = vi.fn<typeof fetch>()
function reply(...values: unknown[]) {
  for (const value of values) upstream.mockResolvedValueOnce(Response.json(value))
}
function action(suffix: string) {
  const found = batchActions.find(row => row.name === 'admin.bulk.' + suffix)
  if (!found) throw new Error(suffix)
  return found
}

beforeEach(() => {
  vi.mocked(auth).mockResolvedValue({ user } as never)
  vi.stubGlobal('fetch', upstream.mockReset())
})
afterEach(() => vi.unstubAllGlobals())

describe('campaign bulk admission', () => {
  const start = action('startCampaign')
  const resume = action('resumeCampaign')
  const args = { campaignId, runId, expectedUpdatedAt: updatedAt }

  it('uses the approved segment and submits one bounded job as staff without a recipient list', async () => {
    expect(checkedArguments(start, { campaignId, parties: [runId] })).toBe(false)
    expect(checkedArguments(start, { campaignId: '../jobs' })).toBe(false)
    reply(campaign, [], { ...run, state: 'PREPARING', admitted: 0, failures: 0, snapshotAt: null, audienceCount: null })
    const preview = await start.review!({ campaignId }, ctx)
    expect(await preview.json()).toMatchObject({
      campaignId, segmentRef: campaign.segmentRef, updatedAt, latest: null,
      audience: {
        selection: 'LIVE_SEGMENT_AT_EXTRACTION', maximumRecipients: 100000, count: null, snapshotAt: null,
        scope: expect.stringContaining('may change'), limit: expect.stringContaining('lower limit'),
      },
      outcome: expect.stringContaining('campaignProgress'),
    })
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
    const result = await start.execute({ campaignId }, ctx)
    expect(result.status).toBe(202)
    expect(await result.json()).toMatchObject({ id: runId, state: 'PREPARING' })
    expect(upstream).toHaveBeenLastCalledWith(expect.stringMatching('/api/v1/campaigns/' + campaignId + '/bulk-runs$'),
      expect.objectContaining({ method: 'POST', signal: ctx.signal, headers: { authorization: 'Bearer ' + accessToken, 'x-request-id': ctx.requestId, 'idempotency-key': ctx.requestId } }))
    expect(upstream.mock.calls[2][1]?.body).toBeUndefined()
  })

  it('does not present a proposal or replay as a submitted job', async () => {
    upstream.mockResolvedValueOnce(Response.json({ proposalId: runId }, { status: 202 }))
    reply(run)
    expect((await start.execute({ campaignId }, ctx)).status).toBe(502)
    expect((await start.execute({ campaignId, previousRunId: runId }, ctx)).status).toBe(502)
    expect(upstream).toHaveBeenCalledTimes(2)
  })

  it('binds a new start to the latest completed run and rejects overlapping work', async () => {
    const completed = { ...run, state: 'COMPLETED' }
    reply(campaign, [completed], campaign, [completed], campaign, [run])
    expect((await start.review!({ campaignId }, ctx)).status).toBe(409)
    const next = { campaignId, previousRunId: runId }
    const nextReview = await start.review!(next, ctx)
    expect(await nextReview.json()).toMatchObject({
      latest: { audienceCount: 20 }, audience: { selection: 'LIVE_SEGMENT_AT_EXTRACTION', snapshotAt: null, count: null },
    })
    expect((await start.review!(next, ctx)).status).toBe(409)
  })

  it.each([{ state: 'DRAFT' }, { approvedBy: null }, { approvedBy: campaign.createdBy }])('requires an active independently approved campaign %o', async change => {
    reply({ ...campaign, ...change })
    expect((await start.review!({ campaignId }, ctx)).status).toBe(409)
    expect(upstream).toHaveBeenCalledTimes(1)
  })

  it('binds resume to the held run, version and distinct operator', async () => {
    reply(campaign, { ...run, createdBy: 'checker' }, campaign, { ...run, createdBy: ctx.userId },
      campaign, { ...run, updatedAt: 'changed' }, campaign, { ...run, campaignId: runId }, campaign, { ...run, state: 'RUNNING' })
    for (const status of [403, 403, 409, 409, 409]) expect((await resume.review!(args, ctx)).status).toBe(status)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('shows a second operator the live scope when resuming before the first snapshot', async () => {
    reply(campaign, { ...run, audienceCount: null, snapshotAt: null, admitted: 0, failures: 0 })
    const review = await resume.review!(args, ctx)
    expect(await review.json()).toMatchObject({
      audience: { selection: 'LIVE_SEGMENT_AT_EXTRACTION', count: null, snapshotAt: null, maximumRecipients: 100000 },
      outcome: expect.stringContaining('campaignProgress'),
    })
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it.each([{ snapshotAt: null }, { audienceCount: null }, { audienceCount: null, snapshotAt: null }])(
    'blocks a resume with inconsistent snapshot facts %j', async patch => {
      reply(campaign, { ...run, ...patch })
      expect((await resume.review!(args, ctx)).status).toBe(409)
      expect(upstream).toHaveBeenCalledTimes(2)
    })

  it('returns progress without party cursor, operators or errors and resumes by immutable run ID', async () => {
    reply(run, campaign, run, { ...run, state: 'RUNNING' })
    const progress = await action('campaignProgress').execute({ campaignId, runId }, ctx)
    const { runs } = await progress.json()
    expect(runs).toEqual([{ id: runId, campaignId, admitted: 8, failures: 1, audienceCount: 20, snapshotAt: updatedAt, state: 'HELD', updatedAt }])
    const review = await resume.review!(args, ctx)
    expect(await review.json()).toMatchObject({
      latest: runs[0], audience: { selection: 'STORED_SNAPSHOT', snapshotAt: updatedAt, count: 20, maximumRecipients: 100000 },
      outcome: expect.stringContaining('delivery can fail'),
    })
    expect((await resume.execute(args, ctx)).status).toBe(202)
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/bulk-runs/' + runId + '/resume'), expect.objectContaining({ method: 'POST' }))
  })

  it('keeps domain refusals, scrubs the response and never retries a write', async () => {
    upstream.mockResolvedValueOnce(Response.json({ error: 'private detail' }, { status: 409 }))
    const result = await start.execute({ campaignId }, ctx)
    expect(result.status).toBe(409)
    expect(await result.text()).not.toContain('private detail')
    expect(upstream).toHaveBeenCalledTimes(1)
  })
})

describe('delegation client actions', () => {
  const revoke = action('proposeRevocation')
  const decide = action('decide')

  it('allows only registered shapes and rejects impersonation, free-form codes and extra recipients', () => {
    expect(checkedArguments(revoke, proposal)).toBe(true)
    expect(revoke.validate!({ ...proposal, clientId: '../other' })).toBe(false)
    expect(checkedArguments(revoke, { ...proposal, reasonCode: 'arbitrary' })).toBe(false)
    expect(checkedArguments(revoke, { ...proposal, proposedBy: 'staff' })).toBe(false)
    expect(checkedArguments(decide, { ...decision, reason: ' ' })).toBe(false)
    expect(checkedArguments(decide, { ...decision, approve: 'true' })).toBe(false)
    expect(checkedArguments(decide, { ...decision, checker: 'staff' })).toBe(false)
  })

  it.each([
    ['proposeRevocation', 'bulk-revoke-requests', 'BULK_REVOKE'],
    ['proposeUnsuspend', 'unsuspend-requests', 'UNSUSPEND'],
  ])('reviews affected counts and submits only the %s request with a stable request ID', async (name, endpoint, operation) => {
    reply({ clients: [client] }, { ...item, operation })
    const tool = action(name)
    const preview = await tool.review!(proposal, ctx)
    expect((await preview.json()).target).toMatchObject({ activeGrants: 10, connectedParties: 2, suspensionRevision: 3 })
    const result = await tool.execute(proposal, ctx)
    expect((await result.json()).state).toBe('PROPOSED')
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/clients/' + client.clientId + '/' + endpoint),
      expect.objectContaining({
        method: 'POST', body: JSON.stringify({ reasonCode: proposal.reasonCode }),
        headers: expect.objectContaining({ authorization: 'Bearer ' + accessToken, 'x-request-id': ctx.requestId }),
      }))
    expect(upstream).toHaveBeenCalledTimes(2)
  })

  it('reads aggregate exposure and pending actions without identities or free-form notes', async () => {
    reply({ clients: [client] }, [item])
    const target = await action('clientExposure').execute({ clientId: client.clientId }, ctx)
    expect(await target.text()).not.toContain('private detail')
    const result = await action('pending').execute({}, ctx)
    expect((await result.json()).approvals).toEqual([{ id: item.id, ...proposal, operation: item.operation, state: item.state }])
  })

  it('refuses self decisions by principal or subject and stale queue entries', async () => {
    reply([{ ...item, proposedBy: 'CHECKER' }], [{ ...item, proposedBy: ctx.userId }], [], [{ ...item, state: 'EXECUTED' }])
    for (const status of [403, 403, 409, 409]) expect((await decide.review!(decision, ctx)).status).toBe(status)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('reviews the approved target and reuses the service decision with no actor override', async () => {
    reply([item], { clients: [client] }, { ...item, state: 'EXECUTED' })
    const review = await decide.review!(decision, ctx)
    expect((await review.json()).target.activeGrants).toBe(10)
    const response = await decide.execute(decision, ctx)
    expect(await response.text()).not.toContain('private detail')
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/action-approvals/' + runId + '/decision'),
      expect.objectContaining({ method: 'POST', body: JSON.stringify({ approve: true, reason: decision.reason }) }))
  })

  it('binds rejection to the proposal even when the client has disappeared', async () => {
    reply([item], { ...item, state: 'REJECTED' })
    const reject = { ...decision, approve: false }
    expect((await decide.review!(reject, ctx)).ok).toBe(true)
    expect((await decide.execute(reject, ctx)).ok).toBe(true)
    expect(upstream).toHaveBeenCalledTimes(2)
  })

  it.each([{ id: 'other' }, { roles: ['ROLE_AUDITOR'] }, { roles: ['ROLE_OPERATOR', 'ROLE_DEMO'] }, { accessToken: '' }])('denies a changed or ineligible session %o', async change => {
    vi.mocked(auth).mockResolvedValue({ user: { ...user, ...change } } as never)
    expect((await revoke.review!(proposal, ctx)).status).toBe(403)
    expect((await revoke.execute(proposal, ctx)).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
  })
})

describe('MCP connections and emergency suspension', () => {
  const connection = {
    connectionId: runId, partyId: campaignId, clientId: client.clientId, status: 'ACTIVE',
    grants: [{ status: 'ACTIVE', resourceId: 'private' }, { status: 'REVOKED' }], jktRef: 'private',
  }
  const incident = {
    id: runId, clientId: client.clientId, suspensionRevision: 4, openedBy: 'maker',
    openedAt: updatedAt, dueAt: updatedAt, state: 'OPEN',
  }
  const close = { reviewId: runId, outcome: 'DISPUTED' }

  it('uses the audited service lookup, strips party and resource details, and binds revocation to that party', async () => {
    const input = { partyId: campaignId, connectionId: runId, reasonCode: proposal.reasonCode }
    const revoke = action('revokeConnection')
    reply({ connections: [connection] }, { connections: [{ ...connection, partyId: runId }] },
      { connections: [connection] }, { connectionId: runId, revokedGrants: 1 })
    const listing = await action('connections').execute({ partyId: campaignId }, ctx)
    const expected = { connectionId: runId, clientId: client.clientId, status: 'ACTIVE', activeGrants: 1 }
    expect(await listing.json()).toEqual({ connections: [expected] })
    expect(upstream).toHaveBeenCalledWith(expect.stringContaining('/connections?partyId=' + campaignId),
      expect.objectContaining({ method: 'GET' }))
    expect(upstream.mock.calls[0][1]?.body).toBeUndefined()
    expect((await revoke.review!(input, ctx)).status).toBe(409)
    expect(await (await revoke.review!(input, ctx)).json()).toEqual(expected)
    expect((await revoke.execute(input, ctx)).ok).toBe(true)
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/connections/' + runId + '/revoke'),
      expect.objectContaining({ method: 'POST', body: JSON.stringify({ reasonCode: proposal.reasonCode }) }))
  })

  it('previews the emergency impact and requires the service to return a mandatory independent review', async () => {
    const suspend = action('suspend')
    reply({ clients: [client] }, { clients: [{ ...client, suspensionState: 'ACTIVE' }] }, {
      clientId: client.clientId, state: 'SUSPENDED', revision: 4, changed: true, reviewId: runId, reviewDueAt: updatedAt,
    })
    expect((await suspend.review!(proposal, ctx)).status).toBe(409)
    const preview = await suspend.review!(proposal, ctx)
    expect(await preview.json()).toMatchObject({ immediate: true, independentReviewWithinHours: 24 })
    expect((await (await suspend.execute(proposal, ctx)).json()).reviewId).toBe(runId)
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/clients/' + client.clientId + '/suspend'),
      expect.objectContaining({ method: 'POST' }))
  })

  it('requires an independent reviewer for an open suspension and routes a dispute without restoring access', async () => {
    reply([incident], [{ ...incident, openedBy: 'checker' }], [{ ...incident, state: 'CONFIRMED' }],
      [incident], { ...incident, state: 'DISPUTED' })
    const pending = await action('openReviews').execute({}, ctx)
    expect(await pending.text()).not.toContain('maker')
    const tool = action('closeReview')
    expect((await tool.review!(close, ctx)).status).toBe(403)
    expect((await tool.review!(close, ctx)).status).toBe(409)
    expect((await tool.review!(close, ctx)).ok).toBe(true)
    expect((await tool.execute(close, ctx)).ok).toBe(true)
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/breakglass-reviews/' + runId + '/close'),
      expect.objectContaining({ method: 'POST', body: JSON.stringify({ outcome: 'DISPUTED' }) }))
    expect(upstream.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
  })
})

describe('native static strategy allocation batch', () => {
  const propose = action('proposePensionStrategy')
  const decide = action('decidePensionStrategy')
  const strategyId = campaignId
  const fundId = ctx.requestId
  const existing = [{ fundId, weight: 1, lowerBand: 1, upperBand: 1 }]
  const current = { id: strategyId, name: 'Income', version: 3, status: 'ACTIVE', allocations: existing, updatedAt, glidePath: [] }
  const portfolio = [
    { fundId, weight: 0.6, lowerBand: 0.4, upperBand: 0.7 },
    { fundId: runId, weight: 0.4, lowerBand: 0.3, upperBand: 0.6 },
  ]
  const registry = [fundId, runId].map((id, i) => ({
    id, updatedAt, name: 'Fund ' + i, status: 'ACTIVE', currency: 'CZK', riskClass: 3, custodyAccountReference: 'private detail',
  }))
  const proposal = {
    strategyId, expectedVersion: 3, effectiveDate: '2099-01-02', reason: 'Reduce concentration',
    allocations: [fundId + ',6000,4000,7000', runId + ',4000,3000,6000'],
  }
  const change = {
    id: runId, strategyId, proposedAllocations: portfolio, proposedGlidePath: [], reason: proposal.reason,
    effectiveDate: proposal.effectiveDate, status: 'PENDING_APPROVAL', submittedBy: 'creator', submittedAt: updatedAt,
  }
  const decision = { strategyId, changeId: runId, expectedVersion: 3, approve: true }

  it('requires an exact static vector with distinct funds and a 10000 bps total', () => {
    expect(checkedArguments(propose, proposal)).toBe(true)
    expect(propose.validate!(proposal)).toBe(true)
    expect(checkedArguments(propose, { ...proposal, submittedBy: 'someone' })).toBe(false)
    expect(checkedArguments(propose, { ...proposal, effectiveDate: '2099-02-30' })).toBe(false)
    expect(checkedArguments(propose, { ...proposal, allocations: Array(26).fill('fund') })).toBe(false)
    for (const allocations of [
      [], [fundId + ',10000,0,10001'], [fundId + ',9999,1000,10000'], [fundId + ',1.0,0,1'],
      [fundId + ',10000,0,9999'], [fundId + ',010000,0,10000'], [fundId + ',10000,0,10000,extra'],
      ['../other,10000,0,10000'], [fundId + ',5000,4500,7000', fundId + ',5000,4000,5500'],
    ]) expect(propose.validate!({ ...proposal, allocations })).toBe(false)
    expect(upstream).not.toHaveBeenCalled()
  })

  it('commits one domain proposal with all reviewed rows and one replay key', async () => {
    reply(current, registry)
    upstream.mockResolvedValueOnce(Response.json({ ...change, submittedBy: 'checker' }, { status: 201 }))
    const evidence = await (await propose.review!(proposal, ctx)).json()
    expect(evidence).toMatchObject({ version: 3, current: existing, proposed: portfolio })
    expect(JSON.stringify(evidence)).not.toContain('private detail')
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
    const result = await propose.execute(proposal, { ...ctx, reviewed: evidence })
    expect(await result.json()).toMatchObject({ status: 'PENDING_APPROVAL', changeId: runId, funds: 2 })
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/api/v2/strategies/' + strategyId + '/changes'),
      expect.objectContaining({ method: 'POST', headers: expect.objectContaining({
        'idempotency-key': ctx.requestId, authorization: 'Bearer ' + accessToken,
      }) }))
    expect(JSON.parse(String(upstream.mock.calls[2][1]?.body))).toEqual({
      allocations: portfolio, glidePath: [], effectiveDate: proposal.effectiveDate, reason: proposal.reason,
    })
    expect(upstream.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
  })

  it.each([{ version: 4 }, { status: 'CLOSED' }, { glidePath: [{ minYearsToRetirement: 0 }] }, { id: runId }])(
    'preserves existing lifecycle, resource and version controls %o', async stale => {
      reply({ ...current, ...stale })
      expect((await propose.review!(proposal, ctx)).status).toBe(409)
      expect(upstream).toHaveBeenCalledTimes(1)
    })

  it('rejects unknown, duplicate or closed funds and a different vector than the one the operator saw', async () => {
    for (const rows of [[registry[0]], [registry[0], registry[0]], [registry[0], { ...registry[1], status: 'CLOSED' }]]) {
      reply(current, rows)
      expect((await propose.review!(proposal, ctx)).status).toBe(409)
    }
    const reviewed = { id: strategyId, version: 3, proposed: existing }
    expect((await propose.execute(proposal, { ...ctx, reviewed })).status).toBe(409)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it.each(['checker', ctx.userId])('denies both dispositions to the submitting human %s', async submittedBy => {
    reply({ ...change, submittedBy }, { ...change, submittedBy })
    for (const approve of [true, false]) expect((await decide.review!({ ...decision, approve }, ctx)).status).toBe(403)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it.each([true, false])('records exactly one independent decision (%s) and leaves application to its own gate', async approve => {
    const status = approve ? 'APPROVED' : 'REJECTED'
    const args = { ...decision, approve }
    reply(change, current, registry, { ...change, status, decidedBy: 'checker', decidedAt: updatedAt, participantNotificationDate: approve ? '2026-04-04' : null })
    const reviewed = await (await decide.review!(args, ctx)).json()
    expect(reviewed.change).toMatchObject({ id: runId, submittedBy: 'creator', proposedAllocations: portfolio })
    expect(await (await decide.execute(args, { ...ctx, reviewed })).json()).toMatchObject({ status, applied: false })
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/strategy-changes/' + runId + (approve ? '/approve' : '/reject')),
      expect.objectContaining({ method: 'POST' }))
    expect(upstream.mock.calls[3][1]?.body).toBeUndefined()
    expect(upstream).toHaveBeenCalledTimes(4)
  })

  it.each([{ status: 'APPROVED' }, { strategyId: runId }, { id: campaignId }, { decidedBy: 'checker' },
    { effectiveDate: '2000-01-01' }, { proposedGlidePath: [{ minYearsToRetirement: 1 }] }])(
    'blocks stale or differently scoped approval evidence %o', async changeFields => {
      reply({ ...change, ...changeFields })
      expect((await decide.review!(decision, ctx)).status).toBe(409)
      expect(upstream).toHaveBeenCalledTimes(1)
    })

  it('keeps upstream refusal statuses with no retry and confirms no unrecognized 202 outcome', async () => {
    const verified = { ...ctx, reviewed: { version: 3, change } }
    upstream.mockResolvedValueOnce(Response.json({ message: 'private detail' }, { status: 403 }))
      .mockResolvedValueOnce(Response.json({ queued: true }, { status: 202 }))
    const response = await decide.execute(decision, verified)
    expect(response.status).toBe(403)
    expect(await response.text()).not.toContain('private detail')
    expect((await decide.execute(decision, verified)).status).toBe(502)
    expect(upstream).toHaveBeenCalledTimes(2)
  })
})

describe('native nostro reconciliation', () => {
  const read = action('nostroReconciliation')
  const input = { statementId: runId }
  const staff = { ...ctx, roles: ['ROLE_ADMIN'] }
  const view = {
    statementUuid: runId, currency: 'EUR', statementDate: '2026-02-28', statementId: 'private',
    iban: 'private', glCode: 'private', reconciled: null, matches: [{ matchType: 'EXACT', entry: 'private' }],
    unmatchedStatementEntries: [], unmatchedLedgerLines: [],
  }

  it('reconciles exactly the selected statement, preserving an indeterminate verdict and projecting counts only', async () => {
    vi.mocked(auth).mockResolvedValue({ user: { ...user, roles: staff.roles } } as never)
    reply(view)
    const result = await read.execute(input, staff)
    expect(await result.json()).toEqual({
      ...input, statementDate: view.statementDate, currency: 'EUR', reconciled: null, matches: 1,
      unmatchedStatementEntries: 0, unmatchedLedgerLines: 0,
    })
    expect(upstream).toHaveBeenCalledWith(expect.stringContaining('/nostro/statements/' + runId + '/reconciliation'),
      expect.objectContaining({ method: 'GET' }))
    expect(upstream.mock.calls[0][1]?.body).toBeUndefined()
  })

  it('requires native treasury read access and rejects mismatched or contradictory verdicts', async () => {
    expect((await read.execute(input, ctx)).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
    vi.mocked(auth).mockResolvedValue({ user: { ...user, roles: staff.roles } } as never)
    reply({ ...view, statementUuid: campaignId }, { ...view, reconciled: true, unmatchedLedgerLines: [{ lineId: 'private' }] })
    expect((await read.execute(input, staff)).status).toBe(502)
    expect((await read.execute(input, staff)).status).toBe(502)
  })
})

describe('reviewed money-market curve upload', () => {
  const upload = action('importCurves')
  const risk = { ...ctx, roles: ['ROLE_OPERATOR', 'ROLE_RISK'] }
  const args = { asOf: '2025-01-02', provenance: 'synthetic', sourceId: 'terminal', quotes: ['ESTR,ON,-0.5', 'CZEONIA,3M,3.575001'] }
  const curves = { ESTR: [{ tenor: 'ON', rate: -0.005 }], CZEONIA: [{ tenor: '3M', rate: 0.03575001 }] }
  const latest = { id: runId, asOf: args.asOf, recordedAt: updatedAt, provenance: 'production', indices: ['ESTR'], source: 'old source' }
  const pillar = { date: '2025-01-03', zeroRate: 0.035, discountFactor: 0.999 }

  beforeEach(() => {
    vi.mocked(auth).mockResolvedValue({ user: { ...user, roles: risk.roles } } as never)
  })

  it('pins the previous set and the exact native decimal conversion, then creates the whole set once', async () => {
    expect(checkedArguments(upload, args) && upload.validate!(args)).toBe(true)
    reply({ curveSets: [latest] })
    const reviewed = await (await upload.review!(args, risk)).json()
    expect(reviewed).toEqual({
      previous: { id: runId, recordedAt: updatedAt, provenance: 'production' },
      payload: { asOf: args.asOf, provenance: 'synthetic', source: expect.any(String), curves },
    })
    expect(upstream).toHaveBeenCalledWith(expect.stringMatching('/api/v1/risk/curve-sets[?]limit=1&asOf=2025-01-02$'),
      expect.objectContaining({ method: 'GET', signal: ctx.signal }))
    upstream.mockResolvedValueOnce(Response.json({
      ...reviewed.payload, id: campaignId, recordedAt: updatedAt,
      curves: [{ index: 'ESTR', currency: 'EUR', pillars: [pillar] }, { index: 'CZEONIA', currency: 'CZK', pillars: [pillar] }],
    }, { status: 201 }))
    const result = await upload.execute(args, { ...risk, reviewed })
    expect(result.status).toBe(201)
    expect(await result.json()).toEqual({ id: campaignId, asOf: args.asOf, provenance: 'synthetic', indices: ['ESTR', 'CZEONIA'] })
    expect(upstream).toHaveBeenCalledTimes(2)
    expect(upstream).toHaveBeenLastCalledWith(expect.stringMatching('/api/v1/risk/curve-sets$'), expect.objectContaining({
      method: 'POST', redirect: 'error', body: JSON.stringify(reviewed.payload),
      headers: expect.objectContaining({ authorization: 'Bearer ' + accessToken, 'idempotency-key': ctx.requestId }),
    }))
  })

  it.each([
    { quotes: ['ESTR,7D,2', 'ESTR,1W,2'] }, { quotes: ['ESTR,ON,4', 'ESTR,1D,3'] }, { quotes: ['ESTR,12M,4', 'ESTR,1Y,3'] },
    { quotes: ['ESTR,ON,1e2'] }, { quotes: ['ESTR,ON,50.000001'] }, { quotes: ['ESTR,3W,-5.000001'] },
    { quotes: ['ESTR,3W,0.0000001'] }, { quotes: ['ESTR,3W,2,5'] }, { quotes: ['ESTR,3Y,1'] },
    { quotes: ['__proto__,ON,0'] }, { quotes: [] }, { quotes: Array(101).fill('ESTR,1M,3') },
    { sourceId: 'sandbox-sample', provenance: 'production' }, { sourceId: 'ecb-estr' },
    { asOf: '2025-02-29' }, { asOf: '2999-12-31' }, { provenance: 'unspecified' }, { owner: 'operator' },
  ])('refuses mismatched scope, unreviewable sources and malformed rows %j', change => {
    const input = { ...args, ...change }
    expect(checkedArguments(upload, input) && upload.validate!(input)).toBe(false)
    expect(upstream).not.toHaveBeenCalled()
  })

  it('enforces department permission on both sides and refuses changed quotes', async () => {
    expect((await upload.review!(args, ctx)).status).toBe(403)
    expect((await upload.execute(args, risk)).status).toBe(409)
    reply({ curveSets: [] })
    const reviewed = await (await upload.review!(args, risk)).json()
    expect((await upload.execute({ ...args, quotes: ['ESTR,1W,1'] }, { ...risk, reviewed })).status).toBe(409)
    vi.mocked(auth).mockResolvedValue({ user } as never)
    expect((await upload.execute(args, { ...risk, reviewed })).status).toBe(403)
    expect(upstream).toHaveBeenCalledTimes(1)
  })

  it('refuses another date and keeps an uncertain submission unknown without retrying', async () => {
    reply({ curveSets: [{ ...latest, asOf: '2025-01-01' }] }, { curveSets: [] })
    expect((await upload.review!(args, risk)).status).toBe(502)
    const reviewed = await (await upload.review!(args, risk)).json()
    upstream.mockResolvedValueOnce(Response.json({ source: 'private' }, { status: 202 }))
    expect((await upload.execute(args, { ...risk, reviewed })).status).toBe(502)
    expect(upstream).toHaveBeenCalledTimes(3)
  })
})
