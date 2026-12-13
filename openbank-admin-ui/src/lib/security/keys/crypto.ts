// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// CNSA 2.0 crypto inventory beyond signatures (#18710): TLS key exchange, encryption at rest and
// integrity hashes. DECLARED state only — crypto-inventory.json is derived from the repo by
// .github/scripts/gen-crypto-inventory.py (never hand-edited; the `crypto-inventory-drift` gate
// proves it current, `crypto-inventory-exceptions` that every gap is owned). Nothing here measures
// a live handshake, and the UI must never present it as measured.

import { readFileSync } from 'node:fs'
import path from 'node:path'

import {
  CATEGORIES, NEEDS_ACK, STATUSES,
  type CnsaStatus, type CryptoCategory, type CryptoEntry, type CryptoGroup, type CryptoInventory, type CryptoReport,
} from './crypto-types'

export { CATEGORIES, STATUSES }
export type { CnsaStatus, CryptoCategory, CryptoEntry, CryptoGroup, CryptoInventory, CryptoReport }

function inventoryFile(): string {
  return process.env.OPENBANK_CRYPTO_INVENTORY ?? path.resolve(process.cwd(), 'crypto-inventory.json')
}

/** null when the baked file is missing, unreadable or empty — the UI says so instead of showing zeros. */
export function loadCryptoInventory(file = inventoryFile()): CryptoInventory | null {
  try {
    const parsed = JSON.parse(readFileSync(file, 'utf-8')) as CryptoInventory
    return Array.isArray(parsed?.entries) && parsed.entries.length > 0 ? parsed : null
  } catch {
    return null
  }
}

export function groupEntries(entries: CryptoEntry[], gated: CryptoCategory[]): CryptoGroup[] {
  const byKey = new Map<string, CryptoGroup>()
  for (const e of entries) {
    const key = [e.category, e.kind, e.cnsaStatus, e.algorithm].join('\u0000')
    const g = byKey.get(key)
    const unack = gated.includes(e.category) && NEEDS_ACK.has(e.cnsaStatus) && e.acknowledged == null
    if (g) {
      g.count += 1
      g.unacknowledged ||= unack
    } else {
      byKey.set(key, {
        category: e.category, kind: e.kind, cnsaStatus: e.cnsaStatus, algorithm: e.algorithm, count: 1,
        basis: e.basis, acknowledged: e.acknowledged, unacknowledged: unack,
      })
    }
  }
  const cat = (c: CryptoCategory) => CATEGORIES.indexOf(c)
  const st = (s: CnsaStatus) => STATUSES.indexOf(s)
  return [...byKey.values()].sort((a, b) =>
    cat(a.category) - cat(b.category) || st(a.cnsaStatus) - st(b.cnsaStatus)
    || b.count - a.count || a.kind.localeCompare(b.kind) || a.algorithm.localeCompare(b.algorithm))
}

export function buildCryptoReport(inv: CryptoInventory | null): CryptoReport {
  if (!inv) return { inventoryAvailable: false, targets: {}, summary: {}, groups: [] }
  return {
    inventoryAvailable: true,
    targets: inv.targets,
    summary: inv.summary,
    groups: groupEntries(inv.entries, inv.gatedCategories),
  }
}
