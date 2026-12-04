// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4: the MCP operator console — what an operator can see, and which steps are proposals.

import { afterEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

let permissions = new Set<string>(['delegations:view', 'delegations:mcp-operate'])
vi.mock('@/lib/auth/useAuth', () => ({
  useAuth: () => ({ hasPermission: (p: string) => permissions.has(p) }),
}))

/** An unsigned JWT whose principal claim is [name] — what Quarkus records as maker/checker. */
function token(name: string): string {
  const b64 = (o: object) => btoa(JSON.stringify(o)).replace(/=+$/, '')
  return `${b64({ alg: 'none' })}.${b64({ preferred_username: name })}.x`
}
let me = 'alice'
vi.mock('next-auth/react', () => ({
  useSession: () => ({ data: { user: { accessToken: token(me) } } }),
}))

import { McpOperatorConsole } from '@/components/delegations/McpOperatorConsole'

const CLIENT = {
  clientId: 'mcp-client-a',
  activeConnections: 3,
  activeGrants: 5,
  connectedParties: 3,
  revokedLast30Days: 1,
  lastConnectedAt: null,
  suspensionState: 'ACTIVE',
  suspensionRevision: null,
  suspensionReasonCode: null,
  suspendedAt: null,
}

function mount() {
  return render(<LanguageProvider><McpOperatorConsole /></LanguageProvider>)
}

afterEach(() => {
  vi.restoreAllMocks()
  permissions = new Set(['delegations:view', 'delegations:mcp-operate'])
})

describe('McpOperatorConsole', () => {
  it('the kill switch posts only a reason code to the suspend route', async () => {
    const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
      if (init?.method === 'POST') return Response.json({ state: 'SUSPENDED' })
      return Response.json({ clients: [CLIENT] })
    })
    mount()
    fireEvent.click(await screen.findByRole('button', { name: /Kill switch|Nouzově pozastavit/ }))
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'SUSPECTED_ABUSE' } })
    fireEvent.click(screen.getByRole('button', { name: /Confirm|Potvrdit/ }))

    await waitFor(() => expect(fetch.mock.calls.some(([, i]) => i?.method === 'POST')).toBe(true))
    const [url, init] = fetch.mock.calls.find(([, i]) => i?.method === 'POST')!
    expect(String(url)).toBe('/api/delegations/mcp-channel/operator/clients/mcp-client-a/suspend')
    expect(init?.body).toBe(JSON.stringify({ reasonCode: 'SUSPECTED_ABUSE' }))
  })

  it('a bulk revoke is sent as a proposal with an idempotency key', async () => {
    const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async (_url, init) =>
      init?.method === 'POST' ? Response.json({ state: 'PROPOSED' }, { status: 202 }) : Response.json({ clients: [CLIENT] }))
    mount()
    fireEvent.click(await screen.findByRole('button', { name: /Propose bulk revoke|Navrhnout hromadné odvolání/ }))
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'CLIENT_COMPROMISED' } })
    fireEvent.click(screen.getByRole('button', { name: /Confirm|Potvrdit/ }))

    await waitFor(() => expect(fetch.mock.calls.some(([, i]) => i?.method === 'POST')).toBe(true))
    const [url, init] = fetch.mock.calls.find(([, i]) => i?.method === 'POST')!
    expect(String(url)).toMatch(/clients\/mcp-client-a\/bulk-revoke-requests$/)
    expect((init?.headers as Record<string, string>)['x-request-id']).toMatch(/^[0-9a-f-]{36}$/)
    expect(await screen.findByRole('status')).toHaveTextContent(/another operator|jiného operátora/)
  })

  it('without the operate permission there are no action buttons', async () => {
    permissions = new Set(['delegations:view'])
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(Response.json({ clients: [CLIENT] }))
    mount()
    expect(await screen.findByText('mcp-client-a')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Kill switch|Nouzově pozastavit/ })).toBeNull()
  })

  it('a name goes only to entity resolution; the operator route only ever sees the party id', async () => {
    const PARTY = '018f4a3c-1b2d-7e00-9a11-000000000001'
    const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async url => {
      const u = String(url)
      if (u.startsWith('/api/entities/resolve')) {
        return Response.json({ results: [{ type: 'party', id: PARTY, label: 'Jan Novak' }, { type: 'account', id: 'x', label: 'acct' }] })
      }
      if (u.includes('/connections')) return Response.json({ connections: [] })
      return Response.json({ clients: [] })
    })
    mount()
    fireEvent.click(screen.getByRole('tab', { name: /Connections|Připojení/ }))
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Jan Novak' } })
    fireEvent.click(screen.getByRole('button', { name: /Search|Hledat/ }))
    fireEvent.click(await screen.findByRole('button', { name: 'Jan Novak' }))

    await waitFor(() => expect(fetch.mock.calls.some(([u]) => String(u).includes('/operator/connections'))).toBe(true))
    const lookups = fetch.mock.calls.filter(([u]) => String(u).includes('/operator/connections'))
    expect(lookups.map(([u]) => String(u))).toEqual(['/api/delegations/mcp-channel/operator/connections/lookup'])
    expect(lookups[0][1]?.method).toBe('POST')
    expect(lookups[0][1]?.body).toBe(JSON.stringify({ partyId: PARTY }))
    const operatorCalls = fetch.mock.calls.map(([u, i]) => `${String(u)} ${String(i?.body ?? '')}`).filter(u => u.includes('/operator/'))
    expect(operatorCalls.join(' ')).not.toContain('Novak')
  })

  it('history and fraud say plainly that warehouse data is not there yet', async () => {
    permissions = new Set(['delegations:view', 'delegations:mcp-operate', 'compliance:view'])
    vi.spyOn(globalThis, 'fetch').mockImplementation(async url =>
      String(url).startsWith('/api/reporting/')
        ? Response.json({ available: false, rows: [] }, { status: 404 })
        : Response.json({ clients: [CLIENT] }))
    mount()
    expect(await screen.findByTestId('mcp-clients-warehouse-unavailable')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('tab', { name: /History|Historie/ }))
    expect(await screen.findByTestId('mcp-history-unavailable')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('tab', { name: /Fraud and abuse|Podvody a zneužití/ }))
    expect(await screen.findByTestId('mcp-fraud-placeholder')).toBeInTheDocument()
  })

  it('reads the registry marts: client columns, history tables, abuse reports', async () => {
    permissions = new Set(['delegations:view', 'compliance:view'])
    const reports: Record<string, Record<string, unknown>[]> = {
      'mcp-client-scorecard': [
        { day: '2026-12-01', client_id: 'mcp-client-a', calls: 40, rejects: 4, proposals_created: 4, proposals_approved: 3 },
        { day: '2026-12-02', client_id: 'mcp-client-a', calls: 60, rejects: 1, proposals_created: 0, proposals_approved: 0 },
      ],
      'mcp-reject-mix': [{ day: '2026-12-01', client_id: 'mcp-client-a', reject_layer: 'dpop', reject_reason: 'replay', rejects: 5 }],
      'mcp-channel-daily': [{ day: '2026-12-02', client_id: 'mcp-client-a', calls: 60 }],
      'mcp-key-reuse': [{ jkt_ref: 'abc', client_id: 'mcp-client-a', distinct_parties: 2 }],
    }
    const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async url => {
      const u = String(url)
      const id = u.match(/^\/api\/reporting\/([^?]+)/)?.[1]
      if (id) {
        const rows = reports[id]
        if (!rows) return Response.json({ available: false, rows: [] }, { status: 404 })
        return Response.json({ available: true, rows, columns: Object.keys(rows[0]).map(key => ({ key, labelCs: key, labelEn: key })) })
      }
      return Response.json({ clients: [CLIENT] })
    })
    mount()
    expect(await screen.findByText('100')).toBeInTheDocument()
    expect(screen.getByText('dpop/replay (5)')).toBeInTheDocument()
    expect(screen.getByText('75 %')).toBeInTheDocument()

    fireEvent.click(screen.getByRole('tab', { name: /History|Historie/ }))
    expect(await screen.findByTestId('mcp-report-mcp-channel-daily')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('tab', { name: /Fraud and abuse|Podvody a zneužití/ }))
    expect(await screen.findByTestId('mcp-report-key-reuse')).toBeInTheDocument()
    const abuseCall = fetch.mock.calls.map(([u]) => String(u)).find(u => u.includes('mcp-abuse-indicators'))
    expect(abuseCall).toMatch(/indicator=calls_per_party/)
  })

  it('without compliance:view the abuse reports are never requested', async () => {
    permissions = new Set(['delegations:view'])
    const fetch = vi.spyOn(globalThis, 'fetch').mockResolvedValue(Response.json({ clients: [] }))
    mount()
    fireEvent.click(screen.getByRole('tab', { name: /Fraud and abuse|Podvody a zneužití/ }))
    expect(await screen.findByTestId('mcp-fraud-forbidden')).toBeInTheDocument()
    expect(fetch.mock.calls.some(([u]) => /mcp-(abuse|key-reuse|grant-bursts)/.test(String(u)))).toBe(false)
  })

  it('a double click on Confirm sends one proposal, with the key minted when the form opened', async () => {
    let release: () => void = () => {}
    const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async (_url, init) => {
      if (init?.method === 'POST') {
        await new Promise<void>(resolve => { release = resolve })
        return Response.json({ state: 'PROPOSED' }, { status: 202 })
      }
      return Response.json({ clients: [CLIENT] })
    })
    mount()
    fireEvent.click(await screen.findByRole('button', { name: /Propose bulk revoke|Navrhnout hromadné odvolání/ }))
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'CLIENT_COMPROMISED' } })
    const confirm = screen.getByRole('button', { name: /Confirm|Potvrdit/ })
    fireEvent.click(confirm)
    fireEvent.click(confirm)
    await waitFor(() => expect(confirm).toBeDisabled())
    release()
    await screen.findByTestId('mcp-clients-message')
    expect(fetch.mock.calls.filter(([, i]) => i?.method === 'POST')).toHaveLength(1)
  })

  it('hides decide and review buttons on the operator own proposal and suspension', async () => {
    me = 'alice'
    const approvals = [
      { id: 'a1', clientId: 'c', operation: 'BULK_REVOKE', reasonCode: 'CLIENT_COMPROMISED', state: 'PROPOSED', proposedBy: 'alice', proposedAt: 't' },
      { id: 'a2', clientId: 'c', operation: 'UNSUSPEND', reasonCode: 'INCIDENT_RESOLVED', state: 'PROPOSED', proposedBy: 'bob', proposedAt: 't' },
    ]
    const reviews = [{ id: 'r1', clientId: 'c', suspensionRevision: 1, openedBy: 'alice', openedAt: 't', dueAt: 't', state: 'OPEN' }]
    vi.spyOn(globalThis, 'fetch').mockImplementation(async url => {
      const u = String(url)
      if (u.includes('action-approvals')) return Response.json(approvals)
      if (u.includes('breakglass-reviews')) return Response.json(reviews)
      return Response.json({ clients: [] })
    })
    mount()
    fireEvent.click(screen.getByRole('tab', { name: /Four eyes|Čtyři oči/ }))
    expect(await screen.findByTestId('mcp-own-proposal')).toBeInTheDocument()
    expect(screen.getAllByRole('button', { name: /Approve and execute|Schválit a provést/ })).toHaveLength(1)
    expect(screen.getByTestId('mcp-own-suspension')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Confirm justified|Potvrdit oprávněnost/ })).toBeNull()
  })

  it('a timed-out proposal keeps its key, so confirming again replays the same proposal', async () => {
    let attempt = 0
    const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async (_url, init) => {
      if (init?.method === 'POST') {
        attempt += 1
        if (attempt === 1) throw new TypeError('network timeout')
        return Response.json({ state: 'PROPOSED' }, { status: 202 })
      }
      return Response.json({ clients: [CLIENT] })
    })
    mount()
    fireEvent.click(await screen.findByRole('button', { name: /Propose bulk revoke|Navrhnout hromadné odvolání/ }))
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'CLIENT_COMPROMISED' } })
    fireEvent.click(screen.getByRole('button', { name: /Confirm|Potvrdit/ }))
    await screen.findByTestId('mcp-clients-message')
    fireEvent.click(await screen.findByRole('button', { name: /Confirm|Potvrdit/ }))
    await waitFor(() => expect(attempt).toBe(2))
    const keys = fetch.mock.calls.filter(([, i]) => i?.method === 'POST')
      .map(([, i]) => (i?.headers as Record<string, string>)['x-request-id'])
    expect(keys).toHaveLength(2)
    expect(keys[0]).toBe(keys[1])
  })

  async function proposeBulk(reason = 'CLIENT_COMPROMISED') {
    fireEvent.click(await screen.findByRole('button', { name: /Propose bulk revoke|Navrhnout hromadné odvolání/ }))
    const select = screen.getByRole('combobox')
    if (!(select as HTMLSelectElement).disabled) fireEvent.change(select, { target: { value: reason } })
    fireEvent.click(screen.getByRole('button', { name: /^(Confirm|Potvrdit)$/ }))
    await screen.findByTestId('mcp-clients-message')
  }

  function keysOf(fetch: ReturnType<typeof vi.spyOn>): string[] {
    return fetch.mock.calls.filter(([, i]: [unknown, RequestInit | undefined]) => i?.method === 'POST')
      .map(([, i]: [unknown, RequestInit | undefined]) => (i?.headers as Record<string, string>)['x-request-id'])
  }

  it('drops the key after success, a 409 and a 400: each next proposal gets a new key', async () => {
    const statuses = [202, 409, 400, 202]
    const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async (_url, init) =>
      init?.method === 'POST'
        ? Response.json({ error: 'x' }, { status: statuses.shift() ?? 202 })
        : Response.json({ clients: [CLIENT] }))
    mount()
    for (let i = 0; i < 4; i++) await proposeBulk()
    const keys = keysOf(fetch)
    expect(keys).toHaveLength(4)
    expect(new Set(keys).size).toBe(4)
  })

  it('after an unknown outcome the reason is locked and the message says to check the queue', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (_url, init) =>
      init?.method === 'POST' ? Response.json({ error: 'upstream_error' }, { status: 502 }) : Response.json({ clients: [CLIENT] }))
    mount()
    await proposeBulk()
    expect(screen.getByTestId('mcp-clients-message')).toHaveTextContent(/Outcome unknown|Výsledek není známý/)
    expect(screen.getByRole('combobox')).toBeDisabled()
  })

  it('Cancel after an unknown outcome keeps the key for the same client, action and reason', async () => {
    let first = true
    const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async (_url, init) => {
      if (init?.method === 'POST') {
        if (first) {
          first = false
          throw new TypeError('timeout')
        }
        return Response.json({ state: 'PROPOSED' }, { status: 202 })
      }
      return Response.json({ clients: [CLIENT] })
    })
    mount()
    await proposeBulk()
    fireEvent.click(screen.getByRole('button', { name: /Cancel|Zrušit/ }))
    await proposeBulk()
    const keys = keysOf(fetch)
    expect(keys).toHaveLength(2)
    expect(keys[0]).toBe(keys[1])
  })

  it('suspend sends no idempotency key (the server treats a repeat as no change)', async () => {
    const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async (_url, init) =>
      init?.method === 'POST' ? Response.json({ state: 'SUSPENDED' }) : Response.json({ clients: [CLIENT] }))
    mount()
    fireEvent.click(await screen.findByRole('button', { name: /Kill switch|Nouzově pozastavit/ }))
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'SUSPECTED_ABUSE' } })
    fireEvent.click(screen.getByRole('button', { name: /^(Confirm|Potvrdit)$/ }))
    await screen.findByTestId('mcp-clients-message')
    expect(keysOf(fetch)).toEqual([undefined])
  })
})

