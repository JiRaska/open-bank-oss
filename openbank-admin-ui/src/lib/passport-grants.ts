// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

/**
 * Passport grants (ADR-0380 / ADR-0394) — admin-UI read model, simulator and slice-A readiness matrix.
 *
 * Every type comes from the product-catalog OpenAPI document (generated). The UI offers propose and
 * revoke only: approval waits for step-up authentication (#17931 / ADR-0399), so no approve call
 * exists in this module on purpose.
 */
import { hasPermission } from '@/lib/auth/roles'
import { classifyBffFailure, svcUrl } from '@/lib/services/bff'
import { CatalogV2Error, catalogV2Operation, type CatalogV2Transport } from '@/lib/product-catalog-v2'
import { catalogOperationPath } from '@/lib/generated/product-catalog-v2'
import type {
  PassportAdmissionRefusalReason, PassportAdmissionSimulation, PassportAdmissionSimulationRequest,
  PassportGrant, PassportGrantMode, PassportGrantPage, PassportGrantProposal, PassportGrantState,
} from '@/lib/generated/product-catalog-v2'

export type {
  PassportAdmissionRefusalReason, PassportAdmissionSimulation, PassportAdmissionSimulationRequest,
  PassportGrant, PassportGrantMode, PassportGrantPage, PassportGrantProposal, PassportGrantState,
}

export const PASSPORT_PAGE_SIZE = 25
export const PASSPORT_MODES: readonly PassportGrantMode[] = ['FOS', 'BRANCH']
export const PASSPORT_STATES: readonly PassportGrantState[] = ['PROPOSED', 'APPROVED', 'REVOKED', 'EXPIRED']

/** Mirrors the OpenAPI enum PassportAdmissionRefusalReason; held equal by a unit test. */
export const PASSPORT_REFUSAL_REASONS: readonly PassportAdmissionRefusalReason[] = [
  'REVISION_NOT_FOUND', 'REVISION_NOT_IN_OFFERING', 'NO_MATCHING_GRANT', 'GRANT_NOT_APPROVED',
  'COUNTRY_PACK_NOT_APPROVED', 'GRANT_REVOKED', 'GRANT_NOT_YET_EFFECTIVE', 'GRANT_EXPIRED',
  'HOST_COUNTRY_NOT_IN_OFFERING_MARKET',
  'REVISION_NOT_PUBLISHED', 'REVISION_NOT_EFFECTIVE', 'BRANCH_ACCOUNT_NOT_LAUNCHED',
]

/** Decision-evidence members the backend nulls for a reader without staff publisher + step-up. */
export const DECISION_EVIDENCE_FIELDS = [
  'evidenceRef', 'proposedBy', 'approvedBy', 'approvalReason', 'revokedBy', 'revokeReason',
] as const satisfies ReadonlyArray<keyof PassportGrant>

export type PassportGrantFilters = {
  hostCountry?: string
  mode?: PassportGrantMode
  offeringId?: string
  state?: PassportGrantState
}

const COUNTRY = /^[A-Z]{2}$/
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const DIGEST = /^[a-f0-9]{64}$/

export const isCountryCode = (value: string) => COUNTRY.test(value)
export const isUuid = (value: string) => UUID.test(value)
export const isPackSetDigest = (value: string) => DIGEST.test(value)

/** Validate filters client-side before calling the typed endpoint (admin-ui rule 2). */
export function filterProblems(filters: PassportGrantFilters): Array<'hostCountry' | 'offeringId'> {
  const problems: Array<'hostCountry' | 'offeringId'> = []
  if (filters.hostCountry && !isCountryCode(filters.hostCountry)) problems.push('hostCountry')
  if (filters.offeringId && !isUuid(filters.offeringId)) problems.push('offeringId')
  return problems
}

export function listPassportGrants(
  filters: PassportGrantFilters,
  after?: string | null,
  limit = PASSPORT_PAGE_SIZE,
  transport?: CatalogV2Transport,
): Promise<PassportGrantPage> {
  return catalogV2Operation('listPassportGrants', {
    query: {
      hostCountry: filters.hostCountry || undefined,
      mode: filters.mode,
      offeringId: filters.offeringId || undefined,
      state: filters.state,
      after: after ?? undefined,
      limit,
    },
  }, transport)
}

export function getPassportGrant(grantId: string, transport?: CatalogV2Transport): Promise<PassportGrant> {
  return catalogV2Operation('getPassportGrant', { pathParameters: { grantId } }, transport)
}

export function proposePassportGrant(
  proposal: PassportGrantProposal,
  transport?: CatalogV2Transport,
): Promise<{ grantId: string }> {
  return catalogV2Operation('proposePassportGrant', { body: proposal }, transport)
}

/** Revoke answers 204 with no body, so it cannot go through the JSON-parsing operation helper. */
export async function revokePassportGrant(grantId: string, reason: string, fetcher: typeof fetch = fetch): Promise<void> {
  const response = await fetcher(svcUrl('product-catalog', `/api/v2${catalogOperationPath('revokePassportGrant', { grantId })}`), {
    method: 'POST',
    cache: 'no-store',
    signal: AbortSignal.timeout(8_000),
    headers: { Accept: 'application/json', 'Content-Type': 'application/json' },
    body: JSON.stringify({ reason: reason.trim() }),
  })
  if (!response.ok) {
    const kind = await classifyBffFailure(response.clone())
    const body = await response.json().catch(() => ({})) as { message?: string; error?: string }
    throw new CatalogV2Error(kind, body.message ?? body.error ?? response.statusText, response.status)
  }
}

export function simulatePassportAdmission(
  request: PassportAdmissionSimulationRequest,
  transport?: CatalogV2Transport,
): Promise<PassportAdmissionSimulation> {
  return catalogV2Operation('simulatePassportAdmission', { body: request }, transport)
}

export const PASSPORT_READINESS_PAGE_LIMIT = 200
export const PASSPORT_READINESS_MAX_PAGES = 20
export const PASSPORT_READINESS_MAX_GRANTS = PASSPORT_READINESS_PAGE_LIMIT * PASSPORT_READINESS_MAX_PAGES

/** Trim every string member, so a form validates and sends the same values. */
export function trimValues<T extends Record<string, unknown>>(values: T): T {
  return Object.fromEntries(Object.entries(values).map(([key, value]) =>
    [key, typeof value === 'string' ? value.trim() : value])) as T
}

/** Which passport-grant actions a role set may take: propose needs author, revoke needs publisher. */
export function passportGrantCapabilities(roles: string[]): { canPropose: boolean; canRevoke: boolean } {
  return { canPropose: hasPermission(roles, 'catalog:author'), canRevoke: hasPermission(roles, 'catalog:publish') }
}

/** Read every page of the list endpoint, bounded so a runaway cursor cannot loop forever. */
export async function listAllPassportGrants(
  filters: PassportGrantFilters = {},
  maxPages = PASSPORT_READINESS_MAX_PAGES,
  transport?: CatalogV2Transport,
): Promise<{ items: PassportGrant[]; truncated: boolean }> {
  const items: PassportGrant[] = []
  let after: string | null | undefined
  for (let page = 0; page < maxPages; page += 1) {
    const result = await listPassportGrants(filters, after, PASSPORT_READINESS_PAGE_LIMIT, transport)
    items.push(...result.items)
    if (!result.nextCursor) return { items, truncated: false }
    after = result.nextCursor
  }
  return { items, truncated: true }
}

// ---------------------------------------------------------------------------------------------
// Readiness matrix, slice A (market-readiness contract §5): today's grants only.
// ---------------------------------------------------------------------------------------------

/** The subset of the contract's states derivable from today's grants. */
export type ReadinessState = 'NOT_ENABLED' | 'DRAFT' | 'READY' | 'ACTIVE' | 'RETIRED'

export type ReadinessCell = {
  hostCountry: string
  mode: PassportGrantMode
  offeringId: string
  state: ReadinessState
  /** Contract §5 Q4: an approved grant is ACTIVE because admission accepts it, but D6 sign-off is not tracked. */
  degraded: boolean
  reasonCode: string | null
  grantIds: string[]
}

export type ReadinessMatrix = {
  offerings: string[]
  columns: Array<{ hostCountry: string; mode: PassportGrantMode }>
  cells: Map<string, ReadinessCell>
}

const RANK: Record<ReadinessState, number> = { NOT_ENABLED: 0, RETIRED: 1, DRAFT: 2, READY: 3, ACTIVE: 4 }

export const cellKey = (offeringId: string, hostCountry: string, mode: PassportGrantMode) =>
  `${offeringId}|${hostCountry}|${mode}`

/** Map one grant to the readiness state it supports at `now`. */
export function grantReadiness(grant: PassportGrant, now: Date): { state: ReadinessState; reasonCode: string | null } {
  if (grant.state === 'REVOKED') return { state: 'RETIRED', reasonCode: 'GRANT_REVOKED' }
  if (grant.state === 'EXPIRED') return { state: 'RETIRED', reasonCode: 'GRANT_EXPIRED' }
  if (grant.state === 'PROPOSED') return { state: 'DRAFT', reasonCode: 'GRANT_NOT_APPROVED' }
  // APPROVED: admission refuses before effectiveFrom, so the matrix must not claim ACTIVE yet.
  if (new Date(grant.effectiveFrom).getTime() > now.getTime()) {
    return { state: 'READY', reasonCode: 'GRANT_NOT_YET_EFFECTIVE' }
  }
  if (new Date(grant.effectiveUntil).getTime() <= now.getTime()) {
    return { state: 'RETIRED', reasonCode: 'GRANT_EXPIRED' }
  }
  return { state: 'ACTIVE', reasonCode: null }
}

export function buildReadinessMatrix(grants: readonly PassportGrant[], now: Date = new Date()): ReadinessMatrix {
  const offerings = [...new Set(grants.map(grant => grant.offeringId))].sort()
  const columnKeys = [...new Set(grants.map(grant => `${grant.hostCountry}|${grant.mode}`))].sort()
  const columns = columnKeys.map(key => {
    const [hostCountry, mode] = key.split('|')
    return { hostCountry, mode: mode as PassportGrantMode }
  })
  const cells = new Map<string, ReadinessCell>()
  for (const offeringId of offerings) {
    for (const { hostCountry, mode } of columns) {
      cells.set(cellKey(offeringId, hostCountry, mode), {
        hostCountry, mode, offeringId, state: 'NOT_ENABLED', degraded: false, reasonCode: 'NO_MATCHING_GRANT', grantIds: [],
      })
    }
  }
  for (const grant of grants) {
    const cell = cells.get(cellKey(grant.offeringId, grant.hostCountry, grant.mode))!
    cell.grantIds.push(grant.grantId)
    const derived = grantReadiness(grant, now)
    if (RANK[derived.state] > RANK[cell.state]) {
      cell.state = derived.state
      cell.reasonCode = derived.state === 'ACTIVE' ? 'ACTIVATION_SIGNOFF_MISSING' : derived.reasonCode
      cell.degraded = derived.state === 'ACTIVE'
    }
  }
  return { offerings, columns, cells }
}
