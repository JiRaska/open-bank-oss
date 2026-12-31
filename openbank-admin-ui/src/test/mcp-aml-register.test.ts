// SPDX-License-Identifier: Apache-2.0
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { auth } from '@/auth'
import { ROLES } from '@/lib/auth/roles'
import { amlRegister } from '@/lib/agent/actions/amlRegister'
import { checkedArguments } from '@/lib/agent/actions/schema'
import type { ActionContext } from '@/lib/agent/actions/contract'

vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth: vi.fn() }))
vi.mock('@/lib/services/bff', () => ({ serverSvcUrl: vi.fn((_service, _domain, _port, path) => path) }))

const context: ActionContext = {
  userId: 'staff-42', roles: [ROLES.ADMIN], requestId: '89485d89-b04a-48a5-b473-ac21a1b96981',
  signal: new AbortController().signal, request: new NextRequest('https://example.test/api/agent/actions'),
}
const staff = { id: context.userId, roles: context.roles, accessToken: 'staff-token' }
const list = amlRegister.find(item => item.name === 'admin.approvals.amlQueue')!
const detail = amlRegister.find(item => item.name === 'admin.approvals.amlCase')!
const id = '60399d89-b04a-48a5-b473-ac21a1b96981'
const second = '15dc10af-3c2b-47b6-bf58-459aad028eba'
const time = '2026-02-01T04:30:00Z'
const row = {
  id, createdAt: time, updatedAt: time, screenedAt: time, decidedAt: null, status: 'OPEN', riskLevel: 'MEDIUM',
  partyId: 'private-party', accountId: 'private-account', transactionId: 'private-payment', customerReference: 'private-reference',
  screeningType: 'MANUAL_INVESTIGATION', alertCode: 'private-code', alertDetail: 'private-detail', matchedEntity: 'private-match',
  assignedAnalyst: 'private-analyst', decidedBy: 'private-staff', decisionReason: 'private-reason',
  unknownReport: 'private-report', movementService: 'private-source', requiresFourEyesDisposition: true,
}
const urgent = { ...row, id: second, createdAt: '2026-02-01T08:30:00Z', riskLevel: 'CRITICAL', assignedAnalyst: null }
const upstream = vi.fn()

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(new Date('2026-02-01T12:30:00Z'))
  vi.mocked(auth).mockResolvedValue({ user: staff } as never)
  vi.stubGlobal('fetch', upstream.mockReset())
})
afterEach(() => { vi.unstubAllGlobals() ; vi.useRealTimers() })

describe('AML operator register metadata', () => {
  it('uses the single native staff snapshot, normal queue priority and a positive output allowlist', async () => {
    upstream.mockResolvedValueOnce(Response.json([row, urgent]))
    const result = await list.execute({ limit: 1 }, context)
    expect(await result.json()).toEqual({
      items: [{ id: second, riskLevel: 'CRITICAL', status: 'OPEN', assigned: false, ageHours: 4 }],
      snapshotCount: 2, matchedCount: 2, truncated: true,
    })
    expect(upstream).toHaveBeenCalledTimes(1)
    expect(upstream).toHaveBeenCalledWith('/api/v1/aml/cases', expect.objectContaining({
      headers: { Authorization: 'Bearer staff-token' }, method: 'GET', cache: 'no-store', redirect: 'error',
    }))
  })

  it.each([
    [{ oldestFirst: true }, [id, second]],
    [{ status: 'OPEN', unassigned: true }, [second]],
    [{ status: 'ESCALATED' }, []],
    [{ riskLevel: 'MEDIUM' }, [id]],
  ] as const)('filters the native snapshot with %j before limiting', async (args, expected) => {
    upstream.mockResolvedValueOnce(Response.json([row, urgent]))
    const body = await (await list.execute(args, context)).json()
    expect(body.items.map((item: { id: string }) => item.id)).toEqual(expected)
    expect(body.snapshotCount).toBe(2)
    expect(body.matchedCount).toBe(expected.length)
    expect(JSON.stringify(body)).not.toContain('private')
    expect(upstream.mock.calls[0][0]).toBe('/api/v1/aml/cases')
  })

  it('returns only typed metadata for the exact authorized case', async () => {
    upstream.mockResolvedValueOnce(Response.json(row))
    const result = await detail.execute({ id }, context)
    expect(await result.json()).toEqual({ id, riskLevel: 'MEDIUM', status: 'OPEN', assigned: true, ageHours: 8 })
    expect(upstream).toHaveBeenCalledWith('/api/v1/aml/cases/' + id, expect.objectContaining({ method: 'GET' }))
  })

  it.each([401, 403, 404, 429, 503])('preserves the service refusal %s and suppresses raw errors', async status => {
    upstream.mockResolvedValueOnce(Response.json(row, { status }))
    const result = await detail.execute({ id }, context)
    expect(result.status).toBe(status)
    expect(await result.text()).not.toContain('private')
    expect(upstream).toHaveBeenCalledTimes(1)
  })

  it('rejects invalid IDs, unknown filters, hidden input fields and free-text queries', async () => {
    for (const extra of [{ partyId: id }, { search: 'private' }, { offset: 1 }, { status: 'BAD' }, { limit: 51 }, { limit: 0 }]) {
      expect(checkedArguments(list, extra)).toBe(false)
    }
    expect(checkedArguments(detail, { id, fields: ['alertDetail'] })).toBe(false)
    expect((await detail.execute({ id: '../reports' }, context)).status).toBe(400)
    expect(upstream).not.toHaveBeenCalled()
  })

  it.each([{ id: 'other' }, { roles: [ROLES.OPERATOR] }, { roles: [ROLES.DEMO, ROLES.ADMIN] }, { accessToken: '' }])(
    'rechecks staff identity and grants before contacting the service %j', async patch => {
      vi.mocked(auth).mockResolvedValue({ user: { ...staff, ...patch } } as never)
      expect((await list.execute({}, context)).status).toBe(403)
      expect((await detail.execute({ id }, context)).status).toBe(403)
      expect(upstream).not.toHaveBeenCalled()
    })

  it('fails closed on malformed, mismatched and duplicate cases even outside the requested filter', async () => {
    for (const body of [[row, row], [row, { ...urgent, id: 'private' }], [row, { ...urgent, status: 'free-text' }], {}]) {
      upstream.mockResolvedValueOnce(Response.json(body))
      expect((await list.execute({ riskLevel: 'MEDIUM' }, context)).status).toBe(502)
    }
    for (const body of [urgent, { ...row, riskLevel: 'private' }, null]) {
      upstream.mockResolvedValueOnce(Response.json(body))
      expect((await detail.execute({ id }, context)).status).toBe(502)
    }
  })
})
