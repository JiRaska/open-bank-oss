// SPDX-License-Identifier: Apache-2.0
import { createHash } from 'crypto'
import { ROLES } from '@/lib/auth/roles'

const KC_INTERNAL = process.env.KEYCLOAK_URL || 'http://keycloak:8080'
const KC_REALM = process.env.KEYCLOAK_REALM || 'openbank'
const CLIENT_ID = process.env.KEYCLOAK_CLIENT_ID || 'openbank-admin-ui'
const CLIENT_SECRET = process.env.KEYCLOAK_CLIENT_SECRET || ''
const MCP_AUDIENCE = process.env.OBO_MCP_AUDIENCE || 'openbank-mcp-service'
const EXPIRY_SKEW_MS = 30_000
const CACHE_MAX_ENTRIES = 1000
export const UPSTREAM_DEADLINE_MS = 10_000

export function mcpUrl(): string {
  if (process.env.SERVICES_HOST === 'container') {
    return 'http://openbank-mcp-service:8150/mcp'
  }
  return process.env.MCP_SERVICE_URL ?? 'http://localhost:8150/mcp'
}

function mcpSessionUrl(path: string): string {
  const base = process.env.SERVICES_HOST === 'container'
    ? 'http://openbank-mcp-service:8150'
    : (process.env.MCP_SERVICE_URL?.replace(/\/mcp$/, '') ?? 'http://localhost:8150')
  return `${base}/api/v1/mcp/sessions${path}`
}

const oboCache = new Map<string, { token: string; expiresAt: number; sessionId: string }>()

function tokenExpMs(token: string): number {
  const payload = JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString())
  return (payload.exp ?? 0) * 1000
}

function tokenJti(token: string): string {
  const payload = JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString())
  return payload.jti ?? ''
}

// Exactly the domain-specific scope projections checked by mcp-service on
// issuance and again for the bound OBO token. These are never realm roles.
function eligibleGrant(role: string, held: string[]) {
  if (role === ROLES.PENSION_LEGAL_APPROVER) return held.includes('ROLE_PENSION_LEGAL_COUNSEL')
  if (role === ROLES.PENSION_PRODUCT_OWNER) return held.includes('ROLE_PENSION_PRODUCT_OWNER')
  return role.startsWith('ROLE_') || role === ROLES.CATALOG_AUTHOR || role === ROLES.CATALOG_PUBLISH
}

// ADR-0224 D2 wiring: a fresh OBO token always comes with a fresh session row — created by the
// operator's own bearer (ceiling = the operator's roles), then bound to the exchanged token's
// jti so mcp-service can validate it live on every call.
async function createSession(bearer: string, roles: string[], signal: AbortSignal): Promise<string> {
  const res = await fetch(mcpSessionUrl(''), {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', authorization: `Bearer ${bearer}` },
    body: JSON.stringify({ clientId: 'admin-ui', roleCeiling: roles.filter(role => eligibleGrant(role, roles)), purpose: 'operator console' }),
    signal,
    cache: 'no-store',
  })
  if (!res.ok) throw new Error(`session create failed: ${res.status}`)
  const data = (await res.json()) as { id: string }
  return data.id
}

async function bindSession(bearer: string, sessionId: string, jti: string, signal: AbortSignal): Promise<void> {
  const res = await fetch(mcpSessionUrl(`/${sessionId}/bind`), {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', authorization: `Bearer ${bearer}` },
    body: JSON.stringify({ jti }),
    signal,
    cache: 'no-store',
  })
  if (!res.ok) throw new Error(`session bind failed: ${res.status}`)
}

export async function delegatedSession(subjectToken: string, roles: string[], signal: AbortSignal) {
  const key = createHash('sha256').update(subjectToken).digest('hex')
  const cached = oboCache.get(key)
  if (cached && cached.expiresAt - EXPIRY_SKEW_MS > Date.now()) return cached

  // Fresh token ⇒ fresh session: the row lives exactly one token-lifetime, so the one-time
  // bind never races a re-exchange.
  const sessionId = await createSession(subjectToken, roles, signal)
  const res = await fetch(`${KC_INTERNAL}/realms/${KC_REALM}/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'urn:ietf:params:oauth:grant-type:token-exchange',
      client_id: CLIENT_ID,
      client_secret: CLIENT_SECRET,
      subject_token: subjectToken,
      subject_token_type: 'urn:ietf:params:oauth:token-type:access_token',
      requested_token_type: 'urn:ietf:params:oauth:token-type:access_token',
      audience: MCP_AUDIENCE,
    }),
    signal,
    cache: 'no-store',
  })
  if (!res.ok) throw new Error(`token exchange failed: ${res.status}`)
  const data = (await res.json()) as { access_token: string }
  await bindSession(subjectToken, sessionId, tokenJti(data.access_token), signal)
  const expiresAt = tokenExpMs(data.access_token)
  oboCache.delete(key)
  if (oboCache.size >= CACHE_MAX_ENTRIES) {
    const now = Date.now()
    for (const [k, v] of oboCache) if (v.expiresAt - EXPIRY_SKEW_MS <= now) oboCache.delete(k)
    // All entries can still be live when a new operator arrives.
    const oldest = oboCache.keys().next()
    if (oboCache.size >= CACHE_MAX_ENTRIES && !oldest.done) oboCache.delete(oldest.value)
  }
  const entry = { token: data.access_token, expiresAt, sessionId }
  oboCache.set(key, entry)
  return entry
}


// The exchange cache saves token exchanges only. Revalidate the live role ceiling
// before every domain dispatch, including the final human disposition.
export async function operatorCeiling(accessToken: string, subject: string, roles: string[], signal: AbortSignal) {
  const grant = await delegatedSession(accessToken, roles, signal)
  if (!subject || !(grant.expiresAt > Date.now())) return null
  // Only the service can validate the exchanged principal, issuer, audience,
  // client and live binding. The staff lifecycle GET proves ownership alone.
  const response = await fetch(mcpSessionUrl('/current'), {
    headers: { Authorization: 'Bearer ' + grant.token }, signal, cache: 'no-store', redirect: 'error',
  })
  if (!response.ok) return null
  const row = await response.json()
  if (row?.id !== grant.sessionId || row.clientId !== 'admin-ui' || !Array.isArray(row.roles)
    || row.roles.some((role: unknown) => typeof role !== 'string')
    || !(grant.expiresAt > Date.now())) return null
  const effective = roles.filter(role => eligibleGrant(role, roles) && row.roles.includes(role)
    && eligibleGrant(role, row.roles))
  return { id: grant.sessionId, roles: effective }
}
