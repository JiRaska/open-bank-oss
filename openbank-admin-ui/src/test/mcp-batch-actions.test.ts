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
  id: runId, campaignId, state: 'HELD', admitted: 8, failures: 1, audienceCount: 20,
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
    reply(campaign, [], { ...run, state: 'PREPARING' })
    const preview = await start.review!({ campaignId }, ctx)
    expect(await preview.json()).toEqual({ campaignId, segmentRef: campaign.segmentRef, updatedAt, latest: null })
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
    const result = await start.execute({ campaignId }, ctx)
    expect(result.status).toBe(202)
    expect(await result.json()).toMatchObject({ id: runId, state: 'PREPARING' })
    expect(upstream).toHaveBeenLastCalledWith(expect.stringMatching('/api/v1/campaigns/' + campaignId + '/bulk-runs$'),
      expect.objectContaining({ method: 'POST', signal: ctx.signal, headers: { authorization: 'Bearer ' + accessToken, 'x-request-id': ctx.requestId } }))
    expect(upstream.mock.calls[2][1]?.body).toBeUndefined()
  })

  it('binds a new start to the latest completed run and rejects overlapping work', async () => {
    const completed = { ...run, state: 'COMPLETED' }
    reply(campaign, [completed], campaign, [completed], campaign, [run])
    expect((await start.review!({ campaignId }, ctx)).status).toBe(409)
    const next = { campaignId, previousRunId: runId }
    expect((await start.review!(next, ctx)).ok).toBe(true)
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

  it('returns progress without party cursor, operators or errors and resumes by immutable run ID', async () => {
    reply(run, campaign, run, { ...run, state: 'RUNNING' })
    const progress = await action('campaignProgress').execute({ campaignId, runId }, ctx)
    const { runs } = await progress.json()
    expect(runs).toEqual([{ id: runId, campaignId, admitted: 8, failures: 1, audienceCount: 20, state: 'HELD', updatedAt }])
    const review = await resume.review!(args, ctx)
    expect((await review.json()).latest).toEqual(runs[0])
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
      expect.objectContaining({ method: 'GET', body: undefined }))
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
