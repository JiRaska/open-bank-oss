// SPDX-License-Identifier: Apache-2.0

// A UI consistency check, never an identity credential. Only the server's authenticated
// session supplies the bearer sent to Communication; the browser can only veto a mismatch.
export const STYLE_OPERATOR_HEADER = 'x-communication-operator'

// ADR-0152: sessionStorage is origin-scoped to one bank. An OIDC sub is issuer-relative.
// Auth.js login IDs can change on reauthentication; display names and email are mutable.
export function styleOperator(token?: string | null): string | null {
  if (!token) return null
  try {
    const parts = token.split('.')
    if (parts.length !== 3 || parts.some(part => !part)) return null
    const base64 = parts[1].replace(/-/g, '+').replace(/_/g, '/')
    const bytes = Uint8Array.from(atob(base64.padEnd(Math.ceil(base64.length / 4) * 4, '=')), ch => ch.charCodeAt(0))
    const { iss, sub } = JSON.parse(new TextDecoder().decode(bytes))
    if (typeof iss !== 'string' || !iss.trim() || typeof sub !== 'string' || !sub.trim()) return null
    return JSON.stringify([iss, sub])
  } catch {
    return null
  }
}

export async function operatorFingerprint(scope: string): Promise<string | null> {
  try {
    const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(scope))
    return Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('')
  } catch {
    return null
  }
}
