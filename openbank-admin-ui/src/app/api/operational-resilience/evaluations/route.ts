// SPDX-License-Identifier: Apache-2.0
import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { inCluster, resolveInClusterService } from '@/lib/discovery'
import { evaluationPageSchema, scopeSchema } from '@/lib/operational-resilience/evaluations'
import { z } from 'zod'

export const dynamic = 'force-dynamic'
export const revalidate = 0

export async function GET(request: Request) {
  const token = (await auth())?.user?.accessToken
  if (!token) return NextResponse.json({ error: 'unauthorized' }, { status: 401 })
  const params = new URL(request.url).searchParams
  const scope = scopeSchema.safeParse({
    entityId: params.get('entityId'), establishmentId: params.get('establishmentId'), arrangementId: params.get('arrangementId'),
  })
  const cursor = z.string().uuid().nullable().safeParse(params.get('after'))
  if (!scope.success || !cursor.success) return NextResponse.json({ error: 'invalid_request' }, { status: 400 })
  let base: string | null
  if (inCluster()) {
    const discovery = await resolveInClusterService('operational-resilience-service')
    if (discovery.state !== 'found') return NextResponse.json({ error: 'service_unavailable' }, { status: 503 })
    base = discovery.baseUrl
  } else {
    base = process.env.OPERATIONAL_RESILIENCE_URL ?? null
  }
  if (!base) return NextResponse.json({ error: 'service_unavailable' }, { status: 503 })
  const { entityId, establishmentId, arrangementId } = scope.data
  const path = [entityId, establishmentId, arrangementId].map(encodeURIComponent)
  const query = new URLSearchParams({ limit: '50' })
  if (cursor.data) query.set('after', cursor.data)
  try {
    const response = await fetch(`${base}/api/v1/entities/${path[0]}/establishments/${path[1]}/arrangements/${path[2]}/regime-evaluations?${query}`, {
      headers: { Authorization: `Bearer ${token}`, Accept: 'application/json' },
      cache: 'no-store', signal: AbortSignal.timeout(10_000),
    })
    if (!response.ok) {
      const status = response.status === 401 || response.status === 403 ? response.status : 502
      return NextResponse.json({ error: status === 403 ? 'forbidden' : status === 401 ? 'unauthorized' : 'upstream_error' }, { status })
    }
    const page = evaluationPageSchema.safeParse(await response.json())
    if (!page.success || page.data.items.some(item =>
      item.scope.entityId !== entityId || item.scope.establishmentId !== establishmentId ||
      item.scope.arrangementId !== arrangementId || item.outcomes.some(outcome =>
        outcome.snapshotId !== item.snapshotId || outcome.asOf !== item.asOf,
      ),
    )) return NextResponse.json({ error: 'invalid_response' }, { status: 502 })
    return NextResponse.json(page.data, { headers: { 'Cache-Control': 'no-store' } })
  } catch {
    return NextResponse.json({ error: 'upstream_unreachable' }, { status: 502 })
  }
}
