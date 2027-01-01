// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { isDeepStrictEqual } from 'node:util'
import { z } from 'zod'
import { auth } from '@/auth'
import { principalNameFromToken } from '@/lib/auth/principal'
import { ROLES } from '@/lib/auth/roles'
import { contextHeaders, contextServiceUrl } from '@/lib/context/server'
import { AUTHORITY_UUID } from '@/lib/context/authorityHistory'
import { independent } from './staff'
import type { ActionContext, ActionField, OperatorAction } from './contract'

const uuid = (description: string): ActionField => ({ type: 'string', required: true, format: 'uuid', description })
const text = (description: string, maxLength: number): ActionField => ({ type: 'string', required: true, maxLength, description })
const choice = (description: string, values: readonly string[]): ActionField =>
  ({ type: 'string', required: true, enum: values, description })
type Input = Record<string, unknown>
const endpoint = '/api/v1/context/assignment-proposals'
const restricted = {
  path: '/audit', permission: 'audit:view',
  allowed: (roles: string[]) => roles.includes(ROLES.ADMIN),
} as const
const assignmentId = uuid('Immutable assignment or proposal ID')
const instant = z.iso.datetime({ offset: true })
const active = z.object({
  id: z.uuid(), principalId: z.string().trim().min(1), caseId: z.string().min(1),
  purpose: z.string().min(1), rootRef: z.string().min(1), validFrom: instant, validTo: instant,
})
const proposalRow = active.extend({
  makerId: z.string().trim().min(1), status: z.enum(['PENDING', 'REJECTED', 'APPROVED']),
  checkerId: z.string().nullish(), assignmentId: z.uuid().nullish(),
})

function failure(status: number) {
  return Response.json({ error: 'case_access_unavailable' }, { status })
}

async function tokenFor(ctx: ActionContext) {
  const human = (await auth())?.user
  if (human?.error || !human?.accessToken || human.id !== ctx.userId
    || !restricted.allowed(ctx.roles) || !restricted.allowed(human.roles ?? []) || human.roles?.includes(ROLES.DEMO)) return null
  return human.accessToken
}

function relay(ctx: ActionContext, token: string, suffix: string, method = 'GET', body?: Input) {
  const headers = new Headers(contextHeaders(token))
  headers.set('X-Request-ID', ctx.requestId)
  return fetch(contextServiceUrl(endpoint + suffix), {
    method, headers, body: body && JSON.stringify(body), signal: ctx.signal, cache: 'no-store', redirect: 'error',
  })
}

// Keep the absolute expiration fixed through inspection and dispatch.
async function assignmentEvidence(args: Input, ctx: ActionContext) {
  const start = ctx.preparedAt ?? Date.now()
  const validTo = new Date(start + Number(args.hours) * 3600000).toISOString()
  return Response.json({ independentApproval: true, validTo })
}

async function proposeAssignment(args: Input, ctx: ActionContext) {
  const token = await tokenFor(ctx)
  if (!token) return failure(403)
  const { validTo } = await (await assignmentEvidence(args, ctx)).json()
  if (validTo !== ctx.reviewed?.validTo || Date.parse(validTo) <= Date.now()) return failure(409)
  const { principalId, caseId, purpose, rootRef } = args
  const created = await relay(ctx, token, '', 'POST', { principalId, caseId, purpose, rootRef, validTo })
  if (!created.ok) return failure(created.status)
  const parsed = proposalRow.safeParse(await created.json().catch(() => null))
  if (!parsed.success) return failure(502)
  const row = parsed.data
  if (created.status !== 201 || row.status !== 'PENDING' || row.assignmentId || row.checkerId ||
      row.principalId !== principalId || row.caseId !== caseId || row.purpose !== purpose || row.rootRef !== rootRef
      || Date.parse(row.validTo) !== Date.parse(validTo)) return failure(502)
  return Response.json({ id: row.id, status: row.status, validTo, independentApproval: true }, { status: 201 })
}

const proposal: OperatorAction = {
  ...restricted,
  name: 'admin.form.assignment.propose', description: 'Propose purpose-bound case access for a different checker. The expiry is fixed at preparation.',
  effect: 'propose',
  fields: {
    principalId: text('Staff principal', 200), caseId: text('Case identifier', 200),
    purpose: choice('Case purpose', ['PAYMENT_COMPLAINT', 'INCIDENT_IMPACT', 'AUTHORIZATION_REVIEW', 'AML_INVESTIGATION']),
    rootRef: text('Approved purpose-specific root reference', 211),
    hours: { type: 'integer', required: true, minimum: 1, maximum: 744, description: 'Hours of validity' },
  },
  validate({ purpose, rootRef, caseId, principalId }) {
    if (caseId !== String(caseId).trim() || principalId !== String(principalId).trim()) return false
    const root = String(rootRef)
    if (purpose === 'AML_INVESTIGATION') return AUTHORITY_UUID.test(String(caseId)) && caseId === String(caseId).toLowerCase() && root === 'aml-case:' + caseId
    if (purpose !== 'PAYMENT_COMPLAINT' && root !== root.toLowerCase()) return false
    if (purpose === 'INCIDENT_IMPACT') return root.startsWith('incident:') && AUTHORITY_UUID.test(root.slice(9))
    if (purpose === 'AUTHORIZATION_REVIEW') return root.startsWith('delegation:') && AUTHORITY_UUID.test(root.slice(11))
    return purpose === 'PAYMENT_COMPLAINT' && /^complaint:[A-Za-z0-9._:-]{1,200}$/.test(root)
  },
  review: assignmentEvidence, execute: proposeAssignment,
}


const lookup = { id: assignmentId }

// Review only the requested row in the same constrained queues as Audit.
// Service identity, bank scope and the PENDING -> terminal transition belong
// to the context service. A missing row is never interpreted as an approval.
function reviewAssignment(activeOnly: boolean) {
  return async ({ id }: Input, ctx: ActionContext) => {
    const token = await tokenFor(ctx)
    if (!token) return failure(403)
    const source = await relay(ctx, token, activeOnly ? '/assignments?limit=100' : '?limit=100')
    if (!source.ok) return failure(source.status)
    const rows = await source.json().catch(() => null)
    if (!Array.isArray(rows) || rows.length > 100) return failure(502)
    const candidates = rows.filter(row => row?.id === id)
    if (candidates.length !== 1) return failure(409)
    const parsed = (activeOnly ? active : proposalRow).safeParse(candidates[0])
    if (!parsed.success || parsed.data.id !== id) return failure(502)
    const item = parsed.data
    if (!(Date.parse(item.validTo) > Date.now()) || !(Date.parse(item.validTo) > Date.parse(item.validFrom))) return failure(409)
    if (!activeOnly) {
      const row = proposalRow.parse(item)
      if (row.status !== 'PENDING' || row.checkerId || row.assignmentId) return failure(409)
      if (!independent(row.makerId, token, ctx) || !independent(row.principalId, token, ctx)) return failure(403)
    }
    return Response.json(item)
  }
}

function disposition(name: string, revoke: boolean): OperatorAction {
  const review = reviewAssignment(revoke)
  return {
    ...restricted,
    name,
    effect: 'decide',
    description: revoke ? 'Revoke one reviewed active case access grant.' : 'Independently decide a pending access proposal as a different case administrator.',
    fields: revoke ? lookup : { ...lookup, approve: { type: 'boolean', required: true, description: 'Approve the exact access proposal' } },
    review,
    execute: async (args, ctx) => {
      const check = await review(args, ctx)
      if (!check.ok) return failure(check.status)
      const schema = revoke ? active : proposalRow
      const prior = schema.safeParse(ctx.reviewed)
      const current = schema.safeParse(await check.json())
      if (!ctx.reviewed || !prior.success || !current.success || !isDeepStrictEqual(prior.data, current.data)) return failure(409)
      const token = await tokenFor(ctx)
      if (!token) return failure(403)
      const result = revoke
        ? await relay(ctx, token, '/assignments/' + args.id, 'DELETE')
        : await relay(ctx, token, '/' + args.id, 'PATCH', { approve: args.approve })
      if (!result.ok) return failure(result.status)
      if (revoke) return result.status === 204 ? Response.json({ id: args.id, status: 'REVOKED' }) : failure(502)
      const receipt = proposalRow.safeParse(await result.json().catch(() => null))
      const expected = args.approve ? 'APPROVED' : 'REJECTED'
      if (!receipt.success || receipt.data.id !== args.id || receipt.data.status !== expected
        || receipt.data.makerId !== ctx.reviewed.makerId || !receipt.data.checkerId
        || receipt.data.checkerId !== principalNameFromToken(token) || !independent(receipt.data.makerId, token, ctx) || !!receipt.data.assignmentId !== args.approve
        || receipt.data.principalId !== ctx.reviewed.principalId || receipt.data.caseId !== ctx.reviewed.caseId
        || receipt.data.validFrom !== ctx.reviewed.validFrom || receipt.data.validTo !== ctx.reviewed.validTo
        || receipt.data.rootRef !== ctx.reviewed.rootRef || receipt.data.purpose !== ctx.reviewed.purpose) return failure(502)
      return Response.json({ id: receipt.data.id, status: expected, assignmentId: receipt.data.assignmentId ?? null })
    },
  }
}

const queue: OperatorAction = {
  ...restricted, name: 'admin.form.assignment.queue', effect: 'read',
  description: 'List the first 100 pending case access proposals or live assignments under native bank scope. Verify one ID before any action.',
  fields: { queue: choice('Case access queue', ['PENDING', 'ACTIVE']) },
  execute: async ({ queue }, ctx) => {
    const token = await tokenFor(ctx)
    if (!token) return failure(403)
    const pending = queue === 'PENDING'
    const response = await relay(ctx, token, pending ? '?limit=100' : '/assignments?limit=100')
    if (!response.ok) return failure(response.status)
    const result = await response.json().catch(() => null)
    if (!Array.isArray(result) || result.length > 100) return failure(502)
    const matches = []
    const seen = new Set<string>()
    for (const raw of result) {
      const row = (pending ? proposalRow : active).safeParse(raw)
      if (!row.success || seen.has(row.data.id) || (pending && raw.status !== 'PENDING')
        || Date.parse(row.data.validTo) <= Date.parse(row.data.validFrom)) return failure(502)
      const { id, purpose, validFrom, validTo } = row.data
      seen.add(id)
      matches.push({ id, purpose, validFrom, validTo })
    }
    return Response.json({ queue, items: matches, atLimit: matches.length === 100 })
  },
}

export const assignmentActions: OperatorAction[] = [
  queue, proposal,
  disposition('admin.approvals.assignmentDecision', false),
  disposition('admin.form.assignment.revoke', true),
]
