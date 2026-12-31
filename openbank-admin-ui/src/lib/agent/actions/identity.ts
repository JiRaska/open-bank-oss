// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { createHash } from 'node:crypto'
import { confirmed } from './checker'
import { z } from 'zod'
import { operatorApprovalSchema } from '@/lib/approvals/operator'
import { principalNameFromToken } from '@/lib/auth/principal'
import { serverSvcUrl } from '@/lib/services/bff'
import { independent, withStaff } from './staff'
import type { ActionContext, ActionField, OperatorAction } from './contract'

const caseId: ActionField = { type: 'string', required: true, description: 'Identity verification case UUID', format: 'uuid' }
const firstAt: ActionField = { type: 'string', required: true, description: 'Exact firstAt from the pending case', maxLength: 64 }
const verdict = z.enum(['LINK_TO_EXISTING', 'DISTINCT_NEW', 'REJECT'])
const decision = {
  verdict: { type: 'string', required: true, enum: verdict.options, description: 'Verdict after checking the applicant in Identity Cases' },
  linkPartyId: { ...caseId, required: false, description: 'Candidate party UUID, required only for LINK_TO_EXISTING' },
} satisfies Record<string, ActionField>
const identityCase = z.object({
  id: z.uuid(), status: z.enum(['OPEN', 'AWAITING_SECOND_APPROVAL', 'DECIDED']),
  trigger: z.enum(['RN_COLLISION', 'NAMESAKE_CANDIDATE', 'PROBABILISTIC_CANDIDATE']),
  applicant: z.object({
    givenName: z.string().trim().min(1), familyName: z.string().trim().min(1), birthdate: z.iso.date(),
    birthplace: z.string().nullish(), nationalities: z.array(z.string().trim().min(1)),
  }),
  firstNotes: z.string().nullish(),
  candidatePartyIds: z.uuid().array(), firstApprover: z.string().trim().min(1).nullish(),
  firstVerdict: verdict.nullish(), firstLinkPartyId: z.uuid().nullish(), firstAt: z.string().min(1).nullish(),
  secondApprover: z.string().trim().min(1).nullish(), finalVerdict: verdict.nullish(), finalLinkPartyId: z.uuid().nullish(),
  updatedAt: z.string().min(1),
})
const publicCase = identityCase.pick({ id: true, status: true, trigger: true, updatedAt: true, firstAt: true })
const cases = '/api/v1/parties/cases'
const approvals = '/api/v1/communications/approvals'
const identity = { path: '/identity-cases', permission: 'identity-cases:decide' } as const
const communication = { path: '/approvals/communication', permission: 'communication:style:decide' } as const

function failure(status: number) {
  return Response.json({ error: 'case_unavailable' }, { status })
}

function request(ctx: ActionContext, token: string, method: 'GET' | 'POST' | 'PATCH', body?: object): RequestInit {
  return {
    method, redirect: 'error', signal: ctx.signal, cache: 'no-store',
    headers: {
      authorization: 'Bearer ' + token, 'x-request-id': ctx.requestId, 'content-type': 'application/json',
      ...(method === 'GET' ? {} : { 'Idempotency-Key': ctx.requestId }),
    },
    body: body && JSON.stringify(body),
  }
}

function validVote(args: Record<string, unknown>) {
  return (args.verdict === 'LINK_TO_EXISTING') === (args.linkPartyId !== undefined)
}

type Phase = 'first' | 'second' | 'reopen'
function reviewVote(phase: Phase) {
  return withStaff(identity.permission, async (args, ctx, token) => {
    const id = z.uuid().parse(args.caseId)
    const result = await fetch(serverSvcUrl('pid-service', 'pid', 8105, cases + '/' + id), request(ctx, token, 'GET'))
    if (!result.ok) return failure(result.status)
    const row = identityCase.parse(await result.json())
    if (row.id !== id || row.secondApprover || row.finalVerdict || row.finalLinkPartyId
      || new Set(row.candidatePartyIds).size !== row.candidatePartyIds.length
      || !Number.isFinite(Date.parse(row.updatedAt))) return failure(409)
    if (phase === 'first') {
      if (row.status !== 'OPEN' || row.firstApprover || row.firstAt || row.firstVerdict || row.firstLinkPartyId) return failure(409)
    } else {
      if (row.status !== 'AWAITING_SECOND_APPROVAL' || !row.firstAt || !row.firstApprover
        || !row.firstVerdict || row.firstAt !== args.firstAt) return failure(409)
      if (phase === 'second') {
        if (!independent(row.firstApprover, token, ctx)) return failure(403)
        if (row.firstVerdict !== args.verdict || (row.firstLinkPartyId ?? null) !== (args.linkPartyId ?? null)) return failure(409)
      }
    }
    if (args.linkPartyId && !row.candidatePartyIds.includes(String(args.linkPartyId))) return failure(409)
    // Keep applicant attributes and free-text notes in the native console.
    // Bind their exact typed snapshot to the ticket, including changes under the
    // same timestamp. The public queue and final receipt carry no applicant data.
    const evidenceVersion = createHash('sha256').update(JSON.stringify([row.applicant, row.firstNotes])).digest('hex')
    return Response.json({
      ...publicCase.parse(row), candidates: row.candidatePartyIds, firstVerdict: row.firstVerdict,
      firstLinkPartyId: row.firstLinkPartyId, firstApprover: row.firstApprover, href: identity.path,
      evidenceVersion, requireApplicantReview: phase !== 'reopen',
    })
  })
}

function recordVote(phase: Phase) {
  return withStaff(identity.permission, async (args, ctx, token) => {
    const id = z.uuid().parse(args.caseId)
    const principal = principalNameFromToken(token)
    if (!principal) return failure(403)
    const evidence = await reviewVote(phase)(args, ctx)
    if (!evidence.ok || !await confirmed(evidence, ctx) || ctx.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
    const reopen = phase === 'reopen'
    const path = cases + '/' + id + (reopen ? '/reopen' : '/decision')
    const body = reopen ? undefined : { verdict: args.verdict, linkPartyId: args.linkPartyId ?? null, notes: args.notes ?? null }
    const result = await fetch(serverSvcUrl('pid-service', 'pid', 8105, path), request(ctx, token, 'POST', body))
    if (!result.ok) return failure(result.status)
    const row = identityCase.parse(await result.json())
    if (row.id !== id) return failure(502)
    if (reopen) {
      if (row.status !== 'OPEN' || row.firstApprover || row.firstVerdict || row.firstAt) return failure(502)
    } else if (phase === 'first') {
      if (row.status !== 'AWAITING_SECOND_APPROVAL' || row.firstApprover !== principal || !row.firstAt
        || row.firstVerdict !== args.verdict || (row.firstLinkPartyId ?? null) !== (args.linkPartyId ?? null)) return failure(502)
    } else if (row.status !== 'DECIDED' || !row.firstApprover || !independent(row.firstApprover, token, ctx)
      || row.firstApprover !== ctx.reviewed?.firstApprover || row.firstVerdict !== args.verdict
      || (row.firstLinkPartyId ?? null) !== (args.linkPartyId ?? null)
      || row.firstAt !== args.firstAt || row.secondApprover !== principal || row.finalVerdict !== args.verdict
      || (row.finalLinkPartyId ?? null) !== (args.linkPartyId ?? null)) return failure(502)
    return Response.json(publicCase.parse(row))
  })
}

const publishRequest = operatorApprovalSchema.extend({
  action: z.enum(['commstyle.publish', 'commstyle.retire']), resourceId: z.string().trim().min(1).max(255),
  makerId: z.string().trim().min(1), createdAt: z.string().min(1),
})
const pending = withStaff(communication.permission, async (args, ctx, token) => {
  const url = serverSvcUrl('communication-service', 'communication', 8158, approvals, { limit: '50' })
  const response = await fetch(url, request(ctx, token, 'GET'))
  if (!response.ok) return failure(response.status)
  const rows = operatorApprovalSchema.array().parse(await response.json()).filter(row => row.status === 'PENDING' && !row.decidedBy)
  if (!args.approvalId) return Response.json({ approvals: rows.map(({ id, action, createdAt }) => ({ id, action, createdAt })) })
  const matches = rows.filter(row => row.id === args.approvalId)
  if (matches.length !== 1) return failure(409)
  const parsed = publishRequest.safeParse(matches[0])
  if (!parsed.success || parsed.data.expired || !Number.isFinite(Date.parse(parsed.data.createdAt))
    || (parsed.data.expiresAt != null && !(Date.parse(parsed.data.expiresAt) > Date.now()))) return failure(409)
  const { id, action, resourceId, makerId, createdAt, summary } = parsed.data
  if (!independent(makerId, token, ctx)) return failure(403)
  if (args.approve && (!summary?.trim() || (summary.length === 1024 && summary.endsWith('…')))) return failure(409)
  return Response.json({
    id, action, resourceId, makerId, createdAt, summary, expiresAt: parsed.data.expiresAt ?? null,
    consequence: 'Records one decision. Only the maker can retry publication of the exact approved request.',
  })
})

export const identityActions: OperatorAction[] = [
  {
    ...identity, name: 'admin.approvals.identityCases', effect: 'read', permission: 'identity-cases:view',
    description: 'List active verification case IDs and voting stages without applicant attributes.', fields: {},
    execute: withStaff('identity-cases:view', async (_, ctx, token) => {
      const result = await fetch(serverSvcUrl('pid-service', 'pid', 8105, cases), request(ctx, token, 'GET'))
      if (!result.ok) return failure(result.status)
      return Response.json({ cases: publicCase.array().parse(await result.json()).filter(row => row.status !== 'DECIDED') })
    }),
  },
  {
    ...identity, name: 'admin.approvals.identityPropose', effect: 'propose',
    description: 'Record a first identity vote after checking applicant evidence in Identity Cases. Requires independent concurrence.',
    fields: { caseId, ...decision, notes: { type: 'string', maxLength: 500, description: 'Internal rationale without applicant data' } },
    validate: validVote, review: reviewVote('first'), execute: recordVote('first'),
  },
  {
    ...identity, name: 'admin.approvals.identityConfirm', effect: 'decide',
    description: 'Independently verify and concur with the exact first verdict and candidate. Review the applicant in Identity Cases.',
    fields: { caseId, firstAt, ...decision },
    validate: validVote, review: reviewVote('second'), execute: recordVote('second'),
  },
  {
    ...identity, name: 'admin.approvals.identityReopen', effect: 'submit',
    description: 'Withdraw the pending verdict and reopen the verification case for two new votes.',
    fields: { caseId, firstAt }, review: reviewVote('reopen'), execute: recordVote('reopen'),
  },
  {
    ...communication, name: 'admin.approvals.communicationPending', effect: 'read',
    description: 'List up to 50 pending communication requests for a style checker.', fields: {}, execute: pending,
  },
  {
    ...communication, name: 'admin.approvals.communicationDecide', effect: 'decide',
    description: 'Independently approve or reject one communication request. The maker performs publication separately.',
    fields: {
      approvalId: { ...caseId, description: 'Pending communication approval UUID' },
      approve: { type: 'boolean', required: true, description: 'Approve or reject this request' },
    },
    review: pending,
    execute: withStaff(communication.permission, async (args, ctx, token) => {
      const id = z.uuid().parse(args.approvalId)
      const checker = principalNameFromToken(token)
      if (!checker) return failure(403)
      const evidence = await pending(args, ctx)
      if (!evidence.ok || !await confirmed(evidence, ctx) || ctx.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
      const reviewed = await evidence.json()
      const url = serverSvcUrl('communication-service', 'communication', 8158, approvals + '/' + id)
      const response = await fetch(url, request(ctx, token, 'PATCH', { approve: args.approve }))
      if (!response.ok) return failure(response.status)
      const row = publishRequest.parse(await response.json())
      if (row.id !== id || row.decidedBy !== checker || !independent(row.makerId, token, ctx)
        || row.makerId !== reviewed.makerId || row.action !== reviewed.action || row.createdAt !== reviewed.createdAt
        || row.resourceId !== reviewed.resourceId || row.summary !== reviewed.summary
        || row.status !== (args.approve ? 'APPROVED' : 'REJECTED')) return failure(502)
      return Response.json({ id, status: row.status, published: false })
    }),
  },
]
