// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { createHash } from 'node:crypto'
import { z } from 'zod'
import { auth } from '@/auth'
import { hasPermission, pathAllowedByRoles, ROLES, type Permission } from '@/lib/auth/roles'
import { principalNameFromToken } from '@/lib/auth/principal'
import { serverSvcUrl } from '@/lib/services/bff'
import { legalTransitions, type CardAction } from '@/lib/cards/lifecycle'
import { parseCard } from '@/lib/cards/clientContract'
import { validateAccountDetail } from '@/lib/accounts/detailContract'
import { czPolicyRevisionSchema } from '@/components/lending/risk/contracts'
import type { ActionContext, ActionField, OperatorAction } from './contract'

const target: ActionField = { type: 'string', required: true, format: 'uuid', description: 'Target UUID from the operator console' }
const reason: ActionField = { type: 'string', required: true, maxLength: 500, description: 'Audit reason without personal details' }
const unavailable = (status: number) => Response.json({ error: 'action_unavailable' }, { status })

async function staffToken(ctx: ActionContext, permission: Permission) {
  const staff = (await auth())?.user
  if (staff?.error || !staff?.accessToken || staff.id !== ctx.userId || !staff.roles ||
    !hasPermission(ctx.roles, permission) || !hasPermission(staff.roles, permission) ||
    staff.roles.includes(ROLES.DEMO) || !ctx.roles.every(role => staff.roles?.includes(role))) return null
  return staff.accessToken
}

function load(url: string, token: string, ctx: ActionContext, body?: unknown) {
  ctx.signal.throwIfAborted()
  return fetch(url, {
    method: body === undefined ? 'GET' : 'POST',
    cache: 'no-store', redirect: 'error', signal: ctx.signal,
    headers: {
      authorization: 'Bearer ' + token, 'X-Request-Id': ctx.requestId,
      ...(body === undefined ? {} : { 'Content-Type': 'application/json', 'Idempotency-Key': ctx.requestId }),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
}

const state = z.enum(['PROPOSED', 'EXECUTED', 'REJECTED'])
const hash = z.string().regex(/^[a-f0-9]{64}$/)
const complianceView = z.object({
  id: z.uuid(), jurisdiction: z.string().min(1), productType: z.string().min(1),
  packVersion: z.number().int().positive(), effectiveFrom: z.iso.date(), contentHash: hash,
  state, proposedBy: z.string().trim().min(1), pack: z.record(z.string(), z.unknown()),
})

const rule = z.strictObject({
  id: z.string().min(1), attribute: z.string().min(1), operator: z.enum(['GT', 'GTE', 'LT', 'LTE', 'EQ', 'NEQ', 'IN', 'NOT_IN']),
  threshold: z.number().finite().nullish(), values: z.array(z.string()).optional(), band: z.string().nullish(), detail: z.string().optional(),
})
const dates = {
  version: z.number().int().positive(), effectiveFrom: z.iso.date(), effectiveTo: z.iso.date().nullish(),
}
const policyInput = z.strictObject({
  tables: z.array(z.strictObject({
    ...dates, kind: z.enum(['EXCLUSION', 'ELIGIBILITY', 'AFFORDABILITY', 'PRICING_BAND']),
    name: z.string().min(1), rules: z.array(rule),
  })).min(1),
})
const packInput = z.strictObject({
  ...dates, jurisdiction: z.string().regex(/^[A-Z]{2}$/),
  productType: z.enum(['CONSUMER_CREDIT', 'MORTGAGE', 'OVERDRAFT', 'SME_CREDIT']),
  requiredSteps: z.array(z.string()).optional(), coolingOffDays: z.number().int().nonnegative(),
  reflectionPeriodDays: z.number().int().nonnegative().nullish(),
  aprDisclosure: z.strictObject({ label: z.string().min(1), locale: z.string().min(1) }),
  earlyRepaymentCompensationCap: z.number().nonnegative().nullish(),
  terminationRules: z.strictObject({
    noticePeriodDays: z.number().int().nonnegative(), permittedGrounds: z.array(z.string()),
    defaultDpdThreshold: z.number().int().nonnegative().optional(),
  }),
  disclosures: z.array(z.strictObject({
    id: z.string(), templateKey: z.string(), languages: z.array(z.string()), requiresAcknowledgement: z.boolean(), stage: z.string(),
  })).optional(),
  mandatoryChecks: z.array(rule).optional(),
})

type Domain = 'policy' | 'compliance'
const lending = {
  policy: {
    path: '/lending/risk', base: '/api/v1/lending/risk/policy/proposals', pending: '',
    propose: 'lending:risk:view', decide: 'lending:risk:view',
  },
  compliance: {
    path: '/lending/compliance-packs', base: '/api/v1/lending/compliance-packs/proposals', pending: '/pending',
    propose: 'lending:compliance:propose', decide: 'lending:compliance:decide',
  },
} as const

function lendingUrl(domain: Domain, suffix = '') {
  return serverSvcUrl('lending-service', 'lending', 8126, lending[domain].base + suffix)
}

function authorized(domain: Domain, roles: string[]) {
  return domain === 'policy' ? roles.includes(ROLES.CREDIT_RISK) : hasPermission(roles, 'lending:compliance:view')
}

// Limit the editor to the service's declarative documents. The domain compiler
// checks completeness, future activation dates, rule semantics and jurisdiction.
function documentFor(domain: Domain, value: unknown) {
  if (typeof value !== 'string' || value.length > 16_384) return null
  try {
    const raw = JSON.parse(value)
    const parsed = (domain === 'policy' ? policyInput : packInput).safeParse(raw)
    return parsed.success ? parsed.data : null
  } catch {
    return null
  }
}

function revision(domain: Domain, value: unknown) {
  if (domain === 'policy') {
    const result = czPolicyRevisionSchema.safeParse(value)
    if (!result.success || !result.data.proposedBy.trim()) return null
    const { id, revision, effectiveFrom, state, contentHash, proposedBy, policyJson } = result.data
    return { id, revision, effectiveFrom, state, contentHash, proposedBy, content: policyJson }
  }
  const parsed = complianceView.safeParse(value)
  if (!parsed.success) return null
  const { id, jurisdiction, productType, packVersion, effectiveFrom, state, contentHash, proposedBy, pack } = parsed.data
  return { id, jurisdiction, productType, revision: packVersion, effectiveFrom, state, contentHash, proposedBy, content: JSON.stringify(pack) }
}

function proposer(name: string, domain: Domain): OperatorAction {
  const { path, propose } = lending[domain]
  return {
    name, path, permission: propose, effect: 'propose',
    description: 'Submit a ' + domain + ' draft for independent lending review. Activation requires a separate checker.',
    allowed: roles => authorized(domain, roles),
    fields: {
      document: { type: 'string', required: true, maxLength: 16384, description: domain === 'policy'
        ? 'Czech credit policy bundle JSON with versioned tables and rules'
        : 'Jurisdictional compliance pack JSON with legal requirements and disclosures' },
    },
    validate: args => documentFor(domain, args.document) !== null,
    async execute(args, ctx) {
      const body = documentFor(domain, args.document)
      if (!body) return unavailable(400)
      const token = await staffToken(ctx, propose)
      if (!token || !authorized(domain, ctx.roles)) return unavailable(403)
      // Policy command keys are scoped to staff. Compliance identifies an
      // identical pending proposal by its compiled content hash (ADR-0297).
      const response = await load(lendingUrl(domain), token, ctx, body)
      if (!response.ok) return unavailable(response.status)
      const result = revision(domain, await response.json())
      if (!result || result.state !== 'PROPOSED') return unavailable(502)
      return Response.json({ id: result.id, state: result.state, contentHash: result.contentHash })
    },
  }
}

function checker(name: string, domain: Domain): OperatorAction {
  const { path, decide, pending } = lending[domain]
  return {
    name, path, permission: decide, effect: 'decide',
    description: 'Approve or reject one immutable lending ' + domain + ' revision as an independent checker.',
    allowed: roles => authorized(domain, roles),
    fields: {
      id: target, contentHash: { type: 'string', required: true, maxLength: 64, description: 'Expected content hash from the native review' },
      approve: { type: 'boolean', required: true, description: 'Approve this exact revision' }, reason,
    },
    validate: args => hash.safeParse(args.contentHash).success,
    async review(args, ctx) {
      const token = await staffToken(ctx, decide)
      const principal = principalNameFromToken(token)?.trim()
      if (!token || !principal || !authorized(domain, ctx.roles)) return unavailable(403)
      const response = await load(lendingUrl(domain, pending), token, ctx)
      if (!response.ok) return unavailable(response.status)
      const rows = await response.json()
      if (!Array.isArray(rows)) return unavailable(502)
      const matches = rows.filter(row => row?.id === args.id)
      if (matches.length !== 1) return unavailable(409)
      const item = revision(domain, matches[0])
      if (!item || item.state !== 'PROPOSED' || item.contentHash !== args.contentHash ||
        item.content.length > 16384 || !documentFor(domain, item.content)) return unavailable(409)
      // Policy uses token subject. The pack resource uses the authenticated principal.
      if ([ctx.userId, principal].some(id => id.trim().toLowerCase() === item.proposedBy.trim().toLowerCase())) return unavailable(403)
      return Response.json(item)
    },
    async execute(args, ctx) {
      const token = await staffToken(ctx, decide)
      if (!token || !authorized(domain, ctx.roles)) return unavailable(403)
      const id = z.uuid().parse(args.id)
      // The service atomically claims PROPOSED and rejects self-decision and stale attempts.
      const response = await load(lendingUrl(domain, '/' + id + '/decide'), token, ctx,
        { approve: args.approve, reason: String(args.reason).trim() })
      if (!response.ok) return unavailable(response.status)
      const result = revision(domain, await response.json())
      if (!result || result.id !== id || result.contentHash !== args.contentHash ||
        result.state !== (args.approve ? 'EXECUTED' : 'REJECTED')) return unavailable(502)
      return Response.json({ id, state: result.state, contentHash: result.contentHash })
    },
  }
}

type Transition = {
  status: string
  target: string
  reasonRequired: boolean
  irreversible: boolean
}

type Lifecycle = {
  path: '/cards' | '/accounts'
  permission: Permission
  action: CardAction | 'close' | 'freeze' | 'unfreeze'
  idField: 'cardId' | 'accountId'
  reasonRequired: boolean
  url: (id: string) => string
  transition: (value: unknown, id: string) => Transition | null
  matches: (value: unknown, id: string, status: string) => boolean
}

function lifecycle(name: string, spec: Lifecycle): OperatorAction {
  const { path, permission, action, idField, reasonRequired, url } = spec
  const canView = (roles: string[]) => hasPermission(roles, path === '/cards' ? 'cards:view' : 'accounts:view')
  // Recheck both the staff grant and its current delegated subset. Use the same
  // session-derived operator header as the native service BFF for CardResource.
  async function operator(id: string, ctx: ActionContext) {
    const user = (await auth())?.user
    if (!user?.accessToken || user.error || user.id !== ctx.userId || !user.roles || user.roles.includes(ROLES.DEMO) ||
      ![ctx.roles, user.roles].every(roles => canView(roles) && hasPermission(roles, permission)
        && pathAllowedByRoles(path + '/' + id, roles))) return null
    const actor = user.email ?? user.name
    if (path === '/cards' && !actor?.trim()) return null
    return { token: user.accessToken, actor }
  }

  // The domain endpoints can apply changes immediately. A conditional 202
  // is not a maker-only contract (account.freeze is in the enforcement
  // allowlist). Never call these endpoints to discover their policy verdict.
  const requiresChecker = path === '/accounts' || action === 'block' || action === 'cancel'
  const inspect: OperatorAction['execute'] = async (args, ctx) => {
    const id = z.uuid().parse(args[idField])
    const staff = await operator(id, ctx)
    if (!staff) return unavailable(403)
    const response = await load(url(id), staff.token, ctx)
    if (!response.ok) return unavailable(response.status)
    const current = await response.json()
    const transition = spec.transition(current, id)
    if (!transition || transition.reasonRequired !== reasonRequired) return unavailable(409)
    // Changes to the saved record invalidate the one-shot disposition, even
    // when the status stayed the same. Never expose the raw card or account.
    const revision = createHash('sha256').update(JSON.stringify(current)).digest('hex')
    const projection = { id, action, ...transition, revision, href: path + '/' + id }
    if (!requiresChecker) return transition.irreversible ? unavailable(403) : Response.json(projection)
    return Response.json({
      ...projection, submission: 'BLOCKED',
      requiredApproval: 'A second authorized human, distinct from the maker, must approve the same target, action, reason and revision with fresh step-up in the governed UI.',
    })
  }
  if (requiresChecker) {
    return {
      name, path, permission, effect: 'read', allowed: canView,
      description: 'Inspect ' + action + ' only. A different authorized human must approve the exact request with fresh step-up.',
      fields: { [idField]: target }, execute: inspect,
    }
  }

  return {
    name, path, permission, effect: 'submit', allowed: canView,
    description: 'Request ' + action + ' on the selected card after human review of its live state.',
    fields: { [idField]: target }, review: inspect,
    async execute(args, ctx) {
      const reviewed = ctx.reviewed
      const id = z.uuid().parse(args[idField])
      if (!reviewed || reviewed.id !== id || reviewed.action !== action || !hash.safeParse(reviewed.revision).success ||
        reviewed.irreversible !== false || reviewed.reasonRequired !== reasonRequired || typeof reviewed.target !== 'string') return unavailable(403)
      const staff = await operator(id, ctx)
      if (!staff) return unavailable(403)
      const explanation = typeof args.reason === 'string' ? args.reason.trim() : ''
      if (reasonRequired ? !explanation || explanation.length > 500 : args.reason !== undefined) return unavailable(400)
      ctx.signal.throwIfAborted()
      // The dispatcher consumed the reviewed operation exactly once and pinned
      // its inputs and live evidence. The domain owns the final state guard.
      // Never replay an ambiguous outcome or accept an approval header from MCP.
      const response = await fetch(url(id) + '/' + action, {
        method: 'POST', cache: 'no-store', redirect: 'error', signal: ctx.signal,
        headers: {
          authorization: 'Bearer ' + staff.token, 'X-Request-Id': ctx.requestId, 'Idempotency-Key': ctx.requestId,
          ...(staff.actor ? { 'x-operator-id': 'admin-ui:' + staff.actor } : {}),
          ...(reasonRequired ? { 'Content-Type': 'application/json' } : {}),
        },
        body: reasonRequired ? JSON.stringify({ reason: explanation }) : undefined,
      })
      if (!response.ok) return unavailable(response.status)
      const result = await response.json().catch(() => null)
      if (response.status === 202) {
        const parked = z.object({ status: z.literal('PENDING_APPROVAL'), approvalId: z.uuid() }).safeParse(result)
        if (!parked.success) return unavailable(502)
        return Response.json(parked.data, { status: 202 })
      }
      if (response.status !== 200 || !spec.matches(result, id, reviewed.target)) return unavailable(502)
      return Response.json({ id, status: reviewed.target })
    },
  }
}

function cardTransition(name: string, action: CardAction): OperatorAction {
  return lifecycle(name, {
    path: '/cards', action, idField: 'cardId',
    permission: action === 'cancel' || action === 'block' ? 'cards:block' : 'cards:manage',
    reasonRequired: action === 'cancel' || action === 'block',
    url: id => serverSvcUrl('card-issuance-service', 'payments', 8118, '/api/v1/cards/' + id),
    transition(value, id) {
      const card = parseCard(value)
      const step = legalTransitions(card.status).find(t => t.action === action)
      if (card.id !== id || !step) return null
      return { status: card.status, target: step.to, reasonRequired: step.reason, irreversible: step.irreversible }
    },
    matches(value, id, status) {
      if (!value) return false
      const card = parseCard(value)
      return card.id === id && card.status === status
    },
  })
}

function accountTransition(name: string, action: 'freeze' | 'unfreeze' | 'close'): OperatorAction {
  const targetStatus = { freeze: 'FROZEN', unfreeze: 'ACTIVE', close: 'CLOSED' } as const
  const allowed: Record<typeof action, string[]> = { freeze: ['ACTIVE'], unfreeze: ['FROZEN'], close: ['ACTIVE', 'DORMANT'] }
  return lifecycle(name, {
    path: '/accounts', action, idField: 'accountId',
    permission: action === 'close' ? 'accounts:close' : 'accounts:freeze',
    reasonRequired: true,
    url: id => serverSvcUrl('account-service', 'accounts', 8100, '/api/v1/accounts/' + id),
    transition(value, id) {
      const account = validateAccountDetail(value, id)
      if (!account || !allowed[action].includes(account.status)) return null
      return { status: account.status, target: targetStatus[action], reasonRequired: true, irreversible: action === 'close' }
    },
    matches: (value, id, status) => validateAccountDetail(value, id)?.status === status,
  })
}

export const bankingActions: OperatorAction[] = [
  proposer('admin.form.lending.policy.propose', 'policy'),
  checker('admin.form.lending.policy.decide', 'policy'),
  proposer('admin.form.lending.compliance.propose', 'compliance'),
  checker('admin.form.lending.compliance.decide', 'compliance'),
  cardTransition('admin.form.card.activate', 'activate'),
  cardTransition('admin.form.card.suspend', 'suspend'),
  cardTransition('admin.form.card.resume', 'resume'),
  cardTransition('admin.form.card.block', 'block'),
  cardTransition('admin.form.card.cancel', 'cancel'),
  accountTransition('admin.form.account.freeze', 'freeze'),
  accountTransition('admin.form.account.unfreeze', 'unfreeze'),
  accountTransition('admin.form.account.close', 'close'),
]
