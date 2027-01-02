// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { createHash } from 'node:crypto'
import { z } from 'zod'
import { dealSchema, productSchema } from '@/components/treasury/contracts'
import { principalNameFromToken } from '@/lib/auth/principal'
import { hasPermission, ROLES } from '@/lib/auth/roles'
import { serverSvcUrl } from '@/lib/services/bff'
import { confirmed, failure } from './checker'
import { independent, withStaff } from './staff'
import type { ActionContext, OperatorAction } from './contract'

const permission = 'treasury:deal:approve'
const decision = z.object({
  id: z.uuid(), approve: z.boolean(), reason: z.string().trim().min(1).max(500).optional(),
}).strict().refine(row => row.approve === (row.reason === undefined))
const deal = dealSchema.extend({
  dealId: z.uuid(), reviewRevision: z.string().regex(/^(0|[1-9][0-9]{0,18})$/),
  product: productSchema, counterpartyId: z.string().trim().min(1),
  submittedBy: z.string().trim().min(1).nullable(),
})
const root = '/api/v1/treasury/deals/'

async function request(path: string, token: string, context: ActionContext, args?: z.infer<typeof decision>) {
  const headers = new Headers({ Authorization: 'Bearer ' + token })
  if (args) headers.set('Idempotency-Key', context.requestId)
  if (args && !args.approve) headers.set('Content-Type', 'application/json')
  return fetch(serverSvcUrl('treasury-service', 'treasury', 8160, path), {
    method: args ? 'POST' : 'GET', headers, redirect: 'error', cache: 'no-store',
    body: args && !args.approve ? JSON.stringify({ reason: args.reason }) : undefined,
    signal: AbortSignal.any([context.signal, AbortSignal.timeout(8000)]),
  })
}

// Review the service response exactly, including terms that the standard deal
// grid does not display. Keep the opaque binding to the whole approved version.
const review = withStaff(permission, async (args, context, token) => {
  const input = decision.safeParse(args)
  if (!input.success) return failure(400)
  const { id, approve } = input.data
  const response = await request(root + id, token, context)
  if (response.status !== 200) return failure(response.ok ? 502 : response.status)
  const raw = await response.text()
  let wire: unknown
  try {
    wire = JSON.parse(raw)
  } catch {
    return failure(502)
  }
  const parsed = deal.safeParse(wire)
  if (!parsed.success) return failure(502)
  const row = parsed.data
  const submission = row.history.filter(change => change.from === 'DRAFT' && change.to === 'PENDING_APPROVAL').at(-1)
  if (row.dealId !== id || row.state !== 'PENDING_APPROVAL' || row.approvedBy || !row.submittedBy
    || row.history.at(-1)?.to !== row.state || submission?.actor !== row.submittedBy || submission.actorType !== 'HUMAN') return failure(409)
  const authors = [row.createdBy, row.submittedBy, ...row.history.filter(change => change.from === 'DRAFT' && change.to === 'DRAFT')
    .map(change => change.actor)]
  if (row.limitOverride) authors.push(row.limitOverride.by)
  if (!authors.every(actor => independent(actor, token, context))) return failure(403)
  const terms = deal.omit({ rationale: true, history: true, journals: true }).parse(wire)
  return Response.json({
    ...terms, maker: row.submittedBy, submittedAt: submission.at, termsEdited: row.history.some(h => h.from === 'DRAFT' && h.to === 'DRAFT'),
    evidence: createHash('sha256').update(raw).digest('hex'),
    href: '/treasury/deals/' + id, consequence: approve
      ? 'Book this exact pending deal, subject to current limits. Confirmation and settlement remain separate.'
      : 'Return this exact pending deal to draft with the reviewed rejection reason.',
  })
})

export const treasuryDecision: OperatorAction = {
  name: 'admin.approvals.treasuryDecision', path: '/treasury/deals', permission, effect: 'decide', retype: 'id',
  allowed: roles => roles.includes(ROLES.TREASURY_APPROVER) && hasPermission(roles, 'treasury:view'),
  description: 'Independently book or return a submitted treasury deal after reviewing its exact stored revision and terms.',
  fields: {
    id: { type: 'string', required: true, format: 'uuid', description: 'Pending treasury deal UUID' },
    approve: { type: 'boolean', required: true, description: 'Book this deal or return it to draft' },
    reason: { type: 'string', minLength: 1, maxLength: 500, description: 'Mandatory reason only when returning the deal to draft' },
  },
  validate: args => decision.safeParse(args).success,
  review,
  execute: withStaff(permission, async (args, context, token) => {
    const input = decision.safeParse(args)
    const checker = principalNameFromToken(token)?.trim()
    if (!input.success || !checker) return failure(403)
    const current = await review(args, context)
    if (!current.ok || !await confirmed(current, context) || context.signal.aborted) return failure(current.ok ? 409 : current.status)
    const { id, approve, reason } = input.data
    const inspected = await current.json()
    const path = root + id + (approve ? '/approve' : '/reject') + '?reviewRevision=' + inspected.reviewRevision
    const response = await request(path, token, context, input.data)
    if (response.status !== 200) return failure(response.ok ? 502 : response.status)
    const result = deal.safeParse(await response.json().catch(() => null))
    if (!result.success) return failure(502)
    const row = result.data
    const vote = row.history.at(-1)
    if (row.dealId !== id || row.state !== (approve ? 'BOOKED' : 'DRAFT') || row.reviewRevision === inspected.reviewRevision
      || row.createdBy !== inspected.createdBy || vote?.from !== 'PENDING_APPROVAL' || vote.to !== row.state
      || vote.actor !== checker || vote.actorType !== 'HUMAN' || (approve
        ? row.approvedBy !== checker || row.submittedBy !== inspected.submittedBy
        : row.approvedBy !== null || row.submittedBy !== null || vote.note !== 'rejected: ' + reason)) return failure(502)
    return Response.json({ id, state: row.state, reviewRevision: row.reviewRevision })
  }),
}
