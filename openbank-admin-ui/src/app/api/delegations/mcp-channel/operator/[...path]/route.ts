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

/** The only upstream failures the console can act on; anything else is a 502 with no detail. */
const ERROR_CODES: Record<number, string> = {
  400: 'invalid_request',
  401: 'unauthenticated',
  403: 'forbidden',
  404: 'not_found',
  409: 'conflict',
}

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

  // A read sent as POST (the party lookup) keeps the party id out of the browser URL and this BFF's
  // inbound request log. The BFF -> delegation-service hop still carries it in the query string:
  // accepted, because that is the service's existing API and an in-cluster hop.
  const read = route.readViaPost
  const upstreamMethod = read ? 'GET' : method
  const upstreamPath = read
    ? `${UPSTREAM_PREFIX}/${read.upstream.join('/')}?${new URLSearchParams({ [read.queryParam]: body ?? '' })}`
    : `${UPSTREAM_PREFIX}/${path.map(encodeURIComponent).join('/')}${query.query}`
  if (read) {
    body = undefined
    delete headers['content-type']
  }
  try {
    const res = await fetch(serverSvcUrl('delegation-service', 'delegation', 8126, upstreamPath), {
      method: upstreamMethod,
      headers,
      body,
      signal: AbortSignal.timeout(TIMEOUT_MS),
      cache: 'no-store',
    })
    if (!res.ok) {
      // Never relay an upstream error body: only a fixed code reaches the browser. A 4xx keeps its
      // status (the request was refused, not the service broken); only a 5xx becomes a 502.
      if (res.status >= 500) return NextResponse.json({ error: 'upstream_error' }, { status: 502 })
      return NextResponse.json({ error: ERROR_CODES[res.status] ?? 'upstream_error' }, { status: res.status })
    }
    if (res.status === 204) return new NextResponse(null, { status: 204 })
    const text = await res.text()
    let json: unknown = null
    try {
      json = text ? JSON.parse(text) : null
    } catch {
      return NextResponse.json({ error: 'upstream_error' }, { status: 502 })
    }
    return NextResponse.json(json ?? {}, { status: res.status })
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
