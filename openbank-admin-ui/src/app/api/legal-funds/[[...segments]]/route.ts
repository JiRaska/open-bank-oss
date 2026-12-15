// SPDX-License-Identifier: Apache-2.0

// BFF for balance-service's legal funds release (ADR-0397 D4 payouts): a supervisor requests the
// release of a permitted legal debit that never booked, a different approver approves it. The
// service requires Idempotency-Key == transactionId and refuses the same operator (SAME_OPERATOR).

import { NextRequest } from 'next/server'
import { LEGAL_ID, legalForward, type LegalRoute } from '@/lib/legal/proxy'

export const dynamic = 'force-dynamic'

type Context = { params: Promise<{ segments?: string[] }> }

function resolve(method: string, s: string[]): LegalRoute | null {
  const [area, transactionId, op] = s
  if (method !== 'POST' || s.length !== 3 || area !== 'disbursements' || !transactionId || !LEGAL_ID.test(transactionId)) return null
  const canonicalId = transactionId.toLowerCase()
  const path = `/api/v1/balances/legal/disbursements/${canonicalId}/${op}`
  if (op === 'void-requests') return { path, permission: 'legal:funds-request', idempotency: canonicalId }
  if (op === 'void-approvals') return { path, permission: 'legal:approve', idempotency: canonicalId }
  return null
}

async function handle(req: NextRequest, { params }: Context) {
  const segments = (await params).segments ?? []
  return legalForward(req, segments,
    { k8sName: 'balance-service', namespace: 'balances', port: 8103, overrideEnv: 'BALANCE_SERVICE_URL' },
    resolve)
}

export const POST = handle
