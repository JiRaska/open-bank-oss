// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

/**
 * ADR-0399 staff step-up: the authentication context a token records.
 *
 * `acr` is the Keycloak level of authentication reached (`passkey-stepup` only after a WebAuthn
 * assertion in the CURRENT authentication) and `auth_time` the epoch second of that
 * authentication. Both are read off the access token for UI HINTS only ("this action will ask for
 * your passkey"). They are never an authorization input here: the service's OPA policy decides,
 * from the verified token, and refuses with `step_up_required` regardless of what the UI thinks.
 */
export const STEP_UP_ACR = 'passkey-stepup'

/** `rules.yaml: step_up.max_age_seconds` — the backend value is authoritative. */
export const DEFAULT_STEP_UP_MAX_AGE_SECONDS = 300

export interface AuthContext {
  acr?: string
  /** Epoch SECONDS, as in the OIDC `auth_time` claim. */
  authTime?: number
}

function decodePayload(token: string): Record<string, unknown> {
  try {
    const part = token.split('.')[1]
    if (!part) return {}
    const json = Buffer.from(part.replace(/-/g, '+').replace(/_/g, '/'), 'base64').toString('utf8')
    const parsed: unknown = JSON.parse(json)
    return parsed && typeof parsed === 'object' ? (parsed as Record<string, unknown>) : {}
  } catch {
    return {}
  }
}

/** Unverified decode of `acr` / `auth_time` from a JWT. Absent or malformed claims are omitted. */
export function extractAuthContext(jwt: string | undefined): AuthContext {
  if (!jwt) return {}
  const payload = decodePayload(jwt)
  const out: AuthContext = {}
  if (typeof payload.acr === 'string' && payload.acr.length > 0) out.acr = payload.acr
  const at = payload.auth_time
  const n = typeof at === 'number' ? at : typeof at === 'string' ? Number(at) : NaN
  if (Number.isFinite(n) && n > 0) out.authTime = Math.floor(n)
  return out
}

/**
 * Hint only: does the session look like it would satisfy a step-up action right now?
 * `false` means "the action will probably ask for your passkey". A `true` can still be refused by
 * the backend (clock skew, a different max_age), and the UI must handle that refusal anyway.
 */
export function looksSteppedUp(
  ctx: AuthContext | undefined,
  maxAgeSeconds: number = DEFAULT_STEP_UP_MAX_AGE_SECONDS,
  nowMs: number = Date.now(),
): boolean {
  if (!ctx || ctx.acr !== STEP_UP_ACR || ctx.authTime === undefined) return false
  const age = nowMs / 1000 - ctx.authTime
  return age >= 0 && age <= maxAgeSeconds
}
