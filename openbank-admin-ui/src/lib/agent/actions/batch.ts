// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import { hasPermission } from '@/lib/auth/roles'
import { withStaff, independent } from './staff'
import { financialBatches } from './financialBatches'
import { identityActions } from './identity'
import { serverSvcUrl } from '@/lib/services/bff'
import {
  isClientId, isUuid, REASON_CODES, UPSTREAM_PREFIX, isRequestKey, matchOperatorRoute, operatorBody, operatorQuery,
} from '@/lib/delegations/mcpOperator'
import type { ActionContext, ActionField, OperatorAction } from './contract'

type Input = Record<string, unknown>
const uuid = z.string().refine(isUuid)
const count = z.number().int().nonnegative()
const actor = z.string().trim().min(1)
const campaignId: ActionField = { type: 'string', required: true, format: 'uuid', description: 'Campaign UUID' }
const runId: ActionField = { ...campaignId, description: 'Bulk run UUID' }

function failure(status: number) {
  return Response.json({ error: 'bulk_action_unavailable' }, { status })
}

// Like the campaign BFF, send no body or actor. Keep real refusal statuses:
// the UI's lifecycle adapter wraps conflicts and outages in HTTP 200.
async function campaignRequest(ctx: ActionContext, token: string, id: string, suffix: string, method: 'GET' | 'POST' = 'GET') {
  if (!isUuid(id)) return failure(400)
  const path = '/api/v1/campaigns/' + id + suffix
  return fetch(serverSvcUrl('campaign-service', 'campaign', 8128, path), {
    method, cache: 'no-store', redirect: 'error', signal: ctx.signal,
    headers: {
      authorization: 'Bearer ' + token, 'x-request-id': ctx.requestId,
      ...(method === 'POST' ? { 'idempotency-key': ctx.requestId } : {}),
    },
  })
}

// BulkAdmissionService accepts a lower configured cap but rejects anything
// above this service ceiling. A segment revision fixes criteria, not membership.
const maxAudience = 100_000
const run = z.object({
  id: uuid, campaignId: uuid, state: z.enum(['PREPARING', 'RUNNING', 'HELD', 'COMPLETED']),
  admitted: count, failures: count, audienceCount: count.max(maxAudience).nullish(), snapshotAt: z.iso.datetime({ offset: true }).nullish(), updatedAt: z.string().min(1),
})
const campaign = z.object({
  id: uuid, state: z.literal('ACTIVE'), updatedAt: z.string().min(1),
  createdBy: actor, approvedBy: actor, segmentRef: z.object({ name: actor, version: count.positive() }),
})

async function progress(args: Input, ctx: ActionContext, token: string) {
  const id = String(args.campaignId)
  if (args.runId && !isUuid(String(args.runId))) return failure(400)
  const suffix = args.runId ? '/bulk-runs/' + args.runId : '/bulk-runs'
  const response = await campaignRequest(ctx, token, id, suffix)
  if (!response.ok) return failure(response.status)
  const body = await response.json()
  const parsed = run.array().parse(args.runId ? [body] : body)
  if (parsed.some(row => row.campaignId !== id || (args.runId && args.runId !== row.id))) return failure(409)
  return Response.json({ runs: parsed })
}

const reviewCampaign = withStaff('campaign:create', async (args, ctx, token) => {
  const id = String(args.campaignId)
  const response = await campaignRequest(ctx, token, id, '')
  if (!response.ok) return failure(response.status)
  const parsed = campaign.safeParse(await response.json())
  if (!parsed.success || parsed.data.id !== id || parsed.data.createdBy.toLowerCase() === parsed.data.approvedBy.toLowerCase()) return failure(409)
  const { segmentRef, updatedAt } = parsed.data
  let latest: z.infer<typeof run> | null
  if (args.runId) {
    if (!isUuid(String(args.runId))) return failure(400)
    const source = await campaignRequest(ctx, token, id, '/bulk-runs/' + args.runId)
    if (!source.ok) return failure(source.status)
    const current = run.extend({ createdBy: actor }).parse(await source.json())
    if (current.id !== args.runId || current.campaignId !== id || current.state !== 'HELD'
      || current.updatedAt !== args.expectedUpdatedAt) return failure(409)
    if (!independent(current.createdBy, token, ctx)) return failure(403)
    if ((current.snapshotAt == null) !== (current.audienceCount == null)
      || (current.audienceCount == null && (current.admitted || current.failures))) return failure(409)
    latest = run.parse(current)
  } else {
    const source = await campaignRequest(ctx, token, id, '/bulk-runs')
    if (!source.ok) return failure(source.status)
    const runs = run.array().parse(await source.json())
    latest = runs[0] ?? null
    if (runs.some(row => row.campaignId !== id || row.state !== 'COMPLETED')
      || (latest?.id ?? null) !== (args.previousRunId ?? null)) return failure(409)
  }
  // Only an already frozen HELD job resumes from a specific audience.
  // A previous completed job gives no assurance about a new extraction.
  const snapshot = args.runId && latest?.snapshotAt ? latest : null
  return Response.json({
    campaignId: id, segmentRef, updatedAt, latest,
    audience: {
      selection: snapshot ? 'STORED_SNAPSHOT' : 'LIVE_SEGMENT_AT_EXTRACTION',
      snapshotAt: snapshot?.snapshotAt ?? null, count: snapshot?.audienceCount ?? null,
      maximumRecipients: maxAudience,
      scope: snapshot
        ? 'Continue the same stored audience from its saved cursor. A failed page may be revisited.'
        : 'Membership and count may change until extraction. The service freezes the live segment after confirmation.',
      limit: 'The service may enforce a lower limit or hold the entire job before admission.',
    },
    outcome: 'Acceptance records one job. Admission and delivery can fail or pause. Check campaignProgress before retrying.',
  })
})

// Each call is a single service-owned job. No fan-out, automatic retries or
// caller-selected recipients. A new start must acknowledge the previous run.
const submitRun = withStaff('campaign:create', async (args, ctx, token) => {
  if (args.runId && !isUuid(String(args.runId))) return failure(400)
  const suffix = args.runId ? '/bulk-runs/' + args.runId + '/resume' : '/bulk-runs'
  const response = await campaignRequest(ctx, token, String(args.campaignId), suffix, 'POST')
  if (!response.ok) return failure(response.status)
  // A 202 may also represent a policy proposal. An unrecognized response
  // is an unknown outcome, never proof that an admission job exists.
  const parsed = run.safeParse(await response.json().catch(() => null))
  if (!parsed.success) return failure(502)
  const result = parsed.data
  if (result.campaignId !== args.campaignId || (args.runId && result.id !== args.runId)
    || (!args.runId && args.previousRunId === result.id)) return failure(502)
  return Response.json(result, { status: 202 })
})

// Campaign Studio's enrol button uses this same bounded admission API.
export const campaignAdmission: Omit<OperatorAction, 'name'> = {
  path: '/campaigns', permission: 'campaign:create', effect: 'bulk',
  description: 'Start one approved live segment run, up to 100000 parties. Membership is fixed during extraction.',
  fields: { campaignId, previousRunId: { ...runId, required: false, description: 'Latest completed run UUID. Omit only for the first run.' } },
  review: reviewCampaign, execute: submitRun,
}

const client = z.object({
  clientId: z.string().refine(isClientId), activeGrants: count, activeConnections: count,
  connectedParties: count, suspensionState: z.enum(['ACTIVE', 'SUSPENDED']), suspensionRevision: count.nullable(),
})
const approval = z.object({
  id: uuid, clientId: z.string().refine(isClientId), operation: z.enum(['BULK_REVOKE', 'UNSUSPEND']),
  reasonCode: z.enum(REASON_CODES), state: z.enum(['PROPOSED', 'REJECTED', 'EXECUTED']), proposedBy: actor,
})
const publicApproval = approval.omit({ proposedBy: true })
const delegation = { path: '/delegations/mcp-channel', permission: 'delegations:mcp-operate' } as const

// Reuse the operator BFF's route allowlist, role checks and exact body serializers.
async function operator(ctx: ActionContext, token: string, path: string[], input?: Input) {
  const method = input ? 'POST' : 'GET'
  const route = matchOperatorRoute(method, path)
  if (!route || !hasPermission(ctx.roles, route.permission)) return failure(403)
  const filters = path[0] === 'breakglass-reviews' ? 'state=OPEN&limit=200' : 'state=PROPOSED&limit=200'
  const query = operatorQuery(route, new URLSearchParams(route.query ? filters : ''))
  if ('error' in query) return failure(400)
  const headers: Record<string, string> = { authorization: 'Bearer ' + token }
  let body: string | undefined
  if (input) {
    const parsed = operatorBody(route, input)
    if ('error' in parsed || !isRequestKey(ctx.requestId)) return failure(400)
    body = parsed.body
    headers['content-type'] = 'application/json'
    headers['x-request-id'] = ctx.requestId
  }
  // The operator contract keeps party IDs out of the inbound URL. The
  // service owns the audited lookup and accepts only its validated UUID.
  const read = route.readViaPost
  const url = read
    ? UPSTREAM_PREFIX + '/' + read.upstream.join('/') + '?' + new URLSearchParams({ [read.queryParam]: body ?? '' })
    : UPSTREAM_PREFIX + '/' + path.map(encodeURIComponent).join('/') + query.query
  if (read) delete headers['content-type']
  return fetch(serverSvcUrl('delegation-service', 'delegation', 8126, url), {
    method: read ? 'GET' : method, headers, body: read ? undefined : body, signal: ctx.signal, cache: 'no-store', redirect: 'error',
  })
}

async function exposure(clientId: string, ctx: ActionContext, token: string) {
  const response = await operator(ctx, token, ['clients'])
  if (!response.ok) return failure(response.status)
  const rows = z.object({ clients: client.array() }).parse(await response.json())
  const target = rows.clients.filter(row => row.clientId === clientId)
  return target.length === 1 ? Response.json(target[0]) : failure(404)
}

function proposal(operation: 'BULK_REVOKE' | 'UNSUSPEND'): OperatorAction {
  const revoke = operation === 'BULK_REVOKE'
  return {
    ...delegation, effect: 'propose',
    name: revoke ? 'admin.bulk.proposeRevocation' : 'admin.bulk.proposeUnsuspend',
    description: revoke ? 'Propose revoking all grants of one client. Requires an independent decision.'
      : 'Propose lifting a client suspension. Requires an independent decision.',
    fields: {
      clientId: clientField,
      reasonCode: operatorReason,
    },
    validate: args => isClientId(String(args.clientId)),
    review: withStaff(delegation.permission, async (args, ctx, token) => {
      const result = await exposure(String(args.clientId), ctx, token)
      if (!result.ok) return result
      const target = await result.json()
      if (revoke ? !target.activeGrants : target.suspensionState !== 'SUSPENDED') return failure(409)
      return Response.json({ operation, target })
    }),
    execute: withStaff(delegation.permission, async (args, ctx, token) => {
      const endpoint = revoke ? 'bulk-revoke-requests' : 'unsuspend-requests'
      const response = await operator(ctx, token, ['clients', String(args.clientId), endpoint], { reasonCode: args.reasonCode })
      if (!response.ok) return failure(response.status)
      const row = publicApproval.parse(await response.json())
      if (row.operation !== operation || row.clientId !== args.clientId || row.reasonCode !== args.reasonCode) return failure(502)
      return Response.json(row, { status: response.status })
    }),
  }
}

async function queue(args: Input, ctx: ActionContext, token: string) {
  const response = await operator(ctx, token, ['action-approvals'])
  if (!response.ok) return failure(response.status)
  const rows = approval.array().parse(await response.json()).filter(row => row.state === 'PROPOSED')
  if (!args.approvalId) return Response.json({ approvals: rows.map(row => publicApproval.parse(row)) })
  const pending = rows.filter(row => row.id === args.approvalId)
  if (pending.length !== 1) return failure(409)
  const item = pending[0]
  if (!independent(item.proposedBy, token, ctx)) return failure(403)
  if (!args.approve) return Response.json(publicApproval.parse(item))
  const result = await exposure(item.clientId, ctx, token)
  if (!result.ok) return result
  return Response.json({ approval: publicApproval.parse(item), target: await result.json() })
}

const operatorReason: ActionField = {
  type: 'string', required: true, description: 'Operator reason code', enum: REASON_CODES,
}
const clientField: ActionField = { type: 'string', required: true, maxLength: 255, description: 'Registered MCP client ID' }
const partyId: ActionField = { ...runId, description: 'Party UUID from governed party search' }
const connection = z.object({
  connectionId: uuid, partyId: uuid, clientId: client.shape.clientId,
  status: z.enum(['ACTIVE', 'REVOKED', 'EXPIRED']), grants: z.object({ status: z.string() }).array(),
})
async function connections(args: Input, ctx: ActionContext, token: string) {
  const response = await operator(ctx, token, ['connections', 'lookup'], { partyId: args.partyId })
  if (!response.ok) return failure(response.status)
  const rows = z.object({ connections: connection.array() }).parse(await response.json()).connections
  if (rows.some(row => row.partyId !== args.partyId)) return failure(409)
  const results = rows.map(row => ({
    connectionId: row.connectionId, clientId: row.clientId, status: row.status,
    activeGrants: row.grants.filter(grant => grant.status === 'ACTIVE').length,
  }))
  if (!args.connectionId) return Response.json({ connections: results })
  const target = results.filter(row => row.connectionId === args.connectionId)
  if (target.length !== 1 || target[0].status !== 'ACTIVE') return failure(409)
  return Response.json(target[0])
}

const incident = z.object({
  id: uuid, clientId: client.shape.clientId, suspensionRevision: count, openedBy: actor,
  openedAt: actor, dueAt: actor, state: z.enum(['OPEN', 'CONFIRMED', 'DISPUTED']),
})
const publicIncident = incident.omit({ openedBy: true })
async function incidents(args: Input, ctx: ActionContext, token: string) {
  const response = await operator(ctx, token, ['breakglass-reviews'])
  if (!response.ok) return failure(response.status)
  const rows = incident.array().parse(await response.json()).filter(row => row.state === 'OPEN')
  if (!args.reviewId) return Response.json({ reviews: rows.map(row => publicIncident.parse(row)) })
  const matches = rows.filter(row => row.id === args.reviewId)
  if (matches.length !== 1) return failure(409)
  if (!independent(matches[0].openedBy, token, ctx)) return failure(403)
  return Response.json(publicIncident.parse(matches[0]))
}

const channelActions: OperatorAction[] = [
  {
    ...delegation, name: 'admin.bulk.connections', permission: 'delegations:view', effect: 'read',
    description: 'List party connections and active grant counts without resource details.',
    fields: { partyId }, execute: withStaff('delegations:view', connections),
  },
  {
    ...delegation, name: 'admin.bulk.revokeConnection', effect: 'submit',
    description: 'Immediately revoke one active MCP connection and its grants for the selected party.',
    fields: { partyId, connectionId: { ...runId, description: 'Active connection UUID' }, reasonCode: operatorReason },
    review: withStaff(delegation.permission, connections),
    execute: withStaff(delegation.permission, async (args, ctx, token) => {
      const response = await operator(ctx, token, ['connections', String(args.connectionId), 'revoke'], { reasonCode: args.reasonCode })
      if (!response.ok) return failure(response.status)
      const result = z.object({ connectionId: uuid, revokedGrants: count }).parse(await response.json())
      return result.connectionId === args.connectionId ? Response.json(result) : failure(502)
    }),
  },
  {
    ...delegation, name: 'admin.bulk.suspend', effect: 'bulk',
    description: 'Emergency stop of all connections for one client. An independent operator must review within 24 hours.',
    fields: { clientId: clientField, reasonCode: operatorReason },
    validate: args => isClientId(String(args.clientId)),
    review: withStaff(delegation.permission, async (args, ctx, token) => {
      const result = await exposure(String(args.clientId), ctx, token)
      if (!result.ok) return result
      const target = await result.json()
      if (target.suspensionState !== 'ACTIVE') return failure(409)
      return Response.json({ target, immediate: true, independentReviewWithinHours: 24 })
    }),
    execute: withStaff(delegation.permission, async (args, ctx, token) => {
      const response = await operator(ctx, token, ['clients', String(args.clientId), 'suspend'], { reasonCode: args.reasonCode })
      if (!response.ok) return failure(response.status)
      const result = z.object({
        clientId: client.shape.clientId, state: z.literal('SUSPENDED'), revision: count,
        changed: z.literal(true), reviewId: uuid, reviewDueAt: actor,
      }).parse(await response.json())
      return result.clientId === args.clientId ? Response.json(result) : failure(502)
    }),
  },
  {
    ...delegation, name: 'admin.bulk.openReviews', permission: 'delegations:view', effect: 'read',
    description: 'Read open emergency suspension reviews with their deadlines.',
    fields: {}, execute: withStaff('delegations:view', incidents),
  },
  {
    ...delegation, name: 'admin.bulk.closeReview', effect: 'decide',
    description: 'Independently confirm or dispute an emergency suspension. Lifting it requires a separate proposal.',
    fields: {
      reviewId: { ...runId, description: 'Open suspension review UUID' },
      outcome: { type: 'string', required: true, enum: ['CONFIRMED', 'DISPUTED'], description: 'Independent finding' },
    },
    review: withStaff(delegation.permission, incidents),
    execute: withStaff(delegation.permission, async (args, ctx, token) => {
      const response = await operator(ctx, token, ['breakglass-reviews', String(args.reviewId), 'close'], { outcome: args.outcome })
      if (!response.ok) return failure(response.status)
      const result = publicIncident.parse(await response.json())
      return result.id === args.reviewId && result.state === args.outcome ? Response.json(result) : failure(502)
    }),
  },
]

export const batchActions: OperatorAction[] = [
  ...channelActions, ...identityActions, ...financialBatches,
  {
    name: 'admin.bulk.campaignProgress', path: '/campaigns', permission: 'campaign:view', effect: 'read',
    description: 'Read recent campaign runs or a specific run with admission, failure and audience counts.',
    fields: { campaignId, runId: { ...runId, required: false } },
    execute: withStaff('campaign:view', progress),
  },
  { ...campaignAdmission, name: 'admin.bulk.startCampaign' },
  {
    name: 'admin.bulk.resumeCampaign', path: '/campaigns', permission: 'campaign:create', effect: 'bulk',
    description: 'Independently resume a held run. With no saved audience the service extracts the live segment after confirmation.',
    fields: { campaignId, runId, expectedUpdatedAt: { type: 'string', required: true, maxLength: 64, description: 'Exact updatedAt from campaignProgress' } },
    review: reviewCampaign, execute: submitRun,
  },
  {
    ...delegation, name: 'admin.bulk.clientExposure', permission: 'delegations:view', effect: 'read',
    fields: { clientId: clientField },
    description: 'Check the number of grants, connections and affected parties for one client.',
    validate: args => isClientId(String(args.clientId)),
    execute: withStaff('delegations:view', (args, ctx, token) => exposure(String(args.clientId), ctx, token)),
  },
  proposal('BULK_REVOKE'), proposal('UNSUSPEND'),
  {
    ...delegation, name: 'admin.bulk.pending', permission: 'delegations:view', effect: 'read',
    description: 'List the oldest 200 pending bulk revocations and unsuspensions.', fields: {}, execute: withStaff('delegations:view', queue),
  },
  {
    ...delegation, name: 'admin.bulk.decide', effect: 'decide',
    description: 'Independently approve and execute or reject one client action proposal.',
    fields: {
      approvalId: { ...runId, description: 'Pending client action approval UUID' },
      approve: { type: 'boolean', required: true, description: 'Approve and execute or reject' },
      reason: { type: 'string', required: true, maxLength: 500, description: 'Decision rationale without personal data' },
    },
    review: withStaff(delegation.permission, queue),
    execute: withStaff(delegation.permission, async (args, ctx, token) => {
      const response = await operator(ctx, token, ['action-approvals', String(args.approvalId), 'decision'], {
        approve: args.approve, reason: args.reason,
      })
      if (!response.ok) return failure(response.status)
      const result = publicApproval.parse(await response.json())
      if (result.id !== args.approvalId || result.state !== (args.approve ? 'EXECUTED' : 'REJECTED')) return failure(502)
      return Response.json(result)
    }),
  },
]
