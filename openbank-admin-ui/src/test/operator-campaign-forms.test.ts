// SPDX-License-Identifier: Apache-2.0
// @vitest-environment node
import { NextRequest } from 'next/server'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { auth } from '@/auth'
import { POST as mcp } from '@/app/api/agent/admin-mcp/route'
import { POST as review } from '@/app/api/agent/operator-review/route'
import { STEP_UP_ACR } from '@/lib/auth/authContext'
import { operatorCeiling } from '@/lib/agent/actions/delegation'

vi.mock('@/auth', () => ({ auth: vi.fn() }))
vi.mock('@/lib/agent/actions/delegation', () => ({ operatorCeiling: vi.fn() }))

const upstream = vi.fn<typeof fetch>()
const campaignId = 'c1427f99-6ae5-4db4-b59c-0123456789ab'
const runId = 'a4d93145-fecc-421e-87a2-0123456789ab'
const updatedAt = '2026-02-01T10:00:00Z'
function request(path: string, body: unknown) {
  return new NextRequest('https://admin.test/api/agent/' + path, {
    method: 'POST', headers: { 'content-type': 'application/json', 'sec-fetch-site': 'same-origin',
      ...(path === 'operator-review' ? { 'x-openbank-review': 'human' } : {}) },
    body: JSON.stringify(body),
  })
}

let currentActor: string
beforeEach(() => {
  upstream.mockReset()
  vi.stubGlobal('fetch', upstream)
  vi.stubEnv('OBO_MCP_ENABLED', 'true')
  // The dispatcher remembers consumed intents per human, across sessions.
  currentActor = crypto.randomUUID()
  const user = { id: currentActor, accessToken: 'test.' + Buffer.from(JSON.stringify({ sub: currentActor, preferred_username: 'checker' })).toString('base64url') + '.test', roles: ['ROLE_OPERATOR'], acr: STEP_UP_ACR, authTime: Math.floor(Date.now() / 1000) }
  vi.mocked(auth).mockImplementation((async () => ({ user })) as never)
  vi.mocked(operatorCeiling).mockResolvedValue({ id: crypto.randomUUID(), roles: user.roles })
})

afterEach(() => {
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  vi.resetAllMocks()
})

const campaign = {
  id: campaignId, name: 'reviewed', goal: 'retention', productKind: 'NONE', createdBy: 'creator',
  approvedBy: null, updatedAt, segmentRef: { name: 'audience', version: 1 }, holdoutPercent: 0,
  steps: [{ order: 1, template: 'pilot', channel: 'EMAIL', delaySeconds: 0, variables: { private: 'hidden-variable' } }],
}
const program = {
  id: runId, name: 'test-program', version: 1, rewardAmount: 100, currency: 'CZK', qualifyingEvent: 'account.opened',
  attributionWindowEndsAt: '2029-01-02T00:00:00Z', status: 'DRAFT', maker: 'creator', checker: null,
}

async function prepare(name: string, args: object) {
  const res = await mcp(request('admin-mcp', {
    jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'admin.form.' + name, arguments: args },
  }))
  return { status: res.status, result: (await res.json()).result?.structuredContent }
}

describe('campaign lifecycle forms', () => {
  it.each([
    ['campaign.pause', { campaignId }, { ...campaign, state: 'ACTIVE', approvedBy: 'other' }, { ...campaign, state: 'PAUSED', approvedBy: 'other' }, '/pause'],
    ['campaign.resume', { campaignId }, { ...campaign, state: 'PAUSED', approvedBy: 'other' }, { ...campaign, state: 'ACTIVE', approvedBy: 'other' }, '/resume'],
    ['campaign.close', { campaignId }, { ...campaign, state: 'ACTIVE', approvedBy: 'other' }, { ...campaign, state: 'CLOSED', approvedBy: 'other' }, '/close'],
    ['campaign.close', { campaignId }, { ...campaign, state: 'PAUSED', approvedBy: 'other' }, { ...campaign, state: 'CLOSED', approvedBy: 'other' }, '/close'],
    ['campaign.submit', { campaignId }, { ...campaign, state: 'DRAFT' }, { ...campaign, state: 'PENDING_APPROVAL' }, '/submit'],
    ['campaign.activate', { campaignId }, { ...campaign, state: 'PENDING_APPROVAL' }, { ...campaign, state: 'ACTIVE', approvedBy: 'checker' }, '/activate'],
    ['referral.publish', { programId: runId }, [program], { ...program, status: 'PUBLISHED', checker: 'checker' }, '/publish'],
  ] as const)('reviews and executes %s under the current identity only', async (name, args, current, expected, suffix) => {
    for (let i = 0; i < 3; i++) upstream.mockResolvedValueOnce(Response.json(current))
    upstream.mockResolvedValueOnce(Response.json(expected))
    const { result } = await prepare(name, args)
    expect(result.state).toBe('awaiting_human')
    expect(result).not.toHaveProperty('challenge')
    const draft = { name: 'admin.form.' + name, arguments: args, ticket: result.ticket }
    const display = await review(request('operator-review', { ...draft, inspect: true }))
    expect(display.status).toBe(200)
    const evidence = await display.json()
    expect(JSON.stringify(evidence)).not.toContain('hidden-variable')
    expect(evidence.snapshot.fields).toEqual(args)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
    const confirmed = await review(request('operator-review', { ...draft, confirmed: true, challenge: evidence.challenge,
      ...(name === 'campaign.close' ? { confirmation: campaignId } : {}) }))
    expect(confirmed.status).toBe(200)
    expect(upstream).toHaveBeenCalledTimes(4)
    const [url, options] = upstream.mock.calls[3]
    expect(String(url).endsWith('/' + expected.id + suffix)).toBe(true)
    expect(options?.method).toBe('POST')
    expect(options?.body).toBeUndefined()
    expect(new Headers(options?.headers).get('idempotency-key')).toBe(result.requestId)
  })

  it.each([
    ['pause', 'PAUSED', 'reviewer'], ['resume', 'ACTIVE', 'reviewer'], ['close', 'CLOSED', 'reviewer'],
    ['pause', 'ACTIVE', null], ['resume', 'PAUSED', campaign.createdBy], ['close', 'ACTIVE', 'CREATOR'],
  ])('refuses invalid %s state %s or missing independent approval', async (action, state, approvedBy) => {
    upstream.mockResolvedValueOnce(Response.json({ ...campaign, state, approvedBy }))
    const { status } = await prepare('campaign.' + action, { campaignId })
    expect([403, 409]).toContain(status)
    expect(upstream).toHaveBeenCalledOnce()
  })

  it.each([undefined, runId])('refuses permanent closure without exact campaign re-entry (%s)', async confirmation => {
    const current = { ...campaign, state: 'ACTIVE', approvedBy: 'other' }
    for (let i = 0; i < 3; i++) upstream.mockResolvedValueOnce(Response.json(current))
    const { result } = await prepare('campaign.close', { campaignId })
    const draft = { name: 'admin.form.campaign.close', arguments: { campaignId }, ticket: result.ticket }
    const display = await review(request('operator-review', { ...draft, inspect: true }))
    const { challenge } = await display.json()
    const resultOfReview = await review(request('operator-review', { ...draft, confirmed: true, challenge, confirmation }))
    expect(resultOfReview.status).toBe(403)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('enrol uses the native bounded job after human confirmation and never the synchronous small audience API', async () => {
    const current = { ...campaign, approvedBy: 'reviewer', state: 'ACTIVE' }
    for (let i = 0; i < 3; i++) upstream.mockResolvedValueOnce(Response.json(current)).mockResolvedValueOnce(Response.json([]))
    upstream.mockResolvedValueOnce(Response.json({
      id: runId, campaignId, state: 'PREPARING', admitted: 0, failures: 0, audienceCount: null, updatedAt,
      cursor: 'hidden-variable',
    }, { status: 201 }))
    const { result } = await prepare('campaign.enrol', { campaignId })
    expect(result.state).toBe('awaiting_human')
    const draft = { name: 'admin.form.campaign.enrol', arguments: { campaignId }, ticket: result.ticket }
    const display = await review(request('operator-review', { ...draft, inspect: true }))
    expect(display.status).toBe(200)
    const evidence = await display.json()
    expect(evidence.snapshot.evidence).toMatchObject({
      segmentRef: campaign.segmentRef, updatedAt,
      audience: { selection: 'LIVE_SEGMENT_AT_EXTRACTION', maximumRecipients: 100000, count: null },
      outcome: expect.stringContaining('campaignProgress'),
    })
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
    const confirmed = await review(request('operator-review', { ...draft, confirmed: true, challenge: evidence.challenge }))
    expect(confirmed.status).toBe(200)
    expect(await confirmed.json()).toMatchObject({ state: 'accepted', result: { id: runId, campaignId } })
    expect(upstream.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
    expect(upstream).toHaveBeenLastCalledWith(expect.stringMatching('/campaigns/' + campaignId + '/bulk-runs$'),
      expect.objectContaining({ method: 'POST' }))
  })

  it('refuses the maker, an ambiguous program and a draft in the wrong state', async () => {
    const maker = currentActor
    upstream.mockResolvedValueOnce(Response.json({ ...campaign, createdBy: 'CHECKER', state: 'PENDING_APPROVAL' }))
      .mockResolvedValueOnce(Response.json([{ ...program, maker }]))
      .mockResolvedValueOnce(Response.json([program, program]))
      .mockResolvedValueOnce(Response.json({ ...campaign, state: 'ACTIVE' }))
    expect((await prepare('campaign.activate', { campaignId })).status).toBe(403)
    expect((await prepare('referral.publish', { programId: runId })).status).toBe(403)
    expect((await prepare('referral.publish', { programId: runId })).status).toBe(409)
    expect((await prepare('campaign.submit', { campaignId })).status).toBe(409)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('invalidates an invisible variable change between prepare and review', async () => {
    const current = { ...campaign, state: 'PENDING_APPROVAL' }
    upstream.mockResolvedValueOnce(Response.json(current)).mockResolvedValueOnce(Response.json({
      ...current, steps: [{ ...campaign.steps[0], variables: { private: 'changed' } }],
    }))
    const { result } = await prepare('campaign.activate', { campaignId })
    const response = await review(request('operator-review', {
      name: 'admin.form.campaign.activate', arguments: { campaignId }, ticket: result.ticket, inspect: true,
    }))
    expect(response.status).toBe(409)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })
})

describe('campaign definition forms', () => {
  const values = {
    name: campaign.name, goal: campaign.goal, productKind: campaign.productKind,
    segmentName: campaign.segmentRef.name, segmentVersion: campaign.segmentRef.version,
    templates: ['OFFER', 'OFFER_PUSH'], spacingSeconds: 86400,
    offerTitle: 'Available in the app', offerText: 'See the details', ctaText: 'Open',
  }
  const catalog = [
    { template: 'OFFER', channel: 'EMAIL', variables: ['offerTitle', 'offerText', 'ctaText'] },
    { template: 'OFFER_PUSH', channel: 'PUSH', variables: ['offerTitle'] },
  ]
  const steps = [
    { order: 1, template: 'OFFER', channel: 'EMAIL', delaySeconds: 0,
      variables: { offerTitle: values.offerTitle, offerText: values.offerText, ctaText: values.ctaText } },
    { order: 2, template: 'OFFER_PUSH', channel: 'PUSH', delaySeconds: 86400, variables: { offerTitle: values.offerTitle } },
  ]
  const draft = { ...campaign, state: 'DRAFT', createdBy: 'checker', steps }
  const revision = { ...values, campaignId, expectedUpdatedAt: updatedAt, replaceDefinition: true }

  async function commit(name: string, args: object) {
    const { result } = await prepare('campaign.' + name, args)
    expect(result?.state).toBe('awaiting_human')
    const command = { name: 'admin.form.campaign.' + name, arguments: args, ticket: result.ticket }
    const display = await review(request('operator-review', { ...command, inspect: true }))
    expect(display.status).toBe(200)
    const evidence = await display.json()
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
    return review(request('operator-review', { ...command, confirmed: true, challenge: evidence.challenge }))
  }

  it.each([false, true])('uses the service catalogue and only saves a maker-owned draft (replace=%s)', async revise => {
    for (let i = 0; i < 3; i++) {
      if (revise) upstream.mockResolvedValueOnce(Response.json(draft))
      upstream.mockResolvedValueOnce(Response.json(catalog))
    }
    upstream.mockResolvedValueOnce(Response.json(draft, { status: revise ? 200 : 201 }))
    const result = await commit(revise ? 'reviseDraft' : 'createDraft', revise ? revision : values)
    expect(result.status).toBe(200)
    expect(await result.json()).toMatchObject({ result: { id: campaignId, state: 'DRAFT', updatedAt } })
    const [url, options] = upstream.mock.calls.at(-1)!
    expect(String(url).endsWith('/api/v1/campaigns' + (revise ? '/' + campaignId : ''))).toBe(true)
    expect(options?.method).toBe(revise ? 'PUT' : 'POST')
    expect(JSON.parse(String(options?.body))).toEqual({
      name: values.name, goal: values.goal, productKind: values.productKind,
      segmentName: values.segmentName, segmentVersion: values.segmentVersion, holdoutPercent: 0, steps,
    })
  })

  it('refuses writes without an explicit product classification and rejects actor, recipient and content overrides', async () => {
    const invalid = [
      { ...values, productKind: undefined }, { ...values, createdBy: 'other' }, { ...values, approvedBy: 'other' },
      { ...values, partyIds: [runId] }, { ...values, templates: ['../contacts'] },
      { ...values, holdoutPercent: 51 }, { ...values, holdoutPercent: 10 },
      { ...values, cadence: 'DAILY', trigger: 'new-client' }, { ...values, offerTitle: '<script>example</script>' },
    ]
    for (const input of invalid) expect((await prepare('campaign.createDraft', input)).status).toBe(400)
    expect((await prepare('campaign.reviseDraft', { ...revision, replaceDefinition: false })).status).toBe(400)
    expect(upstream).not.toHaveBeenCalled()
  })

  it('requires live catalogue membership and blocks unsafe push variables', async () => {
    upstream.mockResolvedValueOnce(Response.json([])).mockResolvedValueOnce(Response.json([
      catalog[0], { ...catalog[1], variables: ['offerTitle', 'offerText'] },
    ]))
    expect((await prepare('campaign.createDraft', values)).status).toBe(409)
    expect((await prepare('campaign.createDraft', values)).status).toBe(409)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('refuses a stale, foreign or already-submitted definition without writing', async () => {
    for (const mismatch of [{ updatedAt: 'different' }, { createdBy: 'another' }, { state: 'PENDING_APPROVAL' }, { id: runId }]) {
      upstream.mockResolvedValueOnce(Response.json({ ...draft, ...mismatch }))
      expect([403, 409]).toContain((await prepare('campaign.reviseDraft', revision)).status)
    }
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('rejects a catalogue change after human inspection', async () => {
    upstream.mockResolvedValueOnce(Response.json(catalog)).mockResolvedValueOnce(Response.json(catalog))
      .mockResolvedValueOnce(Response.json([{ ...catalog[0], channel: 'BANNER' }, catalog[1]]))
    expect((await commit('createDraft', values)).status).toBe(409)
    expect(upstream).toHaveBeenCalledTimes(3)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('copies the exact source to a new unapproved ID without a body or approval transfer', async () => {
    const source = { ...campaign, state: 'ACTIVE', approvedBy: 'independent' }
    for (let i = 0; i < 3; i++) upstream.mockResolvedValueOnce(Response.json(source))
    upstream.mockResolvedValueOnce(Response.json({ ...campaign, state: 'DRAFT', createdBy: 'checker', id: runId }, { status: 201 }))
    const response = await commit('duplicate', { campaignId })
    expect(response.ok).toBe(true)
    expect(await response.json()).toMatchObject({ result: { id: runId, state: 'DRAFT' } })
    expect(upstream).toHaveBeenLastCalledWith(expect.stringContaining('/campaigns/' + campaignId + '/duplicate'),
      expect.objectContaining({ method: 'POST' }))
    expect(upstream.mock.calls[3][1]?.body).toBeUndefined()
  })

  it('keeps an ambiguous accepted response unknown, without retry or completion', async () => {
    for (let i = 0; i < 3; i++) upstream.mockResolvedValueOnce(Response.json(catalog))
    upstream.mockResolvedValueOnce(Response.json({ queued: true }, { status: 202 }))
    expect((await commit('createDraft', values)).status).toBe(502)
    expect(upstream).toHaveBeenCalledTimes(4)
  })
})
