// SPDX-License-Identifier: Apache-2.0

// Shared BFF plumbing for the legal area (ADR-0397 D4/D5). Each route supplies an allow-list
// resolver; everything else — the operator's bearer, area access plus the exact action permission,
// same-origin CSRF check against the public origin, body cap, no-store, and an opaque error
// envelope — lives here once. Nothing request-specific is ever logged: these bodies carry party
// identifiers and court references.

import { NextRequest, NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission, type Permission } from '@/lib/auth/roles'
import { serverSvcUrl } from '@/lib/services/bff'
import { serverEffectiveRoles } from '@/lib/legal/elevation-server'

export const LEGAL_ID = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i

export type LegalRoute = {
  /** Upstream path, starting with /api/v1. */
  path: string
  /** The exact permission the fronted endpoint requires, beyond legal:view. */
  permission: Permission
  query?: Record<string, string>
  /** POST carries a JSON body (validated as an object, capped at maxBytes). */
  body?: boolean
  maxBytes?: number
  /** Idempotency-Key to forward: 'client' takes a UUID from the request, a string is fixed. */
  idempotency?: 'client' | string
  /** Stream the upstream bytes as a download with this file name. */
  download?: string
}

export type LegalUpstream = { k8sName: string; namespace: string; port: number; overrideEnv: string }

function publicOriginMatches(origin: string | null): boolean {
  if (!origin) return false
  try {
    return new URL(process.env.NEXTAUTH_URL ?? '').origin === origin
  } catch {
    return false
  }
}

const json = (error: string, status: number) =>
  NextResponse.json({ error }, { status, headers: { 'Cache-Control': 'no-store' } })

export async function legalForward(
  req: NextRequest,
  segments: string[],
  upstream: LegalUpstream,
  resolve: (method: string, segments: string[], search: URLSearchParams) => LegalRoute | null,
  areaPermissions: Permission[] = ['legal:view'],
): Promise<NextResponse> {
  const session = await auth()
  const token = session?.user?.error === 'RefreshAccessTokenError' ? undefined : session?.user?.accessToken
  if (!token) return json('unauthorized', 401)
  // A live admin elevation widens the roles for this request only; the service re-checks it.
  const roles = await serverEffectiveRoles(session?.user?.roles ?? [], token)
  if (!areaPermissions.some(permission => hasPermission(roles, permission))) return json('forbidden', 403)

  const route = resolve(req.method, segments, req.nextUrl.searchParams)
  if (!route) return json('not_found', 404)
  // Fail closed before any upstream call; the service still decides.
  if (!hasPermission(roles, route.permission)) return json('forbidden', 403)

  const post = req.method === 'POST'
  if (post) {
    const fetchSite = req.headers.get('sec-fetch-site')
    const sameOrigin = fetchSite ? fetchSite === 'same-origin' : publicOriginMatches(req.headers.get('origin'))
    if (!sameOrigin) return json('invalid_request', 400)
  }

  let body: string | undefined
  if (post && route.body) {
    if (req.headers.get('content-type')?.split(';')[0] !== 'application/json') return json('invalid_request', 400)
    const max = route.maxBytes ?? 8192
    const length = req.headers.get('content-length')
    if (!length || !/^\d{1,9}$/.test(length) || Number(length) > max) return json('invalid_request', 400)
    try {
      const text = await req.text()
      if (text.length > max) return json('invalid_request', 400)
      const parsed: unknown = JSON.parse(text)
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return json('invalid_request', 400)
      body = JSON.stringify(parsed)
    } catch {
      return json('invalid_request', 400)
    }
  }

  let idempotencyKey: string | undefined
  if (route.idempotency === 'client') {
    const key = req.headers.get('idempotency-key')
    if (!key || !LEGAL_ID.test(key)) return json('invalid_request', 400)
    idempotencyKey = key
  } else if (route.idempotency) {
    idempotencyKey = route.idempotency
  }

  const override = process.env[upstream.overrideEnv]?.replace(/\/+$/, '')
  const qs = route.query && Object.keys(route.query).length ? '?' + new URLSearchParams(route.query).toString() : ''
  const url = override
    ? override + route.path + qs
    : serverSvcUrl(upstream.k8sName, upstream.namespace, upstream.port, route.path, route.query)

  try {
    const response = await fetch(url, {
      method: req.method,
      headers: {
        Authorization: 'Bearer ' + token,
        ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
        ...(idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : {}),
      },
      body,
      redirect: 'error',
      cache: 'no-store',
      signal: AbortSignal.timeout(15_000),
    })
    const headers = new Headers({ 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' })
    if (!response.ok) {
      // A Refusal / outcome / ApiError code is a closed enum, safe to relay and needed for the UI hint;
      // anything else collapses to an opaque error.
      let relay: Record<string, string> = { error: 'legal_upstream_error' }
      try {
        const parsed = (await response.json()) as { refusal?: unknown; outcome?: unknown; code?: unknown }
        if (typeof parsed?.refusal === 'string' && /^[A-Z_]{1,40}$/.test(parsed.refusal)) relay = { ...relay, refusal: parsed.refusal }
        if (typeof parsed?.code === 'string' && /^[A-Z_]{1,40}$/.test(parsed.code)) relay = { ...relay, code: parsed.code }
        if (typeof parsed?.outcome === 'string' && /^[A-Z_]{1,40}$/.test(parsed.outcome)) relay = { ...relay, outcome: parsed.outcome }
      } catch {
        // non-JSON body
      }
      return NextResponse.json(relay, { status: response.status, headers })
    }
    if (route.download) {
      headers.set('Content-Type', 'application/octet-stream')
      const disposition = response.headers.get('Content-Disposition') ?? ''
      const safeReplyFilename = /^attachment; filename="(reply-(?:1?\d)\.(?:pdf|zfo))"$/.exec(disposition)?.[1]
      headers.set('Content-Disposition', `attachment; filename="${safeReplyFilename ?? route.download}"`)
    } else {
      headers.set('Content-Type', 'application/json')
    }
    return new NextResponse(response.body, { status: response.status, headers })
  } catch {
    return json('upstream_unreachable', 502)
  }
}

export function offsetQuery(search: URLSearchParams): Record<string, string> | null {
  const offset = search.get('offset') ?? '0'
  return /^\d{1,9}$/.test(offset) ? { offset } : null
}
