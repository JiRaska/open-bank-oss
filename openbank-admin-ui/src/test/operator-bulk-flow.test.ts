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
const name = 'admin.bulk.startCampaign'
const campaignId = 'c1427f99-6ae5-4db4-b59c-0123456789ab'
const runId = 'a4d93145-fecc-421e-87a2-0123456789ab'
const updatedAt = '2026-02-01T10:00:00Z'
const campaign = {
  id: campaignId, state: 'ACTIVE', updatedAt, createdBy: 'creator', approvedBy: 'checker',
  segmentRef: { name: 'reviewed-audience', version: 3 }, privateNotes: 'internal-only',
}
const run = {
  id: runId, campaignId, state: 'PREPARING', admitted: 0, failures: 0, audienceCount: null, updatedAt,
}
const args = { campaignId }
const reads = () => upstream.mockResolvedValueOnce(Response.json(campaign)).mockResolvedValueOnce(Response.json([]))

function request(path: string, body: unknown) {
  return new NextRequest('https://admin.test/api/agent/' + path, {
    method: 'POST', headers: { 'content-type': 'application/json', 'sec-fetch-site': 'same-origin',
      ...(path === 'operator-review' ? { 'x-openbank-review': 'human' } : {}) },
    body: JSON.stringify(body),
  })
}

async function prepare() {
  reads()
  const response = await mcp(request('admin-mcp', {
    jsonrpc: '2.0', id: 8, method: 'tools/call', params: { name, arguments: args },
  }))
  expect(response.status).toBe(200)
  const rpc = await response.json()
  const result = rpc.result.structuredContent
  expect(result.state).toBe('awaiting_human')
  expect(result).not.toHaveProperty('challenge')
  expect(result).not.toHaveProperty('snapshot')
  expect(JSON.stringify(rpc)).not.toContain('internal-only')
  expect(upstream.mock.calls.map(([, options]) => options?.method)).toEqual(['GET', 'GET'])
  return { name, arguments: args, ticket: result.ticket }
}

async function inspect() {
  const draft = await prepare()
  reads()
  const response = await review(request('operator-review', { ...draft, inspect: true }))
  expect(response.status).toBe(200)
  const evidence = await response.json()
  expect(evidence.snapshot.fields).toEqual(args)
  expect(evidence.snapshot.evidence).toEqual({
    campaignId, segmentRef: campaign.segmentRef, updatedAt, latest: null,
    audience: {
      selection: 'LIVE_SEGMENT_AT_EXTRACTION', snapshotAt: null, count: null, maximumRecipients: 100000,
      scope: expect.stringContaining('Membership'), limit: expect.stringContaining('lower limit'),
    },
    outcome: expect.stringContaining('campaignProgress'),
  })
  expect(evidence.challenge).toEqual(expect.any(String))
  expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  return { ...draft, confirmed: true, challenge: evidence.challenge }
}

beforeEach(() => {
  upstream.mockReset()
  vi.stubGlobal('fetch', upstream)
  vi.stubEnv('OBO_MCP_ENABLED', 'true')
  const user = { id: crypto.randomUUID(), accessToken: crypto.randomUUID(), roles: ['ROLE_OPERATOR'], acr: STEP_UP_ACR, authTime: Math.floor(Date.now() / 1000) }
  vi.mocked(auth).mockImplementation((async () => ({ user })) as never)
  vi.mocked(operatorCeiling).mockResolvedValue({ id: crypto.randomUUID(), roles: user.roles })
})

afterEach(() => {
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  vi.resetAllMocks()
})

describe('MCP bulk campaign through the real review dispatcher and campaign adapter', () => {
  it('starts exactly one service-owned run after a matching review and reports acceptance', async () => {
    const command = await inspect()
    reads().mockResolvedValueOnce(Response.json({ ...run, privateNotes: 'internal-only' }, { status: 202 }))
    const result = await review(request('operator-review', command))
    expect(result.status).toBe(200)
    const body = await result.json()
    expect(body).toMatchObject({ state: 'accepted', result: run })
    expect(JSON.stringify(body)).not.toContain('internal-only')
    expect(upstream).toHaveBeenCalledTimes(7)
    const [url, options] = upstream.mock.calls[6]
    expect(new URL(String(url)).pathname).toBe('/api/v1/campaigns/' + campaignId + '/bulk-runs')
    expect(options).toMatchObject({ method: 'POST', redirect: 'error', cache: 'no-store' })
    expect(options?.body).toBeUndefined()
    expect(new Headers(options?.headers).get('x-request-id')).toBe(body.requestId)
    expect(vi.mocked(operatorCeiling)).toHaveBeenCalledTimes(3)
    expect((await review(request('operator-review', command))).status).toBe(409)
    expect(upstream).toHaveBeenCalledTimes(7)
  })

  it('preserves a native service refusal, with no automatic retry and no reusable challenge', async () => {
    const command = await inspect()
    reads().mockResolvedValueOnce(Response.json({ error: 'internal-only' }, { status: 409 }))
    const refused = await review(request('operator-review', command))
    expect(refused.status).toBe(409)
    expect(await refused.json()).toEqual({ error: 'domain_refused' })
    expect((await review(request('operator-review', command))).status).toBe(409)
    expect(upstream.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
  })

  it('blocks changed audience evidence before queuing any job', async () => {
    const command = await inspect()
    upstream.mockResolvedValueOnce(Response.json({ ...campaign, segmentRef: { ...campaign.segmentRef, version: 4 } }))
      .mockResolvedValueOnce(Response.json([]))
    const result = await review(request('operator-review', command))
    expect(result.status).toBe(409)
    expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('rejects a maker matching the campaign checker before reading recipients', async () => {
    upstream.mockResolvedValueOnce(Response.json({ ...campaign, approvedBy: campaign.createdBy.toUpperCase() }))
    const response = await mcp(request('admin-mcp', {
      jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name, arguments: args },
    }))
    expect(response.status).toBe(409)
    expect(upstream).toHaveBeenCalledOnce()
  })
})
