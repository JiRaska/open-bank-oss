// SPDX-License-Identifier: Apache-2.0
import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'
import { inCluster, resolveInClusterService } from '@/lib/discovery'
import { evaluationPageSchema, evaluationSchema, scopeSchema, type Scope } from '@/lib/operational-resilience/evaluations'
import { z } from 'zod'

export const dynamic = 'force-dynamic'
export const revalidate = 0

function parseScope(request: Request) {
  const params = new URL(request.url).searchParams
  return scopeSchema.safeParse({
    entityId: params.get('entityId'), establishmentId: params.get('establishmentId'), arrangementId: params.get('arrangementId'),
  })
}

const SERVICE = 'operational-resilience-service'

// Same error bodies as the generic proxy, so classifyBffFailure() tells "not deployed" from "unknown".
function notDeployed() {
  return NextResponse.json({ error: `Unknown service: ${SERVICE}` }, { status: 404 })
}

async function endpoint(scope: Scope): Promise<string | NextResponse> {
  let base: string | undefined
  if (inCluster()) {
    const discovery = await resolveInClusterService(SERVICE)
    if (discovery.state === 'unknown') return NextResponse.json({ error: 'discovery_unavailable' }, { status: 503 })
    base = discovery.state === 'found' ? discovery.baseUrl : undefined
  } else {
    base = process.env.OPERATIONAL_RESILIENCE_URL
  }
  if (!base) return notDeployed()
  const path = [scope.entityId, scope.establishmentId, scope.arrangementId].map(encodeURIComponent)
  return `${base}/api/v1/entities/${path[0]}/establishments/${path[1]}/arrangements/${path[2]}/regime-evaluations`
}

function matchesScope(item: z.infer<typeof evaluationSchema>, scope: Scope) {
  return item.scope.entityId === scope.entityId && item.scope.establishmentId === scope.establishmentId &&
    item.scope.arrangementId === scope.arrangementId && item.outcomes.every(outcome =>
      outcome.snapshotId === item.snapshotId && outcome.asOf === item.asOf,
    )
}

function sameOrigin(request: Request) {
  const site = request.headers.get('sec-fetch-site')
  if (site) return site === 'same-origin'
  try { return new URL(process.env.NEXTAUTH_URL ?? '').origin === request.headers.get('origin') } catch { return false }
}

function upstreamError(status: number) {
  const code = status === 401 || status === 403 ? status : status === 404 || status === 409 ? status : 502
  return NextResponse.json({ error: code === 403 ? 'forbidden' : code === 401 ? 'unauthorized' : 'upstream_error' }, { status: code })
}

export async function GET(request: Request) {
  const session = await auth()
  const token = session?.user?.accessToken
  if (!token) return NextResponse.json({ error: 'unauthorized' }, { status: 401 })
  if (!hasPermission(session.user.roles ?? [], 'operational-resilience:view')) {
    return NextResponse.json({ error: 'forbidden' }, { status: 403 })
  }
  const scope = parseScope(request)
  const cursor = z.string().uuid().nullable().safeParse(new URL(request.url).searchParams.get('after'))
  if (!scope.success || !cursor.success) return NextResponse.json({ error: 'invalid_request' }, { status: 400 })
  const base = await endpoint(scope.data)
  if (typeof base !== 'string') return base
  const query = new URLSearchParams({ limit: '50' })
  if (cursor.data) query.set('after', cursor.data)
  try {
    const response = await fetch(`${base}?${query}`, {
      headers: { Authorization: `Bearer ${token}`, Accept: 'application/json' },
      cache: 'no-store', redirect: 'error', signal: AbortSignal.timeout(10_000),
    })
    if (!response.ok) return upstreamError(response.status)
    const page = evaluationPageSchema.safeParse(await response.json())
    if (!page.success || page.data.items.some(item => !matchesScope(item, scope.data))) {
      return NextResponse.json({ error: 'invalid_response' }, { status: 502 })
    }
    return NextResponse.json(page.data, { headers: { 'Cache-Control': 'no-store' } })
  } catch {
    return NextResponse.json({ error: 'upstream_unreachable' }, { status: 502 })
  }
}

export async function POST(request: Request) {
  const session = await auth()
  const token = session?.user?.accessToken
  if (!token) return NextResponse.json({ error: 'unauthorized' }, { status: 401 })
  if (!hasPermission(session?.user?.roles ?? [], 'operational-resilience:view')) {
    return NextResponse.json({ error: 'forbidden' }, { status: 403 })
  }
  const scope = parseScope(request)
  const length = request.headers.get('content-length')
  if (!scope.success || !sameOrigin(request) || request.headers.get('content-type')?.split(';')[0] !== 'application/json' ||
      (length !== null && (!/^\d{1,5}$/.test(length) || Number(length) > 4096))) {
    return NextResponse.json({ error: 'invalid_request' }, { status: 400 })
  }
  let body: z.infer<typeof requestSchema>
  try {
    const reader = request.body?.getReader()
    if (!reader) throw new Error('missing body')
    const chunks: Uint8Array[] = []
    let total = 0
    for (;;) {
      const part = await reader.read()
      if (part.done) break
      total += part.value.byteLength
      if (total > 4096) { await reader.cancel(); throw new Error('body too large') }
      chunks.push(part.value)
    }
    if (length !== null && total !== Number(length)) throw new Error('body length mismatch')
    const text = new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks))
    body = requestSchema.parse(JSON.parse(text))
  } catch {
    return NextResponse.json({ error: 'invalid_request' }, { status: 400 })
  }
  const base = await endpoint(scope.data)
  if (typeof base !== 'string') return base
  try {
    const response = await fetch(base, {
      method: 'POST', headers: { Authorization: `Bearer ${token}`, Accept: 'application/json', 'Content-Type': 'application/json' },
      body: JSON.stringify(body), cache: 'no-store', redirect: 'error', signal: AbortSignal.timeout(15_000),
    })
    if (!response.ok) return upstreamError(response.status)
    const result = evaluationSchema.safeParse(await response.json())
    if (!result.success || !matchesScope(result.data, scope.data) || result.data.snapshotId !== body.snapshotId) {
      return NextResponse.json({ error: 'invalid_response' }, { status: 502 })
    }
    return NextResponse.json(result.data, { headers: { 'Cache-Control': 'no-store' } })
  } catch {
    return NextResponse.json({ error: 'upstream_unreachable' }, { status: 502 })
  }
}

const requestSchema = z.object({ snapshotId: z.string().min(1).max(256).refine(value => value.trim().length > 0) }).strict()
