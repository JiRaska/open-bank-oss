// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4: the MCP channel health BFF keeps absence, query failure and measured zero distinct.

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', () => ({ auth: vi.fn() }))
import { auth } from '@/auth'

const SESSION = { user: { accessToken: 'operator-token', roles: ['ROLE_OPERATOR'] } }

function vector(result: { metric: Record<string, string>; value: [number, string] }[]) {
  return new Response(JSON.stringify({ status: 'success', data: { resultType: 'vector', result } }), { status: 200 })
}

function respondBy(map: (q: string) => Response) {
  vi.mocked(global.fetch).mockImplementation(async (url: unknown) => {
    const q = decodeURIComponent(String(url).split('query=')[1] ?? '')
    return map(q)
  })
}

beforeEach(() => {
  vi.resetModules()
  vi.mocked(auth).mockResolvedValue(SESSION as never)
  global.fetch = vi.fn() as never
})
afterEach(() => vi.restoreAllMocks())

async function get() {
  const { GET } = await import('@/app/api/delegations/mcp-channel/route')
  return GET()
}

describe('GET /api/delegations/mcp-channel', () => {
  it('rejects an unauthenticated caller', async () => {
    vi.mocked(auth).mockResolvedValue(null as never)
    expect((await get()).status).toBe(401)
  })

  it('refuses a signed-in caller without delegations:view', async () => {
    vi.mocked(auth).mockResolvedValue({ user: { accessToken: 't', roles: ['ROLE_TELLER'] } } as never)
    const res = await get()
    expect(res.status).toBe(403)
    expect(vi.mocked(global.fetch)).not.toHaveBeenCalled()
  })

  it('a failed ALERTS query is null (unknown), not an empty list (none firing)', async () => {
    respondBy(q => (q.includes('ALERTS') ? new Response('boom', { status: 500 }) : vector([])))
    const body = await (await get()).json()
    expect(body.state).toBe('ok')
    expect(body.firingAlerts).toBeNull()
    expect(body.unavailableMetrics).toEqual(['firingAlerts'])
  })

  it('t=0: reachable Prometheus with no customer series reports null, never 0', async () => {
    respondBy(() => vector([]))
    const body = await (await get()).json()
    expect(body.state).toBe('ok')
    expect(body.customerCalls).toBeNull()
    expect(body.syntheticCalls).toBeNull()
    expect(body.successfulBalanceReads).toBeNull()
    expect(body.successfulDraftRequests).toBeNull()
    expect(body.rejectsByLayer).toBeNull()
    expect(body.unavailableMetrics).toEqual([])
    expect(body.activeGrants).toBeNull()
    expect(body.connectedClients).toBeNull()
    expect(body.firingAlerts).toEqual([])
  })

  it('an unreachable Prometheus is unavailable, not an idle channel', async () => {
    vi.mocked(global.fetch).mockRejectedValue(new Error('ECONNREFUSED'))
    expect(await (await get()).json()).toEqual({ state: 'unavailable' })
  })

  it('maps measured series and only ever sends the fixed queries', async () => {
    respondBy(q => {
      if (q.includes('ALERTS')) return vector([{ metric: { alertname: 'McpCustomerDpopRejectSpike' }, value: [0, '1'] }])
      if (q === 'openbank_mcp_channel_active_grants') return vector([{ metric: {}, value: [0, '7'] }])
      if (q === 'openbank_mcp_channel_connected_clients') return vector([{ metric: {}, value: [0, '2'] }])
      if (q.includes('by (layer)')) return vector([
        { metric: { layer: 'dpop' }, value: [0, '12.4'] },
        { metric: { layer: 'throttle' }, value: [0, '3'] },
      ])
      if (q.includes('tool="get_balance",result="SUCCESS"')) return vector([{ metric: {}, value: [0, '8'] }])
      if (q.includes('tool="propose_payment",result="SUCCESS"')) return vector([{ metric: {}, value: [0, '0'] }])
      if (q.includes('synthetic="true"')) return vector([{ metric: {}, value: [0, '5'] }])
      if (q.includes('channel="customer"')) return vector([{ metric: {}, value: [0, '40.2'] }])
      return vector([{ metric: {}, value: [0, '0'] }])
    })
    const body = await (await get()).json()
    expect(body).toMatchObject({
      customerCalls: 40,
      syntheticCalls: 5,
      agentCalls: 0,
      successfulBalanceReads: 8,
      successfulDraftRequests: 0,
      activeGrants: 7,
      connectedClients: 2,
      unavailableMetrics: [],
      rejectsByLayer: { dpop: 12, throttle: 3 },
      firingAlerts: ['McpCustomerDpopRejectSpike'],
    })
    const sent = vi.mocked(global.fetch).mock.calls.map(c => decodeURIComponent(String(c[0])))
    expect(sent).toHaveLength(9)
    for (const q of sent) expect(q).not.toMatch(/party|grant_id|jkt|sub=/)
  })
})
