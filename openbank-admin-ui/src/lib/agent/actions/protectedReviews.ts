// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { createHash } from 'node:crypto'
import { z } from 'zod'
import { hasPermission } from '@/lib/auth/roles'
import { principalNameFromToken } from '@/lib/auth/principal'
import { protectedAccountHandler } from '@/lib/legal/protectedAccountHandler'
import { protectedRequestSchema, type ProtectedRequest } from '@/lib/legal/types'
import { protectedActions } from '@/lib/legal/ui'
import { confirmed, failure } from './checker'
import { independent, withStaff } from './staff'
import { formRequest } from './formRequest'
import type { ActionContext, ActionField, OperatorAction } from './contract'

const requestId: ActionField = { type: 'string', required: true, format: 'uuid', description: 'Protected-account request UUID' }
const approve: ActionField = { type: 'boolean', required: true, description: 'Proposed disposition for human confirmation' }
const permission = 'legal:approve'
const path = '/legal-process/protected-accounts'
const api = '/api/legal-protected-accounts/'
type Step = 'proposal/approve' | 'proposal/reject' | 'withdrawal/confirm' | 'withdrawal/decline'

async function load(id: string, context: ActionContext, step?: Step, reason?: string) {
  const segments = step ? [id, ...step.split('/')] : [id]
  const request = formRequest(context, api + segments.join('/'), step ? 'POST' : 'GET', reason ? { reason } : undefined)
  const result = await protectedAccountHandler(request, { params: Promise.resolve({ segments }) })
  if (!result.ok) return failure(result.status)
  const parsed = protectedRequestSchema.safeParse(await result.json().catch(() => null))
  if (!parsed.success || parsed.data.id !== id) return failure(502)
  return parsed.data
}

// An independent withdrawal checker also cannot be the proposer or recorder.
// An initial withdrawal can precede both court notice and opening proposal.
function review(step: Step, record: ProtectedRequest, context: ActionContext, token: string) {
  const withdrawal = step.startsWith('withdrawal/')
  const roles = protectedActions(record, { id: context.userId }, permission => hasPermission(context.roles, permission))
  if (!roles.includes(step) || record.approvedBy || record.accountId) return failure(409)
  const { proposedBy, courtNoticeRecordedBy, withdrawalRequestedBy } = record
  const participants = [proposedBy, courtNoticeRecordedBy]
  if (withdrawal) participants.push(withdrawalRequestedBy)
  if (participants.some(actor => actor != null && !independent(actor, token, context))) return failure(403)
  const maker = withdrawal ? withdrawalRequestedBy : proposedBy
  if (!maker?.trim() || (record.status === 'PENDING_APPROVAL' && (!proposedBy?.trim() || !courtNoticeRecordedBy?.trim()
    || proposedBy.trim().toLowerCase() === courtNoticeRecordedBy.trim().toLowerCase()))) return failure(409)
  // The human retypes the exact service reference after consulting the document.
  // Never obtain it from tool arguments, trim it into another identifier, or
  // accept invisible controls that the human could not reliably inspect.
  const evidenceReference = withdrawal ? record.withdrawalDocumentReference : record.courtNoticeReference
  if (typeof evidenceReference !== 'string' || !evidenceReference || evidenceReference.length > 128
    || evidenceReference !== evidenceReference.trim() || /[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(evidenceReference)) return failure(409)
  if (!withdrawal && (record.courtNoticeVerification !== 'VERIFIED'
    || !record.courtNoticeSourceMessageId?.trim() || !record.courtNoticeReceivedOn)) return failure(409)
  if (withdrawal && (typeof record.withdrawalReason !== 'string' || !record.withdrawalReason.trim())) return failure(409)

  // Bind even masked evidence and opaque service fields. Staff review the source
  // document in the legal cockpit. The decision receipt contains only the outcome.
  const revision = createHash('sha256').update(JSON.stringify(record)).digest('hex')
  return Response.json({
    id: record.id, status: record.status, maker, revision, step, proposedBy, courtNoticeRecordedBy,
    requestedOn: record.requestedOn, operationalDueBy: record.operationalDueBy,
    courtNoticeVerification: record.courtNoticeVerification, withdrawalPending: record.withdrawalPending,
    evidenceReference,
    evidenceDate: record.courtNoticeReceivedOn, href: path, requiresDocumentReview: true,
    consequence: {
      'proposal/approve': 'Authorizes establishment of the protected account. Check the original verified court notice.',
      'proposal/reject': 'Returns the request to the officer and records your reason.',
      'withdrawal/confirm': 'Withdraws the request. Check the signed debtor document before confirming.',
      'withdrawal/decline': 'Declines the withdrawal. The protected-account request continues.',
    }[step],
  })
}

function dispositionConfirmed(step: Step, row: ProtectedRequest, status: unknown, principal: string, reason?: string) {
  if (row.withdrawalPending) return false
  switch (step) {
    case 'proposal/approve':
      return row.approvedBy === principal && (row.status === 'OPENING' || (row.status === 'ESTABLISHED' && !!row.accountId))
    case 'proposal/reject':
      return row.status === 'READY' && !row.proposedBy && row.lastRejectionBy === principal && row.lastRejectionReason === reason
    case 'withdrawal/confirm':
      return row.status === 'WITHDRAWN' && row.withdrawalConfirmedBy === principal
    case 'withdrawal/decline':
      return row.status === status && !row.withdrawalRequestedBy
  }
}

function protectedDecision(withdrawal: boolean) {
  const step = (approve: boolean): Step => withdrawal
    ? approve ? 'withdrawal/confirm' : 'withdrawal/decline'
    : approve ? 'proposal/approve' : 'proposal/reject'
  const preview = withStaff(permission, async (args, context, token) => {
    const { requestId, approve } = args
    if (typeof requestId !== 'string' || !z.uuid().safeParse(requestId).success || typeof approve !== 'boolean'
      || !principalNameFromToken(token)?.trim()) return failure(403)
    const row = await load(requestId, context)
    if (row instanceof Response) return row
    return review(step(approve), row, context, token)
  })
  return {
    path, permission, effect: 'decide', retypeEvidence: 'evidenceReference', review: preview,
    execute: withStaff(permission, async (args, context, token) => {
      const evidence = await preview(args, context)
      if (!evidence.ok || !await confirmed(evidence, context) || context.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
      const target = step(args.approve === true)
      const principal = principalNameFromToken(token)?.trim()
      if (!principal) return failure(403)
      const reason = typeof args.reason === 'string' ? args.reason.trim() : undefined
      if (target === 'proposal/reject' ? !reason : args.reason !== undefined) return failure(400)
      const row = await load(String(args.requestId), context, target, reason)
      if (row instanceof Response) return row
      if (!dispositionConfirmed(target, row, context.reviewed?.status, principal, reason)) return failure(502)
      return Response.json({ id: row.id, status: row.status, withdrawalPending: row.withdrawalPending })
    }),
  } as const
}

export const protectedReviews: OperatorAction[] = [
  {
    ...protectedDecision(false), name: 'admin.approvals.protectedDecision',
    description: 'Review a proposed protected-account opening after independent verification of the court evidence.',
    fields: {
      requestId, approve,
      reason: { type: 'string', minLength: 1, maxLength: 500, description: 'Mandatory on rejection only. Exclude personal data.' },
    },
    validate: args => args.approve ? args.reason === undefined : typeof args.reason === 'string' && !!args.reason.trim(),
  },
  {
    ...protectedDecision(true), name: 'admin.approvals.withdrawalDecision',
    description: 'Confirm or decline an independently recorded signed protected-account withdrawal.',
    fields: { requestId, approve },
  },
]
