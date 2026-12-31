// SPDX-License-Identifier: Apache-2.0
import { NextRequest } from 'next/server'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { auth } from '@/auth'
import { POST as mcp } from '@/app/api/agent/admin-mcp/route'
import { POST as review } from '@/app/api/agent/operator-review/route'
import { STEP_UP_ACR } from '@/lib/auth/authContext'
import { operatorCeiling } from '@/lib/agent/actions/delegation'
import { operatorActions, actionTools, dispatchAction, type Staff } from '@/lib/agent/actions/dispatcher'
import { checkedArguments } from '@/lib/agent/actions/schema'
import type { OperatorAction } from '@/lib/agent/actions/contract'

const mocks = vi.hoisted(() => ({ send: vi.fn(), review: vi.fn() }))
vi.mock('@/auth', () => ({ auth: vi.fn() }))
vi.mock('@/lib/agent/actions/delegation', () => ({ operatorCeiling: vi.fn() }))
vi.mock('@/app/api/agent/obo-mcp/route', () => ({ POST: vi.fn() }))
vi.mock('@/lib/agent/actions/approvals', () => ({ approvalActions: [{
  name: 'admin.approvals.sample', description: 'Review one case', fields: {
    id: { type: 'string', required: true, format: 'uuid' },
    approve: { type: 'boolean', required: true },
  }, permission: 'operator-approvals:decide', path: '/approvals', effect: 'decide',
  review: mocks.review, execute: mocks.send,
}] }))
vi.mock('@/lib/agent/actions/forms', () => ({ formActions: [] }))
vi.mock('@/lib/agent/actions/batch', () => ({ batchActions: [] }))

const name = 'admin.approvals.sample'
const args = { id: '00000000-0000-4000-8000-000000000022', approve: false }
let staff: Staff
function request(body: unknown, site = 'same-origin') {
  return new NextRequest('https://example.test/api/agent/operator-review', {
    method: 'POST', headers: { 'content-type': 'application/json', 'sec-fetch-site': site, 'x-openbank-review': 'human' },
    body: JSON.stringify(body),
  })
}
async function prepare() {
  const response = await mcp(request({
    jsonrpc: '2.0', id: 8, method: 'tools/call', params: { name, arguments: args },
  }))
  const data = await response.json()
  expect(response.status).toBe(200)
  expect(data.result.structuredContent.state).toBe('awaiting_human')
  expect(mocks.send).not.toHaveBeenCalled()
  expect(data.result.structuredContent).not.toHaveProperty('snapshot')
  expect(data.result.structuredContent).not.toHaveProperty('challenge')
  const base = { name, arguments: args, ticket: data.result.structuredContent.ticket }
  expect((await review(request({ ...base, confirmed: true }))).ok).toBe(false)
  const evidence = await (await review(request({ ...base, inspect: true }))).json()
  expect(evidence.snapshot.fields).toEqual(args)
  return { ...base, challenge: evidence.challenge, confirmed: true }
}

beforeEach(() => {
  // Each test is an independent operator session. Within a test the same
  // identity remains bound even if its authentication token is refreshed.
  const shared = globalThis as typeof globalThis & { operatorDispositions?: Map<string, number> }
  shared.operatorDispositions?.clear()
  vi.stubEnv('OBO_MCP_ENABLED', 'true')
  staff = { id: 'checker', accessToken: crypto.randomUUID(), roles: ['ROLE_ADMIN'], acr: STEP_UP_ACR, authTime: Math.floor(Date.now() / 1000) }
  vi.mocked(auth).mockImplementation((async () => ({ user: staff })) as never)
  vi.mocked(operatorCeiling).mockResolvedValue({ id: 'live-session', roles: ['ROLE_ADMIN'] })
  vi.spyOn(console, 'info').mockImplementation(() => {})
  mocks.review.mockImplementation(async () => Response.json({ maker: 'other', version: 1 }))
  mocks.send.mockImplementation(async () => Response.json({ state: 'REJECTED' }))
})
afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllEnvs()
  vi.restoreAllMocks()
  vi.resetAllMocks()
})

describe('ADR-0224 independent human disposition', () => {
  it('requires the reference from the fresh human-only evidence at disposition', async () => {
    const tool = operatorActions.find(action => action.name === name)!
    tool.retypeEvidence = 'evidenceReference'
    try {
      mocks.review.mockImplementation(async () => Response.json({ evidenceReference: 'doc-87' }))
      const body = await prepare()
      for (const confirmation of [undefined, args.id, 'doc-88']) {
        expect((await review(request({ ...body, confirmation }))).status).toBe(403)
      }
      expect(mocks.send).not.toHaveBeenCalled()
      expect((await review(request({ ...body, confirmation: 'doc-87' }))).status).toBe(200)
      expect(mocks.send).toHaveBeenCalledTimes(1)
    } finally {
      delete tool.retypeEvidence
    }
  })
  it('coalesces duplicate drafts and invalidates the first display on redisplay', async () => {
    const first = await prepare()
    const second = await prepare()
    expect(first.ticket).toEqual(second.ticket)
    expect(first.challenge).not.toEqual(second.challenge)
    expect((await review(request(first))).status).toBe(409)
    expect((await review(request(second))).status).toBe(200)
    expect(mocks.send).toHaveBeenCalledTimes(1)
  })
  it('rejects oversized JSON before opening a delegated session', async () => {
    const response = await mcp(request({ jsonrpc: '2.0', id: 8, method: 'tools/call',
      params: { name, arguments: { note: 'x'.repeat(131072) } } }))
    expect(response.status).toBe(400)
    expect(operatorCeiling).not.toHaveBeenCalled()
  })
  it('refuses a lost domain grant after the ticket has been issued', async () => {
    const body = await prepare()
    vi.mocked(operatorCeiling).mockResolvedValueOnce({ id: 'live-session', roles: [] })
    expect((await review(request(body))).status).toBe(403)
    expect(mocks.send).not.toHaveBeenCalled()
  })
  it('requires reconciliation before recreating the same committed operation as a new draft', async () => {
    const first = await prepare()
    expect((await review(request(first))).status).toBe(200)
    staff.accessToken = crypto.randomUUID()
    await expect(dispatchAction(request({}), staff, { name, arguments: args }, 'prepare'))
      .rejects.toMatchObject({ status: 409, message: 'reconcile_first' })
    expect(mocks.send).toHaveBeenCalledTimes(1)
  })
  it('only prepares from tools/call, even for an authenticated checker', async () => {
    const body = await prepare()
    expect((await review(request(body, 'cross-site'))).status).toBe(403)
    expect((await review(request({ ...body, confirmed: false }))).status).toBe(400)
    expect((await review(request({ ...body, decidedBy: 'other' }))).status).toBe(400)
    expect((await review(request({ ...body, arguments: { ...args, approve: true } }))).status).toBe(409)
    expect(mocks.send).not.toHaveBeenCalled()
    const result = await Promise.all([review(request(body)), review(request(body))])
    expect(result.map(item => item.status).sort()).toEqual([200, 409])
    expect(mocks.send).toHaveBeenCalledTimes(1)
    expect(mocks.send).toHaveBeenCalledWith(args, expect.objectContaining({ userId: 'checker' }))
    expect(JSON.stringify(vi.mocked(console.info).mock.calls)).not.toContain(args.id)
  })
  it('denies a changed review, switched identity, changed grant or revoked operator session', async () => {
    const body = await prepare()
    staff.id = 'someoneElse'
    expect((await review(request(body))).status).toBe(409)
    staff.id = 'checker'
    staff.roles = ['ROLE_VIEWER']
    expect((await review(request(body))).ok).toBe(false)
    staff.roles = ['ROLE_ADMIN']
    vi.mocked(operatorCeiling).mockResolvedValueOnce(null)
    expect((await review(request(body))).status).toBe(403)
    mocks.review.mockImplementationOnce(async () => Response.json({ maker: 'other', version: 2 }))
    expect((await review(request(body))).status).toBe(409)
    expect(mocks.send).not.toHaveBeenCalled()
  })
  it('requires recent operator authentication on both edges and expires review tickets', async () => {
    vi.useFakeTimers()
    const body = await prepare()
    staff.acr = 'password'
    expect((await review(request(body))).status).toBe(403)
    staff.acr = STEP_UP_ACR
    vi.advanceTimersByTime(91_000)
    expect((await review(request(body))).status).toBe(409)
    expect(mocks.send).not.toHaveBeenCalled()
  })
  it('retains a consumed disposition after an ambiguous upstream failure', async () => {
    const body = await prepare()
    mocks.send.mockRejectedValueOnce(new Error('private'))
    const response = await review(request(body))
    expect(response.status).toBe(502)
    expect(await response.text()).not.toContain('private')
    expect((await review(request(body))).status).toBe(409)
    expect(mocks.send).toHaveBeenCalledTimes(1)
  })
  it('rejects identity fields, stale authority and unsupported domains before dispatch', async () => {
    expect(actionTools(['ROLE_ADMIN', 'ROLE_DEMO'])).toHaveLength(0)
    expect(actionTools(['ROLE_OPERATOR']).map(tool => tool.name)).not.toContain('admin.form.optional')
    for (const input of [{ ...args, maker: 'self' }, { ...args, approve: 'true' }, { id: '../', approve: true }]) {
      await expect(dispatchAction(request({}), staff, { name, arguments: input }, 'prepare')).rejects.toMatchObject({ status: 400 })
    }
    staff.authTime = 0
    await expect(dispatchAction(request({}), staff, { name, arguments: args }, 'prepare')).rejects.toMatchObject({ status: 403 })
    expect(operatorCeiling).not.toHaveBeenCalled()
    expect(mocks.send).not.toHaveBeenCalled()
  })
})

it('validates bounded sets, date validity and integer ranges', () => {
  const tool = { fields: {
    ids: { type: 'array', required: true, maxItems: 2, items: { type: 'string', format: 'uuid' } },
    asOf: { type: 'string', format: 'date' }, limit: { type: 'integer', minimum: 1, maximum: 3 },
  } } as OperatorAction
  const input = { ids: [args.id], asOf: '2024-02-29', limit: 3 }
  expect(checkedArguments(tool, input)).toBe(true)
  for (const change of [{ ids: [] }, { ids: [args.id, args.id] }, { asOf: '2023-02-29' }, { limit: 1.5 }, { limit: 4 }]) {
    expect(checkedArguments(tool, { ...input, ...change })).toBe(false)
  }
})
