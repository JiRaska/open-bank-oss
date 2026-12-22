// SPDX-License-Identifier: Apache-2.0

// BFF for account-service's protected-account requests (o.s.ř. §304c, ADR-0397). Allow-list mapped
// onto ProtectedAccountResource's role sets; every write forwards the client's Idempotency-Key so a
// retried click replays instead of duplicating. The service enforces maker ≠ checker.

import { NextRequest } from 'next/server'
import { LEGAL_ID, legalForward, type LegalRoute } from '@/lib/legal/proxy'
import type { Permission } from '@/lib/auth/roles'

export const dynamic = 'force-dynamic'

type Context = { params: Promise<{ segments?: string[] }> }

const ACTIONS: Record<string, { permission: Permission; body: boolean }> = {
  'court-notice': { permission: 'legal:court-notice', body: true },
  proposal: { permission: 'legal:propose', body: false },
  'proposal/approve': { permission: 'legal:approve', body: false },
  'proposal/reject': { permission: 'legal:approve', body: true },
  withdrawal: { permission: 'legal:protected-record', body: true },
  'withdrawal/confirm': { permission: 'legal:approve', body: false },
  'withdrawal/decline': { permission: 'legal:approve', body: false },
}

function resolve(method: string, s: string[]): LegalRoute | null {
  const base = '/api/v1/protected-account-requests'
  if (method === 'POST' && s.length === 0) {
    return { path: base, permission: 'legal:protected-record', body: true, idempotency: 'client' }
  }
  const [id, ...rest] = s
  if (!id || !LEGAL_ID.test(id)) return null
  if (method === 'GET' && rest.length === 0) return { path: `${base}/${id}`, permission: 'legal:protected-read' }
  // Client documents: compliance and legal counsel list them to erase one (GDPR).
  if (rest[0] === 'client-documents') {
    const permission = 'account:protected-client-document-erase' as const
    if (method === 'GET' && rest.length === 1) return { path: `${base}/${id}/client-documents`, permission }
    if (method === 'POST' && rest.length === 3 && LEGAL_ID.test(rest[1]) && rest[2] === 'erasure') {
      return { path: `${base}/${id}/client-documents/${rest[1]}/erasure`, permission, body: true, idempotency: 'client' }
    }
    return null
  }
  const action = ACTIONS[rest.join('/')]
  if (method !== 'POST' || !action) return null
  return { path: `${base}/${id}/${rest.join('/')}`, permission: action.permission, body: action.body, idempotency: 'client' }
}

async function handle(req: NextRequest, { params }: Context) {
  const segments = (await params).segments ?? []
  return legalForward(req, segments,
    { k8sName: 'account-service', namespace: 'accounts', port: 8100, overrideEnv: 'ACCOUNT_SERVICE_URL' },
    resolve, ['legal:view', 'legal:protected-read'])
}

export const GET = handle
export const POST = handle
