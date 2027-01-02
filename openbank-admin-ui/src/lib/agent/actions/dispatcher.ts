// SPDX-License-Identifier: Apache-2.0
import { createHash, randomUUID } from 'node:crypto'
import type { NextRequest } from 'next/server'
import { hasPermission, pathAllowedByRoles, ROLES } from '@/lib/auth/roles'
import { looksSteppedUp } from '@/lib/auth/authContext'
import type { ActionContext, OperatorAction } from './contract'
import { operatorCeiling } from './delegation'
import { actionDefinition, checkedArguments } from './schema'
import { approvalActions } from './approvals'
import { batchActions } from './batch'
import { formActions } from './forms'

export const operatorActions = [...approvalActions, ...batchActions, ...formActions]
export interface Staff {
  id: string
  accessToken: string
  roles: string[]
  acr?: string
  authTime?: number
  error?: string
}
const duration = 90_000
const capacity = 2048
// The ticket lives at the issuing replica. A restart or another replica cannot
// recognize it and therefore cannot dispatch it. Never re-create a missing ticket.
const shared = globalThis as typeof globalThis & { operatorReviews?: Map<string, Ticket>, operatorDispositions?: Map<string, number> }
const reviews = shared.operatorReviews ??= new Map<string, Ticket>()
// Domain writes can time out after taking effect. Keep a short consumed
// fingerprint for exact resubmissions, even when a client asks for a new
// draft instead of replaying the old ticket. No evidence is retained.
const dispatched = shared.operatorDispositions ??= new Map<string, number>()
type Ticket = { challenge?: string, owner: string, fingerprint: string, expiresAt: number, requestId: string }

function digest(value: unknown): string {
  return createHash('sha256').update(JSON.stringify(value)).digest('hex')
}

function normalized(input: unknown): unknown {
  if (Array.isArray(input)) return input.map(normalized)
  if (input && typeof input === 'object') {
    return Object.fromEntries(Object.entries(input).sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0)
      .map(([key, value]) => [key, normalized(value)]))
  }
  return input
}

export function visibleActions(roles: string[]) {
  if (!roles.some(role => role === ROLES.ADMIN || role === ROLES.OPERATOR)) return []
  if (!hasPermission(roles, 'agent:view') || !hasPermission(roles, 'agent:execute') || roles.includes(ROLES.DEMO)) return []
  return operatorActions.filter(tool => hasPermission(roles, tool.permission) && pathAllowedByRoles(tool.path, roles)
    && (!tool.allowed || tool.allowed(roles)))
}

export function actionTools(roles: string[]) {
  return visibleActions(roles).map(actionDefinition)
}

type ActionRequest = {
  name: string
  arguments: unknown
  ticket?: string
  confirmed?: boolean
  confirmation?: string
  challenge?: string
}
export class ActionError extends Error {
  constructor(public status: number, reason: string) { super(reason) }
}

async function safeResult(response: Response) {
  if (!response.ok) {
    const status = [400, 401, 403, 404, 409, 412, 422, 429].includes(response.status) ? response.status : 502
    throw new ActionError(status, status === 502 ? 'outcome_unknown' : 'domain_refused')
  }
  if (response.status === 204) return { status: 204 }
  const value = await response.json()
  if (!value || typeof value !== 'object') throw new ActionError(502, 'outcome_unknown')
  return value
}

function logEvent(action: OperatorAction, context: ActionContext, session: string, phase: string) {
  console.info(JSON.stringify({
    event: 'operator.action', channel: 'mcp', session, actor: context.userId,
    action: action.name, effect: action.effect, requestId: context.requestId, phase,
  }))
}

// Domain calls never take a URL, identity, authorization header or HTTP method from MCP.
export async function dispatchAction(
  request: NextRequest, staff: Staff, command: ActionRequest, mode: 'prepare' | 'inspect' | 'commit',
) {
  const action = visibleActions(staff.roles).find(item => item.name === command.name)
  const args = command.arguments
  if (!staff.id || !staff.accessToken || staff.error || !action || !checkedArguments(action, args) || (action.validate && !action.validate(args))) {
    throw new ActionError(400, 'unavailable_or_invalid')
  }
  if (mode !== 'prepare' && (action.effect === 'read' || (mode === 'commit' && (command.confirmed !== true || typeof command.challenge !== 'string'))
    || typeof command.ticket !== 'string')) throw new ActionError(403, 'review_required')
  if (!looksSteppedUp(staff)) throw new ActionError(403, 'step_up_required')
  const signal = AbortSignal.timeout(25_000)
  const session = await operatorCeiling(staff.accessToken, staff.id, staff.roles, signal)
  if (!session || !visibleActions(session.roles).includes(action)) throw new ActionError(403, 'operator_session_required')
  const sessionId = session.id
  const owner = digest([sessionId, [...session.roles].sort(), staff.id, staff.authTime, staff.acr, [...staff.roles].sort(), digest(staff.accessToken)])
  const ticket = mode !== 'prepare' && command.ticket ? reviews.get(command.ticket) : undefined
  if (mode !== 'prepare' && (!ticket || ticket.owner !== owner || ticket.expiresAt <= Date.now())) {
    throw new ActionError(409, 'review_expired')
  }
  const ctx = {
    userId: staff.id, roles: session.roles, requestId: ticket?.requestId ?? randomUUID(), signal, request,
    preparedAt: ticket ? ticket.expiresAt - duration : Date.now(),
  }
  logEvent(action, ctx, sessionId, mode)
  try {
    if (action.effect === 'read') {
      const result = await safeResult(await action.execute(args, ctx))
      logEvent(action, ctx, sessionId, 'read')
      return { state: 'read', requestId: ctx.requestId, result }
    }
    if (action.effect === 'decide' && !action.review) throw new ActionError(403, 'evidence_required')
    const evidence = action.review ? await safeResult(await action.review(args, ctx)) : {}
    const snapshot = { tool: action.name, effect: action.effect, fields: args, evidence, target: action.path }
    const fingerprint = digest(normalized(snapshot))
    const intent = digest([staff.id, action.name, normalized(args)])
    if (mode === 'prepare') {
      const now = Date.now()
      for (const [id, until] of dispatched) if (until <= now) dispatched.delete(id)
      if (dispatched.has(intent)) throw new ActionError(409, 'reconcile_first')
      for (const [id, entry] of reviews) if (entry.expiresAt <= now) reviews.delete(id)
      // Coalesce identical pending drafts. Two tabs reviewing the same
      // operation must contend for the same single-use disposition.
      for (const [id, entry] of reviews) {
        if (entry.owner === owner && entry.fingerprint === fingerprint) {
          return { state: 'awaiting_human', ticket: id, expiresAt: entry.expiresAt, requestId: entry.requestId }
        }
      }
      if (reviews.size + dispatched.size >= capacity) throw new ActionError(429, 'review_capacity')
      const id = randomUUID()
      const expiresAt = ctx.preparedAt + duration
      reviews.set(id, { owner, fingerprint, expiresAt, requestId: ctx.requestId })
      logEvent(action, ctx, sessionId, 'awaiting_human')
      return { state: 'awaiting_human', ticket: id, expiresAt, requestId: ctx.requestId }
    }
    if (!ticket || !command.ticket || ticket.fingerprint !== fingerprint || ticket.expiresAt <= Date.now()
      || !looksSteppedUp(staff) || reviews.get(command.ticket) !== ticket) throw new ActionError(409, 'review_changed_or_consumed')
    if (mode === 'inspect') {
      // The evidence and the confirmation challenge never enter the MCP result.
      ticket.challenge = randomUUID()
      return { snapshot, challenge: ticket.challenge, requestId: ctx.requestId }
    }
    if (action.retype || action.retypeEvidence) {
      const expected = action.retypeEvidence ? evidence[action.retypeEvidence] : args[action.retype!]
      if (typeof expected !== 'string' || !expected.trim() || typeof command.confirmation !== 'string'
        || command.confirmation.trim() !== expected) {
        throw new ActionError(403, 'target_confirmation_required')
      }
    } else if (command.confirmation !== undefined) throw new ActionError(400, 'unexpected_confirmation')
    if ((dispatched.get(intent) ?? 0) > Date.now()) throw new ActionError(409, 'reconcile_first')
    if (!ticket.challenge || ticket.challenge !== command.challenge || !reviews.delete(command.ticket)) {
      throw new ActionError(409, 'review_required')
    }
    // No await between the atomic consume and dispatch. A failure is never retried automatically.
    dispatched.set(intent, Date.now() + duration)
    if (action.previewOnly) throw new ActionError(403, 'preview_only')
    const response = await action.execute(args, { ...ctx, reviewed: evidence })
    const result = await safeResult(response)
    logEvent(action, ctx, sessionId, response.status === 202 ? 'accepted' : 'completed')
    return { state: response.status === 202 ? 'accepted' : 'completed', result, requestId: ctx.requestId }
  } catch (error) {
    logEvent(action, ctx, sessionId, error instanceof ActionError && error.status < 500 ? 'denied' : 'unknown')
    if (error instanceof ActionError) throw error
    throw new ActionError(502, 'outcome_unknown')
  }
}
