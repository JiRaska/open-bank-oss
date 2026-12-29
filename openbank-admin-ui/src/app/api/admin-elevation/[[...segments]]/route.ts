// SPDX-License-Identifier: Apache-2.0

// BFF for legal-process-service AdminElevationResource (admin just-in-time legal elevation,
// ADR-0397 D5 exception). Allow-list only, gated by legal:elevate (ADMIN):
//   GET config   GET current   GET pending   POST (request)   POST current/end
//   POST {id}/approve   POST {id}/reject
// Same-origin check on POST, no-store, opaque errors. The reason/ticket body is forwarded as-is
// and never logged. The service is the control: flag, human-admin check, TTL, scope and audit.

import { NextRequest, NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'
import { elevationUrl } from '@/lib/legal/elevation-server'
import { resolveElevationPath } from '@/lib/legal/elevation'

export const dynamic = 'force-dynamic'

type Context = { params: Promise<{ segments?: string[] }> }

const MAX_BODY = 4096
const json = (error: string, status: number) =>
  NextResponse.json({ error }, { status, headers: { 'Cache-Control': 'no-store' } })

function sameOrigin(req: NextRequest): boolean {
  const site = req.headers.get('sec-fetch-site')
  if (site) return site === 'same-origin'
  try {
    return new URL(process.env.NEXTAUTH_URL ?? '').origin === req.headers.get('origin')
  } catch {
    return false
  }
}

async function handle(req: NextRequest, { params }: Context) {
  const session = await auth()
  const token = session?.user?.error === 'RefreshAccessTokenError' ? undefined : session?.user?.accessToken
  if (!token) return json('unauthorized', 401)
  if (!hasPermission(session?.user?.roles ?? [], 'legal:elevate')) return json('forbidden', 403)
  const route = resolveElevationPath(req.method, (await params).segments ?? [])
  if (!route) return json('not_found', 404)
  if (req.method === 'POST' && !sameOrigin(req)) return json('invalid_request', 400)

  let body: string | undefined
  if (route.body) {
    if (req.headers.get('content-type')?.split(';')[0] !== 'application/json') return json('invalid_request', 400)
    try {
      const text = await req.text()
      if (text.length > MAX_BODY) return json('invalid_request', 400)
      const parsed: unknown = JSON.parse(text)
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return json('invalid_request', 400)
      body = JSON.stringify(parsed)
    } catch {
      return json('invalid_request', 400)
    }
  }

  try {
    const response = await fetch(elevationUrl(route.path), {
      method: req.method,
      headers: { Authorization: 'Bearer ' + token, ...(body === undefined ? {} : { 'Content-Type': 'application/json' }) },
      body,
      redirect: 'error',
      cache: 'no-store',
      signal: AbortSignal.timeout(10_000),
    })
    const headers = new Headers({ 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' })
    if (response.status === 204) return new NextResponse(null, { status: 204, headers })
    if (!response.ok) {
      let relay: Record<string, string> = { error: 'elevation_upstream_error' }
      try {
        const parsed = (await response.json()) as { code?: unknown; refusal?: unknown }
        const code = typeof parsed?.code === 'string' ? parsed.code : parsed?.refusal
        if (typeof code === 'string' && /^[A-Z_]{1,40}$/.test(code)) relay = { ...relay, code }
      } catch {
        // non-JSON body
      }
      return NextResponse.json(relay, { status: response.status, headers })
    }
    headers.set('Content-Type', 'application/json')
    return new NextResponse(response.body, { status: response.status, headers })
  } catch {
    return json('upstream_unreachable', 502)
  }
}

export const GET = handle
export const POST = handle
