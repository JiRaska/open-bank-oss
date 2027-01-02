// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import { curveSetSchema, curveSetListSchema } from '@/components/balance-sheet/contracts'
import { formProblems, SOURCE_OPTIONS, toPayload, type FormState } from '@/components/balance-sheet/curveForm'
import { CURVE_INDICES } from '@/components/balance-sheet/model'
import { principalNameFromToken } from '@/lib/auth/principal'
import { hasPermission } from '@/lib/auth/roles'
import { serverSvcUrl } from '@/lib/services/bff'
import { independent, withStaff } from './staff'
import type { ActionContext, ActionField, OperatorAction } from './contract'

const cap = 25
const actor = z.string().trim().min(1)
const id: ActionField = { type: 'string', required: true, format: 'uuid', description: 'Strategy UUID' }
const version: ActionField = {
  type: 'integer', required: true, minimum: 1, maximum: 2147483647, description: 'Current version of this strategy',
}
const access = {
  permission: 'pension:operate', path: '/pension/strategies',
  allowed: (roles: string[]) => hasPermission(roles, 'pension:view'),
} as const
const denied = (status: number) => Response.json({ error: 'batch_unavailable' }, { status })
const part = z.number().min(0).max(1)
const allocation = z.object({ fundId: z.uuid(), weight: part, lowerBand: part, upperBand: part })
const vector = allocation.array().min(1).max(cap).refine(rows =>
  new Set(rows.map(row => row.fundId.toLowerCase())).size === rows.length
    && rows.every(row => row.lowerBand <= row.weight && row.weight <= row.upperBand)
    && rows.every(row => [row.lowerBand, row.weight, row.upperBand].every(v => Math.round(v * 10000) / 10000 === v))
    && rows.reduce((sum, row) => sum + Math.round(row.weight * 10000), 0) === 10000)
const strategy = z.object({
  id: z.uuid(), status: z.literal('ACTIVE'), version: z.number().int().positive(), name: actor,
  updatedAt: actor, allocations: vector, glidePath: z.array(z.unknown()).max(0),
})
const change = z.object({
  id: z.uuid(), strategyId: z.uuid(), proposedAllocations: vector, proposedGlidePath: z.array(z.unknown()).max(0),
  effectiveDate: z.iso.date(), submittedBy: actor, submittedAt: actor, reason: actor.max(500),
  status: z.enum(['PENDING_APPROVAL', 'APPROVED', 'REJECTED']), decidedBy: actor.nullish(), decidedAt: actor.nullish(),
  participantNotificationDate: z.iso.date().nullish(), appliedAt: actor.nullish(),
})

function allocations(value: unknown) {
  if (!Array.isArray(value) || !value.length || value.length > cap) return null
  const rows = []
  for (const line of value) {
    if (typeof line !== 'string') return null
    const columns = line.split(',')
    if (columns.length !== 4 || !columns.slice(1).every(n => /^(?:0|[1-9]\d{0,3}|10000)$/.test(n))) return null
    const [fundId, weight, lower, upper] = columns
    rows.push({ fundId: fundId.toLowerCase(), weight: Number(weight) / 10000, lowerBand: Number(lower) / 10000, upperBand: Number(upper) / 10000 })
  }
  const parsed = vector.safeParse(rows)
  return parsed.success ? parsed.data : null
}

// One service call owns the entire allocation. Never turn this into one write per fund.
function pension(ctx: ActionContext, token: string, path: string, write = false, body?: object) {
  return fetch(serverSvcUrl('pension-fund-service', 'pension-fund', 8162, '/api/v2/' + path), {
    method: write ? 'POST' : 'GET', cache: 'no-store', redirect: 'error', signal: ctx.signal,
    headers: {
      authorization: 'Bearer ' + token, 'x-request-id': ctx.requestId,
      ...(write ? { 'idempotency-key': ctx.requestId } : {}),
      ...(body && { 'content-type': 'application/json' }),
    },
    body: body && JSON.stringify(body),
  })
}

async function currentStrategy(ctx: ActionContext, token: string, strategyId: string, expected: unknown) {
  const response = await pension(ctx, token, 'strategies/' + strategyId)
  if (!response.ok) return denied(response.status)
  const row = strategy.safeParse(await response.json())
  if (!row.success || row.data.id !== strategyId || row.data.version !== expected) return denied(409)
  return row.data
}

async function portfolio(ctx: ActionContext, token: string, current: z.infer<typeof strategy>, proposed: z.infer<typeof vector>) {
  const source = await pension(ctx, token, 'funds')
  if (!source.ok) return denied(source.status)
  const selection = new Set([...proposed, ...current.allocations].map(line => line.fundId))
  const available = z.array(z.looseObject({ id: z.uuid() })).safeParse(await source.json())
  if (!available.success) return denied(502)
  const funds = z.object({
    id: z.uuid(), name: actor, currency: z.string().regex(/^[A-Z]{3}$/), riskClass: z.number().int(), status: z.literal('ACTIVE'),
    updatedAt: actor,
  }).array().safeParse(available.data.filter(row => selection.has(row.id)))
  if (!funds.success || funds.data.length !== selection.size || new Set(funds.data.map(row => row.id)).size !== selection.size) return denied(409)
  const { id, name, version, updatedAt, allocations } = current
  return Response.json({
    id, name, version, updatedAt, current: allocations, proposed, funds: funds.data.sort((a, b) => a.id.localeCompare(b.id)),
    scope: 'Replace the entire static vector. A separate approval and notice period precede application.',
  })
}

const propose: OperatorAction = {
  ...access, name: 'admin.bulk.proposePensionStrategy', effect: 'propose',
  description: 'Submit a complete static pension fund allocation for independent approval. The service controls eligibility and notice.',
  fields: {
    strategyId: id, expectedVersion: version,
    allocations: {
      type: 'array', required: true, maxItems: cap, items: { type: 'string' },
      description: '1–25 rows of fundUUID,weight,lowerBand,upperBand in integer basis points. Unique funds, total weight exactly 10000.',
    },
    effectiveDate: { type: 'string', format: 'date', required: true, description: 'Future effective date allowing the required notice' },
    reason: { type: 'string', required: true, maxLength: 500, description: 'Business reason for the allocation change, without personal data' },
  },
  validate: args => !!allocations(args.allocations) && String(args.reason).trim() === args.reason,
  review: withStaff(access.permission, async (args, ctx, token) => {
    const proposed = allocations(args.allocations)
    if (!proposed || String(args.effectiveDate) <= new Date().toISOString().slice(0, 10)) return denied(400)
    const current = await currentStrategy(ctx, token, z.uuid().parse(args.strategyId), args.expectedVersion)
    if (current instanceof Response) return current
    return portfolio(ctx, token, current, proposed)
  }),
  execute: withStaff(access.permission, async (args, ctx, token) => {
    const strategyId = z.uuid().parse(args.strategyId)
    const rows = allocations(args.allocations)
    if (!rows || ctx.reviewed?.id !== strategyId || ctx.reviewed.version !== args.expectedVersion
      || JSON.stringify(rows) !== JSON.stringify(ctx.reviewed.proposed)) return denied(409)
    const response = await pension(ctx, token, 'strategies/' + strategyId + '/changes', true, {
      allocations: rows, glidePath: [], reason: args.reason, effectiveDate: args.effectiveDate,
    })
    if (!response.ok) return denied(response.status)
    if (response.status !== 201) return denied(502)
    const result = change.parse(await response.json())
    if (result.strategyId !== strategyId || result.status !== 'PENDING_APPROVAL' || result.decidedBy || result.appliedAt
      || result.submittedBy !== principalNameFromToken(token) || result.reason !== args.reason || result.effectiveDate !== args.effectiveDate
      || JSON.stringify(result.proposedAllocations) !== JSON.stringify(rows)) return denied(502)
    return Response.json({ strategyId, changeId: result.id, status: result.status, funds: rows.length, effectiveDate: result.effectiveDate })
  }),
}

const decide: OperatorAction = {
  ...access, name: 'admin.bulk.decidePensionStrategy', effect: 'decide',
  description: 'Check one immutable pension allocation proposal as a different operator. Approval starts the notice period. Application is separate.',
  fields: {
    strategyId: id, expectedVersion: version, changeId: { ...id, description: 'Pending strategy change UUID' },
    approve: { type: 'boolean', required: true, description: 'Approve after independent review, or reject' },
  },
  review: withStaff(access.permission, async (args, ctx, token) => {
    const id = z.uuid().parse(args.changeId)
    const response = await pension(ctx, token, 'strategy-changes/' + id)
    if (!response.ok) return denied(response.status)
    const parsed = change.safeParse(await response.json())
    if (!parsed.success || parsed.data.id !== id || parsed.data.strategyId !== args.strategyId
      || parsed.data.status !== 'PENDING_APPROVAL' || parsed.data.decidedBy || parsed.data.decidedAt
      || parsed.data.participantNotificationDate || parsed.data.appliedAt) return denied(409)
    const row = parsed.data
    if (!independent(row.submittedBy, token, ctx)) return denied(403)
    if (args.approve && row.effectiveDate <= new Date().toISOString().slice(0, 10)) return denied(409)
    const current = await currentStrategy(ctx, token, row.strategyId, args.expectedVersion)
    if (current instanceof Response) return current
    const evidence = await portfolio(ctx, token, current, row.proposedAllocations)
    if (!evidence.ok) return evidence
    return Response.json({ ...await evidence.json(), change: row })
  }),
  execute: withStaff(access.permission, async (args, ctx, token) => {
    const stored = change.safeParse(ctx.reviewed?.change)
    if (!stored.success || stored.data.id !== args.changeId || stored.data.strategyId !== args.strategyId
      || stored.data.status !== 'PENDING_APPROVAL' || ctx.reviewed?.version !== args.expectedVersion) return denied(409)
    if (!independent(stored.data.submittedBy, token, ctx)) return denied(403)
    const suffix = args.approve ? '/approve' : '/reject'
    const response = await pension(ctx, token, 'strategy-changes/' + stored.data.id + suffix, true)
    if (!response.ok) return denied(response.status)
    if (response.status !== 200) return denied(502)
    const row = change.parse(await response.json())
    const before = stored.data
    if (row.id !== before.id || row.strategyId !== before.strategyId || row.submittedBy !== before.submittedBy
      || !row.decidedAt || row.submittedAt !== before.submittedAt || (!!args.approve !== !!row.participantNotificationDate)
      || row.status !== (args.approve ? 'APPROVED' : 'REJECTED') || row.decidedBy !== principalNameFromToken(token)
      || row.appliedAt || row.reason !== before.reason || row.effectiveDate !== before.effectiveDate
      || JSON.stringify(row.proposedAllocations) !== JSON.stringify(before.proposedAllocations)) return denied(502)
    return Response.json({ strategyId: row.strategyId, changeId: row.id, status: row.status, effectiveDate: row.effectiveDate, applied: false })
  }),
}

const report = z.object({
  statementUuid: z.uuid(), statementDate: z.iso.date(), currency: z.string().regex(/^[A-Z]{3}$/),
  reconciled: z.boolean().nullable(), matches: z.array(z.object({ matchType: z.enum(['EXACT', 'AMOUNT_DATE']) })),
  unmatchedStatementEntries: z.array(z.object({ sequence: z.number().int() })),
  unmatchedLedgerLines: z.array(z.object({ lineId: actor })),
})

const reconciliation: OperatorAction = {
  name: 'admin.bulk.nostroReconciliation', path: '/treasury/nostro', permission: 'treasury:nostro:read', effect: 'read',
  description: 'Reconcile one stored nostro statement against the ledger. Return counts and the bank verdict without account details.',
  fields: { statementId: { ...id, description: 'Stored statement UUID' } },
  execute: withStaff('treasury:nostro:read', async (args, ctx, token) => {
    const statementId = z.uuid().parse(args.statementId)
    const path = '/api/v1/treasury/nostro/statements/' + statementId + '/reconciliation'
    const response = await fetch(serverSvcUrl('treasury-service', 'treasury', 8160, path), {
      method: 'GET', cache: 'no-store', redirect: 'error', signal: ctx.signal,
      headers: { authorization: 'Bearer ' + token, 'x-request-id': ctx.requestId },
    })
    if (!response.ok) return denied(response.status)
    const parsed = report.safeParse(await response.json())
    if (!parsed.success || parsed.data.statementUuid !== statementId) return denied(502)
    const { statementDate, currency, reconciled, matches, unmatchedStatementEntries, unmatchedLedgerLines } = parsed.data
    if (reconciled && (unmatchedStatementEntries.length || unmatchedLedgerLines.length)) return denied(502)
    return Response.json({
      statementId, statementDate, currency, reconciled, matches: matches.length,
      unmatchedStatementEntries: unmatchedStatementEntries.length, unmatchedLedgerLines: unmatchedLedgerLines.length,
    })
  }),
}

const curvePath = '/api/v1/risk/curve-sets'
const curveAccess = 'balance-sheet:curves:upload'
const quoteLimit = 100

// Use the desk's native percent-to-decimal conversion and blocking rules. Reject
// malformed rows rather than silently dropping them as a clipboard parser might.
function curvePayload(args: Record<string, unknown>) {
  const values = z.object({
    asOf: z.iso.date(), provenance: z.enum(['production', 'synthetic']),
    sourceId: z.string(), quotes: z.array(z.string().max(40)).min(1).max(quoteLimit),
  }).strict().safeParse(args)
  if (!values.success) return null
  const { asOf, provenance, sourceId, quotes } = values.data
  const source = SOURCE_OPTIONS.find(option => option.id === sourceId && option.wire && !option.sandboxOnly)
  if (!source) return null
  const curves: FormState['curves'] = {}
  for (const quote of quotes) {
    const columns = quote.split(',')
    if (columns.length !== 3) return null
    const [key, tenor, rate] = columns
    const index = CURVE_INDICES.find(id => id === key)
    if (!index || (source.indices && !source.indices.includes(index))) return null
    if (!/^(ON|[1-9]\d{0,2}[DWMY])$/.test(tenor) || !/^-?(0|[1-9]\d?)(\.\d{1,6})?$/.test(rate)) return null
    const rows = curves[index] ??= []
    // Alias tenors have identical maturity. Preserve the exact submitted
    // spelling on the wire and only normalize for duplicate detection.
    const canonical = (t: string) => t === '1D' ? 'ON' : t === '7D' ? '1W' : t
    if (rows.some(row => canonical(row.tenor) === canonical(tenor))) return null
    rows.push({ tenor, rate })
  }
  const state = { asOf, provenance, sourceId, sourceOther: '', curves }
  if (formProblems(state).length) return null
  return toPayload(state)
}

const importCurves: OperatorAction = {
  name: 'admin.bulk.importCurves', path: '/balance-sheet/curve-sets', permission: curveAccess, effect: 'bulk',
  allowed: roles => hasPermission(roles, 'balance-sheet:view'),
  description: 'Store one new set of deposit quotes. It becomes the latest curve set for the valuation date.',
  fields: {
    asOf: { type: 'string', required: true, format: 'date', description: 'Valuation date through today' },
    provenance: { type: 'string', required: true, enum: ['synthetic', 'production'], description: 'Test or actual market data' },
    sourceId: {
      type: 'string', required: true, description: 'Named source for all quotes',
      enum: SOURCE_OPTIONS.filter(option => option.wire && !option.sandboxOnly).map(option => option.id),
    },
    quotes: {
      type: 'array', required: true, maxItems: quoteLimit, items: { type: 'string' },
      description: 'INDEX,TENOR,PERCENT rows for ' + CURVE_INDICES.join(', ') + '. Example ESTR,3M,2.50 means 2.50%.',
    },
  },
  validate: args => !!curvePayload(args),
  review: withStaff(curveAccess, async (args, ctx, token) => {
    const payload = curvePayload(args)
    if (!payload) return denied(400)
    const path = curvePath + '?limit=1&asOf=' + payload.asOf
    const response = await fetch(serverSvcUrl('risk-engine', 'risk', 8159, path), {
      method: 'GET', cache: 'no-store', redirect: 'error', signal: ctx.signal,
      headers: { authorization: 'Bearer ' + token, 'x-request-id': ctx.requestId },
    })
    if (!response.ok) return denied(response.status)
    const list = curveSetListSchema.safeParse(await response.json())
    if (!list.success || list.data.curveSets.length > 1) return denied(502)
    const latest = list.data.curveSets[0]
    if (latest && (latest.asOf !== payload.asOf || !z.uuid().safeParse(latest.id).success)) return denied(502)
    return Response.json({
      payload, previous: latest ? { id: latest.id, recordedAt: latest.recordedAt, provenance: latest.provenance } : null,
    })
  }),
  execute: withStaff(curveAccess, async (args, ctx, token) => {
    const payload = curvePayload(args)
    if (!payload || JSON.stringify(ctx.reviewed?.payload) !== JSON.stringify(payload)) return denied(409)
    const response = await fetch(serverSvcUrl('risk-engine', 'risk', 8159, curvePath), {
      method: 'POST', cache: 'no-store', redirect: 'error', signal: ctx.signal,
      headers: {
        authorization: 'Bearer ' + token, 'x-request-id': ctx.requestId,
        'idempotency-key': ctx.requestId, 'content-type': 'application/json',
      },
      body: JSON.stringify(payload),
    })
    if (!response.ok) return denied(response.status)
    if (response.status !== 201) return denied(502)
    const row = curveSetSchema.parse(await response.json())
    const indices = Object.keys(payload.curves)
    if (!z.uuid().safeParse(row.id).success || row.asOf !== payload.asOf || row.provenance !== payload.provenance
      || row.source !== payload.source || row.curves.length !== indices.length
      || indices.some(index => row.curves.find(curve => curve.index === index)?.pillars.length !== payload.curves[index].length)) return denied(502)
    return Response.json({ id: row.id, asOf: row.asOf, provenance: row.provenance, indices }, { status: 201 })
  }),
}

export const financialBatches: OperatorAction[] = [propose, decide, reconciliation, importCurves]
