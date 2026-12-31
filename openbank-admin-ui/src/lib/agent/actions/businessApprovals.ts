// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import { ROLES, type Permission } from '@/lib/auth/roles'
import { classifyApprovalRisk } from '@/lib/approvals/risk'
import { createCatalogV2Client } from '@/lib/product-catalog-v2'
import { revisionApprovalPermission } from '@/lib/revision-approval'
import { accountingListSchema, availabilitySchema, receivableSchema } from '@/components/factoring/contracts'
import { blockingAccounting, nextStep } from '@/components/factoring/model'
import { invoiceService, service } from './approvalService'
import { checker, confirmed, failure, independent } from './checker'
import type { ActionContext, ActionField, OperatorAction } from './contract'

type Input = Record<string, unknown>
const uuid: ActionField = { type: 'string', required: true, format: 'uuid', description: 'Immutable record UUID' }
const recordId = z.uuid()

async function invoiceReview({ id }: Input, context: ActionContext) {
  if (!recordId.safeParse(id).success) return failure(400)
  const principal = await checker(context)
  if (!principal) return failure(403)
  const upstream = await invoiceService(context)
  if (!upstream) return failure(403)
  const base = upstream.baseUrl + '/api/v1/factoring'
  const path = base + '/receivables/' + id
  const response = await upstream.fetcher(path)
  if (!response.ok) return failure(response.status)
  const result = receivableSchema.safeParse(await response.json().catch(() => null))
  if (!result.success || result.data.id !== id || result.data.status !== 'VERIFIED' || result.data.approvedBy
    || !recordId.safeParse(result.data.facilityId).success) return failure(409)
  const row = result.data
  if (!independent(row.verifiedBy ?? null, principal, context)) return failure(403)
  const query = new URLSearchParams({ debtorIco: row.debtorIco, invoiceValue: row.originalValue })
  const [bookings, free] = await Promise.all([
    upstream.fetcher(path + '/accounting-operations'),
    upstream.fetcher(base + '/facilities/' + row.facilityId + '/availability?' + query),
  ])
  if (!bookings.ok || !free.ok) return failure(409)
  const operations = accountingListSchema.safeParse(await bookings.json().catch(() => null))
  const limits = availabilitySchema.safeParse(await free.json().catch(() => null))
  if (!operations.success || !limits.success || operations.data.some(op => op.receivableId !== id)) return failure(409)
  const step = nextStep(row, blockingAccounting(operations.data), { actor: principal, roles: context.roles }, (_, en) => en, limits.data)
  if (step.action !== 'approve') return failure(409)
  return Response.json({
    maker: row.verifiedBy, version: row.status, invoice: row, limits: limits.data,
    consequence: 'Approves invoice financing. Funding remains a separate operation.',
  })
}

async function invoiceApprove(args: Input, context: ActionContext) {
  const evidence = await invoiceReview(args, context)
  if (!evidence.ok || !await confirmed(evidence, context) || context.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
  const upstream = await invoiceService(context)
  if (!upstream) return failure(403)
  const url = upstream.baseUrl + '/api/v1/factoring/receivables/' + args.id + '/approval'
  const response = await upstream.fetcher(url, { method: 'POST' })
  if (!response.ok) return failure(response.status)
  const row = receivableSchema.safeParse(await response.json().catch(() => null))
  if (!row.success || row.data.id !== args.id || row.data.status !== 'APPROVED'
    || row.data.approvedBy !== await checker(context)) return failure(502)
  return Response.json({ id: row.data.id, state: row.data.status })
}

// The role must be both a known console permission and present in the
// authoritative schema. Product catalog enforces its required scope and refuses
// the same (issuer, subject) satisfying another approval role on this digest.
function revisionApproval(role: 'LEGAL_COUNSEL' | 'PRODUCT_OWNER', name: string): OperatorAction {
  const permission = revisionApprovalPermission(role)
  if (!permission) throw new Error('Undefined approval role')
  const review = async ({ offeringId, revisionId, reason }: Input, context: ActionContext) => {
    if (!recordId.safeParse(offeringId).success || !recordId.safeParse(revisionId).success
      || typeof reason !== 'string' || !reason.trim()) return failure(400)
    const principal = await checker(context)
    const serviceInfo = await service('product-catalog', context, permission)
    if (!principal || !serviceInfo) return failure(403)
    const catalog = createCatalogV2Client(serviceInfo)
    const pathParameters = { offeringId: String(offeringId), revisionId: String(revisionId) }
    // Preserve the original decimal tokens in the human's evidence.
    let saved = ''
    const draft = await catalog('getOfferingRevisionV2', {
      pathParameters, parseResponse: text => { saved = text; return JSON.parse(text) },
    })
    if (!draft || draft.id !== revisionId || draft.offeringId !== offeringId || draft.state !== 'DRAFT'
      || !Number.isSafeInteger(draft.revision) || draft.revision < 0 || !draft.content?.attributes
      || typeof draft.schemaRef?.id !== 'string' || !/^[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,127}$/.test(draft.schemaRef.id)
      || !Number.isSafeInteger(draft.schemaRef.version) || saved.length > 32768) return failure(409)
    if (!independent(draft.makerId, principal, context)) return failure(403)
    const [schema, approvals] = await Promise.all([
      catalog('getProductTypeVersionV2', { pathParameters: draft.schemaRef }),
      catalog('listRevisionApprovalsV2', { pathParameters }),
    ])
    const policy = schema?.approvalPolicy
    if (!policy || schema.id !== draft.schemaRef.id || schema.version !== draft.schemaRef.version
      || !policy.roles.some(item => item.code === role) || (policy.requireEffectiveFrom && !draft.effectiveFrom)
      || !Array.isArray(approvals) || approvals.some(item => item.role === role)) return failure(409)
    return Response.json({
      maker: draft.makerId, status: draft.state, version: draft.revision, role, policy, approvals, saved,
      consequence: 'Records one role against this revision digest. Publication is a separate operation.',
    })
  }
  return {
    name, permission, path: '/product-studio', effect: 'decide',
    description: 'Prepare independent ' + role + ' approval of an exact saved product revision.',
    fields: {
      offeringId: { ...uuid, description: 'Offering UUID' }, revisionId: { ...uuid, description: 'Draft revision UUID' },
      reason: { type: 'string', required: true, minLength: 1, maxLength: 4096, description: 'Approval rationale' },
    },
    review,
    execute: async (args, context) => {
      const evidence = await review(args, context)
      if (!evidence.ok || !await confirmed(evidence, context) || context.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
      const upstream = await service('product-catalog', context, permission)
      if (!upstream) return failure(403)
      const version = context.reviewed?.version
      const receipt = await createCatalogV2Client(upstream)('approveRevisionV2', {
        pathParameters: { offeringId: String(args.offeringId), revisionId: String(args.revisionId), role },
        headers: { 'If-Match': '"' + version + '"' }, body: { reason: String(args.reason).trim() },
      })
      if (receipt?.role !== role || !receipt.digest || !Number.isFinite(Date.parse(receipt.approvedAt))) return failure(502)
      return Response.json({ id: args.revisionId, version, role, digest: receipt.digest })
    },
  }
}

// Only explicit service-bound actions with the shared PendingApproval contract.
// A human sees the complete service summary. PATCH records a single disposition,
// never a retry of the maker's command or a customer payment authorization.
export type ApprovedQueueKey = 'sanctions-service' | 'notification-service' | 'communication-service' | 'party-service'

interface Queue {
  name: string
  path: string
  permission: Permission
  key: ApprovedQueueKey
  domain: string
  collection: string
  action: string
}

const envelope = z.object({
  id: z.uuid(), action: z.string(), domain: z.string(), status: z.string(),
  makerId: z.string().trim().min(1), makerActorKind: z.enum(['HUMAN', 'AI_AGENT', 'SERVICE_ACCOUNT']),
  resourceId: z.string().nullable(), createdAt: z.iso.datetime({ offset: true }), decidedBy: z.string().nullable(),
  summary: z.string().min(1).max(8192), decidedAt: z.string().nullish(),
  expiresAt: z.iso.datetime({ offset: true }).nullish(), expired: z.boolean().optional(),
})

// ApprovalRequestBindings renders the method and redacted canonical arguments.
// Never accept an incidental ID in the maker's free-text review note as a binding.
const screeningArgs = z.strictObject({
  cmd: z.strictObject({
    checkId: recordId, newStatus: z.enum(['CLEAR', 'POTENTIAL_HIT', 'HIT', 'WHITELISTED', 'ESCALATED']),
    note: z.string().trim().min(1),
  }),
})

function boundScreening({ resourceId, summary }: z.infer<typeof envelope>) {
  if (!resourceId || summary.includes('***')) return false
  const prefix = /^action=sanctions\.clear endpoint=SanctionsResource(?:V3)?#review resource=([a-fA-F0-9-]+) args=/.exec(summary)
  if (!prefix || prefix[1] !== resourceId) return false
  try {
    const argumentsValue = screeningArgs.safeParse(JSON.parse(summary.slice(prefix[0].length)))
    return argumentsValue.success && argumentsValue.data.cmd.checkId === resourceId
  } catch {
    return false
  }
}

function governedQueue(policy: Queue): OperatorAction {
  const base = '/api/v1/' + policy.collection + '/approvals'
  const review = async ({ id }: Input, context: ActionContext) => {
    if (!recordId.safeParse(id).success) return failure(400)
    const principal = await checker(context)
    const upstream = await service(policy.key, context, policy.permission)
    if (!principal || !upstream) return failure(403)
    if (policy.domain === 'party' && !context.roles.includes(ROLES.ADMIN) && !context.roles.includes(ROLES.OPERATOR)) return failure(403)
    const response = await upstream.fetcher(upstream.baseUrl + base + '?limit=200')
    if (!response.ok) return failure(response.status)
    const raw = await response.json().catch(() => null)
    if (!Array.isArray(raw)) return failure(502)
    const matches = raw.filter(item => item?.id === id)
    if (matches.length !== 1) return failure(409)
    const parsed = envelope.safeParse(matches[0])
    if (!parsed.success) return failure(409)
    const item = parsed.data
    if (item.action !== policy.action || item.domain !== policy.domain || item.status !== 'PENDING'
      || item.decidedBy !== null || item.decidedAt || item.expired || (item.expiresAt != null && !(Date.parse(item.expiresAt) > Date.now()))
      || !item.summary.trim() || (item.summary.length >= 1024 && item.summary.endsWith('…'))) return failure(409)
    const riskClass = classifyApprovalRisk(item.domain, item.action)
    // Sanctions is a gated screening clearance. Only the checker disposition
    // under the stepped-up staff session is in scope. Require an exact check
    // reference, the service's complete bound evidence and a single human review.
    // The maker's retry and any separately signed payment stay outside this flow.
    if (item.action === 'sanctions.clear') {
      if (!boundScreening(item)) return failure(409)
    } else if (riskClass === 'MONEY_PATH') return failure(409)
    if (!independent(item.makerId, principal, context)) return failure(403)
    return Response.json({
      ...item, maker: item.makerId, version: item.createdAt, riskClass,
      checkerOnly: true, retryByMaker: true,
      consequence: 'Records one disposition on the service-bound request. The maker must retry independently.',
    })
  }
  return {
    name: policy.name, permission: policy.permission, path: policy.path, effect: 'decide',
    allowed: policy.domain === 'party' ? roles => roles.includes(ROLES.ADMIN) || roles.includes(ROLES.OPERATOR) : undefined,
    description: 'Prepare independent review of a pending ' + policy.action + ' instruction with complete binding evidence.',
    fields: {
      id: uuid, approve: { type: 'boolean', required: true, description: 'Disposition for independent human review' },
    },
    review,
    execute: async (args, context) => {
      const { id, approve } = args
      if (typeof approve !== 'boolean') return failure(400)
      const evidence = await review(args, context)
      if (!evidence.ok || !await confirmed(evidence, context) || context.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
      const upstream = await service(policy.key, context, policy.permission)
      if (!upstream) return failure(403)
      const response = await upstream.fetcher(upstream.baseUrl + base + '/' + id, {
        method: 'PATCH', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ approve }),
      })
      if (!response.ok) return failure(response.status)
      const result = envelope.safeParse(await response.json().catch(() => null))
      const { maker, version, summary } = await evidence.json()
      if (!result.success || result.data.id !== id || result.data.domain !== policy.domain
        || result.data.action !== policy.action || result.data.makerId !== maker || result.data.createdAt !== version
        || result.data.summary !== summary || result.data.resourceId !== context.reviewed?.resourceId
        || result.data.makerActorKind !== context.reviewed?.makerActorKind || result.data.status !== (approve ? 'APPROVED' : 'REJECTED')
        || result.data.decidedBy !== await checker(context)) return failure(502)
      return Response.json({ id, domain: policy.domain, status: result.data.status, executed: false })
    },
  }
}

export const businessApprovals: OperatorAction[] = [
  governedQueue({
    name: 'admin.approvals.sanctionsReview', permission: 'sanctions:review', path: '/sanctions',
    key: 'sanctions-service', domain: 'sanctions', collection: 'sanctions', action: 'sanctions.clear',
  }),
  governedQueue({
    name: 'admin.approvals.messageDecision', permission: 'opsmessage:approve', path: '/notifications',
    key: 'notification-service', domain: 'notification', collection: 'notifications', action: 'opsmessage.compose',
  }),
  governedQueue({
    name: 'admin.approvals.styleDecision', permission: 'communication:style:decide', path: '/approvals/communication',
    key: 'communication-service', domain: 'communication', collection: 'communications', action: 'commstyle.publish',
  }),
  governedQueue({
    name: 'admin.approvals.mergeDecision', permission: 'parties:edit', path: '/approvals',
    key: 'party-service', domain: 'party', collection: 'parties', action: 'party.merge',
  }),
  {
    name: 'admin.approvals.invoiceApproval', path: '/factoring', effect: 'decide', permission: 'factoring:approve',
    description: 'Check a separately verified invoice against live factoring limits and prepare financing approval.',
    fields: { id: uuid }, review: invoiceReview, execute: invoiceApprove,
  },
  revisionApproval('LEGAL_COUNSEL', 'admin.approvals.revisionLegalApproval'),
  revisionApproval('PRODUCT_OWNER', 'admin.approvals.revisionOwnerApproval'),
]
