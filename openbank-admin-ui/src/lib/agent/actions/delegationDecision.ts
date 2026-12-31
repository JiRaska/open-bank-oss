// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import { principalNameFromToken } from '@/lib/auth/principal'
import { ROLES, hasPermission } from '@/lib/auth/roles'
import { serverSvcUrl } from '@/lib/services/bff'
import { confirmed, failure } from './checker'
import { lifecycle } from './delegationEvidence'
import { independent, withStaff } from './staff'
import type { OperatorAction } from './contract'

// The sole typed transition is a service-owned lifecycle proposal disposition.
// No grant mutation, customer MCP operation, maker route or actor selector exists here.
const base = '/api/v1/delegations/approvals/'
const permission = 'delegations:lifecycle:decide'
const input = z.strictObject({
  approvalId: z.uuid(), approve: z.boolean(), reason: z.string().trim().min(1).max(500),
})
const evidence = lifecycle.extend({
  makerVerified: z.literal(true),
  requestedReason: z.string().min(1).max(500),
  expectedLifecycleRevision: z.number().int().nonnegative(),
  decisionReason: z.null().optional(),
})
const receipt = evidence.extend({
  state: z.enum(['REJECTED', 'EXECUTED']), decidedBy: z.string().trim().min(1),
  decidedAt: z.iso.datetime({ offset: true }), decisionReason: z.string().min(1),
  executedAt: z.iso.datetime({ offset: true }).nullable().optional(),
})

function lifecycleRequest(suffix: string, token: string, signal: AbortSignal, decision?: object) {
  const headers = new Headers({ Authorization: 'Bearer ' + token })
  if (decision) headers.set('Content-Type', 'application/json')
  return fetch(serverSvcUrl('delegation-service', 'delegation', 8126, base + suffix), {
    method: decision ? 'POST' : 'GET', headers, body: decision ? JSON.stringify(decision) : undefined,
    cache: 'no-store', redirect: 'error', signal: AbortSignal.any([signal, AbortSignal.timeout(4000)]),
  })
}

export async function delegationDecisionEnabled(token: string, signal: AbortSignal) {
  if (!token.trim() || signal.aborted) return false
  try {
    const response = await lifecycleRequest('capabilities', token, signal)
    if (response.status !== 200) return false
    const grant = await response.json()
    return !signal.aborted && grant?.mutationsEnabled === true && grant.reviewedDecision === true
  } catch {
    return false
  }
}

const review = withStaff(permission, async (args, context, token) => {
  const choice = input.safeParse(args)
  if (!choice.success) return failure(400)
  if (!await delegationDecisionEnabled(token, context.signal)) return failure(403)
  const { approvalId, approve } = choice.data
  const response = await lifecycleRequest(approvalId, token, context.signal)
  if (response.status !== 200) return failure(response.ok ? 502 : response.status)
  const pending = evidence.safeParse(await response.json().catch(() => null))
  if (!pending.success || pending.data.id !== approvalId) return failure(409)
  const { delegationId, operation, proposedBy, proposedAt, expectedLifecycleRevision, requestedReason } = pending.data
  if (!independent(proposedBy, token, context)) return failure(403)
  return Response.json({
    approvalId, delegationId, operation, maker: proposedBy, proposedAt, expectedLifecycleRevision, requestedReason,
    href: '/approvals/delegation/' + approvalId,
    consequence: approve
      ? 'Execute this exact proposed transition on the revision-matched grant and record its event atomically.'
      : 'Reject this exact proposal with the reviewed rationale. The grant remains as it is.',
  })
})

export const delegationDecision: OperatorAction = {
  name: 'admin.approvals.delegationDecision', path: '/approvals/delegation', permission, effect: 'decide',
  allowed: roles => (roles.includes(ROLES.ADMIN) || roles.includes(ROLES.OPERATOR)) && hasPermission(roles, 'delegations:view'),
  description: 'Independently decide one existing bank-side delegation lifecycle proposal when reviewed decisions are enabled.',
  fields: {
    approvalId: { type: 'string', required: true, format: 'uuid', description: 'Immutable lifecycle approval UUID' },
    approve: { type: 'boolean', required: true, description: 'Execute the proposed transition, or reject it' },
    reason: { type: 'string', required: true, minLength: 1, maxLength: 500, description: 'Independent checker rationale without personal data' },
  },
  validate: args => input.safeParse(args).success,
  retype: 'approvalId',
  review,
  execute: withStaff(permission, async (args, context, token) => {
    const vote = input.safeParse(args)
    const checker = principalNameFromToken(token)?.trim()
    if (!vote.success || !checker) return failure(403)
    const snapshot = await review(args, context)
    if (!snapshot.ok || !await confirmed(snapshot, context) || context.signal.aborted) return failure(snapshot.ok ? 409 : snapshot.status)
    const { approvalId, approve, reason } = vote.data
    const bound = await snapshot.json()
    const reviewed = { proposedBy: bound.maker, expectedLifecycleRevision: bound.expectedLifecycleRevision }
    const response = await lifecycleRequest(approvalId + '/decision', token, context.signal, { approve, reason, reviewed })
    if (response.status !== 200) return failure(response.ok ? 502 : response.status)
    const result = receipt.safeParse(await response.json().catch(() => null))
    if (!result.success) return failure(502)
    const row = result.data
    if (row.id !== approvalId || row.operation !== bound.operation || row.delegationId !== bound.delegationId
      || row.proposedBy !== reviewed.proposedBy || row.expectedLifecycleRevision !== reviewed.expectedLifecycleRevision
      || row.proposedAt !== bound.proposedAt || row.requestedReason !== bound.requestedReason
      || row.decidedBy !== checker || row.decisionReason !== reason || !independent(row.proposedBy, token, context)
      || row.state !== (approve ? 'EXECUTED' : 'REJECTED') || !!row.executedAt !== approve) return failure(502)
    return Response.json({ approvalId, state: row.state, operation: row.operation })
  }),
}
