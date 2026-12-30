// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { NextRequest, NextResponse } from 'next/server'
import { inCluster, resolveInClusterService } from '@/lib/discovery'
import { auth } from '@/auth'
import { requireApiPermission } from '@/lib/auth/api-permission'
import { canonicalUpstreamPath, stillPercentEncoded } from '@/lib/auth/canonicalPath'
import { STYLE_OPERATOR_HEADER, operatorFingerprint, styleOperator } from '@/lib/auth/communicationOperator'
import { demoBlockedRelay, demoBlockedRelayService, permissionForRelay, ROLES } from '@/lib/auth/roles'
import { getProxyAllowlist } from '@/lib/services/fleet'
import { detectUpstreamStepUp, STEP_UP_ERROR, type StepUpRequiredBody } from '@/lib/auth/stepUp'
import { DEFAULT_STEP_UP_MAX_AGE_SECONDS } from '@/lib/auth/authContext'

/** Runtime (not NEXT_PUBLIC_, which is baked at build) — mirrors rules.yaml step_up.max_age_seconds. */
function stepUpMaxAgeSeconds(): number {
  const n = Number(process.env.STEP_UP_MAX_AGE_SECONDS)
  return Number.isFinite(n) && n > 0 ? Math.floor(n) : DEFAULT_STEP_UP_MAX_AGE_SECONDS
}

// Off-cluster (local dev / docker-compose) fallback only — in-cluster the proxy
// resolves via ADR-0051 discovery instead. The KEY is therefore not free-form:
// it is the caller-supplied `/api/svc/<key>` segment, which in-cluster is looked
// up verbatim against real Kubernetes workload names. A key that does not match a
// deployed Deployment/Service/Rollout can only ever work off-cluster and 404s
// (`Unknown service`) in the sandbox — which is exactly how `sepa-instant-service`
// left the payments SCT-Inst panel stuck on `not_deployed`. Keys are checked
// against openbank-infra/gitops by src/test/service-registry.guard.test.ts.
// The allowlist is DERIVED from the code-generated catalog (every runnable openbank-* module,
// keyed by Kubernetes workload name) — see getProxyAllowlist(). It stays an allowlist: a key that
// is not a catalog module resolves to nothing, and the upstream host is the module's own container
// name / SERVICES_HOST, never anything the caller supplies.

// In-cluster, the upstream address must be the real Service DNS
// (`<name>.<namespace>.svc:<port>`). The legacy static map only knew compose
// container names / localhost, so with no SERVICES_HOST set the proxy resolved
// every backend to `localhost:81xx` — i.e. the admin-ui pod itself — and the
// Accounts/Ledger/Transactions screens (and the operator's create-account flow)
// got connection-refused. We resolve via the same ADR-0051 discovery feed as
// System Health, cached briefly so the hot proxy path doesn't hit the K8s API on
// every request while still picking up new services within the TTL.
// A resolved upstream target. `scaledToZero` means the Deployment exists but is
// idle at zero replicas (KEDA scale-to-zero, ADR-0057) — distinct from absence
// in a complete inventory. The proxy short-circuits a scaled-to-zero target with a 503 so
// the UI shows "idle, will wake" instead of "not deployed" or a 10s timeout.
type ResolvedService = { state: 'found'; url: string; scaledToZero: boolean }
  | { state: 'not_found' }
  | { state: 'unknown' }

async function serviceBaseUrl(svcKey: string): Promise<ResolvedService> {
  if (svcKey === 'product-catalog' && process.env.CATALOG_STANDALONE_SIDECAR === 'true') {
    return { state: 'found', url: 'http://127.0.0.1:8104', scaledToZero: false }
  }
  // The catalog allowlist gates BOTH paths: an in-cluster workload that discovery can see but the
  // catalog does not list as a business service (agent, sink, unknown deployment) is not reachable
  // through the operator BFF, and a key is data, never a property lookup on a plain object.
  const allowlist = getProxyAllowlist()
  if (!Object.hasOwn(allowlist, svcKey)) return { state: 'not_found' }
  if (inCluster()) {
    const resolution = await resolveInClusterService(svcKey)
    if (resolution.state === 'found') {
      return { state: 'found', url: resolution.baseUrl, scaledToZero: resolution.service.scaledToZero }
    }
    return resolution.state === 'not_found'
      ? { state: 'not_found' }
      : { state: 'unknown' }
  }
  // Off-cluster (local dev / docker-compose): legacy localhost/container map.
  const svc = allowlist[svcKey]
  if (!svc) return { state: 'not_found' }
  const host =
    process.env.SERVICES_HOST === 'container'
      ? svc.container
      : (process.env.SERVICES_HOST ?? 'localhost')
  return { state: 'found', url: `http://${host}:${svc.port}`, scaledToZero: false }
}

const FORWARD_HEADERS = [
  'content-type', 'accept', 'authorization',
  'idempotency-key', 'if-match', 'x-request-id', 'x-correlation-id',
  // ADR-0155/ADR-0176: the maker's four-eyes retry carries this header once a checker has
  // approved (AuthorizeInterceptor). Without forwarding it, every retry looks identical to the
  // original request and gets 202'd again forever.
  'x-approval-id',
  // NOTE: x-operator-id is deliberately NOT forwarded from the client. It is
  // derived server-side from the session below — see the comment there.
]

export const dynamic = 'force-dynamic'

/** Strip matrix parameters, encoded separators, URL-dropped bytes and dot segments so a gated write cannot be renamed past the check. */
function canonicalProxyPath(pathSegments: string[]): string {
  const stack: string[] = []
  for (const segment of pathSegments) {
    let decoded = segment
    try {
      decoded = decodeURIComponent(segment)
    } catch {
      decoded = segment
    }
    decoded = decoded.replace(/[\u0000-\u001F]/g, '')
    for (const part of decoded.replaceAll('\\', '/').split('/')) {
      // Node URL drops `#` and `?` from the outbound path. Keep the gate on that same path.
      const bare = part.split('#', 1)[0].split('?', 1)[0].split(';', 1)[0].replace(/ +$/g, '')
      if (!bare || bare === '.') continue
      if (bare === '..') {
        stack.pop()
        continue
      }
      stack.push(bare)
    }
  }
  return '/' + stack.join('/')
}

async function proxy(
  req: NextRequest,
  service: string,
  pathSegments: string[],
): Promise<NextResponse> {
  const resolved = await serviceBaseUrl(service)
  if (resolved.state === 'unknown') {
    return NextResponse.json({ error: 'discovery_unavailable' }, { status: 503 })
  }
  if (resolved.state === 'not_found') {
    return NextResponse.json({ error: `Unknown service: ${service}` }, { status: 404 })
  }
  // Deployed but idle at zero replicas (KEDA scale-to-zero, ADR-0057). The pod
  // would be unreachable, so short-circuit with a distinct signal rather than a
  // 10s timeout that reads as a failure. The UI surfaces a calm "idle" state.
  if (resolved.scaledToZero) {
    return NextResponse.json({ error: 'scaled_to_zero' }, { status: 503 })
  }

  // Decode, drop URL-stripped suffixes, and collapse first: Next leaves
  // `%252e%252e` as `%2e%2e`, and fetch then normalizes that parent segment
  // onto `/q/openbank/sbom`. A trailing NUL or space is dropped the same way.
  const upstreamPath = canonicalUpstreamPath(pathSegments)
  if (stillPercentEncoded(upstreamPath)) {
    return NextResponse.json({ error: 'invalid_path' }, { status: 400 })
  }
  const gatedPath = canonicalProxyPath(pathSegments)
  // Dedicated security and audit BFFs already deny ROLE_DEMO. This relay used to
  // skip those gates and forward the session bearer to the same evidence APIs.
  const relayPermission = permissionForRelay(upstreamPath)
  if (relayPermission) {
    const access = await requireApiPermission(relayPermission)
    if (!access.ok) return NextResponse.json({ error: access.error }, { status: access.status })
  }
  if (demoBlockedRelay(upstreamPath) || demoBlockedRelayService(service, upstreamPath)) {
    const session = await auth()
    if ((session?.user?.roles ?? []).includes(ROLES.DEMO)) {
      return NextResponse.json({ error: 'forbidden' }, { status: 403 })
    }
  }
  // Public demo is a read-only board. Docker/local demo also holds ADMIN, so a
  // generic relay write would otherwise succeed against money-path services.
  if (req.method !== 'GET' && req.method !== 'HEAD') {
    const session = await auth()
    if ((session?.user?.roles ?? []).includes(ROLES.DEMO)) {
      return NextResponse.json({ error: 'forbidden' }, { status: 403 })
    }
  }
  const search = req.nextUrl.search
  const upstreamUrl = `${resolved.url}${upstreamPath}${search}`

  const headers = new Headers()
  for (const h of FORWARD_HEADERS) {
    const v = req.headers.get(h)
    if (v) headers.set(h, v)
  }

  // BFF token relay: the browser authenticates to admin-ui with a NextAuth session
  // cookie, not a bearer — so the proxied call carries no Authorization and every
  // @RolesAllowed backend (AccountResource, etc.) answers 401. Inject the session's
  // Keycloak access token (which carries the operator's ROLE_* claims) as the
  // upstream bearer, so backend RBAC sees the real caller. We never overwrite an
  // explicit Authorization already on the request (service-to-service / tests).
  const session = await auth()
  // The tab can still show A after another tab has switched the cookie to B. Bind the
  // two editor mutations to the rendered operator, before any relay. Never forward the hint.
  if (service === 'communication-service' && req.method === 'POST' && (
    /^\/api\/v2\/personas\/[^/]+\/style-versions$/.test(gatedPath) ||
    /^\/api\/v2\/personas\/style-versions\/[^/]+\/submit$/.test(gatedPath)
  )) {
    const expected = req.headers.get(STYLE_OPERATOR_HEADER)
    const actual = !session?.user?.error && styleOperator(session?.user?.accessToken)
    if (!expected || !actual || req.headers.has('authorization') || expected !== await operatorFingerprint(actual)) {
      return NextResponse.json({ error: 'unauthorized' }, { status: 401 })
    }
  }
  if (!headers.has('authorization') && session?.user?.error !== 'RefreshAccessTokenError') {
    const accessToken = session?.user?.accessToken
    if (accessToken) headers.set('authorization', `Bearer ${accessToken}`)
  }

  // The audited human behind a mutation. Several backends take it as a required
  // @HeaderParam — card-issuance's CardResource stamps it onto every
  // CardStatusChanged event — so without it an operator action is anonymous, or a
  // 400, since the parameter is non-nullable there.
  //
  // DERIVED from the session, never forwarded from the request. A browser can set
  // any header it likes, so trusting the client here would let an operator write
  // someone else's name into the audit trail of a card block — an audit field the
  // audited party controls is not an audit field. The header is stripped from
  // FORWARD_HEADERS above precisely so a spoofed one cannot survive this hop.
  const operator = session?.user?.email ?? session?.user?.name
  if (operator) headers.set('x-operator-id', `admin-ui:${operator}`)

  // Edge guard (ADR-0056): the BFF must never be an unauthenticated relay into
  // the cluster. If the caller presented neither an explicit bearer (service-to-
  // service / tests) nor a valid operator session, refuse before touching any
  // backend. This is defense-in-depth on top of each service's own RBAC — a
  // backend that hasn't been auth-gated yet (e.g. product-catalog) would
  // otherwise be reachable anonymously through this proxy.
  if (!headers.has('authorization')) {
    return NextResponse.json({ error: 'unauthorized' }, { status: 401 })
  }

  const hasBody = req.method !== 'GET' && req.method !== 'HEAD'
  const body = hasBody ? await req.arrayBuffer() : undefined

  try {
    const ctrl = new AbortController()
    const timer = setTimeout(() => ctrl.abort(), 10_000)
    const upstream = await fetch(upstreamUrl, {
      method: req.method,
      headers,
      body: body?.byteLength ? body : undefined,
      signal: ctrl.signal,
      cache: 'no-store',
    })
    clearTimeout(timer)

    // ADR-0399 D3: a step-up demand becomes ONE typed envelope the browser can react to (never a
    // 500, never the upstream body), whichever wire form the service used. See lib/auth/stepUp.ts.
    const stepUp = await detectUpstreamStepUp(upstream, stepUpMaxAgeSeconds())
    if (stepUp) {
      const envelope: StepUpRequiredBody = { error: STEP_UP_ERROR, acrValues: stepUp.acrValues, maxAge: stepUp.maxAge }
      return NextResponse.json(envelope, { status: 403, headers: { 'cache-control': 'no-store' } })
    }

    const responseHeaders = new Headers()
    const ct = upstream.headers.get('content-type')
    if (ct) responseHeaders.set('content-type', ct)
    const etag = upstream.headers.get('etag')
    if (etag) responseHeaders.set('etag', etag)
    responseHeaders.set('cache-control', 'no-store')

    const data = await upstream.arrayBuffer()
    return new NextResponse(data, { status: upstream.status, headers: responseHeaders })
  } catch (err: unknown) {
    const msg = err instanceof Error ? err.message : String(err)
    return NextResponse.json({ error: 'upstream_unreachable', detail: msg }, { status: 502 })
  }
}

type RouteContext = { params: Promise<{ service: string; path: string[] }> }

export async function GET(req: NextRequest, { params }: RouteContext) {
  const { service, path } = await params
  return proxy(req, service, path ?? [])
}
export async function POST(req: NextRequest, { params }: RouteContext) {
  const { service, path } = await params
  return proxy(req, service, path ?? [])
}
export async function PUT(req: NextRequest, { params }: RouteContext) {
  const { service, path } = await params
  return proxy(req, service, path ?? [])
}
export async function PATCH(req: NextRequest, { params }: RouteContext) {
  const { service, path } = await params
  return proxy(req, service, path ?? [])
}
export async function DELETE(req: NextRequest, { params }: RouteContext) {
  const { service, path } = await params
  return proxy(req, service, path ?? [])
}
