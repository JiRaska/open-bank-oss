// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { createHash } from 'node:crypto'
import { formRequest } from './formRequest'
import { withStaff } from './staff'
import { confirmed } from './checker'
import { regulatoryForms } from './regulatoryForms'
import { assignmentActions } from './caseAccess'
import { paymentForms } from './paymentForms'
import { merchantForms } from './merchantForms'
import { passportGrantUpstream, PASSPORT_CATALOG } from '@/lib/markets/upstream'
import { z } from 'zod'
import { protectedAccountHandler } from '@/lib/legal/protectedAccountHandler'
import { createReferralDraft } from '@/lib/referrals/createDraft'
import { hasPermission, ROLES } from '@/lib/auth/roles'
import { protectedRequestSchema } from '@/lib/legal/types'
import { protectedActions } from '@/lib/legal/ui'
import { EU_HOSTS, MAX_FIELD, MODES, validateProposal, toProposalBody, MAX_REASON, type GrantProposalInput } from '@/lib/markets/grants'
import { campaignForms } from './campaignForms'
import { makerRetries } from './makerRetry'
import { bankingActions } from './banking'
import type { ActionContext, ActionField, OperatorAction } from './contract'

type Input = Record<string, unknown>
const uuid = (description: string): ActionField => ({ type: 'string', required: true, format: 'uuid', description })
const date = (description: string): ActionField => ({ type: 'string', required: true, format: 'date', description })
const text = (description: string, maxLength: number): ActionField => ({ type: 'string', required: true, maxLength, description })
const choice = (description: string, values: readonly string[]): ActionField =>
  ({ type: 'string', required: true, enum: values, description })

function failure(status: number) {
  return Response.json({ error: 'form_unavailable' }, { status })
}

const protectedPath = '/legal-process/protected-accounts'
const protectedApi = '/api/legal-protected-accounts'
const requestId = uuid('Protected-account request ID')
type Step = 'court-notice' | 'proposal' | 'withdrawal'

// The dispatcher repeats review before consuming the one-shot ticket. Use the same
// state and separation-of-duty checks as the form and leave final authority to the service.
function existingRequest(step: Step) {
  return async (args: Input, ctx: ActionContext) => {
    const segments = [String(args.requestId)]
    const result = await protectedAccountHandler(formRequest(ctx, protectedApi + '/' + segments[0], 'GET'),
      { params: Promise.resolve({ segments }) })
    if (!result.ok) return failure(result.status)
    const parsed = protectedRequestSchema.safeParse(await result.json().catch(() => null))
    if (!parsed.success || parsed.data.id !== args.requestId) return failure(502)
    const item = parsed.data
    const actions = protectedActions(item, { id: ctx.userId }, permission => hasPermission(ctx.roles, permission))
    if (!actions.includes(step)) return failure(403)
    if (step === 'proposal' && (!item.courtNoticeRecordedBy?.trim() || item.courtNoticeVerification !== 'VERIFIED')) {
      return failure(409)
    }
    // The form's retry button reuses the saved notice verbatim. It cannot replace evidence.
    if (step === 'court-notice' && item.status === 'READY' && (
      item.courtNoticeReference !== args.reference || item.courtNoticeReceivedOn !== args.receivedOn ||
      item.courtNoticePayerAccount !== args.payerAccount || item.courtNoticeEnforcedAccount !== args.enforcedAccount ||
      item.courtNoticeSourceMessageId !== args.sourceMessageId
    )) return failure(409)
    // Bind the review to the saved evidence as well as the workflow state, without
    // returning an account number, court document or subject to the assistant.
    const revision = createHash('sha256').update(JSON.stringify([
      item.partyId, item.requestedOn, item.courtNoticeReference, item.courtNoticeReceivedOn,
      item.courtNoticePayerAccount, item.courtNoticeEnforcedAccount, item.courtNoticeSourceMessageId,
      item.courtNoticeVerification, item.courtNoticeRecordedBy, item.proposedBy, item.withdrawalRequestedBy,
    ])).digest('hex')
    return Response.json({ id: item.id, status: item.status, withdrawalPending: item.withdrawalPending, revision })
  }
}

function record(step?: Step) {
  return async ({ requestId, ...body }: Input, ctx: ActionContext) => {
    const segments = step ? [String(requestId), step] : []
    const req = formRequest(ctx, [protectedApi, ...segments].join('/'), 'POST', step === 'proposal' ? undefined : body)
    const result = await protectedAccountHandler(req, { params: Promise.resolve({ segments }) })
    if (!result.ok) return failure(result.status)
    const parsed = protectedRequestSchema.safeParse(await result.json().catch(() => null))
    if (!parsed.success || (step ? parsed.data.id !== requestId : parsed.data.partyId !== body.partyId)) return failure(502)
    const { id, status, withdrawalPending } = parsed.data
    return Response.json({ id, status, withdrawalPending }, { status: result.status })
  }
}

const protectedForms: OperatorAction[] = [
  {
    name: 'admin.form.protected.request', description: 'Record a protected-account request with the debtor declaration.',
    path: protectedPath, permission: 'legal:protected-record', effect: 'submit',
    fields: {
      partyId: uuid('Debtor party'), debtorLegalName: text('Debtor legal name', 255),
      requestedOn: date('Date of request'), enforcedAccountId: { ...uuid('Enforced account'), required: false },
      declaredNoOtherProtectedAccount: { type: 'boolean', required: true, description: 'Debtor declared no other protected account' },
    },
    validate: args => args.declaredNoOtherProtectedAccount === true,
    execute: record(),
  },
  {
    name: 'admin.form.protected.notice', description: 'Record court evidence or recheck the identical saved notice.',
    path: protectedPath, permission: 'legal:court-notice', effect: 'submit',
    fields: {
      requestId, reference: text('Court reference', 128), receivedOn: date('Receipt date'),
      payerAccount: text('Payer account', 128), enforcedAccount: text('Enforced account', 128),
      sourceMessageId: text('Source ISDS message', 128),
    },
    review: existingRequest('court-notice'), execute: record('court-notice'),
  },
  {
    name: 'admin.form.protected.propose', description: 'Propose opening for independent approval.',
    path: protectedPath, permission: 'legal:propose', effect: 'propose', fields: { requestId },
    review: existingRequest('proposal'), execute: record('proposal'),
  },
  {
    name: 'admin.form.protected.withdraw', description: 'Record signed withdrawal for independent confirmation.',
    path: protectedPath, permission: 'legal:protected-record', effect: 'propose',
    fields: { requestId, reason: text('Withdrawal reason', 500), documentReference: text('Signed withdrawal reference', 128) },
    review: existingRequest('withdrawal'), execute: record('withdrawal'),
  },
]

function validAmount(value: unknown) {
  return typeof value === 'string' && /^(?:0|[1-9]\d{0,11})(?:\.\d{1,2})?$/.test(value) && Number(value) > 0
}

// The service uniquely constrains (name, version). A replay cannot publish or
// overwrite an earlier draft. Refusals are encoded in the BFF's HTTP 200 envelope.
const referralDraft: OperatorAction = {
  name: 'admin.form.referral.draft', description: 'Create a referral program draft for a separate publisher.',
  permission: 'referral:program:create', path: '/campaigns/referrals/new', effect: 'propose',
  allowed: roles => roles.includes(ROLES.OPERATOR) || roles.includes(ROLES.MARKETING),
  fields: {
    name: { ...text('Lowercase program slug', 64), minLength: 3 },
    version: { type: 'integer', required: true, minimum: 1, maximum: 2147483647, description: 'Unique version for this slug' },
    rewardAmount: text('Positive decimal reward, up to two fractional digits', 15),
    currency: choice('Reward currency', ['CZK', 'EUR', 'USD']),
    qualifyingEvent: choice('Supported event', ['account.opened']),
    attributionDate: { ...date('Last attribution day in UTC'), required: false },
  },
  validate: args => /^[a-z0-9-]{3,64}$/.test(String(args.name)) && validAmount(args.rewardAmount),
  async execute({ attributionDate, rewardAmount, ...draft }, ctx) {
    const response = await createReferralDraft(formRequest(ctx, '/api/referral-programs', 'POST', {
      ...draft, rewardAmount: Number(rewardAmount),
      ...(attributionDate ? { attributionWindowEndsAt: new Date(attributionDate + 'T23:59:59Z').toISOString() } : {}),
    }))
    if (!response.ok) return failure(response.status)
    const result = await response.json().catch(() => null)
    if (result?.state === 'unauthorized') return failure(403)
    if (result?.state === 'rejected') return failure(409)
    if (result?.state !== 'ok' || !z.uuid().safeParse(result.id).success ||
      result.name !== draft.name || result.version !== draft.version || result.status !== 'DRAFT') return failure(502)
    return Response.json({ id: result.id, status: 'DRAFT' })
  },
}

// The catalog publisher must still be a different person.
const grant: OperatorAction = {
  name: 'admin.form.grant.propose', description: 'Submit a passport grant proposal for a separate catalog publisher.',
  permission: 'markets:grant:propose', path: '/markets/grants/new', effect: 'propose',
  fields: {
    bankId: uuid('Bank'), establishmentId: uuid('Establishment'), offeringId: uuid('Offering'),
    hostCountry: choice('Host country', EU_HOSTS), mode: choice('Passport mode', MODES),
    channel: text('Channel', MAX_FIELD), customerSegment: text('Customer segment', MAX_FIELD),
    packSetDigest: text('Lowercase pack set digest', 64), evidenceRef: text('Evidence reference', MAX_FIELD),
    effectiveFrom: text('UTC start instant', 32), effectiveUntil: text('UTC end instant', 32),
  },
  validate: args => z.iso.datetime().safeParse(args.effectiveFrom).success
    && z.iso.datetime().safeParse(args.effectiveUntil).success && Object.keys(validateProposal(args)).length === 0,
  review: async () => Response.json({ independentApproval: true, consequence: 'Submit for publication review only.' }),
  execute: withStaff('markets:grant:propose', async (args, ctx) => {
    if (!ctx.reviewed?.independentApproval) return failure(409)
    const result = await passportGrantUpstream('markets:grant:propose', '/api/v2/passport-grants',
      toProposalBody(args as GrantProposalInput))
    if (!result.ok) return failure(result.status)
    const receipt = z.object({ grantId: z.uuid() }).safeParse(await result.json().catch(() => null))
    if (!receipt.success || result.status !== 201) return failure(502)
    return Response.json({ grantId: receipt.data.grantId, state: 'PROPOSED' }, { status: 201 })
  }),
}

const grantDecisionFields = {
  grantId: uuid('Exact passport grant ID'), reason: text('Reason for the decision', MAX_REASON),
}
const grantProof = z.object({
  grantId: z.uuid(), bankId: z.uuid(), establishmentId: z.uuid(), offeringId: z.uuid(),
  state: z.string().min(1), mode: z.enum(MODES), hostCountry: z.string().regex(/^[A-Z]{2}$/),
  channel: z.string().min(1), customerSegment: z.string().min(1), packSetDigest: z.string().regex(/^[a-f0-9]{64}$/),
  effectiveFrom: z.iso.datetime({ offset: true }), effectiveUntil: z.iso.datetime({ offset: true }),
  proposedBy: z.uuid(), approvedBy: z.uuid().nullish(), revokedAt: z.string().nullish(),
  decisionEvidenceIncluded: z.literal(true), evidenceRef: z.string().trim().min(1),
})

const reviewGrant = withStaff('markets:grant:revoke', async ({ grantId }, ctx, token) => {
  if (typeof grantId !== 'string' || !z.uuid().safeParse(grantId).success) return failure(400)
  const response = await fetch(PASSPORT_CATALOG + '/api/v2/passport-grants/' + grantId.toLowerCase(), {
    headers: { authorization: 'Bearer ' + token }, cache: 'no-store', signal: ctx.signal, redirect: 'error',
  })
  if (response.status !== 200) return failure(response.ok ? 502 : response.status)
  const parsed = grantProof.safeParse(await response.json().catch(() => null))
  if (!parsed.success || parsed.data.grantId !== grantId.toLowerCase() || parsed.data.revokedAt) return failure(409)
  return Response.json(parsed.data)
})

// Only the approval function atomically excludes the proposer. The service derives
// passport-staff from its own staff identity and performs the comparison in SQL.
const reviewPublication = async (args: Input, ctx: ActionContext) => {
  const evidence = await reviewGrant(args, ctx)
  if (!evidence.ok) return evidence
  const row = await evidence.clone().json()
  return row.state === 'PROPOSED' && !row.approvedBy ? evidence : failure(409)
}
const publishGrant: OperatorAction = {
  name: 'admin.form.grant.approve', permission: 'catalog:publish', path: '/markets/grants', effect: 'decide',
  allowed: roles => roles.includes(ROLES.CATALOG_PUBLISH),
  description: 'Approve one proposed grant under the publisher scope. The service rejects the original maker.',
  fields: grantDecisionFields, retype: 'grantId', review: reviewPublication,
  execute: withStaff('markets:grant:revoke', async (args, ctx) => {
    const evidence = await reviewPublication(args, ctx)
    if (!evidence.ok || !await confirmed(evidence, ctx)) return failure(evidence.ok ? 409 : evidence.status)
    const result = await passportGrantUpstream('markets:grant:revoke',
      '/api/v2/passport-grants/' + String(args.grantId).toLowerCase() + '/approve', { reason: String(args.reason).trim() })
    if (!result.ok) return failure(result.status)
    const receipt = await result.json().catch(() => null)
    if (receipt?.ok !== true) return failure(502)
    return Response.json({ grantId: args.grantId, status: 'APPROVED' })
  }),
}

const revokeGrant: OperatorAction = {
  name: 'admin.form.grant.revoke', permission: 'markets:grant:revoke', path: '/markets/grants', effect: 'read',
  description: 'Inspect the current scope before withdrawal. The service needs a separate checker transition for revocation.',
  fields: { grantId: grantDecisionFields.grantId },
  async execute(args, ctx) {
    const current = await reviewGrant(args, ctx)
    if (!current.ok) return current
    const { grantId, state, hostCountry, mode, effectiveFrom, effectiveUntil } = await current.json()
    return Response.json({ grantId, state, hostCountry, mode, effectiveFrom, effectiveUntil, withdrawal: 'BLOCKED' })
  },
}

export const formActions: OperatorAction[] = [...regulatoryForms, ...campaignForms, ...bankingActions, ...makerRetries, ...protectedForms, referralDraft, grant, publishGrant, revokeGrant, ...assignmentActions, ...paymentForms, ...merchantForms]
