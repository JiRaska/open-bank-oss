// SPDX-License-Identifier: Apache-2.0

// BFF for legal-process-service's case, reply and receipt-triage APIs (openapi.yaml). An allow-list
// mapped onto the service's own role sets, not a generic proxy: any other path is a 404 here.
//   cases[?offset]  cases/{id}  cases/{id}/timeline
//   POST cases  cases/{id}/assignment  cases/{id}/instruments/{instrumentId}/revisions
//   replies[?offset]  replies/{id}  replies/{id}/attachments/{n}  POST replies/{id}/approval|withdrawal|requeue
//   receipts/{id}/replies (GET, POST draft)  POST receipts/{id}/classification

import { NextRequest } from 'next/server'
import { LEGAL_ID, legalForward, offsetQuery, type LegalRoute } from '@/lib/legal/proxy'

export const dynamic = 'force-dynamic'

type Context = { params: Promise<{ segments?: string[] }> }

function resolve(method: string, s: string[], search: URLSearchParams): LegalRoute | null {
  const [area, id, op, sub, target] = s
  const get = method === 'GET'
  const post = method === 'POST'
  const validId = !!id && LEGAL_ID.test(id)
  if (area === 'cases') {
    if (get && s.length === 1) {
      const query = offsetQuery(search)
      return query ? { path: '/api/v1/legal-cases', permission: 'legal:cases', query } : null
    }
    if (post && s.length === 1) {
      return { path: '/api/v1/legal-cases', permission: 'legal:case-write', body: true }
    }
    if (!validId) return null
    if (get && s.length === 2) return { path: `/api/v1/legal-cases/${id}`, permission: 'legal:cases' }
    if (get && s.length === 3 && op === 'timeline') return { path: `/api/v1/legal-cases/${id}/timeline`, permission: 'legal:cases' }
    if (post && s.length === 3 && op === 'assignment') {
      return { path: `/api/v1/legal-cases/${id}/assignment`, permission: 'legal:case-write', body: true }
    }
    if (post && s.length === 5 && op === 'instruments' && LEGAL_ID.test(sub) && target === 'revisions') {
      return { path: `/api/v1/legal-cases/${id}/instruments/${sub}/revisions`, permission: 'legal:case-write', body: true }
    }
    return null
  }
  if (area === 'replies') {
    if (get && s.length === 1) {
      const query = offsetQuery(search)
      return query ? { path: '/api/v1/legal-replies', permission: 'legal:replies', query } : null
    }
    if (!validId) return null
    if (get && s.length === 2) return { path: `/api/v1/legal-replies/${id}`, permission: 'legal:replies' }
    if (get && s.length === 4 && op === 'attachments' && /^(?:1?\d)$/.test(sub ?? '')) {
      return { path: `/api/v1/legal-replies/${id}/attachments/${sub}`, permission: 'legal:replies', download: `reply-attachment-${sub}` }
    }
    if (post && s.length === 3 && op === 'approval') {
      return { path: `/api/v1/legal-replies/${id}/approval`, permission: 'legal:approve', body: true }
    }
    if (post && s.length === 3 && op === 'withdrawal') {
      return { path: `/api/v1/legal-replies/${id}/withdrawal`, permission: 'legal:reply-draft', body: true }
    }
    if (post && s.length === 3 && op === 'requeue') {
      return { path: `/api/v1/legal-replies/${id}/requeue`, permission: 'legal:reply-requeue', body: true }
    }
    return null
  }
  if (area === 'receipts' && validId && s.length === 3) {
    if (op === 'replies' && get) return { path: `/api/v1/legal-inbox/${id}/replies`, permission: 'legal:replies' }
    // A draft carries up to 20 base64 attachments; the service enforces its own size limit.
    if (op === 'replies' && post) {
      return { path: `/api/v1/legal-inbox/${id}/replies`, permission: 'legal:reply-draft', body: true, maxBytes: 20_000_000 }
    }
    if (op === 'classification' && post) {
      return { path: `/api/v1/legal-inbox/${id}/classification`, permission: 'legal:classify', body: true }
    }
  }
  return null
}

async function handle(req: NextRequest, { params }: Context) {
  const segments = (await params).segments ?? []
  return legalForward(req, segments,
    { k8sName: 'legal-process-service', namespace: 'legal-process', port: 8191, overrideEnv: 'LEGAL_PROCESS_SERVICE_URL' },
    resolve)
}

export const GET = handle
export const POST = handle
