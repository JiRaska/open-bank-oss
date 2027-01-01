// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import { ROLES, type Permission } from '@/lib/auth/roles'
import { classifyApprovalRisk } from '@/lib/approvals/risk'
import { approvalHosts } from '@/lib/approvals/pendingUpstream'
import { service } from './approvalService'
import { checker, confirmed, failure, independent } from './checker'
import type { ActionContext, OperatorAction } from './contract'

// Each service admits only these native, already paused actions. A checker cannot
// send the maker's command, sign an order, change its target or select a service.
const queues = [
  {
    name: 'admin.approvals.lendingDisposition', domain: 'lending', permission: 'operator-approvals:decide',
    key: approvalHosts['lending'], collection: 'lending', operations: ['lending.disburse', 'lending.collateralRegister'],
    checkers: [ROLES.LENDING_OFFICER, ROLES.ADMIN],
  },
  {
    name: 'admin.approvals.transactionDisposition', domain: 'transaction', permission: 'operator-approvals:decide',
    key: approvalHosts['transaction'], collection: 'transactions', operations: ['transaction.reverse'],
    checkers: [ROLES.OPERATOR, ROLES.ADMIN],
  },
  {
    name: 'admin.approvals.domesticPaymentDisposition', domain: 'domestic-payment', permission: 'operator-approvals:decide',
    key: approvalHosts['domestic-payment'], collection: 'domestic-payments', operations: ['domestic-payment.transitionStatus'],
    checkers: [ROLES.OPERATOR, ROLES.ADMIN, ROLES.PAYMENTS],
  },
  {
    name: 'admin.approvals.clearingDisposition', domain: 'clearing', permission: 'operator-approvals:decide',
    key: approvalHosts['clearing'], collection: 'clearing', operations: ['clearingBatch.settle'],
    checkers: [ROLES.PAYMENTS, ROLES.ADMIN],
  },
  {
    name: 'admin.approvals.fxDisposition', domain: 'fx', permission: 'operator-approvals:decide',
    key: approvalHosts['fx'], collection: 'fx', operations: ['fx.convert'],
    checkers: [ROLES.OPERATOR, ROLES.ADMIN],
  },
  {
    name: 'admin.approvals.ledgerDisposition', domain: 'ledger', permission: 'operator-approvals:decide',
    key: approvalHosts['ledger'], collection: 'journals', operations: ['ledger.reverse'],
    checkers: [ROLES.OPERATOR, ROLES.ADMIN],
  },
  {
    name: 'admin.approvals.swiftDisposition', domain: 'swift', permission: 'operator-approvals:decide',
    key: approvalHosts['swift'], collection: 'swift', operations: ['swift.send'],
    checkers: [ROLES.OPERATOR, ROLES.ADMIN, ROLES.PAYMENTS],
  },
  {
    name: 'admin.approvals.sepaPaymentDisposition', domain: 'sepa-payment', permission: 'operator-approvals:decide',
    key: approvalHosts['sepa-payment'], collection: 'sepa-payments', operations: ['sepaPayment.transitionStatus'],
    checkers: [ROLES.OPERATOR, ROLES.ADMIN, ROLES.PAYMENTS],
  },
  {
    name: 'admin.approvals.sepaInstantDisposition', domain: 'sepa-instant', permission: 'operator-approvals:decide',
    key: approvalHosts['sepa-instant'], collection: 'sepa-instant', operations: ['sctInstPayment.recall'],
    checkers: [ROLES.OPERATOR, ROLES.ADMIN, ROLES.PAYMENTS],
  },
  {
    name: 'admin.approvals.accountDisposition', domain: 'account', permission: 'operator-approvals:decide',
    key: approvalHosts['account'], collection: 'accounts', operations: ['account.freeze'],
    checkers: [ROLES.OPERATOR, ROLES.ADMIN],
  },
  {
    name: 'admin.approvals.consentDisposition', domain: 'consent', permission: 'operator-approvals:decide',
    key: approvalHosts['consent'], collection: 'consents', operations: ['consent.grant', 'consent.revoke'],
    checkers: [ROLES.OPERATOR, ROLES.ADMIN],
  },
  {
    name: 'admin.approvals.balanceDisposition', domain: 'balance', permission: 'operator-approvals:decide',
    key: approvalHosts['balance'], collection: 'balances', operations: ['balance.credit', 'balance.debit'],
    checkers: [ROLES.OPERATOR, ROLES.ADMIN],
  },
  {
    name: 'admin.approvals.billingDisposition', domain: 'billing', permission: 'operator-approvals:decide',
    key: approvalHosts['billing'], collection: 'fees', operations: ['billing.post', 'billing.reverse'],
    checkers: [ROLES.OPERATOR, ROLES.ADMIN],
  },
] as const

type Queue = typeof queues[number]
export type ReviewedServiceKey = Queue['key']

export function checkedQueue(domain: string, operation: string) {
  return queues.find(queue => queue.domain === domain && (queue.operations as readonly string[]).includes(operation))
}

const pending = z.object({
  id: z.uuid(), domain: z.string(), action: z.string(), resourceId: z.string().nullable(),
  status: z.literal('PENDING'),
  // OffsetDateTime.toString() omits zero seconds. Echo the exact native value for the store binding.
  createdAt: z.iso.datetime({ offset: true }).or(z.iso.datetime({ offset: true, precision: -1 })),
  makerId: z.string().min(1), makerActorKind: z.literal('HUMAN'),
  decidedBy: z.null(), summary: z.string().trim().min(1).max(8192),
})
const proof = z.object({
  approval: pending, requestFingerprint: z.string().trim().min(1).max(256), dispositionOnly: z.literal(true),
})
const receipt = pending.extend({
  decidedBy: z.string().min(1), status: z.enum(['APPROVED', 'REJECTED']),
})

function allows(queue: Queue, roles: string[]) {
  return queue.checkers.some(grant => roles.includes(grant))
}

async function openQueue(queue: Queue, ctx: ActionContext) {
  const grant: Permission = queue.permission
  if (!allows(queue, ctx.roles)) return null
  return service(queue.key, ctx, grant)
}

// Reject cut, redacted, unbound or unparseable evidence. Keep decimal strings in
// the original summary. JSON parsing is solely to check its bounded shape.
function complete(row: z.infer<typeof pending>) {
  const prefix = 'action=' + row.action + ' endpoint='
  const separator = ' resource=' + (row.resourceId ?? '-') + ' args='
  const at = row.summary.indexOf(separator)
  if (!row.summary.startsWith(prefix) || at <= prefix.length || row.summary.includes('***') || row.summary.endsWith('…')) return false
  try {
    const data = JSON.parse(row.summary.slice(at + separator.length))
    return data !== null && typeof data === 'object' && !Array.isArray(data) && Object.keys(data).length > 0
  } catch {
    return false
  }
}

function boundDecision(queue: Queue): OperatorAction {
  const base = '/api/v1/' + queue.collection + '/approvals/'
  const review = async ({ id, approve }: Record<string, unknown>, ctx: ActionContext) => {
    if (!z.uuid().safeParse(id).success || typeof approve !== 'boolean') return failure(400)
    const principal = await checker(ctx)
    const upstream = await openQueue(queue, ctx)
    if (!principal || !upstream) return failure(403)
    const response = await upstream.fetcher(upstream.baseUrl + base + id + '/review')
    if (response.status !== 200) return failure(response.ok ? 502 : response.status)
    const record = proof.safeParse(await response.json().catch(() => null))
    if (!record.success) return failure(409)
    const row = record.data.approval
    if (row.id !== id || checkedQueue(row.domain, row.action) !== queue || !complete(row)) return failure(409)
    if (!independent(row.makerId, principal, ctx)) return failure(403)
    return Response.json({
      ...row, requestFingerprint: record.data.requestFingerprint, riskClass: classifyApprovalRisk(row.domain, row.action),
      approve, maker: row.makerId, checkerOnly: true, executed: false,
      consequence: approve
        ? 'One independent vote on this exact command. Only the maker may retry under native signing and execution rules.'
        : 'Reject this request. A new review requires a new proposal.',
    })
  }
  return {
    name: queue.name, permission: queue.permission, path: '/approvals', effect: 'decide', retype: 'id',
    allowed: roles => allows(queue, roles),
    description: 'Record a separate human vote on a pending ' + queue.domain + ' case. No payment or maker retry.',
    fields: {
      id: { type: 'string', required: true, format: 'uuid', description: 'Exact approval UUID from this source' },
      approve: { type: 'boolean', required: true, description: 'Independent disposition after inspecting the service evidence' },
    },
    review,
    async execute(args, ctx) {
      const current = await review(args, ctx)
      if (!current.ok || !await confirmed(current, ctx) || ctx.signal.aborted) return failure(current.ok ? 409 : current.status)
      const upstream = await openQueue(queue, ctx)
      if (!upstream) return failure(403)
      const { id, action, createdAt, requestFingerprint, approve, summary, maker, resourceId } = await current.json()
      const response = await upstream.fetcher(upstream.baseUrl + base + id + '/review', {
        method: 'PATCH', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ approve, requestFingerprint, action, createdAt }),
      })
      if (response.status !== 200) return failure(response.ok ? 502 : response.status)
      const parsed = receipt.safeParse(await response.json().catch(() => null))
      const actor = await checker(ctx)
      if (!parsed.success || !actor) return failure(502)
      const saved = parsed.data
      if (saved.id !== id || saved.domain !== queue.domain || saved.action !== action || saved.resourceId !== resourceId
        || saved.createdAt !== createdAt || saved.summary !== summary || saved.makerId !== maker
        || saved.decidedBy !== actor || saved.status !== (approve ? 'APPROVED' : 'REJECTED')) return failure(502)
      return Response.json({ id, domain: saved.domain, action, status: saved.status, executed: false, makerRetryRequired: approve })
    },
  }
}

export const pendingDecisions = queues.map(boundDecision)
