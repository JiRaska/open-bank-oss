// SPDX-License-Identifier: Apache-2.0
import { NextRequest, NextResponse } from 'next/server'
import { auth } from '@/auth'
import { ROLES } from '@/lib/auth/roles'

export const dynamic = 'force-dynamic'
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
function agentBase(): string {
  if (process.env.SERVICES_HOST === 'container') return 'http://openbank-agent-service:8109'
  return process.env.AGENT_SERVICE_URL?.replace(/\/mcp$/, '') ?? 'http://localhost:8109'
}
function validUuid(id: unknown): id is string { return typeof id === 'string' && UUID.test(id) }
async function relay(path: string, token: string, body?: unknown) {
  try {
    const response = await fetch(`${agentBase()}${path}`, {
      method: body === undefined ? 'GET' : 'POST',
      headers: { ...(body === undefined ? {} : { 'Content-Type': 'application/json' }), Authorization: `Bearer ${token}` },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      signal: AbortSignal.timeout(body === undefined ? 10_000 : 120_000), cache: 'no-store',
    })
    const result = await response.json().catch(() => null) as { error?: unknown } | null
    if (!response.ok) {
      if (response.status === 503) return NextResponse.json({ error: 'model unavailable' }, { status: 503 })
      return NextResponse.json({ error: 'upstream_error' }, { status: response.status })
    }
    return NextResponse.json(result, { status: response.status })
  } catch {
    return NextResponse.json({ error: 'agent_unreachable' }, { status: 502 })
  }
}

async function officerToken(): Promise<string | NextResponse> {
  const session = await auth()
  const token = session?.user?.accessToken
  if (!token) return NextResponse.json({ error: 'unauthenticated' }, { status: 401 })
  if ((session.user.roles ?? []).includes(ROLES.DEMO)) {
    return NextResponse.json({ error: 'forbidden' }, { status: 403 })
  }
  return token
}

export async function GET(request: NextRequest) {
  const token = await officerToken()
  if (typeof token !== 'string') return token
  const briefId = request.nextUrl.searchParams.get('briefId')
  const applicationId = request.nextUrl.searchParams.get('applicationId')
  if (briefId !== null && !validUuid(briefId)) return NextResponse.json({ error: 'invalid briefId' }, { status: 400 })
  if (applicationId !== null && !validUuid(applicationId)) return NextResponse.json({ error: 'invalid applicationId' }, { status: 400 })
  if (briefId !== null && applicationId !== null) return NextResponse.json({ error: 'ambiguous brief selector' }, { status: 400 })
  if (applicationId) return relay(`/agent/credit-officer/applications/${applicationId}/briefs/latest`, token)
  return relay(briefId ? `/agent/credit-officer/briefs/${briefId}` : '/agent/credit-officer/capability', token)
}

export async function POST(request: NextRequest) {
  const token = await officerToken()
  if (typeof token !== 'string') return token
  const body = await request.json().catch(() => null) as {
    action?: unknown; applicationId?: unknown; model?: unknown; briefId?: unknown; feedback?: unknown; editedMemo?: unknown
  } | null
  if (body?.action === 'generate' && validUuid(body.applicationId)) {
    return relay(`/agent/credit-officer/${body.applicationId}/briefs`, token,
      typeof body.model === 'string' && body.model.length <= 200 ? { model: body.model } : {})
  }
  if (body?.action === 'feedback' && validUuid(body.briefId) &&
      (body.feedback === 'ACCEPT' || body.feedback === 'REJECT' || body.feedback === 'EDIT')) {
    if (body.feedback === 'EDIT' && (typeof body.editedMemo !== 'string' || !body.editedMemo.trim() || body.editedMemo.length > 12_000)) {
      return NextResponse.json({ error: 'editedMemo is required for EDIT' }, { status: 400 })
    }
    return relay(`/agent/credit-officer/briefs/${body.briefId}/feedback`, token,
      { action: body.feedback, ...(body.feedback === 'EDIT' ? { editedMemo: body.editedMemo } : {}) })
  }
  return NextResponse.json({ error: 'invalid request' }, { status: 400 })
}
