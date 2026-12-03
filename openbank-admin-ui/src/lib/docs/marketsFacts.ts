// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Types and pure derivations for the "Markets and distribution" guide (#16327). The facts come
// from markets.json, baked by scripts/generate-markets.mjs; nothing here re-types an enum.

export interface MarketsAdr {
  number: string
  onMain: boolean
  title: string | null
  decisionStatus: string | null
  deliveryStatus: string | null
  file: string | null
}

export interface MarketsRefusal {
  operationId: string
  method: string
  path: string
  status: number
  description: string
  headers: { name: string; values: string[] }[]
}

export interface MarketsFacts {
  schema: string
  sources: string[]
  operatingModes: string[]
  grantStates: string[]
  admissionOperations: { scope: string; schema: string; operations: string[] }[]
  refusals: MarketsRefusal[]
  reasonCodeEnum: string[] | null
  adrs: MarketsAdr[]
}

/** What the "delivered vs planned" block shows per ADR, derived only from its recorded status. */
export type DeliveryPhase = 'not-merged' | 'proposed' | 'planned' | 'partial' | 'shipped' | 'invariant' | 'unknown'

export function deliveryPhase(adr: MarketsAdr): DeliveryPhase {
  if (!adr.onMain) return 'not-merged'
  if (adr.decisionStatus === 'proposed') return 'proposed'
  if (adr.decisionStatus !== 'accepted') return 'unknown'
  switch (adr.deliveryStatus) {
    case 'planned': return 'planned'
    case 'partial': return 'partial'
    case 'shipped': return 'shipped'
    case 'n-a': return 'invariant'
    default: return 'unknown'
  }
}

export function isMarketsFacts(value: unknown): value is MarketsFacts {
  const v = value as Partial<MarketsFacts> | null
  return !!v && v.schema === 'openbank.markets/v1'
    && Array.isArray(v.operatingModes) && v.operatingModes.length > 0
    && Array.isArray(v.grantStates) && Array.isArray(v.adrs) && Array.isArray(v.refusals)
    && Array.isArray(v.admissionOperations)
}
