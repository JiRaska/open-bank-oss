// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import type { ApprovalInboxItem } from '@/lib/approvals/evidence'
import { principalNameFromToken } from '@/lib/auth/principal'
import { serverSvcUrl } from '@/lib/services/bff'
import { independent, failure } from './checker'
import { withStaff } from './staff'
import type { ActionContext } from './contract'

// ADR-0230: loading evidence is independent of permission to decide. The customer MCP client's
// bulk revocation/unsuspension store uses different operations and IDs.
export const lifecycle = z.object({
  id: z.uuid(), delegationId: z.uuid(), state: z.literal('PROPOSED'),
  operation: z.enum(['SUSPEND', 'REINSTATE', 'REVOKE']),
  makerVerified: z.boolean().optional(),
  proposedBy: z.string().min(1), proposedAt: z.iso.datetime({ offset: true }),
  expectedLifecycleRevision: z.number().int().nonnegative().nullable(),
  decidedBy: z.null().optional(), decidedAt: z.null().optional(), executedAt: z.null().optional(),
})

export function delegationEvidence(item: ApprovalInboxItem, context: ActionContext, principal: string) {
  return withStaff('delegations:view', async (_, ctx, token) => {
    if (item.domain !== 'delegation' || !z.uuid().safeParse(item.id).success) return failure(400)
    if (principalNameFromToken(token)?.trim() !== principal) return failure(403)
    const endpoint = '/api/v1/delegations/approvals/' + item.id
    const response = await fetch(serverSvcUrl('delegation-service', 'delegation', 8126, endpoint), {
      method: 'GET', headers: { Authorization: 'Bearer ' + token }, cache: 'no-store', redirect: 'error',
      signal: AbortSignal.any([ctx.signal, AbortSignal.timeout(4000)]),
    })
    if (response.status !== 200) return failure(response.ok ? 502 : response.status)
    const parsed = lifecycle.safeParse(await response.json().catch(() => null))
    if (!parsed.success) return failure(409)
    const record = parsed.data
    if (!independent(record.proposedBy, principal, ctx)) return failure(403)
    if (record.id !== item.id || record.delegationId !== item.resourceId
      || 'delegation.' + record.operation.toLowerCase() !== item.action
      || record.proposedBy !== item.maker || record.proposedAt !== item.proposedAt) return failure(409)
    return Response.json({
      operation: record.operation, state: record.state, expectedLifecycleRevision: record.expectedLifecycleRevision,
      makerVerified: record.makerVerified === true,
    })
  })({}, context)
}
