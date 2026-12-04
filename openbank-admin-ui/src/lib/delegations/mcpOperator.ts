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
// At least one letter or digit: a dot-only segment (".", "..") is a path-traversal shape, never a client id.
const CLIENT_ID_RE = /^(?=.*[A-Za-z0-9])[A-Za-z0-9._:-]{1,255}$/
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
  body?: 'reason' | 'decision' | 'review' | 'party'
  /**
   * A read sent as POST so its parameter stays out of URLs and access logs (the party id). The BFF
   * forwards it upstream as a GET with the validated value; it changes nothing.
   */
  readViaPost?: { upstream: readonly string[]; queryParam: 'partyId' }
  /** Query parameters forwarded (validated); everything else is dropped. */
  query?: readonly ('partyId' | 'state' | 'limit')[]
  /** Forward the X-Request-ID idempotency key (four-eyes proposals). */
  requestKey?: boolean
}

/** The whole operator surface. A path that matches none of these never leaves the BFF. */
export const OPERATOR_ROUTES: readonly OperatorRoute[] = [
  { method: 'GET', segments: ['clients'], permission: 'delegations:view' },
  {
    method: 'POST',
    segments: ['connections', 'lookup'],
    permission: 'delegations:view',
    body: 'party',
    readViaPost: { upstream: ['connections'], queryParam: 'partyId' },
  },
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
    case 'party':
      return typeof b.partyId === 'string' && isUuid(b.partyId) ? { body: b.partyId } : { error: 'invalid_party_id' }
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
 * ADR-0384 D3 gold marts, read through the governed query registry (ADR-0286,
 * `GET /api/reporting/{id}`). The ids are registered by the warehouse slice; until a report is
 * registered and its mart exists, the route answers 404 or `available: false` and the console shows
 * an explicit "warehouse history not available yet" state, never an empty chart that reads as
 * "no traffic". The abuse reports need compliance:view.
 */
export const MCP_REPORTS = {
  daily: 'mcp-channel-daily',
  rejectMix: 'mcp-reject-mix',
  scorecard: 'mcp-client-scorecard',
  cohorts: 'mcp-connection-cohorts',
  funnel: 'mcp-proposal-funnel',
  abuse: 'mcp-abuse-indicators',
  keyReuse: 'mcp-key-reuse',
  grantBursts: 'mcp-grant-bursts',
} as const

export const ABUSE_INDICATORS = ['calls_per_party', 'denies_per_party', 'read_sweep_score', 'proposals_created_per_party'] as const

export type ReportColumn = { key: string; labelCs: string; labelEn: string; format?: string }
export type ReportRows = { columns: ReportColumn[]; rows: Record<string, unknown>[]; truncated: boolean }

/** ISO dates for the trailing [days] window ending today (UTC). */
export function trailingWindow(days: number, now: Date = new Date()): { from: string; to: string } {
  const to = now.toISOString().slice(0, 10)
  const from = new Date(now.getTime() - (days - 1) * 86_400_000).toISOString().slice(0, 10)
  return { from, to }
}

/** One registry report, or null when it is not registered, not permitted or the mart is absent. */
export async function loadMcpReport(id: string, params: Record<string, string>): Promise<ReportRows | null> {
  try {
    const res = await fetch(`/api/reporting/${encodeURIComponent(id)}?${new URLSearchParams(params)}`, { cache: 'no-store' })
    if (!res.ok) return null
    const body = await res.json() as { available?: boolean; columns?: ReportColumn[]; rows?: Record<string, unknown>[]; truncated?: boolean }
    if (body.available !== true || !Array.isArray(body.rows)) return null
    return { columns: body.columns ?? [], rows: body.rows, truncated: body.truncated === true }
  } catch {
    return null
  }
}

const num = (v: unknown): number => {
  const n = typeof v === 'number' ? v : Number(v)
  return Number.isFinite(n) ? n : 0
}

export type ClientWarehouseStats = {
  calls: number
  rejects: number
  proposalsCreated: number
  proposalsApproved: number
  /** approved / created, or null when no proposal was created in the window. */
  approvalRate: number | null
  /** Top deny reasons as "layer/reason" with counts, largest first (at most 3). */
  denyMix: { reason: string; count: number }[]
}

/** Folds the daily scorecard and reject-mix rows into one row of figures per client. */
export function clientWarehouseStats(
  scorecard: Record<string, unknown>[],
  rejectMix: Record<string, unknown>[],
): Map<string, ClientWarehouseStats> {
  const out = new Map<string, ClientWarehouseStats>()
  const get = (client: string) => {
    let s = out.get(client)
    if (!s) {
      s = { calls: 0, rejects: 0, proposalsCreated: 0, proposalsApproved: 0, approvalRate: null, denyMix: [] }
      out.set(client, s)
    }
    return s
  }
  for (const row of scorecard) {
    const s = get(String(row.client_id ?? ''))
    s.calls += num(row.calls)
    s.rejects += num(row.rejects)
    s.proposalsCreated += num(row.proposals_created)
    s.proposalsApproved += num(row.proposals_approved)
  }
  const mix = new Map<string, Map<string, number>>()
  for (const row of rejectMix) {
    const client = String(row.client_id ?? '')
    const reason = `${String(row.reject_layer ?? '?')}/${String(row.reject_reason ?? '?')}`
    const byReason = mix.get(client) ?? new Map<string, number>()
    byReason.set(reason, (byReason.get(reason) ?? 0) + num(row.rejects))
    mix.set(client, byReason)
  }
  for (const [client, byReason] of mix) {
    get(client).denyMix = [...byReason.entries()]
      .map(([reason, count]) => ({ reason, count }))
      .sort((a, b) => b.count - a.count || a.reason.localeCompare(b.reason))
      .slice(0, 3)
  }
  for (const s of out.values()) {
    s.approvalRate = s.proposalsCreated > 0 ? s.proposalsApproved / s.proposalsCreated : null
  }
  return out
}
