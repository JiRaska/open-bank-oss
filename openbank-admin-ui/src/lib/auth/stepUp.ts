// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { DEFAULT_STEP_UP_MAX_AGE_SECONDS, STEP_UP_ACR } from '@/lib/auth/authContext'

/**
 * ADR-0399 D3 — staff step-up, admin-ui side.
 *
 * The service's OPA policy refuses a declared high-impact action with reason `step_up_required`
 * unless the token carries `acr=passkey-stepup` and a fresh `auth_time`. The UI never decides
 * that; it only reacts: re-authenticate with `acr_values=passkey-stepup` + `max_age`, then retry
 * the pending action ONCE, and only if its SHA-256 digest still matches the request that was refused.
 * The digest is unkeyed: it detects corruption or an accidental change of the stored entry, NOT
 * tampering — anything able to rewrite sessionStorage can recompute it.
 *
 * WIRE CONTRACT (the backend does not emit it yet — see the PR body): a refusal is recognised as a
 * step-up demand when the upstream answers 401/403 AND any one of
 *   - body `code: "STEP_UP_REQUIRED"` (the libs-runtime ApiError shape),
 *   - body `reason: "step_up_required"` (problem-details style),
 *   - `WWW-Authenticate: Bearer error="insufficient_user_authentication"` (RFC 9470), whose
 *     `acr_values` / `max_age` parameters, when present, override the defaults.
 * A plain 403 (`code: "FORBIDDEN"`) is NOT a step-up demand and stays `unauthorized`.
 *
 * The BFF proxy normalises every such answer to {@link StepUpRequiredBody} so the browser only ever
 * has to recognise one shape.
 */

export const STEP_UP_ERROR = 'step_up_required'

export interface StepUpRequiredBody {
  error: typeof STEP_UP_ERROR
  acrValues: string
  maxAge: number
}

export interface StepUpDemand {
  acrValues: string
  maxAge: number
}

function parseWwwAuthenticate(header: string | null): StepUpDemand | null {
  if (!header || !/error\s*=\s*"?insufficient_user_authentication"?/i.test(header)) return null
  const acr = /acr_values\s*=\s*"([^"]*)"/i.exec(header)?.[1]
  const age = /max_age\s*=\s*"?(\d+)"?/i.exec(header)?.[1]
  return {
    acrValues: acr && acr.trim() ? acr.trim() : STEP_UP_ACR,
    maxAge: age ? Number(age) : DEFAULT_STEP_UP_MAX_AGE_SECONDS,
  }
}

/**
 * Server side (BFF): does this UPSTREAM answer demand a step-up? Reads a clone, never throws.
 * `defaultMaxAge` is the BFF's runtime configuration (env, not a NEXT_PUBLIC_ build-time value).
 */
export async function detectUpstreamStepUp(
  res: Response,
  defaultMaxAge: number = DEFAULT_STEP_UP_MAX_AGE_SECONDS,
): Promise<StepUpDemand | null> {
  if (res.status !== 401 && res.status !== 403) return null
  const fromHeader = parseWwwAuthenticate(res.headers.get('www-authenticate'))
  if (fromHeader) return fromHeader
  try {
    const body = (await res.clone().json()) as { code?: unknown; reason?: unknown; error?: unknown }
    if (body?.code === 'STEP_UP_REQUIRED' || body?.reason === STEP_UP_ERROR || body?.error === STEP_UP_ERROR) {
      return { acrValues: STEP_UP_ACR, maxAge: defaultMaxAge }
    }
  } catch {
    // non-JSON body: not a step-up demand
  }
  return null
}

/** Browser side: is this BFF answer the normalised step-up envelope? Reads a clone, never throws. */
export async function readStepUpRequired(res: Response): Promise<StepUpDemand | null> {
  if (res.status !== 403) return null
  try {
    const body = (await res.clone().json()) as Partial<StepUpRequiredBody>
    if (body?.error !== STEP_UP_ERROR) return null
    const maxAge = typeof body.maxAge === 'number' && body.maxAge > 0 ? Math.floor(body.maxAge) : DEFAULT_STEP_UP_MAX_AGE_SECONDS
    const acrValues = typeof body.acrValues === 'string' && body.acrValues ? body.acrValues : STEP_UP_ACR
    return { acrValues, maxAge }
  } catch {
    return null
  }
}

// ---------------------------------------------------------------------------------------------
// Pending action — stored for exactly one retry across the OIDC redirect.
// ---------------------------------------------------------------------------------------------

export interface StepUpRequest {
  /** Same-origin BFF URL (must start with `/`). */
  url: string
  method: string
  /** Serialised body, exactly as sent. */
  body?: string
  contentType?: string
  /** Optimistic write precondition, preserved over the Keycloak redirect. */
  ifMatch?: string
}

interface PendingStepUp {
  actionId: string
  request: StepUpRequest
  digest: string
  createdAt: number
}

export const PENDING_STEP_UP_KEY = 'openbank.stepUp.pending'
/** A pending retry older than this is discarded, never replayed. */
export const PENDING_STEP_UP_TTL_MS = 10 * 60_000

/**
 * SHA-256 over method, URL, write precondition and body — the identity a retry is bound to. Unkeyed, so it detects
 * corruption or accidental change only, not deliberate tampering.
 */
export async function requestDigest(req: StepUpRequest): Promise<string> {
  const canonical = JSON.stringify([req.method.toUpperCase(), req.url, req.contentType ?? '', req.body ?? '', req.ifMatch ?? ''])
  const bytes = new TextEncoder().encode(canonical)
  const hash = await crypto.subtle.digest('SHA-256', bytes)
  return Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2, '0')).join('')
}

function storage(): Storage | null {
  try {
    return typeof window !== 'undefined' ? window.sessionStorage : null
  } catch {
    return null
  }
}

export function clearPendingStepUp(): void {
  try { storage()?.removeItem(PENDING_STEP_UP_KEY) } catch { /* storage unavailable */ }
}

export async function savePendingStepUp(actionId: string, request: StepUpRequest, now = Date.now()): Promise<void> {
  const entry: PendingStepUp = { actionId, request, digest: await requestDigest(request), createdAt: now }
  storage()?.setItem(PENDING_STEP_UP_KEY, JSON.stringify(entry))
}

/** Read AND delete — whatever happens next, the stored action can be consumed only once. */
function takePendingStepUp(): PendingStepUp | null {
  const s = storage()
  if (!s) return null
  let raw: string | null = null
  try {
    raw = s.getItem(PENDING_STEP_UP_KEY)
    s.removeItem(PENDING_STEP_UP_KEY)
  } catch {
    return null
  }
  if (!raw) return null
  try {
    const parsed = JSON.parse(raw) as PendingStepUp
    if (!parsed || typeof parsed.actionId !== 'string' || typeof parsed.digest !== 'string' || !parsed.request) return null
    return parsed
  } catch {
    return null
  }
}

export type SignInFn = (
  provider: string,
  options: { callbackUrl: string },
  authorizationParams: Record<string, string>,
) => Promise<unknown> | unknown

/** The OIDC authorization parameters for a step-up. `max_age` forces a fresh authentication. */
export function stepUpAuthorizationParams(demand: StepUpDemand): Record<string, string> {
  return { acr_values: demand.acrValues, max_age: String(demand.maxAge) }
}

const PROBE_ORIGIN = 'http://x'
// Control characters and whitespace, raw or percent-encoded; encoded slash or backslash.
const FORBIDDEN_RAW = /[\\\s\u0000-\u001f\u007f]/
const FORBIDDEN_ENCODED = /%(?:2f|5c|[01][0-9a-f]|7f|20)/i

/**
 * True only for a same-origin relative path: starts with exactly one `/`, carries no backslash,
 * whitespace or control character (raw or percent-encoded), no encoded slash, and resolves against
 * a probe origin without leaving it. Rejects `//host`, `/\\host`, `/%2f%2fhost`, absolute URLs.
 */
export function isSameOriginPath(value: unknown): value is string {
  return resolvesSameOrigin(value) && !FORBIDDEN_ENCODED.test(value)
}

/**
 * The raw-form half of {@link isSameOriginPath}, without the percent-encoding ban — for the API
 * request a retry replays, whose query may legitimately carry encoded characters.
 */
function resolvesSameOrigin(value: unknown): value is string {
  if (typeof value !== 'string' || !value.startsWith('/') || value.startsWith('//')) return false
  if (FORBIDDEN_RAW.test(value)) return false
  try {
    return new URL(value, PROBE_ORIGIN).origin === PROBE_ORIGIN
  } catch {
    return false
  }
}

/** The step-up return target, or `/` when it is not a same-origin relative path. */
export function safeReturnPath(value: unknown): string {
  return isSameOriginPath(value) ? value : '/'
}

/**
 * Store the pending action, then redirect to Keycloak. Call only after the operator agreed
 * (the `StepUpPrompt`) — never silently.
 */
export async function startStepUp(opts: {
  actionId: string
  request: StepUpRequest
  demand: StepUpDemand
  returnTo: string
  signIn: SignInFn
}): Promise<void> {
  if (!resolvesSameOrigin(opts.request.url)) {
    throw new Error('step-up retry must target a same-origin path')
  }
  await savePendingStepUp(opts.actionId, opts.request)
  const callbackUrl = safeReturnPath(opts.returnTo)
  await opts.signIn('keycloak', { callbackUrl }, stepUpAuthorizationParams(opts.demand))
}

export type StepUpResume =
  | { kind: 'none' }
  | { kind: 'discarded'; why: 'other_action' | 'expired' | 'digest_mismatch' }
  | { kind: 'retried'; response: Response }
  | { kind: 'still_required'; response: Response }

/**
 * After the redirect back: re-issue the stored action ONCE. The entry is deleted before anything
 * else, so a reload, a second mount or a still-refused retry can never replay it. The request is
 * replayed only if it still hashes to the digest recorded when it was refused, it belongs to this
 * `actionId`, and it is younger than the TTL. A retry that is refused again is reported, not
 * re-prompted automatically.
 */
export async function resumePendingStepUp(
  actionId: string,
  fetchFn: typeof fetch = fetch,
  now = Date.now(),
): Promise<StepUpResume> {
  const pending = takePendingStepUp()
  if (!pending) return { kind: 'none' }
  if (pending.actionId !== actionId) return { kind: 'discarded', why: 'other_action' }
  if (now - pending.createdAt > PENDING_STEP_UP_TTL_MS || now < pending.createdAt) {
    return { kind: 'discarded', why: 'expired' }
  }
  if ((await requestDigest(pending.request)) !== pending.digest) return { kind: 'discarded', why: 'digest_mismatch' }
  const response = await sendStepUpRequest(pending.request, fetchFn)
  if (await readStepUpRequired(response)) return { kind: 'still_required', response }
  return { kind: 'retried', response }
}

export function sendStepUpRequest(req: StepUpRequest, fetchFn: typeof fetch = fetch): Promise<Response> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (req.contentType) headers['Content-Type'] = req.contentType
  if (req.ifMatch) headers['If-Match'] = req.ifMatch
  return fetchFn(req.url, { method: req.method, headers, body: req.body, cache: 'no-store' })
}
