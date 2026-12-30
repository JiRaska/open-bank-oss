// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0224 D4 (embedded-console profile): the BFF relays MCP JSON-RPC for a signed-in operator
// under an OBO-exchanged, audience-restricted token — the exchanged token NEVER leaves the
// server side. The browser sees only this route; mcp-service sees a HUMAN principal whose realm
// roles were bounded at issuance (resolver: mcp.obo.enabled, ADR-0224 phase 1b).
//
// The whole chain is inert by default: this route 404s unless OBO_MCP_ENABLED=true, the realm
// permission lives in #2762, and mcp-service's resolver flag defaults off — three independent
// flips must all be turned on deliberately.
//
// The exchanged token is cached server-side keyed by a HASH of the operator's subject token
// (the subject token itself is never a map key), evicted at expiry minus a 30 s skew — one
// exchange per operator session per 5-minute token lifetime, not one per JSON-RPC call.

import { createHash } from 'crypto'
import { NextRequest, NextResponse } from 'next/server'
import { auth } from '@/auth'

export const dynamic = 'force-dynamic'

const KC_INTERNAL = process.env.KEYCLOAK_URL || 'http://keycloak:8080'
const KC_REALM = process.env.KEYCLOAK_REALM || 'openbank'
const CLIENT_ID = process.env.KEYCLOAK_CLIENT_ID || 'openbank-admin-ui'
const CLIENT_SECRET = process.env.KEYCLOAK_CLIENT_SECRET || ''
const MCP_AUDIENCE = process.env.OBO_MCP_AUDIENCE || 'openbank-mcp-service'
const ENABLED = process.env.OBO_MCP_ENABLED === 'true'
const EXPIRY_SKEW_MS = 30_000
const CACHE_MAX_ENTRIES = 1000
const UPSTREAM_DEADLINE_MS = 10_000

function mcpUrl(): string {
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

const oboCache = new Map<string, { token: string; expiresAt: number }>()

function tokenExpMs(token: string): number {
  const payload = JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString())
  return (payload.exp ?? 0) * 1000
}

function tokenJti(token: string): string {
  const payload = JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString())
  return payload.jti ?? ''
}

// ADR-0224 D2 wiring: a fresh OBO token always comes with a fresh session row — created by the
// operator's own bearer (ceiling = the operator's roles), then bound to the exchanged token's
// jti so mcp-service can validate it live on every call.
async function createSession(bearer: string, roles: string[], signal: AbortSignal): Promise<string> {
  const res = await fetch(mcpSessionUrl(''), {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', authorization: `Bearer ${bearer}` },
    body: JSON.stringify({ clientId: 'admin-ui', roleCeiling: roles, purpose: 'operator console' }),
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

async function oboToken(subjectToken: string, roles: string[], signal: AbortSignal): Promise<string> {
  const key = createHash('sha256').update(subjectToken).digest('hex')
  const cached = oboCache.get(key)
  if (cached && cached.expiresAt - EXPIRY_SKEW_MS > Date.now()) return cached.token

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
  oboCache.set(key, { token: data.access_token, expiresAt })
  return data.access_token
}

export async function POST(req: NextRequest) {
  if (!ENABLED) {
    return NextResponse.json({ error: 'not_found' }, { status: 404 })
  }
  try {
    const body = await req.json()
    // Same session gate as every BFF relay (ADR-0056): no operator session, no relay.
    const session = await auth()
    const accessToken = session?.user?.accessToken
    if (!accessToken) {
      return NextResponse.json(
        { jsonrpc: '2.0', id: null, error: { code: -32001, message: 'unauthenticated' } },
        { status: 401 },
      )
    }
    // One deadline across session creation, exchange, bind, relay and response body reads.
    const signal = AbortSignal.timeout(UPSTREAM_DEADLINE_MS)
    const obo = await oboToken(accessToken, session?.user?.roles ?? [], signal)
    const res = await fetch(mcpUrl(), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${obo}` },
      body: JSON.stringify(body),
      signal,
      cache: 'no-store',
    })
    if (!res.ok) {
      return NextResponse.json(
        { jsonrpc: '2.0', id: null, error: { code: -32603, message: 'mcp_unreachable' } },
        { status: res.status },
      )
    }
    const data = await res.json()
    return NextResponse.json(data, { status: res.status })
  } catch {
    return NextResponse.json(
      { jsonrpc: '2.0', id: null, error: { code: -32603, message: 'mcp_unreachable' } },
      { status: 502 },
    )
  }
}
