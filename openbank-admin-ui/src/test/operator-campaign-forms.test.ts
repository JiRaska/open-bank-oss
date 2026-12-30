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

beforeEach(() => {
  upstream.mockReset()
  vi.stubGlobal('fetch', upstream)
  vi.stubEnv('OBO_MCP_ENABLED', 'true')
  const user = { id: 'operator', accessToken: 'test.' + Buffer.from(JSON.stringify({ sub: 'operator', preferred_username: 'checker' })).toString('base64url') + '.test', roles: ['ROLE_OPERATOR'], acr: STEP_UP_ACR, authTime: Math.floor(Date.now() / 1000) }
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
    const confirmed = await review(request('operator-review', { ...draft, confirmed: true, challenge: evidence.challenge }))
    expect(confirmed.status).toBe(200)
    expect(upstream).toHaveBeenCalledTimes(4)
    const [url, options] = upstream.mock.calls[3]
    expect(String(url).endsWith('/' + expected.id + suffix)).toBe(true)
    expect(options?.method).toBe('POST')
    expect(options?.body).toBeUndefined()
    expect(new Headers(options?.headers).get('idempotency-key')).toBe(result.requestId)
  })

  it('refuses the maker, an ambiguous program and a draft in the wrong state', async () => {
    upstream.mockResolvedValueOnce(Response.json({ ...campaign, createdBy: 'CHECKER', state: 'PENDING_APPROVAL' }))
      .mockResolvedValueOnce(Response.json([{ ...program, maker: 'operator' }]))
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

  it.each([['pause', 'ACTIVE'], ['resume', 'PAUSED'], ['close', 'ACTIVE'], ['enrol', 'ACTIVE']])(
    'checks live evidence and leaves %s in the campaign screen', async (operation, state) => {
      upstream.mockResolvedValueOnce(Response.json({ ...campaign, approvedBy: 'other', state }))
      const { result } = await prepare('campaign.' + operation, { campaignId })
      expect(result.state).toBe('handoff')
      expect(result).not.toHaveProperty('ticket')
      expect(result.snapshot.evidence.href).toBe('/campaigns/' + campaignId)
      expect(upstream).toHaveBeenCalledOnce()
      expect(upstream.mock.calls[0][1]?.method).toBe('GET')
    })
})
