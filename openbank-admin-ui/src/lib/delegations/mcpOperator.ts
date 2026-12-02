// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4: the customer MCP channel operator surface. The BFF forwards ONLY the routes in
// OPERATOR_ROUTES to delegation-service's /api/v1/delegations/mcp-operator family, each with its own
// console permission. Every parameter is validated here before any upstream call, so free text
// never reaches the service (admin-ui rule #2) and no route outside this table can be reached.

import type { Permission } from '@/lib/auth/roles'

export const UPSTREAM_PREFIX = '/api/v1/delegations/mcp-operator'

export const REASON_CODES = [
  'SUSPECTED_ABUSE',
  'CLIENT_COMPROMISED',
  'CUSTOMER_REQUEST',
  'REGULATORY_ORDER',
  'CLIENT_OFFBOARDED',
  'INCIDENT_RESOLVED',
  'FALSE_POSITIVE',
] as const
export type ReasonCode = (typeof REASON_CODES)[number]

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const CLIENT_ID_RE = /^[A-Za-z0-9._:-]{1,255}$/
const REQUEST_KEY_RE = /^[A-Za-z0-9._:-]{1,200}$/

export const isUuid = (v: string): boolean => UUID_RE.test(v)
export const isClientId = (v: string): boolean => CLIENT_ID_RE.test(v)
export const isReasonCode = (v: unknown): v is ReasonCode => typeof v === 'string' && (REASON_CODES as readonly string[]).includes(v)
export const isRequestKey = (v: string): boolean => REQUEST_KEY_RE.test(v)

type Segment = { param: 'uuid' | 'clientId' } | string

export type OperatorRoute = {
  method: 'GET' | 'POST'
  /** BFF path below /api/delegations/mcp-channel/operator, segment by segment. */
  segments: readonly Segment[]
  permission: Permission
  /** Body shape the BFF accepts and re-serialises; anything else is a 400. */
  body?: 'reason' | 'decision' | 'review'
  /** Query parameters forwarded (validated); everything else is dropped. */
  query?: readonly ('partyId' | 'state' | 'limit')[]
  /** Forward the X-Request-ID idempotency key (four-eyes proposals). */
  requestKey?: boolean
}

/** The whole operator surface. A path that matches none of these never leaves the BFF. */
export const OPERATOR_ROUTES: readonly OperatorRoute[] = [
  { method: 'GET', segments: ['clients'], permission: 'delegations:view' },
  { method: 'GET', segments: ['connections'], permission: 'delegations:view', query: ['partyId'] },
  { method: 'GET', segments: ['action-approvals'], permission: 'delegations:view', query: ['state', 'limit'] },
  { method: 'GET', segments: ['breakglass-reviews'], permission: 'delegations:view', query: ['state', 'limit'] },
  { method: 'POST', segments: ['connections', { param: 'uuid' }, 'revoke'], permission: 'delegations:mcp-operate', body: 'reason' },
  { method: 'POST', segments: ['clients', { param: 'clientId' }, 'suspend'], permission: 'delegations:mcp-operate', body: 'reason' },
  {
    method: 'POST',
    segments: ['clients', { param: 'clientId' }, 'unsuspend-requests'],
    permission: 'delegations:mcp-operate',
    body: 'reason',
    requestKey: true,
  },
  {
    method: 'POST',
    segments: ['clients', { param: 'clientId' }, 'bulk-revoke-requests'],
    permission: 'delegations:mcp-operate',
    body: 'reason',
    requestKey: true,
  },
  { method: 'POST', segments: ['action-approvals', { param: 'uuid' }, 'decision'], permission: 'delegations:mcp-operate', body: 'decision' },
  { method: 'POST', segments: ['breakglass-reviews', { param: 'uuid' }, 'close'], permission: 'delegations:mcp-operate', body: 'review' },
]

/** The route for a method + path, or null. Parameters are checked against their declared shape. */
export function matchOperatorRoute(method: string, path: readonly string[]): OperatorRoute | null {
  return OPERATOR_ROUTES.find(route => route.method === method && route.segments.length === path.length &&
    route.segments.every((seg, i) => typeof seg === 'string'
      ? seg === path[i]
      : seg.param === 'uuid' ? isUuid(path[i]) : isClientId(path[i]))) ?? null
}

const STATES: Record<string, readonly string[]> = {
  'action-approvals': ['PROPOSED', 'REJECTED', 'EXECUTED'],
  'breakglass-reviews': ['OPEN', 'CONFIRMED', 'DISPUTED'],
}

/** Validated query string for [route], or an error code. Unknown parameters are dropped, not forwarded. */
export function operatorQuery(route: OperatorRoute, params: URLSearchParams): { query: string } | { error: string } {
  const out = new URLSearchParams()
  for (const name of route.query ?? []) {
    const value = params.get(name)
    if (value === null || value === '') {
      if (name === 'partyId') return { error: 'party_id_required' }
      continue
    }
    if (name === 'partyId' && !isUuid(value)) return { error: 'invalid_party_id' }
    if (name === 'state' && !(STATES[String(route.segments[0])] ?? []).includes(value)) return { error: 'invalid_state' }
    if (name === 'limit') {
      const n = Number(value)
      if (!Number.isInteger(n) || n < 1 || n > 200) return { error: 'invalid_limit' }
    }
    out.set(name, value)
  }
  const s = out.toString()
  return { query: s ? `?${s}` : '' }
}

/** Re-serialised body for [route], built only from known fields; or an error code. */
export function operatorBody(route: OperatorRoute, raw: unknown): { body: string } | { error: string } {
  const b = (raw && typeof raw === 'object') ? raw as Record<string, unknown> : {}
  switch (route.body) {
    case 'reason':
      return isReasonCode(b.reasonCode) ? { body: JSON.stringify({ reasonCode: b.reasonCode }) } : { error: 'invalid_reason_code' }
    case 'decision': {
      const reason = typeof b.reason === 'string' ? b.reason.trim() : ''
      if (typeof b.approve !== 'boolean') return { error: 'approve_required' }
      if (reason.length < 1 || reason.length > 500) return { error: 'invalid_decision_reason' }
      return { body: JSON.stringify({ approve: b.approve, reason }) }
    }
    case 'review':
      return b.outcome === 'CONFIRMED' || b.outcome === 'DISPUTED'
        ? { body: JSON.stringify({ outcome: b.outcome }) }
        : { error: 'invalid_outcome' }
    default:
      return { body: '' }
  }
}

// --- view models (delegation-service openapi 1.54.0) ---

export type McpClientRow = {
  clientId: string
  activeConnections: number
  activeGrants: number
  connectedParties: number
  revokedLast30Days: number
  lastConnectedAt: string | null
  suspensionState: 'ACTIVE' | 'SUSPENDED'
  suspensionRevision: number | null
  suspensionReasonCode: string | null
  suspendedAt: string | null
}

export type McpConnectionGrant = {
  grantId: string
  resourceType: string
  resourceId: string
  status: string
  capabilities: string[]
  validTo: string | null
}

export type McpConnection = {
  connectionId: string
  partyId: string
  clientId: string
  status: 'ACTIVE' | 'EXPIRED' | 'REVOKED'
  hosted: boolean
  activatedAt: string | null
  expiresAt: string | null
  revokedAt: string | null
  revokedReasonCode: string | null
  revokedByKind: 'CUSTOMER' | 'OPERATOR' | 'SYSTEM' | null
  jktRef: string | null
  grants: McpConnectionGrant[]
}

export type McpActionApproval = {
  id: string
  clientId: string
  operation: 'UNSUSPEND' | 'BULK_REVOKE'
  reasonCode: ReasonCode
  state: 'PROPOSED' | 'REJECTED' | 'EXECUTED'
  proposedBy: string
  proposedAt: string
  decidedBy: string | null
  decidedAt: string | null
  decisionReason: string | null
  executedAt: string | null
}

export type BreakGlassReview = {
  id: string
  clientId: string
  suspensionRevision: number
  openedBy: string
  openedAt: string
  dueAt: string
  state: 'OPEN' | 'CONFIRMED' | 'DISPUTED'
  closedBy: string | null
  closedAt: string | null
}

/**
 * ADR-0384 D3 gold marts the History tab will read through the governed query registry
 * (ADR-0286). Empty until the warehouse slice registers them: the tab then shows an explicit
 * "warehouse history not yet available" state instead of an empty chart that reads as "no traffic".
 */
export const MCP_HISTORY_MARTS: readonly string[] = []
