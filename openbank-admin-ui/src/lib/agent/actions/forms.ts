// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { createHash } from 'node:crypto'
import { NextRequest } from 'next/server'
import { z } from 'zod'
import { protectedAccountHandler } from '@/lib/legal/protectedAccountHandler'
import { createReferralDraft } from '@/lib/referrals/createDraft'
import { hasPermission, ROLES } from '@/lib/auth/roles'
import { protectedRequestSchema } from '@/lib/legal/types'
import { protectedActions } from '@/lib/legal/ui'
import { EU_HOSTS, MAX_FIELD, MODES, validateProposal } from '@/lib/markets/grants'
import { AUTHORITY_UUID } from '@/lib/context/authorityHistory'
import { campaignForms } from './campaignForms'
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

// Re-enter the existing handlers with the current session. Never accept a bearer,
// actor, origin, idempotency key, or a destination URL in tool arguments.
function formRequest(ctx: ActionContext, path: string, method: 'GET' | 'POST', payload?: Input) {
  const headers = new Headers()
  const body = payload === undefined ? undefined : JSON.stringify(payload)
  if (method === 'POST') {
    for (const header of ['origin', 'sec-fetch-site']) {
      const value = ctx.request.headers.get(header)
      if (value) headers.set(header, value)
    }
    headers.set('Idempotency-Key', ctx.requestId)
    if (body !== undefined) {
      headers.set('Content-Type', 'application/json')
      headers.set('Content-Length', String(new TextEncoder().encode(body).length))
    }
  }
  return new NextRequest(new URL(path, ctx.request.url), { method, headers, body, signal: ctx.signal })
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

const nativeOnly = {
  handoff: true,
  execute: async () => failure(409),
} as const

// Creation has no replay-safe upstream command. Validate the entire maker form,
// then require the native MFA and maker/checker workflow.
const grant: OperatorAction = {
  ...nativeOnly,
  name: 'admin.form.grant.propose', description: 'Check a passport grant proposal for native catalog review and MFA.',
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
  review: async () => Response.json({ href: '/markets/grants/new', independentApproval: true }),
}

const assignment: OperatorAction = {
  ...nativeOnly,
  name: 'admin.form.assignment.propose', description: 'Check bounded case access for native proposal and independent approval.',
  permission: 'audit:view', allowed: roles => roles.includes(ROLES.ADMIN), path: '/audit', effect: 'propose',
  fields: {
    principalId: text('Staff principal', 200), caseId: text('Case identifier', 200),
    purpose: choice('Case purpose', ['PAYMENT_COMPLAINT', 'INCIDENT_IMPACT', 'AUTHORIZATION_REVIEW', 'AML_INVESTIGATION']),
    rootRef: text('Approved purpose-specific root reference', 211),
    hours: { type: 'integer', required: true, minimum: 1, maximum: 744, description: 'Hours of validity' },
  },
  validate({ purpose, rootRef, caseId }) {
    const root = String(rootRef)
    if (purpose === 'AML_INVESTIGATION') return AUTHORITY_UUID.test(String(caseId)) && root.toLowerCase() === 'aml-case:' + String(caseId).toLowerCase()
    if (purpose === 'INCIDENT_IMPACT') return root.startsWith('incident:') && AUTHORITY_UUID.test(root.slice(9))
    if (purpose === 'AUTHORIZATION_REVIEW') return root.startsWith('delegation:') && AUTHORITY_UUID.test(root.slice(11))
    return purpose === 'PAYMENT_COMPLAINT' && /^complaint:[A-Za-z0-9._:-]{1,200}$/.test(root)
  },
  review: async () => Response.json({ href: '/audit', independentApproval: true }),
}

const payment: OperatorAction = {
  ...nativeOnly,
  name: 'admin.form.payment.review', description: 'Check a payment amount and rail. Enter beneficiary details and sign in Payments.',
  path: '/payments', permission: 'payments:create', effect: 'submit',
  fields: {
    rail: choice('Payment type', ['domestic-standard', 'domestic-instant', 'sepa', 'sct-inst']),
    amount: text('Positive decimal amount in major units', 15),
  },
  validate: args => validAmount(args.amount),
  review: async args => Response.json({ href: '/payments', currency: String(args.rail).startsWith('domestic') ? 'CZK' : 'EUR' }),
}

export const formActions: OperatorAction[] = [...campaignForms, ...bankingActions, ...protectedForms, referralDraft, grant, assignment, payment]
