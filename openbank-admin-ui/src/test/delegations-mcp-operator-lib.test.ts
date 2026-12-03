// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4: the operator route table's validators and the registry-report loader, branch by branch.

import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  OPERATOR_ROUTES,
  clientWarehouseStats,
  isReasonCode,
  loadMcpReport,
  matchOperatorRoute,
  operatorBody,
  operatorQuery,
} from '@/lib/delegations/mcpOperator'

const ID = '11111111-1111-4111-8111-111111111111'
const route = (method: string, path: string[]) => {
  const r = matchOperatorRoute(method, path)
  if (!r) throw new Error(`no route ${method} ${path.join('/')}`)
  return r
}

afterEach(() => vi.restoreAllMocks())

describe('operatorQuery', () => {
  const approvals = route('GET', ['action-approvals'])
  const reviews = route('GET', ['breakglass-reviews'])

  it('validates state per report family and drops unknown parameters', () => {
    expect(operatorQuery(approvals, new URLSearchParams('state=PROPOSED&limit=10&x=1'))).toEqual({ query: '?state=PROPOSED&limit=10' })
    expect(operatorQuery(approvals, new URLSearchParams('state=OPEN'))).toEqual({ error: 'invalid_state' })
    expect(operatorQuery(reviews, new URLSearchParams('state=OPEN'))).toEqual({ query: '?state=OPEN' })
    expect(operatorQuery(reviews, new URLSearchParams(''))).toEqual({ query: '' })
  })

  it('bounds the limit', () => {
    for (const bad of ['0', '201', '1.5', 'abc']) {
      expect(operatorQuery(approvals, new URLSearchParams(`limit=${bad}`))).toEqual({ error: 'invalid_limit' })
    }
    expect(operatorQuery(approvals, new URLSearchParams('limit=200'))).toEqual({ query: '?limit=200' })
  })

  it('the party lookup takes a UUID from the body only', () => {
    const lookup = route('POST', ['connections', 'lookup'])
    expect(operatorBody(lookup, { partyId: ID })).toEqual({ body: ID })
    expect(operatorBody(lookup, { partyId: 'nope' })).toEqual({ error: 'invalid_party_id' })
    expect(operatorBody(lookup, {})).toEqual({ error: 'invalid_party_id' })
  })

  it('a dot-only client id is never a client id (path traversal shape)', () => {
    for (const bad of ['.', '..', decodeURIComponent('%2E%2E'), '...', ':-.']) {
      expect(matchOperatorRoute('POST', ['clients', bad, 'suspend']), bad).toBeNull()
    }
    expect(matchOperatorRoute('POST', ['clients', 'client.v2', 'suspend'])).not.toBeNull()
  })

  it('a route with no declared query forwards nothing', () => {
    expect(operatorQuery(route('GET', ['clients']), new URLSearchParams('partyId=x'))).toEqual({ query: '' })
  })
})

describe('operatorBody', () => {
  it('rebuilds each body shape from known fields only', () => {
    expect(operatorBody(route('POST', ['clients', 'c', 'suspend']), { reasonCode: 'FALSE_POSITIVE', extra: 1 }))
      .toEqual({ body: JSON.stringify({ reasonCode: 'FALSE_POSITIVE' }) })
    expect(operatorBody(route('POST', ['clients', 'c', 'suspend']), null)).toEqual({ error: 'invalid_reason_code' })
    expect(operatorBody(route('POST', ['action-approvals', ID, 'decision']), { approve: false, reason: ' no ' }))
      .toEqual({ body: JSON.stringify({ approve: false, reason: 'no' }) })
    expect(operatorBody(route('POST', ['action-approvals', ID, 'decision']), { approve: true, reason: 'x'.repeat(501) }))
      .toEqual({ error: 'invalid_decision_reason' })
    expect(operatorBody(route('POST', ['breakglass-reviews', ID, 'close']), { outcome: 'DISPUTED' }))
      .toEqual({ body: JSON.stringify({ outcome: 'DISPUTED' }) })
    expect(operatorBody(route('POST', ['breakglass-reviews', ID, 'close']), { outcome: 'OPEN' })).toEqual({ error: 'invalid_outcome' })
    expect(operatorBody(route('GET', ['clients']), {})).toEqual({ body: '' })
  })

  it('every route in the table is reachable by its own shape', () => {
    for (const r of OPERATOR_ROUTES) {
      const path = r.segments.map(seg => (typeof seg === 'string' ? seg : seg.param === 'uuid' ? ID : 'client-a'))
      expect(matchOperatorRoute(r.method, path)).toBe(r)
    }
    expect(isReasonCode(42)).toBe(false)
  })
})

describe('loadMcpReport', () => {
  it('only an available report with rows is data', async () => {
    const fetch = vi.spyOn(globalThis, 'fetch')
    fetch.mockResolvedValueOnce(Response.json({ available: true, rows: [{ a: 1 }], columns: [], truncated: true }))
    expect(await loadMcpReport('mcp-channel-daily', { from: '2026-12-01', to: '2026-12-02' }))
      .toEqual({ columns: [], rows: [{ a: 1 }], truncated: true })
    fetch.mockResolvedValueOnce(Response.json({ available: true, rows: [] }))
    expect(await loadMcpReport('x', {})).toEqual({ columns: [], rows: [], truncated: false })
    fetch.mockResolvedValueOnce(Response.json({ available: false, rows: [] }))
    expect(await loadMcpReport('x', {})).toBeNull()
    fetch.mockResolvedValueOnce(Response.json({ error: 'unknown report' }, { status: 404 }))
    expect(await loadMcpReport('x', {})).toBeNull()
    fetch.mockResolvedValueOnce(Response.json({ available: true }))
    expect(await loadMcpReport('x', {})).toBeNull()
    fetch.mockRejectedValueOnce(new Error('offline'))
    expect(await loadMcpReport('x', {})).toBeNull()
  })
})

describe('clientWarehouseStats edge cases', () => {
  it('tolerates missing fields and non-numeric values', () => {
    const stats = clientWarehouseStats([{ calls: 'n/a' }], [{ rejects: 2 }])
    expect(stats.get('')).toMatchObject({ calls: 0, approvalRate: null, denyMix: [{ reason: '?/?', count: 2 }] })
  })
})
