// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { NextRequest } from 'next/server'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { GET } from '@/app/api/factoring/companies/[partyId]/route'

const auth = vi.hoisted(() => vi.fn())
vi.mock('@/auth', () => ({ auth }))
vi.mock('@/lib/services/fleet', () => ({
  getProxyAllowlist: () => ({ 'party-service': {}, 'factoring-service': {} }),
}))
vi.mock('@/lib/discovery', () => ({
  inCluster: () => true,
  resolveInClusterService: async (service: string) => ({
    state: 'found', baseUrl: `https://${service}.invalid`, service: { scaledToZero: false },
  }),
}))

// Keep the service proxy and permission matrix real so the tests exercise session relay and both grants.
const partyId = '00000000-0000-4000-8000-000000000001'
const otherId = '00000000-0000-4000-8000-000000000002'
const viewer = { roles: ['ROLE_VIEWER'], accessToken: 'synthetic-session', email: 'operator@example.test' }
const party = { id: partyId, partyType: 'COMPANY', mergedIntoPartyId: null, piiMasked: true }
const facility = { id: otherId, creditLimit: '1000.00', used: '100.00' }
const debtor = { debtorIco: '00123456', creditLimit: '1500.00', used: '0.00' }
const upstream = vi.fn<(url: string, init?: RequestInit) => Promise<Response>>()

async function read(id = partyId) {
  const request = new NextRequest(`https://admin.invalid/api/factoring/companies/${id}?service=other&registrationNumber=87654321`, {
    headers: { authorization: 'Bearer synthetic-caller', 'x-operator-id': 'spoofed' },
  })
  const response = await GET(request, { params: Promise.resolve({ partyId: id }) })
  expect(response.headers.get('cache-control')).toBe('private, no-store')
  return response
}

beforeEach(() => {
  auth.mockResolvedValue({ user: viewer })
  vi.stubGlobal('fetch', upstream)
})

afterEach(() => { vi.unstubAllGlobals(); auth.mockReset(); upstream.mockReset() })

describe('the company factoring read boundary', () => {
  it.each([null, { user: { roles: viewer.roles } }, { user: { ...viewer, error: 'RefreshAccessTokenError' } }])(
    'requires a valid session token before either service read', async session => {
      auth.mockResolvedValue(session)
      expect((await read()).status).toBe(401)
      expect(upstream).not.toHaveBeenCalled()
    },
  )

  it.each(['ROLE_KYC', 'ROLE_RISK', 'ROLE_COMPLIANCE'])('keeps company exposure private for credit risk plus %s', async role => {
    auth.mockResolvedValue({ user: { ...viewer, roles: ['ROLE_CREDIT_RISK', role] } })
    expect((await read()).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
  })

  it.each(['ROLE_KYC', 'ROLE_CREDIT_RISK'])('denies %s without both permissions', async role => {
    auth.mockResolvedValue({ user: { ...viewer, roles: [role] } })
    expect((await read()).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
  })

  it('rejects a malformed party identifier before proxying', async () => {
    expect((await read('invalid')).status).toBe(400)
    expect(upstream).not.toHaveBeenCalled()
  })

  it.each([{ ...party, id: otherId }, { ...party, mergedIntoPartyId: otherId }, { ...party, partyType: 'INDIVIDUAL' }])(
    'stops after the party read on missing business identity or a merged party', async evidence => {
      upstream.mockResolvedValueOnce(Response.json(evidence))
      expect((await read()).status).toBe(403)
      expect(upstream).toHaveBeenCalledTimes(1)
    },
  )

  it.each(['COMPANY', 'SOLE_TRADER'])('relays only session identity and returns only the exact limits for %s', async partyType => {
    upstream.mockResolvedValueOnce(Response.json({ ...party, partyType, registrationNumber: '********' }))
      .mockResolvedValueOnce(Response.json({
        partyId, facility: { ...facility, sellerId: 'private' }, debtor: { ...debtor, extra: 'private' }, notes: 'private',
      }))
    const response = await read()
    expect(response.status).toBe(200)
    expect(await response.json()).toEqual({ partyId, facility, debtor })
    expect(upstream.mock.calls.map(([url]) => url)).toEqual([
      `https://party-service.invalid/api/v1/parties/${partyId}`,
      `https://factoring-service.invalid/api/v1/factoring/companies/${partyId}`,
    ])
    for (const [, init] of upstream.mock.calls) {
      const headers = new Headers(init?.headers)
      expect(headers.get('authorization')).toBe(`Bearer ${viewer.accessToken}`)
      expect(headers.get('x-operator-id')).toBe(`admin-ui:${viewer.email}`)
    }
  })

  it('returns an empty match only on explicit nulls from factoring', async () => {
    const empty = { partyId, facility: null, debtor: null }
    upstream.mockResolvedValueOnce(Response.json(party)).mockResolvedValueOnce(Response.json(empty))
    expect(await (await read()).json()).toEqual(empty)
  })

  it.each([{ partyId: otherId, facility, debtor }, { partyId, facility }, { partyId, debtor }])(
    'rejects cross-party or incomplete financial evidence', async usage => {
      upstream.mockResolvedValueOnce(Response.json(party)).mockResolvedValueOnce(Response.json(usage))
      const response = await read()
      expect(response.status).toBe(502)
      expect(await response.json()).toEqual({ available: false })
    },
  )

  it.each([1, 2])('keeps upstream %i failure private and distinct from an empty match', async index => {
    if (index === 2) upstream.mockResolvedValueOnce(Response.json(party))
    upstream.mockResolvedValueOnce(Response.json({ detail: 'private failure' }, { status: 503 }))
    const response = await read()
    expect(response.status).toBe(503)
    expect(await response.json()).toEqual({ available: false })
    expect(upstream).toHaveBeenCalledTimes(index)
  })
})
