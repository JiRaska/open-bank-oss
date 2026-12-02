// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4: the BFF half of the customer MCP channel operator surface (ADR-0056).
//
// One handler, one closed route table (OPERATOR_ROUTES). A path outside it is 404 here and never
// reaches delegation-service; every parameter is validated and every body is rebuilt from known
// fields only. The operator's own bearer is relayed, so delegation-service + OPA make the real
// decision (human operator only, maker != checker); the console permission is the UX gate.
//
// X-Customer-Party-Id is never sent: this is a back-office call, gated by role and OPA.

import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'
import { serverSvcUrl } from '@/lib/services/bff'
import {
  UPSTREAM_PREFIX,
  isRequestKey,
  matchOperatorRoute,
  operatorBody,
  operatorQuery,
} from '@/lib/delegations/mcpOperator'

export const dynamic = 'force-dynamic'

const TIMEOUT_MS = 5000

type Ctx = { params: Promise<{ path: string[] }> }

async function forward(req: Request, ctx: Ctx, method: 'GET' | 'POST'): Promise<Response> {
  const session = await auth()
  if (!session?.user?.accessToken) {
    return NextResponse.json({ error: 'unauthenticated' }, { status: 401 })
  }
  const { path } = await ctx.params
  const route = matchOperatorRoute(method, path)
  if (!route) return NextResponse.json({ error: 'not_found' }, { status: 404 })
  if (!hasPermission(session.user.roles ?? [], route.permission)) {
    return NextResponse.json({ error: 'forbidden' }, { status: 403 })
  }

  const query = operatorQuery(route, new URL(req.url).searchParams)
  if ('error' in query) return NextResponse.json({ error: query.error }, { status: 400 })

  const headers: Record<string, string> = { authorization: `Bearer ${session.user.accessToken}` }
  let body: string | undefined
  if (method === 'POST') {
    const parsed = operatorBody(route, await req.json().catch(() => null))
    if ('error' in parsed) return NextResponse.json({ error: parsed.error }, { status: 400 })
    body = parsed.body
    headers['content-type'] = 'application/json'
    if (route.requestKey) {
      const key = req.headers.get('x-request-id') ?? ''
      if (!isRequestKey(key)) return NextResponse.json({ error: 'request_id_required' }, { status: 400 })
      headers['x-request-id'] = key
    }
  }

  const upstreamPath = `${UPSTREAM_PREFIX}/${path.map(encodeURIComponent).join('/')}${query.query}`
  try {
    const res = await fetch(serverSvcUrl('delegation-service', 'delegation', 8126, upstreamPath), {
      method,
      headers,
      body,
      signal: AbortSignal.timeout(TIMEOUT_MS),
      cache: 'no-store',
    })
    const text = await res.text()
    // Relay the upstream status so the console can tell 403 (self-approval) from 409 (stale) —
    // but only a JSON body, never an arbitrary upstream payload.
    let json: unknown = null
    try {
      json = text ? JSON.parse(text) : null
    } catch {
      json = null
    }
    return NextResponse.json(json ?? { error: res.ok ? 'empty' : 'upstream_error' }, { status: res.status })
  } catch {
    return NextResponse.json({ error: 'upstream_unreachable' }, { status: 502 })
  }
}

export async function GET(req: Request, ctx: Ctx) {
  return forward(req, ctx, 'GET')
}

export async function POST(req: Request, ctx: Ctx) {
  return forward(req, ctx, 'POST')
}
