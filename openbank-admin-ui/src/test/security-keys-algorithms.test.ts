// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { mkdtempSync, readFileSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  buildAlgorithmsReport, compareJwks, COMPLIANT_FAMILIES, loadInventory, measureRealmJwks, summarize, type Inventory, type InventoryEntry,
} from '@/lib/security/keys/algorithms'

const mocks = vi.hoisted(() => ({ auth: vi.fn() }))
vi.mock('@/auth', () => ({ auth: mocks.auth }))

const row = (o: Partial<InventoryEntry>): InventoryEntry => ({
  id: o.id ?? 'x', kind: 'realm-signing-key', realm: 'openbank-customers', subject: 's', algorithm: 'ES256',
  implicit: false, signer: 'bank', exposure: 'external', file: 'f', family: 'EC', exception: null, pqStatus: 'pending-issuer', pq: null, ...o,
})

const JWKS = {
  keys: [
    { kid: 'secret-kid', kty: 'EC', alg: 'ES256', use: 'sig', crv: 'P-256', x: 'XCOORD', y: 'YCOORD' },
    { kid: 'rsa-kid', kty: 'RSA', alg: 'RS256', use: 'sig', n: 'MODULUS', e: 'AQAB' },
    { kid: 'enc-kid', kty: 'RSA', alg: 'RSA-OAEP', use: 'enc', n: 'MODULUS2', e: 'AQAB' },
  ],
}

beforeEach(() => {
  vi.resetModules()
  vi.clearAllMocks()
  vi.unstubAllGlobals()
  process.env.KEYCLOAK_URL = 'http://keycloak.test'
  process.env.OPENBANK_SIGNING_ALGORITHM_INVENTORY = path.resolve(__dirname, '..', '..', 'signing-algorithm-inventory.json')
})

describe('summarize', () => {
  it('counts only bank-signed EC/RSA rows in the external share, never verifiers or client assertions', () => {
    const s = summarize([
      row({ id: 'a' }),
      row({ id: 'b', family: 'RSA', algorithm: 'RS256', exception: { reason: 'r', owner: 'o', issue: '#1' } }),
      row({ id: 'c', kind: 'client-assertion', signer: 'client', family: 'RSA', algorithm: 'RS256' }),
      row({ id: 'd', family: 'HMAC', algorithm: 'HS512' }),
      row({ id: 'e', kind: 'verifier-pin', exposure: 'internal', realm: null, family: 'unpinned', algorithm: null }),
      row({ id: 'f', exposure: 'internal', family: 'RSA', exception: { reason: 'r', owner: 'o', issue: '#1' } }),
    ])
    expect(s).toEqual({
      externalBankSigned: 2, externalBankSignedEc: 1, externalEcPercent: 50,
      externalExceptions: 1, internalExceptions: 1, unpinnedVerifiers: 1,
      pqDual: 0, pqPendingDual: 0, pqSymmetric: 0, pqClassicalException: 0, pqPendingIssuer: 6, pqUnclassified: 0,
    })
  })

  it('reports no share (null), not 100 %, when there is nothing external', () => {
    expect(summarize([]).externalEcPercent).toBeNull()
  })
})

describe('measureRealmJwks', () => {
  it('keeps only signing algorithm names — no kid, modulus or curve point', async () => {
    const fetchMock = vi.fn(async () => new Response(JSON.stringify(JWKS)))
    vi.stubGlobal('fetch', fetchMock)
    const m = await measureRealmJwks('openbank')
    expect(m).toEqual({ realm: 'openbank', reachable: true, algorithms: ['ES256', 'RS256'] })
    expect(JSON.stringify(m)).not.toMatch(/MODULUS|XCOORD|secret-kid|RSA-OAEP/)
    expect(String((fetchMock.mock.calls[0] as unknown[])[0])).toBe('http://keycloak.test/realms/openbank/protocol/openid-connect/certs')
  })

  it('is unreachable — never an assumed list — on an error status, a bad body, or a network failure', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('nope', { status: 503 })))
    expect(await measureRealmJwks('openbank')).toEqual({ realm: 'openbank', reachable: false, algorithms: [] })
    vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ nokeys: true }))))
    expect((await measureRealmJwks('openbank')).reachable).toBe(false)
    vi.stubGlobal('fetch', vi.fn(async () => { throw new Error('ECONNREFUSED') }))
    expect((await measureRealmJwks('openbank')).reachable).toBe(false)
  })

  it('refuses a realm name that could alter the URL path', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    expect((await measureRealmJwks('../admin')).reachable).toBe(false)
    expect(fetchMock).not.toHaveBeenCalled()
  })
})

describe('the committed derived inventory', () => {
  const inv = loadInventory() as Inventory

  it('loads, is labelled declared, and lists the bank realms', () => {
    expect(inv).not.toBeNull()
    expect(inv.source).toBe('declared')
    expect(new Set(inv.entries.map((e) => e.realm).filter(Boolean))).toEqual(new Set(['openbank', 'openbank-customers']))
  })

  it('has a declared exception on every non-EC/HMAC row (the CI gate enforces the same in python)', () => {
    // In-code signers are classified by pqStatus (below), not by the RSA-exception list.
    const undeclared = inv.entries.filter((e) => e.kind !== 'code-signer' && !COMPLIANT_FAMILIES.has(e.family) && !e.exception)
    expect(undeclared).toEqual([])
    for (const e of inv.entries.filter((x) => x.exception)) {
      expect(e.exception?.reason && e.exception.owner && e.exception.issue).toBeTruthy()
    }
  })

  it('gives EVERY row a post-quantum status, and a counterparty + review date to every classical exception (ADR-0403)', () => {
    expect(inv.entries.filter((e) => !e.pqStatus)).toEqual([])
    for (const e of inv.entries) {
      expect(['dual', 'pending-dual', 'classical-exception', 'pending-issuer', 'symmetric']).toContain(e.pqStatus)
      // Tokens wait for the issuer (D7); only in-code signers can be anything else.
      if (e.kind !== 'code-signer') expect(e.pqStatus).toBe('pending-issuer')
    }
    for (const e of inv.entries.filter((x) => x.pqStatus === 'classical-exception')) {
      expect(e.pq?.counterparty).toBeTruthy()
      expect(e.pq?.counterparty).not.toMatch(/^bank \(self/i)
      expect(e.pq?.reviewDate).toMatch(/^\d{4}-\d{2}-\d{2}$/)
    }
    for (const e of inv.entries.filter((x) => x.pqStatus === 'pending-dual')) {
      expect(e.pq?.issue).toMatch(/^#\d+$/)
      expect(e.pq?.reviewDate).toMatch(/^\d{4}-\d{2}-\d{2}$/)
    }
    // symmetric is only ever HMAC (the CI gate enforces it; this pins the baked artefact too)
    for (const e of inv.entries.filter((x) => x.pqStatus === 'symmetric')) expect(e.family).toBe('HMAC')
    for (const e of inv.entries.filter((x) => x.pqStatus === 'dual')) expect(e.pq?.evidence).toBeTruthy()
  })

  it('keeps code signers out of the external EC share', () => {
    const withoutCode = summarize(inv.entries.filter((e) => e.kind !== 'code-signer'))
    const all = summarize(inv.entries)
    expect(all.externalBankSigned).toBe(withoutCode.externalBankSigned)
    expect(all.externalEcPercent).toBe(withoutCode.externalEcPercent)
    expect(all.pqUnclassified).toBe(0)
    // Every row has exactly one status, so the buckets partition the inventory whatever mix ships.
    expect(all.pqDual + all.pqPendingDual + all.pqSymmetric + all.pqClassicalException + all.pqPendingIssuer).toBe(inv.entries.length)
  })

  it('carries no key material or Secret reference', () => {
    const text = readFileSync(process.env.OPENBANK_SIGNING_ALGORITHM_INVENTORY!, 'utf-8')
    expect(text).not.toMatch(/BEGIN (RSA |EC )?PRIVATE KEY|secretKeyRef|"privateKey"|"keystore"/i)
  })

  it('returns null — not an empty inventory — for a missing file', () => {
    expect(loadInventory('/nonexistent/signing-algorithm-inventory.json')).toBeNull()
  })

  it('treats a baked file with zero entries as unavailable, not as "all EC"', () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'sig-inv-'))
    const f = path.join(dir, 'inv.json')
    writeFileSync(f, JSON.stringify({ generatedBy: 'g', adr: 'a', source: 'declared', exposureRule: 'r', entries: [] }))
    expect(loadInventory(f)).toBeNull()
  })
})

describe('compareJwks', () => {
  const keys = [
    row({ id: 'k1', realm: 'r', algorithm: 'ES256' }),
    row({ id: 'k2', realm: 'r', kind: 'realm-verification-key', algorithm: 'RS256', family: 'RSA' }),
    row({ id: 'k3', realm: 'r', algorithm: 'HS512', family: 'HMAC' }),
    row({ id: 'k4', realm: 'r', kind: 'realm-default', algorithm: 'PS256', family: 'RSA' }),
  ]
  it('matches when the published set equals the declared keys (HMAC and realm defaults excluded)', () => {
    expect(compareJwks({ realm: 'r', reachable: true, algorithms: ['ES256', 'RS256'] }, keys))
      .toEqual(expect.objectContaining({ declared: ['ES256', 'RS256'], status: 'match' }))
  })
  it('flags an explicit mismatch, in either direction', () => {
    expect(compareJwks({ realm: 'r', reachable: true, algorithms: ['ES256'] }, keys).status).toBe('mismatch')
    expect(compareJwks({ realm: 'r', reachable: true, algorithms: ['ES256', 'RS256', 'PS512'] }, keys).status).toBe('mismatch')
  })
  it('is unknown — never match — when the realm did not answer', () => {
    expect(compareJwks({ realm: 'r', reachable: false, algorithms: [] }, keys).status).toBe('unknown')
  })
})

describe('buildAlgorithmsReport', () => {
  it('orders external rows first and measures every realm named in the inventory', async () => {
    const measure = vi.fn(async (realm: string) => ({ realm, reachable: true, algorithms: ['ES256'] }))
    const r = await buildAlgorithmsReport({
      generatedBy: 'g', adr: 'ADR-0391', source: 'declared', exposureRule: 'r',
      entries: [row({ id: 'i', exposure: 'internal', realm: 'openbank' }), row({ id: 'e' })],
    }, measure)
    expect(r.entries.map((e) => e.id)).toEqual(['e', 'i'])
    expect(measure.mock.calls.map((c) => c[0])).toEqual(['openbank', 'openbank-customers'])
    expect(r.inventoryAvailable).toBe(true)
  })

  it('says the inventory is unavailable instead of rendering an empty, all-clear report', async () => {
    const r = await buildAlgorithmsReport(null, vi.fn())
    expect(r.inventoryAvailable).toBe(false)
    expect(r.summary.externalEcPercent).toBeNull()
  })

  it('an inventory object with empty entries is also unavailable', async () => {
    const r = await buildAlgorithmsReport({ generatedBy: 'g', adr: 'a', source: 'declared', exposureRule: 'r', entries: [] }, vi.fn())
    expect(r.inventoryAvailable).toBe(false)
  })
})

describe('GET /api/security/keys/algorithms', () => {
  it('refuses anonymous callers and DEMO before measuring anything', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    const { GET } = await import('@/app/api/security/keys/algorithms/route')
    mocks.auth.mockResolvedValue(null)
    expect((await GET()).status).toBe(401)
    mocks.auth.mockResolvedValue({ user: { roles: ['ROLE_DEMO'] } })
    expect((await GET()).status).toBe(403)
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('serves declared rows plus measured JWKS, with no key material, for keys:view', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify(JWKS))))
    mocks.auth.mockResolvedValue({ user: { roles: ['ROLE_VIEWER'] } })
    const { GET } = await import('@/app/api/security/keys/algorithms/route')
    const res = await GET()
    expect(res.status).toBe(200)
    const text = await res.text()
    expect(text).not.toMatch(/MODULUS|XCOORD|secret-kid/)
    const body = JSON.parse(text)
    expect(body.inventoryAvailable).toBe(true)
    // Staff realm declares ES256 + RS256 and publishes both: match. The customer realm no longer
    // declares an RSA key, so a JWKS that still publishes RS256 is an explicit MISMATCH.
    expect(body.jwks).toEqual(expect.arrayContaining([
      expect.objectContaining({ realm: 'openbank', reachable: true, algorithms: ['ES256', 'RS256'], declared: ['ES256', 'RS256'], status: 'match' }),
      expect.objectContaining({ realm: 'openbank-customers', declared: ['ES256'], status: 'mismatch' }),
    ]))
    expect(body.entries[0].exposure).toBe('external')
  })

  it('stays 200 and marks realms unreachable when Keycloak is down', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => { throw new Error('down') }))
    mocks.auth.mockResolvedValue({ user: { roles: ['ROLE_VIEWER'] } })
    const { GET } = await import('@/app/api/security/keys/algorithms/route')
    const res = await GET()
    expect(res.status).toBe(200)
    const body = await res.json()
    expect(body.jwks.every((j: { reachable: boolean; algorithms: string[]; status: string }) =>
      !j.reachable && j.algorithms.length === 0 && j.status === 'unknown')).toBe(true)
  })
})
