// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import { backfillRequestSchema, voidRequestSchema } from '@/components/balance-sheet/contracts'
import { service } from './approvalService'
import { checker, confirmed, failure, independent } from './checker'
import type { ActionContext, OperatorAction } from './contract'

const permission = 'ledger-backfill:decide'
const planHash = z.string().regex(/^[a-f0-9]{64}$/)
const data = z.object({
  requestId: z.uuid(), executed: z.literal(false), complete: z.literal(false),
  plan: z.object({
    planHash, cutoverDate: z.iso.date(), executable: z.literal(true),
    tieOut: z.array(z.object({
      currency: z.string().regex(/^[A-Z]{3}$/), loansReceivableAfter: z.number().finite(),
      lendingUnpaidPrincipal: z.number().finite(), ties: z.literal(true),
    })).min(1),
    loans: z.array(z.object({
      loanId: z.uuid(), currency: z.string().regex(/^[A-Z]{3}$/), unsupportedReason: z.null().optional(),
      legs: z.array(z.object({ currency: z.string(), amount: z.number().finite() })),
    })).min(1),
  }),
})
const total = z.object({
  code: z.string().trim().min(1), currency: z.string().regex(/^[A-Z]{3}$/),
  debit: z.number().finite(), credit: z.number().finite(), net: z.number().finite(),
})
const dryRun = z.object({
  execution: data,
  glTotals: total.array().min(1).optional(), offsetGlTotals: total.array().min(1).optional(),
})

type Input = Record<string, unknown>
function ledgerDecision(name: string, reversal: boolean): OperatorAction {
  const branch = reversal ? 'voids' : 'requests'
  const schema = reversal ? voidRequestSchema : backfillRequestSchema
  const destination = '/balance-sheet/ledger-backfill' + (reversal ? '/voids' : '')
  const review = async ({ id }: Input, context: ActionContext) => {
    if (typeof id !== 'string' || !z.uuid().safeParse(id).success) return failure(400)
    const principal = await checker(context)
    const upstream = await service('lending-service', context, permission)
    if (!principal || !upstream) return failure(403)
    const url = upstream.baseUrl + '/api/v1/lending/ledger-backfill/' + branch + '/' + id
    const response = await upstream.fetcher(url)
    if (!response.ok) return failure(response.status)
    const parsed = schema.safeParse(await response.json().catch(() => null))
    if (!parsed.success) return failure(502)
    const row = parsed.data
    if (row.id !== id || row.state !== 'PROPOSED' || row.decidedBy || row.decidedAt || row.executedAt || row.executedBy
      || !row.proposedAt || !Number.isFinite(Date.parse(row.proposedAt)) || !planHash.safeParse(row.planHash).success
      || !row.loanCount || row.legCount <= 0 || reversal !== ('sourceRequestId' in row)
      || ('sourceRequestId' in row && (!z.uuid().safeParse(row.sourceRequestId).success || row.sourceRequestId === id))) return failure(409)
    if (!independent(row.proposedBy, principal, context)) return failure(403)

    // The lending service rebuilds the exact stored scope including the hidden
    // disbursement cutoff. This fixed dry-run flag never posts a journal. The
    // decision endpoint is independent of the separately authorized booking step.
    const preview = await upstream.fetcher(url + '/execute?execute=false', { method: 'POST' })
    if (!preview.ok) return failure(preview.status)
    const simulated = dryRun.safeParse(await preview.json().catch(() => null))
    if (!simulated.success || simulated.data.execution.requestId !== id) return failure(409)
    const { plan } = simulated.data.execution
    const totals = reversal ? simulated.data.offsetGlTotals : simulated.data.glTotals
    const date = 'voidDate' in row ? row.voidDate : row.cutoverDate
    if (!totals || plan.planHash !== row.planHash || plan.cutoverDate !== date || plan.loans.length !== row.loanCount
      || new Set(plan.loans.map(loan => loan.loanId)).size !== row.loanCount
      || plan.loans.reduce((sum, loan) => sum + loan.legs.length, 0) !== row.legCount
      || plan.loans.some(loan => loan.legs.some(leg => leg.currency !== loan.currency))
      || plan.tieOut.some(item => item.lendingUnpaidPrincipal !== item.loansReceivableAfter)) return failure(409)
    return Response.json({
      ...row, maker: row.proposedBy, version: row.planHash, operation: reversal ? 'VOID' : 'BACKFILL',
      totals, tieOut: plan.tieOut,
      consequence: reversal ? 'Reviews reversal of the displayed GL totals. Execution requires a separate authorized operation.'
        : 'Reviews the displayed GL movements. No entries are posted by this disposition.',
    })
  }
  return {
    name, permission, path: destination, effect: 'decide',
    description: 'Prepare independent review of one immutable ' + (reversal ? 'reversal' : 'ledger backfill') + ' plan. Execution is separate.',
    fields: {
      id: { type: 'string', required: true, format: 'uuid', description: 'Pending request UUID' },
      approve: { type: 'boolean', required: true, description: 'Approve or reject this exact plan' },
      reason: { type: 'string', required: true, minLength: 1, maxLength: 500, description: 'Audit rationale' },
    },
    validate: args => typeof args.reason === 'string' && !!args.reason.trim(),
    review,
    execute: async (args, context) => {
      const { id, approve, reason } = args
      if (typeof approve !== 'boolean' || typeof reason !== 'string' || !reason.trim()) return failure(400)
      const evidence = await review(args, context)
      if (!evidence.ok || !await confirmed(evidence, context) || context.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
      const upstream = await service('lending-service', context, permission)
      if (!upstream) return failure(403)
      const url = upstream.baseUrl + '/api/v1/lending/ledger-backfill/' + branch + '/' + id + '/decide'
      const result = await upstream.fetcher(url, {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ approve, reason: reason.trim() }),
      })
      if (!result.ok) return failure(result.status)
      const parsed = schema.safeParse(await result.json().catch(() => null))
      const expected = await evidence.json()
      if (!parsed.success || parsed.data.id !== id || parsed.data.proposedBy !== expected.maker
        || parsed.data.planHash !== expected.version || parsed.data.proposedAt !== expected.proposedAt
        || parsed.data.state !== (approve ? 'APPROVED' : 'REJECTED') || parsed.data.decidedBy !== await checker(context)
        || parsed.data.decisionReason !== reason.trim() || parsed.data.executedBy || parsed.data.executedAt) return failure(502)
      return Response.json({ id, state: parsed.data.state, executed: false })
    },
  }
}

export const ledgerReviews: OperatorAction[] = [
  ledgerDecision('admin.approvals.ledgerDecision', false),
  ledgerDecision('admin.approvals.ledgerVoidDecision', true),
]
