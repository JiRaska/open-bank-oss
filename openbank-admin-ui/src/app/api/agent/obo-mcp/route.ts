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

import { delegatedSession, mcpUrl, UPSTREAM_DEADLINE_MS } from '@/lib/agent/actions/delegation'
import { NextRequest, NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'

export const dynamic = 'force-dynamic'

const ENABLED = process.env.OBO_MCP_ENABLED === 'true'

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
    if (!hasPermission(session.user?.roles ?? [], 'agent:view')) {
      return NextResponse.json(
        { jsonrpc: '2.0', id: null, error: { code: -32003, message: 'forbidden' } },
        { status: 403 },
      )
    }
    // One deadline across session creation, exchange, bind, relay and response body reads.
    const signal = AbortSignal.timeout(UPSTREAM_DEADLINE_MS)
    const { token: obo } = await delegatedSession(accessToken, session?.user?.roles ?? [], signal)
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
