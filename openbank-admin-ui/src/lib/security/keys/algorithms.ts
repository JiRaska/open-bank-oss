// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { readFileSync } from 'node:fs'
import path from 'node:path'

// ── Signing algorithms & crypto agility (ADR-0391, #17863) ───────────────────
//
// Two sources, never mixed:
//   * DECLARED — signing-algorithm-inventory.json, derived from the realm templates and the gitops
//     OIDC pins by .github/scripts/gen-signing-algorithm-inventory.py (never hand-edited; the
//     `signing-algorithm-inventory-drift` gate proves it current, `signing-algorithm-exceptions`
//     proves every RSA row is a declared exception). It says what the repo CONFIGURES.
//   * MEASURED — the realms' public JWKS, fetched server-side from Keycloak. Only `alg`, `kty` and
//     `use` are kept: no key id, no modulus, no curve point ever leaves this module. A realm that
//     did not answer is `reachable: false` with no algorithms, never an assumed list.

import type { Family } from './families'

export { COMPLIANT_FAMILIES, type Family } from './families'
export type Exposure = 'external' | 'internal'

/** ADR-0403: post-quantum status of an inventory row. `null` only on an unclassified in-code signer (the CI gate fails on it). */
export type PqStatus = 'dual' | 'pending-dual' | 'classical-exception' | 'pending-issuer' | 'symmetric'

/** Declaration behind a code signer's status: counterparty (classical-exception), review date, evidence (dual). */
export interface PqException {
  counterparty: string | null
  reviewDate: string | null
  reason: string | null
  owner: string | null
  issue: string | null
  evidence?: string | null
}

export interface InventoryException { reason: string | null; owner: string | null; issue: string | null }

export interface InventoryEntry {
  id: string
  kind: 'realm-default' | 'realm-signing-key' | 'realm-verification-key' | 'client-token-signing'
    | 'client-assertion' | 'client-unknown-alg' | 'verifier-pin' | 'unparseable'
    | 'idp-assertion-signing' | 'idp-assertion-verification' | 'idp-unknown-alg' | 'realm-webauthn'
    | 'code-signer'
  realm: string | null
  subject: string
  algorithm: string | null
  implicit: boolean
  signer: 'bank' | 'client' | 'external' | 'unknown'
  exposure: Exposure
  file: string
  family: Family
  exception: InventoryException | null
  pqStatus: PqStatus | null
  pq: PqException | null
}

export interface Inventory {
  generatedBy: string
  adr: string
  source: 'declared'
  exposureRule: string
  entries: InventoryEntry[]
}

export interface RealmJwks {
  realm: string
  reachable: boolean
  /** Signing algorithms the realm currently publishes; empty when unreachable. */
  algorithms: string[]
}

export interface RealmJwksComparison extends RealmJwks {
  /** Algorithms of the realm's DECLARED published signing keys (HMAC excluded: never in a JWKS). */
  declared: string[]
  /** unknown = not reachable; mismatch = what is published differs from what the repo declares. */
  status: 'match' | 'mismatch' | 'unknown'
}

export interface AlgorithmSummary {
  /** Bank-signed external rows (realm defaults, signing keys, client token overrides). */
  externalBankSigned: number
  externalBankSignedEc: number
  /** null when there is nothing external to measure a share of. */
  externalEcPercent: number | null
  externalExceptions: number
  internalExceptions: number
  unpinnedVerifiers: number
  /** Post-quantum status counts over ALL rows (ADR-0403). */
  pqDual: number
  pqPendingDual: number
  /** HMAC rows: Grover halves the strength, nothing to dual-sign. */
  pqSymmetric: number
  pqClassicalException: number
  pqPendingIssuer: number
  /** Rows with no status — must be 0; the CI gate fails otherwise. */
  pqUnclassified: number
}

export interface AlgorithmsReport {
  measuredAt: string
  summary: AlgorithmSummary
  /** DECLARED rows, external first. */
  entries: InventoryEntry[]
  /** MEASURED live JWKS per realm, compared with the declared keys. */
  jwks: RealmJwksComparison[]
  inventoryAvailable: boolean
}

function inventoryFile(): string {
  return process.env.OPENBANK_SIGNING_ALGORITHM_INVENTORY
    ?? path.resolve(process.cwd(), 'signing-algorithm-inventory.json')
}

/** null when the baked file is missing or unreadable — the UI then says so instead of showing zeros. */
export function loadInventory(file = inventoryFile()): Inventory | null {
  try {
    const parsed = JSON.parse(readFileSync(file, 'utf-8')) as Inventory
    // An EMPTY inventory is not "nothing uses RSA" — it is a broken bake. Treat it as unavailable.
    return Array.isArray(parsed?.entries) && parsed.entries.length > 0 ? parsed : null
  } catch {
    return null
  }
}

const isBankSigning = (e: InventoryEntry) =>
  e.signer === 'bank' && e.kind !== 'verifier-pin' && e.kind !== 'unparseable' && e.kind !== 'code-signer'

export function summarize(entries: InventoryEntry[]): AlgorithmSummary {
  const ext = entries.filter((e) => e.exposure === 'external' && isBankSigning(e))
  // HMAC realm keys sign Keycloak-internal tokens no relying party verifies; they are neither EC
  // nor RSA, so they are left out of the EC share rather than counted against it or for it.
  const asym = ext.filter((e) => e.family === 'EC' || e.family === 'RSA')
  const ec = asym.filter((e) => e.family === 'EC').length
  return {
    externalBankSigned: asym.length,
    externalBankSignedEc: ec,
    externalEcPercent: asym.length === 0 ? null : Math.round((ec / asym.length) * 100),
    externalExceptions: entries.filter((e) => e.exposure === 'external' && e.exception).length,
    internalExceptions: entries.filter((e) => e.exposure === 'internal' && e.exception).length,
    unpinnedVerifiers: entries.filter((e) => e.kind === 'verifier-pin' && e.family === 'unpinned').length,
    pqDual: entries.filter((e) => e.pqStatus === 'dual').length,
    pqPendingDual: entries.filter((e) => e.pqStatus === 'pending-dual').length,
    pqSymmetric: entries.filter((e) => e.pqStatus === 'symmetric').length,
    pqClassicalException: entries.filter((e) => e.pqStatus === 'classical-exception').length,
    pqPendingIssuer: entries.filter((e) => e.pqStatus === 'pending-issuer').length,
    pqUnclassified: entries.filter((e) => !e.pqStatus).length,
  }
}

const KEYCLOAK = () => (process.env.KEYCLOAK_URL || 'http://keycloak:8080').replace(/\/$/, '')
const SAFE_REALM = /^[A-Za-z0-9_-]+$/

/** Fetches one realm's PUBLIC JWKS and keeps only the signing algorithm names. */
export async function measureRealmJwks(realm: string, timeoutMs = 4000): Promise<RealmJwks> {
  if (!SAFE_REALM.test(realm)) return { realm, reachable: false, algorithms: [] }
  try {
    const res = await fetch(`${KEYCLOAK()}/realms/${realm}/protocol/openid-connect/certs`, {
      cache: 'no-store',
      signal: AbortSignal.timeout(timeoutMs),
    })
    if (!res.ok) return { realm, reachable: false, algorithms: [] }
    const body = await res.json() as { keys?: Array<{ alg?: unknown; use?: unknown }> }
    if (!Array.isArray(body?.keys)) return { realm, reachable: false, algorithms: [] }
    const algs = body.keys
      .filter((k) => k?.use === undefined || k.use === 'sig')
      .map((k) => (typeof k?.alg === 'string' ? k.alg : null))
      .filter((a): a is string => !!a && /^[A-Za-z0-9-]{2,16}$/.test(a))
    return { realm, reachable: true, algorithms: [...new Set(algs)].sort() }
  } catch {
    return { realm, reachable: false, algorithms: [] }
  }
}

export function sortEntries(entries: InventoryEntry[]): InventoryEntry[] {
  const rank = (e: InventoryEntry) => (e.exposure === 'external' ? 0 : 1) * 10 + (e.family === 'RSA' ? 0 : 1)
  return [...entries].sort((a, b) => rank(a) - rank(b) || a.id.localeCompare(b.id))
}

export function compareJwks(m: RealmJwks, entries: InventoryEntry[]): RealmJwksComparison {
  const declared = [...new Set(entries
    .filter((e) => e.realm === m.realm && (e.kind === 'realm-signing-key' || e.kind === 'realm-verification-key'))
    .filter((e) => e.family !== 'HMAC' && e.algorithm)
    .map((e) => e.algorithm as string))].sort()
  const status = !m.reachable ? 'unknown'
    : declared.length === m.algorithms.length && declared.every((a, i) => a === m.algorithms[i]) ? 'match' : 'mismatch'
  return { ...m, declared, status }
}

export async function buildAlgorithmsReport(
  inventory: Inventory | null,
  measure: (realm: string) => Promise<RealmJwks> = measureRealmJwks,
  now = new Date(),
): Promise<AlgorithmsReport> {
  const entries = sortEntries(inventory?.entries ?? [])
  const realms = [...new Set(entries.map((e) => e.realm).filter((r): r is string => !!r))].sort()
  const measured = await Promise.all(realms.map((r) => measure(r)))
  const jwks = measured.map((m) => compareJwks(m, entries))
  return { measuredAt: now.toISOString(), summary: summarize(entries), entries, jwks, inventoryAvailable: entries.length > 0 }
}
