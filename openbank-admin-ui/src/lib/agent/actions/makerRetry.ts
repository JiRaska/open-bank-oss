// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import { auth } from '@/auth'
import { ROLES, hasPermission } from '@/lib/auth/roles'
import { approvalHosts } from '@/lib/approvals/pendingUpstream'
import { service } from './approvalService'
import { checkedQueue } from './pendingDecisions'
import { checkedArguments } from './schema'
import type { ActionContext, ActionField, OperatorAction } from './contract'
import type { MakerArgs, MakerCommand } from './makerContract'
import { financialCommands } from './makerFinancial'
import { railCommands } from './makerRails'

const accountFreeze: MakerCommand = {
  action: 'account.freeze', key: approvalHosts.account, permission: 'accounts:freeze',
  roles: [ROLES.ADMIN, ROLES.OPERATOR], method: 'POST',
  description: 'Resubmit the original account freeze after an independent vote.',
  fields: {
    accountId: { type: 'string', required: true, format: 'uuid', description: 'Original account UUID' },
    reason: { type: 'string', required: true, maxLength: 500, description: 'Original reason for the freeze' },
  },
  endpoint: args => '/api/v1/accounts/' + args.accountId + '/freeze',
  body: args => ({ reason: args.reason }),
}

const approvalId: ActionField = {
  type: 'string', required: true, format: 'uuid', description: 'Original approval UUID returned with PENDING_APPROVAL',
}
function failure(status: number) {
  return Response.json({ error: 'maker_retry_unavailable' }, { status })
}

function allowed(command: MakerCommand, roles: string[]) {
  return !roles.includes(ROLES.DEMO) && hasPermission(roles, command.permission)
    && hasPermission(roles, 'agent:execute') && command.roles.some(role => roles.includes(role))
}

// The staff channel authenticates the bearer. This claim supplies only the native
// ledger DTO's mandatory reversedBy field. The owning service authorizes every call.
function subjectOf(token: string): string | null {
  try {
    const payload = JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString('utf8'))
    return z.uuid().safeParse(payload.sub).data ?? null
  } catch {
    return null
  }
}

async function authorized(command: MakerCommand, context: ActionContext) {
  const staff = (await auth())?.user
  if (!staff?.accessToken || staff.error || staff.id !== context.userId || !staff.roles ||
    !allowed(command, staff.roles) || !allowed(command, context.roles) ||
    !context.roles.every(role => staff.roles?.includes(role))) return null
  context.signal.throwIfAborted()
  return staff.accessToken
}

function endpoint(command: MakerCommand, args: MakerArgs) {
  const path = command.endpoint(args)
  // Segment values come from the closed command schema. Fixed service and
  // command names must also belong to the same explicitly reviewed queue.
  if (!/^\/api\/v1\/[\w/-]+(?:\?[^#\s\\]*)?$/.test(path) || path.includes('//') || path.includes('/../')) return null
  return path
}

function retry(name: string, command: MakerCommand): OperatorAction {
  const fields = { ...command.fields, approvalId }
  const action: OperatorAction = {
    name, permission: command.permission, path: '/system/agent',
    description: 'After independent approval, original maker only. ' + command.description + ' Keep the exact original payload and key. Never retry an unknown outcome.',
    effect: 'submit', fields, retype: 'approvalId',
    allowed: roles => allowed(command, roles),
    validate: args => command.validate?.(args) ?? true,
    async review(args, ctx) {
      if (!checkedArguments(action, args) || action.validate?.(args) === false) return failure(400)
      const token = await authorized(command, ctx)
      if (!token) return failure(403)
      if (command.action === 'ledger.reverse' && !subjectOf(token)) return failure(403)
      const queue = Object.keys(approvalHosts).some(domain => checkedQueue(domain, command.action)?.key === command.key)
      if (!queue || !endpoint(command, args)) return failure(409)
      return Response.json({
        approvalId: args.approvalId, action: command.action, source: command.key,
        makerRetry: true, executed: false,
        consequence: 'Submit the original command once. The service rechecks the maker, vote, expiry, command and execution policy.',
      })
    },
    async execute(args, ctx) {
      if (!action.review) return failure(409)
      const current = await action.review(args, ctx)
      if (!current.ok) return current
      const proof = await current.json()
      if (ctx.reviewed?.makerRetry !== true || ctx.reviewed.approvalId !== args.approvalId
        || ctx.reviewed.action !== command.action || ctx.reviewed.source !== proof.source) return failure(409)
      const token = await authorized(command, ctx)
      if (!token) return failure(403)
      const requestId = command.action === 'fx.convert' ? String(args.originalIdempotencyKey) : ctx.requestId
      const target = await service(command.key, { ...ctx, requestId }, command.permission)
      const route = endpoint(command, args)
      if (!target || !route) return failure(403)
      const subject = subjectOf(token)
      if (!subject && command.action === 'ledger.reverse') return failure(403)
      const payload = command.body(args, { subject: subject ?? '', requestId })
      const headers = new Headers({ 'X-Approval-Id': String(args.approvalId) })
      if (command.action === 'consent.grant') {
        if (args.originalRequestId) headers.set('X-Request-ID', String(args.originalRequestId))
      } else {
        headers.set('X-Request-Id', ctx.requestId)
      }
      if (command.action === 'swift.send' && args.orderingPartyId) {
        headers.set('X-Customer-Party-Id', String(args.orderingPartyId))
      }
      if (payload !== null) headers.set('Content-Type', 'application/json')
      const response = await target.fetcher(target.baseUrl + route, {
        method: command.method, headers, body: payload === null ? undefined : JSON.stringify(payload),
      })
      // Return no native response body, account details or checker identity to the agent.
      if (!response.ok) return failure(response.status)
      return Response.json({ approvalId: args.approvalId, action: command.action, httpStatus: response.status },
        { status: response.status === 202 ? 202 : 200 })
    },
  }
  return action
}

// Attach one static MCP name per command. A checker cannot obtain a maker
// action by editing a vote, an HTTP verb, a domain key or a request URL.
const commands = [accountFreeze, ...financialCommands, ...railCommands]
const names = {
  'account.freeze': 'admin.form.retry.account.freeze',
  'balance.credit': 'admin.form.retry.balance.credit',
  'balance.debit': 'admin.form.retry.balance.debit',
  'billing.post': 'admin.form.retry.billing.post',
  'billing.reverse': 'admin.form.retry.billing.reverse',
  'clearingBatch.settle': 'admin.form.retry.clearingBatch.settle',
  'consent.grant': 'admin.form.retry.consent.grant',
  'consent.revoke': 'admin.form.retry.consent.revoke',
  'domestic-payment.transitionStatus': 'admin.form.retry.domestic-payment.transitionStatus',
  'fx.convert': 'admin.form.retry.fx.convert',
  'ledger.reverse': 'admin.form.retry.ledger.reverse',
  'lending.disburse': 'admin.form.retry.lending.disburse',
  'lending.collateralRegister': 'admin.form.retry.lending.collateralRegister',
  'sctInstPayment.recall': 'admin.form.retry.sctInstPayment.recall',
  'sepaPayment.transitionStatus': 'admin.form.retry.sepaPayment.transitionStatus',
  'swift.send': 'admin.form.retry.swift.send',
  'transaction.reverse': 'admin.form.retry.transaction.reverse',
} as const

export const makerRetries = Object.entries(names).map(([action, name]) => {
  const matches = commands.filter(candidate => candidate.action === action)
  if (matches.length !== 1) throw new Error('Invalid maker command inventory for ' + action)
  return retry(name, matches[0])
})
