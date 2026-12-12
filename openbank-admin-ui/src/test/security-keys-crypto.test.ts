// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { mkdtempSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { buildCryptoReport, groupEntries, loadCryptoInventory, type CryptoEntry } from '@/lib/security/keys/crypto'

const mocks = vi.hoisted(() => ({ auth: vi.fn() }))
vi.mock('@/auth', () => ({ auth: mocks.auth }))

const REAL = path.resolve(__dirname, '..', '..', 'crypto-inventory.json')

const row = (o: Partial<CryptoEntry>): CryptoEntry => ({
  id: o.id ?? 'x', category: 'key-exchange', kind: 'cert-manager-certificate', file: 'f', subject: 's',
  algorithm: 'ECDSA-256', cnsaStatus: 'gap', basis: 'b', acknowledged: null, ...o,
})

beforeEach(() => {
  vi.resetModules()
  vi.clearAllMocks()
  process.env.OPENBANK_CRYPTO_INVENTORY = REAL
})

describe('loadCryptoInventory', () => {
  it('is null for a missing file and for an EMPTY inventory — never an all-compliant zero', () => {
    expect(loadCryptoInventory('/nonexistent/crypto-inventory.json')).toBeNull()
    const dir = mkdtempSync(path.join(tmpdir(), 'crypto-inv-'))
    const empty = path.join(dir, 'empty.json')
    writeFileSync(empty, JSON.stringify({ entries: [] }))
    expect(loadCryptoInventory(empty)).toBeNull()
    expect(buildCryptoReport(null)).toEqual({ inventoryAvailable: false, targets: {}, summary: {}, groups: [] })
  })

  it('reads the committed, derived inventory and its summary agrees with its rows', () => {
    const inv = loadCryptoInventory(REAL)
    expect(inv).not.toBeNull()
    expect(inv!.source).toBe('declared')
    for (const [cat, counts] of Object.entries(inv!.summary)) {
      const n = Object.values(counts).reduce((a, b) => a + b, 0)
      expect(n, cat).toBe(inv!.entries.filter((e) => e.category === cat).length)
    }
  })

  it('every gated gap / unknown-default row on main carries an acknowledgement (mirrors the gate)', () => {
    const inv = loadCryptoInventory(REAL)!
    const bad = inv.entries.filter((e) => inv.gatedCategories.includes(e.category)
      && (e.cnsaStatus === 'gap' || e.cnsaStatus === 'unknown-default') && e.acknowledged == null)
    expect(bad.map((e) => e.id)).toEqual([])
  })
})

describe('groupEntries', () => {
  it('collapses identical rows, puts gaps first and flags an unacknowledged gated gap', () => {
    const g = groupEntries([
      row({ id: 'a' }), row({ id: 'b' }),
      row({ id: 'c', category: 'at-rest', kind: 's3-bucket-sse', algorithm: 'AES256', cnsaStatus: 'compliant' }),
      row({ id: 'd', kind: 'kafka-listener', algorithm: 'TLS', cnsaStatus: 'unknown-default',
        acknowledged: { reason: 'r', owner: 'o', issue: '#1', reviewAfter: '2999-01-01' } }),
      row({ id: 'e', category: 'integrity-hash', kind: 'hash-usage', algorithm: 'SHA-256' }),
    ], ['key-exchange', 'at-rest'])
    expect(g.map((x) => [x.category, x.kind, x.cnsaStatus, x.count, x.unacknowledged])).toEqual([
      ['key-exchange', 'cert-manager-certificate', 'gap', 2, true],
      ['key-exchange', 'kafka-listener', 'unknown-default', 1, false],
      ['at-rest', 's3-bucket-sse', 'compliant', 1, false],
      // integrity hashes are listed, never gated: a SHA-256 gap is not "unacknowledged"
      ['integrity-hash', 'hash-usage', 'gap', 1, false],
    ])
  })
})

describe('GET /api/security/keys/crypto', () => {
  it('401 without a session, 403 without keys:view, 200 with the grouped report', async () => {
    const { GET } = await import('@/app/api/security/keys/crypto/route')
    mocks.auth.mockResolvedValueOnce(null)
    expect((await GET()).status).toBe(401)
    mocks.auth.mockResolvedValueOnce({ user: { roles: [] } })
    expect((await GET()).status).toBe(403)
    mocks.auth.mockResolvedValueOnce({ user: { roles: ['ROLE_VIEWER'] } })
    const res = await GET()
    expect(res.status).toBe(200)
    const body = await res.json()
    expect(body.inventoryAvailable).toBe(true)
    expect(body.groups.length).toBeGreaterThan(0)
    expect(JSON.stringify(body)).not.toMatch(/BEGIN|PRIVATE KEY/)
  })
})
