// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Client-safe types and constants (no node: imports) for the CNSA 2.0 crypto inventory beyond signatures (#18710): TLS key exchange, encryption at rest and
// integrity hashes. DECLARED state only — crypto-inventory.json is derived from the repo by
// .github/scripts/gen-crypto-inventory.py (never hand-edited; the `crypto-inventory-drift` gate
// proves it current, `crypto-inventory-exceptions` that every gap is owned). Nothing here measures
// a live handshake, and the UI must never present it as measured.

export type CnsaStatus = 'compliant' | 'interim-ok' | 'gap' | 'unknown-default'
export type CryptoCategory = 'key-exchange' | 'at-rest' | 'integrity-hash'

export interface CryptoEntry {
  id: string
  category: CryptoCategory
  kind: string
  file: string
  subject: string
  algorithm: string
  cnsaStatus: CnsaStatus
  basis: string
  acknowledged: { reason: string; owner: string; issue: string; reviewAfter: string } | null
}

export interface CryptoInventory {
  generatedBy: string
  source: 'declared'
  targets: Record<string, string>
  gatedCategories: CryptoCategory[]
  summary: Partial<Record<CryptoCategory, Record<CnsaStatus, number>>>
  entries: CryptoEntry[]
}

/** One line of the UI: rows sharing category + kind + status + algorithm, counted. */
export interface CryptoGroup {
  category: CryptoCategory
  kind: string
  cnsaStatus: CnsaStatus
  algorithm: string
  count: number
  basis: string
  acknowledged: CryptoEntry['acknowledged']
  /** Gated, needs an acknowledgement, and has none — the gate is red on these. */
  unacknowledged: boolean
}

export interface CryptoReport {
  inventoryAvailable: boolean
  targets: Record<string, string>
  summary: CryptoInventory['summary']
  groups: CryptoGroup[]
}

export const CATEGORIES: CryptoCategory[] = ['key-exchange', 'at-rest', 'integrity-hash']
export const STATUSES: CnsaStatus[] = ['gap', 'unknown-default', 'interim-ok', 'compliant']
export const NEEDS_ACK = new Set<CnsaStatus>(['gap', 'unknown-default'])
