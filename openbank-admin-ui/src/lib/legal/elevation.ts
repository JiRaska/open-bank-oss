// SPDX-License-Identifier: Apache-2.0

// Admin just-in-time legal elevation (ADR-0397 D5 exception; legal-process-service
// AdminElevationResource). ADMIN holds no legal permission. While the service reports an ACTIVE,
// unexpired elevation for this admin, the console treats the elevated legal roles as held, so the
// legal screens render. This is UX only: legal-process-service re-derives the elevation from its
// own record on every request, OPA checks it, and audits each call. Nothing here grants anything
// when there is no active elevation, and an expired one grants nothing even before it is re-read.

import { z } from 'zod'
import { ROLES } from '@/lib/auth/roles'

export const ELEVATABLE_ROLES = [
  ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.LEGAL_APPROVER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR,
] as const

export const TICKET_REF = /^(#[0-9]+|[A-Z][A-Z0-9]+-[0-9]+)$/
export const MIN_REASON = 20

export const elevationSchema = z.object({
  id: z.string(),
  subject: z.string(),
  roles: z.array(z.string()),
  access: z.enum(['READ', 'WRITE']),
  reason: z.string(),
  ticketRef: z.string(),
  status: z.enum(['ACTIVE', 'PENDING_APPROVAL', 'ENDED']),
  grantedAt: z.string().nullable().optional(),
  // Null while PENDING_APPROVAL: the TTL starts at grant (ADR-0406 D2).
  expiresAt: z.string().nullable(),
  // ADR-0406 D7: the explicit tipping-off scope. Absent from an older service means not restricted.
  restricted: z.boolean().optional().default(false),
  caseId: z.uuid().nullish(),
})
export type Elevation = z.infer<typeof elevationSchema>

/** One row of the approver inbox. `requestedByCaller` is computed by the service from the caller's `sub`. */
export const pendingElevationSchema = z.object({
  id: z.string(),
  subject: z.string(),
  // Display only, captured at request time; null on requests stored before the service recorded it.
  username: z.string().nullable(),
  roles: z.array(z.string()),
  access: z.enum(['READ', 'WRITE']),
  reason: z.string(),
  ticketRef: z.string(),
  requestedAt: z.string(),
  requestedByCaller: z.boolean(),
  // Required: an approver must never see a row whose tipping-off scope is unknown (ADR-0406 D7).
  restricted: z.boolean(),
  // Keep old rows visible for rejection, even if they have no case to approve.
  caseId: z.uuid().nullish(),
})
export type PendingElevation = z.infer<typeof pendingElevationSchema>

/**
 * Whether the approve / reject controls render for a pending request: never for the caller's own
 * (maker ≠ checker, bound to `sub` server-side). The service refuses a self-decision regardless.
 */
export function canDecideElevation(pending: PendingElevation): boolean {
  return !pending.requestedByCaller
}

/** Match the scope on the stored request, including ordinary rows from before case binding. */
export function validElevationScope(scope: { restricted?: boolean; caseId?: string | null }): boolean {
  return scope.restricted ? z.uuid().safeParse(scope.caseId).success : scope.caseId == null
}

export const elevationConfigSchema = z.object({
  enabled: z.boolean(),
  requireApproval: z.boolean(),
  ttlMinutes: z.number(),
  elevatableRoles: z.array(z.string()),
  restrictedTtlMinutes: z.number().optional(),
})
export type ElevationConfig = z.infer<typeof elevationConfigSchema>

export type ElevationRequest = {
  reason: string; ticketRef: string; roles: string[]; access: 'READ' | 'WRITE'
  /** ADR-0406 D7: explicit opt-in only; always needs a second person's approval, 30 min max. */
  restricted?: boolean
  caseId?: string
}
export type ElevationRequestError = 'reason' | 'ticket' | 'roles' | 'access' | 'caseId'

/** Client-side mirror of the service's 400 rules; the service validates again. */
export function validateElevationRequest(r: ElevationRequest): ElevationRequestError[] {
  const errors: ElevationRequestError[] = []
  if (r.reason.trim().length < MIN_REASON) errors.push('reason')
  if (!TICKET_REF.test(r.ticketRef.trim())) errors.push('ticket')
  if (r.roles.length === 0 || r.roles.some(role => !(ELEVATABLE_ROLES as readonly string[]).includes(role))) errors.push('roles')
  if (r.access !== 'READ' && (r.restricted || r.access !== 'WRITE')) errors.push('access')
  if (!validElevationScope(r)) errors.push('caseId')
  return errors
}

/** True only for an ACTIVE elevation whose expiry is still in the future. */
export function isLive(elevation: Elevation | null | undefined, now: number = Date.now()): elevation is Elevation {
  if (!elevation || elevation.status !== 'ACTIVE' || !elevation.expiresAt) return false
  if (!validElevationScope(elevation)) return false
  const expires = Date.parse(elevation.expiresAt)
  return Number.isFinite(expires) && expires > now
}

/**
 * The roles the console gates on: the session's own, plus the elevated legal roles for a human
 * ADMIN with a live elevation. Only elevatable roles are ever added (never legal:restricted's
 * holders' extra clearance by another route), and nothing is added for a non-admin.
 */
export function effectiveRoles(roles: string[], elevation: Elevation | null | undefined, now: number = Date.now()): string[] {
  if (!roles.includes(ROLES.ADMIN) || !isLive(elevation, now)) return roles
  const added = elevation.roles.filter(r => (ELEVATABLE_ROLES as readonly string[]).includes(r) && !roles.includes(r))
  return [...roles, ...added]
}

export function remainingMs(elevation: Elevation, now: number = Date.now()): number {
  if (!elevation.expiresAt) return 0
  return Math.max(0, Date.parse(elevation.expiresAt) - now)
}

export function formatCountdown(ms: number): string {
  const total = Math.floor(ms / 1000)
  const m = Math.floor(total / 60)
  const s = total % 60
  return `${m}:${String(s).padStart(2, '0')}`
}

const UUID = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i

/** BFF allow-list onto AdminElevationResource; anything else is a 404. */
export function resolveElevationPath(method: string, s: string[]): { path: string; body: boolean } | null {
  const base = '/api/v1/admin-elevations'
  if (method === 'GET' && s.length === 1 && (s[0] === 'config' || s[0] === 'current' || s[0] === 'pending')) {
    return { path: `${base}/${s[0]}`, body: false }
  }
  if (method !== 'POST') return null
  if (s.length === 0) return { path: base, body: true }
  if (s.length === 2 && s[0] === 'current' && s[1] === 'end') return { path: `${base}/current/end`, body: false }
  if (s.length === 2 && UUID.test(s[0]) && (s[1] === 'approve' || s[1] === 'reject')) return { path: `${base}/${s[0]}/${s[1]}`, body: s[1] === 'approve' }
  return null
}
