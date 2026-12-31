// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { NextRequest } from 'next/server'
import { auth } from '@/auth'
import { z } from 'zod'
import { serverSvcUrl } from '@/lib/services/bff'
import { parseProposal, parseReport } from '@/lib/aml/fourEyes'
import { pendingApprovals as pending } from '@/lib/approvals/pendingUpstream'
import { pendingProposals as proposals, recordProposalDecision as recordDecision } from '@/lib/agent/proposalsUpstream'
import { checker, confirmed, independent, failure } from './checker'
import { amlRegister } from './amlRegister'
import { identityActions } from './identity'
import { delegationEvidence } from './delegationEvidence'
import { bankingActions } from './banking'
import { campaignForms } from './campaignForms'
import { audienceDecision, audienceKey } from './audienceReviews'
import { ledgerReviews } from './ledgerReviews'
import { protectedReviews } from './protectedReviews'
import { checkedQueue, pendingDecisions } from './pendingDecisions'
import { treasuryDecision } from './treasuryReviews'
import { delegationDecision, delegationDecisionEnabled } from './delegationDecision'
import { paymentForms } from './paymentForms'
import { businessApprovals } from './businessApprovals'
import { ROLES, pathAllowedByRoles, hasPermission } from '@/lib/auth/roles'
import {
  APPROVAL_DOMAINS, parseAgentProposalList, parseApprovalInbox, type ApprovalInboxItem,
} from '@/lib/approvals/evidence'
import {
  OPERATOR_APPROVAL_DOMAINS, approvalTarget, isApprovalId, operatorApprovalSchema,
} from '@/lib/approvals/operator'
import { forwardOperatorApproval } from '@/lib/approvals/operatorUpstream'
import { approvalWorkbenchHref } from '@/lib/approvals/triage'
import type { ActionContext, ActionField, OperatorAction } from './contract'

type Input = Record<string, unknown>
const id: ActionField = { type: 'string', required: true, format: 'uuid', description: 'Immutable request UUID' }
const inboxId: ActionField = {
  type: 'string', required: true, minLength: 3, maxLength: 139, description: 'Pending approval UUID or audience name@version',
}
function validReference({ domain, id }: { domain?: unknown, id?: unknown }) {
  return domain === 'audience' ? !!audienceKey(id) : typeof id === 'string' && isApprovalId(id)
}

const domain: ActionField = { type: 'string', required: true, enum: APPROVAL_DOMAINS, description: 'Approval source' }
const operatorDomain: ActionField = { ...domain, enum: OPERATOR_APPROVAL_DOMAINS }
const approve: ActionField = { type: 'boolean', required: true, description: 'Requested disposition for independent review' }

function workbench(item: ApprovalInboxItem, roles: string[]) {
  // A list projection can contain a domain-local external key. Never interpolate
  // an untrusted key into a destination. Preserve the existing queue as fallback.
  const link = item.domain !== 'agent' && validReference(item) ? approvalWorkbenchHref({ ...item, domain: item.domain }) : null
  return link && pathAllowedByRoles(link.split(/[?#]/)[0], roles) ? link : '/approvals'
}

async function inbox(args: Input, context: ActionContext) {
  const response = await pending()
  if (!response.ok) return failure(response.status)
  const result = parseApprovalInbox(await response.json().catch(() => null))
  if (!result) return failure(502)
  const selected = result.items.filter(item => (!args.domain || item.domain === args.domain)
    && result.sources[item.domain] === 'ok' && (!args.riskClass || args.riskClass === item.riskClass))
  const offset = Number(args.offset ?? 0)
  const limit = Number(args.limit ?? 20)
  const items = selected.slice(offset, offset + limit).map(item => ({
    id: item.id, domain: item.domain, riskClass: item.riskClass, makerActorKind: item.makerActorKind,
    proposedAt: item.proposedAt, href: workbench(item, context.roles),
  }))
  const next = offset + items.length
  return Response.json({
    sources: result.sources, items, nextOffset: next < selected.length ? next : null,
    scope: 'Bounded snapshot. Only successful sources contribute. Refresh on each human review.',
  })
}

// Only a service-owned reference from a fresh queue is portable. Resolve the
// exact typed action against the dispatcher's domain and role checks. A link
// grants no authority: disposition starts a new evidence-bound human review.
function dispositions(item: ApprovalInboxItem, roles: string[], delegationEnabled: boolean) {
  const links: { name: string, fields: Record<string, string>, binding: string }[] = []
  function add(name: string, fields: Record<string, string>, binding: string) {
    const tool = [approvalActions, identityActions, bankingActions, campaignForms, paymentForms]
      .flat().find(candidate => candidate.name === name)
    if (!tool || !tool.review || tool.effect !== 'decide'
      || (!roles.includes(ROLES.ADMIN) && !roles.includes(ROLES.OPERATOR)) || roles.includes(ROLES.DEMO)
      || !hasPermission(roles, 'agent:view') || !hasPermission(roles, 'agent:execute')
      || !hasPermission(roles, tool.permission) || !pathAllowedByRoles(tool.path, roles)
      || (tool.allowed && !tool.allowed(roles))) return
    links.push({ name, fields, binding })
  }
  const { id, domain, action } = item
  const queue = checkedQueue(domain, action)
  if (queue) {
    add(queue.name, { id }, 'Complete service evidence, exact request fingerprint and independent staff vote. Execution remains with the maker.')
  } else if (domain === 'treasury' && action.startsWith('treasury.')) {
    add(treasuryDecision.name, { id }, 'Pending deal, native maker/submitter and unchanged terms and revision.')
  } else if (domain === 'delegation' && delegationEnabled
    && ['delegation.suspend', 'delegation.reinstate', 'delegation.revoke'].includes(action)) {
    add(delegationDecision.name, { approvalId: id }, 'Exact proposal, independent staff and expected lifecycle revision checked under lock.')
  } else if (domain === 'account' && item.resourceId && isApprovalId(item.resourceId)
    && ['operator.account.freeze', 'operator.account.unfreeze', 'operator.account.close'].includes(action)) {
    const name = 'admin.form.' + action.slice('operator.'.length) + '.decide'
    add(name, { approvalId: id, accountId: item.resourceId }, 'Recheck the original lifecycle command against its exact account revision.')
  } else if (domain === 'domestic-payment' && action === 'operator.domestic-payment.create') {
    add('admin.approvals.paymentDomesticDecision', { approvalId: id }, 'Compare the full original order and vote. Transaction signing remains outstanding.')
  } else if (domain === 'sepa-payment' && action === 'operator.sepaPayment.create') {
    add('admin.approvals.paymentSepaDecision', { approvalId: id }, 'Verify the exact SEPA proposal under an independent identity. No release.')
  } else if ((domain === 'settlement' && action === 'settlement.create')
    || (domain === 'sca' && ['device.enroll', 'device.revoke', 'scaChallenge.consume'].includes(action))) {
    add('admin.approvals.operatorDecision', { domain, id }, 'Service-bound target, maker, status, expiry and immutable request')
  } else if (domain === 'campaign' && action === 'campaign.activate') {
    add('admin.form.campaign.activate', { campaignId: id }, 'Exact campaign revision and delivery plan with independent activation')
  } else if (domain === 'compliance-pack' && action === 'lending.compliancePack.activate') {
    add('admin.form.lending.compliance.decide', { id }, 'Compiled proposal with independently verified content hash and decision reason')
  } else if (domain === 'audience' && action === 'campaign.audience.approve' && audienceKey(id)) {
    add('admin.approvals.audienceDecision', { id }, 'Exact immutable segment name, version and complete audience rules')
  } else if (domain === 'agent') {
    add('admin.approvals.agentDecision', { id }, 'Exact pending proposal, independent reviewer and audit reason')
  } else if (domain === 'ledger-backfill' && action === 'lending.ledgerBackfill.decide') {
    add('admin.approvals.ledgerDecision', { id }, 'Pending proposal, plan digest and current read-only GL tie-out')
  } else if (domain === 'communication' && (action === 'commstyle.publish' || action === 'commstyle.retire')) {
    add('admin.approvals.communicationDecide', { approvalId: id }, 'Exact saved communication style and pending publication binding')
  } else if (domain === 'notification' && action === 'opsmessage.compose') {
    add('admin.approvals.messageDecision', { id }, 'Bound message request and independent checker')
  } else if (domain === 'party' && action === 'party.merge') {
    add('admin.approvals.mergeDecision', { id }, 'Immutable source and destination party binding')
  } else if (domain === 'identity-case' && action === 'identity.case.secondApproval') {
    add('admin.approvals.identityConfirm', { caseId: id }, 'First vote timestamp, matching verdict and candidate, independently checked evidence')
  } else if (domain === 'sanctions' && action === 'sanctions.clear') {
    add('admin.approvals.sanctionsReview', { id }, 'Exact screening ID, bound clearance instruction and independent human checker')
  }
  return links
}

async function liveDelegationChecker(context: ActionContext) {
  if (!hasPermission(context.roles, 'delegations:lifecycle:decide')) return false
  const user = (await auth())?.user
  return !!user?.accessToken && user.id === context.userId && !user.error
    && delegationDecisionEnabled(user.accessToken, context.signal)
}

async function nativeReview({ id, domain }: Input, context: ActionContext) {
  if (!validReference({ domain, id }) || !domain || !APPROVAL_DOMAINS.some(value => value === domain)) return failure(400)
  const principal = await checker(context)
  if (!principal) return failure(403)
  const response = await pending()
  if (!response.ok) return failure(response.status)
  const result = parseApprovalInbox(await response.json().catch(() => null))
  if (!result) return failure(502)
  const matches = result.items.filter(item => item.id === id && item.domain === domain)
  if (matches.length !== 1 || result.sources[matches[0].domain] !== 'ok') return failure(409)
  const item = matches[0]
  if (!independent(item.maker, principal, context)) return failure(403)
  const detail = item.domain === 'delegation' ? await delegationEvidence(item, context, principal) : null
  if (detail && !detail.ok) return detail
  const lifecycle = detail ? await detail.json() : null
  const canReview = lifecycle?.makerVerified === true && lifecycle.expectedLifecycleRevision !== null
    && await liveDelegationChecker(context)
  const decisions = dispositions(item, context.roles, canReview)
  return Response.json({
    ...(lifecycle && { lifecycle: { ...lifecycle, readOnly: !decisions.length } }),
    ...(item.domain === 'account' && item.action.startsWith('operator.account.') && item.resourceId && isApprovalId(item.resourceId) && { resourceId: item.resourceId }),
    id, domain: item.domain, status: 'PENDING', makerActorKind: item.makerActorKind,
    version: item.proposedAt, riskClass: item.riskClass, href: workbench(item, context.roles),
    decisions,
  })
}

async function operatorRecord(args: Input) {
  const { domain, id } = args
  if ((domain !== 'settlement' && domain !== 'sca') || typeof id !== 'string' || !isApprovalId(id)) return null
  const response = await forwardOperatorApproval(domain, id)
  if (!response.ok) return null
  const parsed = operatorApprovalSchema.safeParse(await response.json().catch(() => null))
  return parsed.success && parsed.data.id === id ? { domain, record: parsed.data } as const : null
}

async function operatorReview(args: Input, context: ActionContext) {
  const request = await operatorRecord(args)
  if (!request) return failure(409)
  const { domain, record } = request
  const target = approvalTarget(domain, record)
  if (!target || !record.createdAt || !Number.isFinite(Date.parse(record.createdAt))
    || record.status !== 'PENDING' || record.expired || record.decidedBy || record.decidedAt
    || (record.expiresAt != null && !(Date.parse(record.expiresAt) > Date.now()))) return failure(409)
  if (!independent(record.makerId, await checker(context), context)) return failure(403)
  // The target summary is the service's own redacted request binding. Only the
  // authenticated human panel may display this evidence (ADR-0224 D3).
  return Response.json({
    id: record.id, domain, action: record.action, status: record.status, maker: record.makerId,
    target, version: record.createdAt, expiresAt: record.expiresAt ?? null,
    consequence: 'Records one disposition. The maker must resubmit the identical operation separately.',
  })
}

async function operatorDecision(args: Input, context: ActionContext) {
  const { id, domain, approve } = args
  if (typeof id !== 'string' || !isApprovalId(id) || (domain !== 'sca' && domain !== 'settlement') || typeof approve !== 'boolean') return failure(400)
  const evidence = await operatorReview(args, context)
  if (!evidence.ok || !await confirmed(evidence, context) || context.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
  const response = await forwardOperatorApproval(domain, id, approve, context.requestId)
  if (!response.ok) return failure(response.status)
  const result = operatorApprovalSchema.safeParse(await response.json().catch(() => null))
  if (!result.success || result.data.id !== id || result.data.status !== (approve ? 'APPROVED' : 'REJECTED')
    || result.data.decidedBy !== await checker(context)) return failure(502)
  return Response.json({ domain, id, status: result.data.status, executed: false })
}

async function agentReview(args: Input, context: ActionContext) {
  const { id, reason } = args
  if (typeof id !== 'string' || !isApprovalId(id) || typeof reason !== 'string' || !reason.trim()) return failure(400)
  const response = await proposals(new NextRequest(new URL('/api/agent/proposals?state=pending', context.request.url)))
  if (!response.ok) return failure(response.status)
  const rows = parseAgentProposalList(await response.json().catch(() => null))
  const record = rows?.find(row => row.id === id)
  if (!record || record.state !== 'PROPOSED' || record.decidedBy || record.decidedAt) return failure(409)
  if (!independent(record.proposedBy, await checker(context), context)) return failure(403)
  return Response.json({
    id, maker: record.proposedBy, status: record.state, version: record.proposedAt,
    title: record.title, rationale: record.rationale, suggestedAction: record.suggestedAction,
    modelId: record.modelId, charterKnown: record.agent?.charterKnown === true,
    consequence: 'Human sign-off only. The agent cannot execute the proposal.',
  })
}

async function agentDecision(args: Input, context: ActionContext) {
  const { id, reason, approve } = args
  if (typeof approve !== 'boolean' || typeof reason !== 'string' || !reason.trim()) return failure(400)
  const evidence = await agentReview(args, context)
  if (!evidence.ok || !await confirmed(evidence, context) || context.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
  const response = await recordDecision(new NextRequest(new URL('/api/agent/proposals', context.request.url), {
    method: 'POST', headers: { 'Content-Type': 'application/json', 'Idempotency-Key': context.requestId },
    body: JSON.stringify({ proposalId: id, approve, reason: reason.trim() }), signal: context.signal,
  }))
  if (!response.ok) return failure(response.status)
  const [record] = parseAgentProposalList([await response.json().catch(() => null)]) ?? []
  if (!record || record.id !== id || record.state !== (approve ? 'APPROVED' : 'REJECTED')
    || record.decidedBy !== await checker(context)) return failure(502)
  return Response.json({ id, state: record.state, executed: false })
}

// Keep AML evidence, particularly STR text, confined to the human review panel.
// Never return it from a read action or a decision receipt.
async function aml(context: ActionContext, suffix: string, method: 'GET' | 'POST', body?: Input) {
  const user = (await auth())?.user
  if (user?.error || !user?.accessToken || user.id !== context.userId || !user.roles?.includes(ROLES.COMPLIANCE)) return failure(403)
  const headers = new Headers({ Authorization: `Bearer ${user.accessToken}` })
  if (method === 'POST') headers.set('Idempotency-Key', context.requestId)
  if (body) headers.set('Content-Type', 'application/json')
  const url = serverSvcUrl('aml-service', 'aml', 8117, '/api/v1/aml/' + suffix)
  return fetch(url, {
    method, headers, body: JSON.stringify(body), signal: AbortSignal.any([context.signal, AbortSignal.timeout(8000)]),
    redirect: 'error', cache: 'no-store',
  })
}

const proposalsPath = 'monitoring/disposition-proposals'
async function amlReview(args: Input, context: ActionContext) {
  const { id, reason, approve } = args
  if (typeof id !== 'string' || !isApprovalId(id) || typeof approve !== 'boolean'
    || typeof reason !== 'string' || reason.trim().length < 10) return failure(400)
  const principal = await checker(context)
  if (!principal || !context.roles.includes(ROLES.COMPLIANCE)) return failure(403)
  const response = await aml(context, proposalsPath + '?limit=200', 'GET')
  if (!response.ok) return failure(response.status)
  const raw = await response.json().catch(() => null)
  if (!Array.isArray(raw)) return failure(502)
  const matching = raw.filter(row => row?.proposalId === id)
  const proposal = matching.length === 1 ? parseProposal(matching[0]) : null
  if (!proposal || !isApprovalId(proposal.caseId) || !Number.isFinite(Date.parse(proposal.proposedAt))
    || !['CLEAR', 'REPORT'].includes(proposal.disposition) || proposal.state !== 'PROPOSED'
    || proposal.decidedAt || proposal.decidedBy) return failure(409)
  if (!independent(proposal.proposedBy, principal, context)) return failure(403)
  return Response.json({
    maker: proposal.proposedBy, version: proposal.proposedAt, ...proposal,
    consequence: 'Approval applies the proposed case disposition immediately. Rejection records the audit reason.',
  })
}

async function amlDecision(args: Input, context: ActionContext) {
  const evidence = await amlReview(args, context)
  if (!evidence.ok || !await confirmed(evidence, context) || context.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
  const { id, approve, reason } = args
  const response = await aml(context, `${proposalsPath}/${id}/decision`, 'POST', { approve, reason: String(reason).trim() })
  if (!response.ok) return failure(response.status)
  const row = parseProposal(await response.json().catch(() => null))
  if (!row || row.proposalId !== id || row.state !== (approve ? 'EXECUTED' : 'REJECTED')
    || row.decidedBy !== await checker(context)) return failure(502)
  return Response.json({ id, state: row.state })
}

const reportEvidence = z.object({
  caseIds: z.array(z.uuid()),
  movements: z.array(z.object({ journalEntryId: z.uuid(), accountId: z.uuid(), currency: z.string().min(1) })),
})

async function reportReview({ id }: Input, context: ActionContext) {
  if (typeof id !== 'string' || !isApprovalId(id)) return failure(400)
  const principal = await checker(context)
  if (!principal || !context.roles.includes(ROLES.COMPLIANCE)) return failure(403)
  const response = await aml(context, `reports/${id}`, 'GET')
  if (!response.ok) return failure(response.status)
  const raw = await response.json().catch(() => null)
  const draft = parseReport(raw)
  const binding = reportEvidence.safeParse(raw)
  if (!draft || !binding.success || draft.reportId !== id || draft.state !== 'DRAFT'
    || !isApprovalId(draft.partyId) || !Number.isFinite(Date.parse(draft.updatedAt))
    || draft.approvedAt || draft.approvedBy || draft.filedAt || draft.withdrawnAt) return failure(409)
  if (!independent(draft.draftedBy, principal, context)) return failure(403)
  return Response.json({
    id, maker: draft.draftedBy, version: draft.updatedAt, status: draft.state, partyId: draft.partyId,
    narrative: draft.narrative, ...binding.data, consequence: 'Approves the draft for separate filing.',
  })
}

async function reportApproval(args: Input, context: ActionContext) {
  const evidence = await reportReview(args, context)
  if (!evidence.ok || !await confirmed(evidence, context) || context.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
  const response = await aml(context, `reports/${args.id}/approval`, 'POST')
  if (!response.ok) return failure(response.status)
  const row = parseReport(await response.json().catch(() => null))
  if (!row || row.reportId !== args.id || row.state !== 'APPROVED' || row.approvedBy !== await checker(context)) return failure(502)
  return Response.json({ id: row.reportId, state: row.state })
}

const compliance = (roles: string[]) => roles.includes(ROLES.COMPLIANCE)

export const approvalActions: OperatorAction[] = [
  ...pendingDecisions, treasuryDecision, delegationDecision,
  ...amlRegister, ...businessApprovals, ...protectedReviews, ...ledgerReviews, audienceDecision,
  {
    name: 'admin.approvals.nativeReview', path: '/approvals', effect: 'read', permission: 'approvals:view',
    description: 'Resolve one fresh pending case and its permitted typed disposition. Each write requires a separate human review.',
    fields: { domain, id: inboxId }, validate: validReference, execute: nativeReview,
  },
  {
    name: 'admin.approvals.inbox', path: '/approvals', effect: 'read', permission: 'approvals:view',
    description: 'Browse pending items across all governed domains. Missing sources are indicated separately.',
    fields: {
      domain: { ...domain, required: false },
      riskClass: { type: 'string', enum: ['MONEY_PATH', 'DESTRUCTIVE', 'OPERATIONAL'], description: 'Approval risk class' },
      offset: { type: 'integer', minimum: 0, maximum: 10000, description: 'Offset in the current snapshot' },
      limit: { type: 'integer', minimum: 1, maximum: 50, description: 'Maximum number of returned cases' },
    },
    execute: inbox,
  },
  {
    name: 'admin.approvals.operatorStatus', path: '/approvals', effect: 'read', permission: 'operator-approvals:decide',
    description: 'Inspect the authoritative SCA or settlement approval status without disclosing instruction details.',
    fields: { domain: operatorDomain, id },
    execute: async args => {
      const row = await operatorRecord(args)
      if (!row) return failure(409)
      return Response.json({ domain: row.domain, id: row.record.id, status: row.record.status, expired: row.record.expired })
    },
  },
  {
    name: 'admin.approvals.operatorDecision', path: '/approvals', effect: 'decide', permission: 'operator-approvals:decide',
    description: 'Prepare independent human review of a bound SCA or settlement request. The maker retries separately.',
    fields: { domain: operatorDomain, id, approve },
    review: operatorReview, execute: operatorDecision,
  },
  {
    name: 'admin.approvals.agentDecision', path: '/approvals', effect: 'decide', permission: 'agent:decide',
    description: 'Prepare a governed human decision on an existing agent proposal. Records sign-off only.',
    fields: { id, approve, reason: { type: 'string', required: true, minLength: 1, maxLength: 1000, description: 'Required audit reason' } },
    review: agentReview, execute: agentDecision,
  },
  {
    name: 'admin.approvals.amlDecision', path: '/aml', effect: 'decide', permission: 'compliance:view', allowed: compliance,
    description: 'Prepare independent compliance review of a pending monitoring proposal. Approval closes the case.',
    fields: { id, approve, reason: { type: 'string', required: true, minLength: 10, maxLength: 1000, description: 'Reason for decision' } },
    review: amlReview, execute: amlDecision,
  },
  {
    name: 'admin.approvals.strApproval', path: '/aml', effect: 'decide', permission: 'compliance:view', allowed: compliance,
    description: 'Prepare independent human approval of a suspicious transaction report draft for separate filing.',
    fields: { id }, review: reportReview, execute: reportApproval,
  },
]
