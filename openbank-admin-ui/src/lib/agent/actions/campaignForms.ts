// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { createHash } from 'node:crypto'
import { z } from 'zod'
import { hasPermission, ROLES, type Permission } from '@/lib/auth/roles'
import { serverSvcUrl } from '@/lib/services/bff'
import { referralServiceUrl } from '@/lib/referrals/createDraft'
import { withStaff, independent } from './staff'
import type { ActionContext, ActionField, OperatorAction } from './contract'

const target: ActionField = { type: 'string', required: true, format: 'uuid', description: 'Immutable target UUID' }
const denied = (status: number) => Response.json({ error: 'workflow_unavailable' }, { status })
const actor = z.string().trim().min(1)
const version = z.number().int().positive()
const segment = z.object({ name: actor, version })
const campaign = z.object({
  id: z.uuid(), state: z.enum(['DRAFT', 'PENDING_APPROVAL', 'ACTIVE', 'PAUSED', 'CLOSED']),
  name: actor, goal: actor, productKind: actor, createdBy: actor, approvedBy: actor.nullish(), updatedAt: actor,
  segmentRef: segment, holdoutPercent: z.number().int().min(0).max(50),
  steps: z.array(z.object({ order: version, template: actor, channel: actor, delaySeconds: z.number().int().nonnegative() })).min(1).max(5),
})

function request(url: string, token: string, ctx: ActionContext, method: 'GET' | 'POST') {
  return fetch(url, {
    method, signal: ctx.signal, cache: 'no-store', redirect: 'error',
    headers: {
      authorization: 'Bearer ' + token, 'x-request-id': ctx.requestId,
      ...(method === 'POST' ? { 'idempotency-key': ctx.requestId } : {}),
    },
  })
}

type Transition = 'submit' | 'activate' | 'pause' | 'resume' | 'close' | 'enrol'
const transitions = {
  submit: ['DRAFT'], activate: ['PENDING_APPROVAL'], pause: ['ACTIVE'], resume: ['PAUSED'],
  close: ['ACTIVE', 'PAUSED'], enrol: ['ACTIVE'],
} satisfies Record<Transition, string[]>

function campaignUrl(id: string, action?: Transition) {
  const path = '/api/v1/campaigns/' + z.uuid().parse(id) + (action ? '/' + action : '')
  return serverSvcUrl('campaign-service', 'campaign', 8128, path)
}

function lifecycle(name: string, action: Transition): OperatorAction {
  const permission: Permission = action === 'submit' ? 'campaign:submit' : action === 'activate' ? 'campaign:activate' : 'campaign:create'
  // Only the two one-way maker/checker transitions have an immutable successor.
  // Reversible transitions, closure and admission keep their native operational controls.
  const handoff = action !== 'submit' && action !== 'activate'
  return {
    name, permission, path: '/campaigns', handoff, effect: action === 'activate' ? 'decide' : action === 'submit' ? 'propose' : 'submit',
    description: handoff ? 'Review campaign state and open the native ' + action + ' workflow.'
      : action === 'submit' ? 'Submit one campaign draft for independent approval.'
        : 'Independently activate a pending campaign. Review its audience, timing and delivery steps.',
    fields: { campaignId: target },
    allowed: roles => hasPermission(roles, 'campaign:view'),
    review: withStaff(permission, async (args, ctx, token) => {
      const id = String(args.campaignId)
      const res = await request(campaignUrl(id), token, ctx, 'GET')
      if (!res.ok) return denied(res.status)
      const raw = await res.json()
      const current = campaign.safeParse(raw)
      if (!current.success || current.data.id !== id || !transitions[action].includes(current.data.state)) return denied(409)
      const { createdBy, approvedBy, ...summary } = current.data
      if (action === 'activate' && (!independent(createdBy, token, ctx) || approvedBy)) return denied(403)
      if (handoff && (!approvedBy || approvedBy.toLowerCase() === createdBy.toLowerCase())) return denied(403)
      // Pin the full draft, including any branch, variable or incentive changes
      // omitted from the public projection. Untrusted template values stay upstream.
      const revision = createHash('sha256').update(JSON.stringify(raw)).digest('hex')
      return Response.json({ ...summary, revision, href: '/campaigns/' + id })
    }),
    execute: withStaff(permission, async (args, ctx, token) => {
      if (handoff) return denied(403)
      const id = String(args.campaignId)
      const res = await request(campaignUrl(id, action), token, ctx, 'POST')
      if (!res.ok) return denied(res.status)
      const result = campaign.safeParse(await res.json())
      if (!result.success || result.data.id !== id || result.data.state !== (action === 'submit' ? 'PENDING_APPROVAL' : 'ACTIVE')) {
        return denied(502)
      }
      const { state, approvedBy, createdBy } = result.data
      if (action === 'activate' && (!approvedBy || approvedBy.toLowerCase() === createdBy.toLowerCase())) return denied(502)
      return Response.json({ id, state })
    }),
  }
}

const program = z.object({
  id: z.uuid(), name: z.string().regex(/^[a-z0-9-]{3,64}$/), version,
  rewardAmount: z.union([z.string().regex(/^\d+(?:\.\d+)?$/), z.number()]).refine(value => Number.isFinite(Number(value)) && Number(value) > 0),
  currency: z.enum(['CZK', 'EUR', 'USD']), qualifyingEvent: actor, attributionWindowEndsAt: z.iso.datetime(),
  status: z.enum(['DRAFT', 'PUBLISHED']), maker: actor, checker: actor.nullish(),
})
const prefix = referralServiceUrl + '/api/v1/referrals/programs'
const publishPermission = 'referral:program:publish'
const publish: OperatorAction = {
  name: 'admin.form.referral.publish', path: '/campaigns/referrals', permission: publishPermission, effect: 'decide',
  description: 'Publish an existing referral version as a second operator after reviewing its reward and qualifying event.',
  allowed: roles => roles.includes(ROLES.OPERATOR) && hasPermission(roles, 'campaign:view'),
  fields: { programId: target },
  review: withStaff(publishPermission, async (args, ctx, token) => {
    const response = await request(prefix + '/drafts', token, ctx, 'GET')
    if (!response.ok) return denied(response.status)
    const list = await response.json()
    if (!Array.isArray(list)) return denied(502)
    const matches = list.filter(item => item?.id === args.programId)
    if (matches.length !== 1) return denied(409)
    const parsed = program.safeParse(matches[0])
    if (!parsed.success || parsed.data.status !== 'DRAFT' || parsed.data.checker) return denied(409)
    const { maker, id, name, version, currency, qualifyingEvent, rewardAmount, attributionWindowEndsAt } = parsed.data
    if (!independent(maker, token, ctx)) return denied(403)
    return Response.json({ id, name, version, currency, qualifyingEvent, rewardAmount, attributionWindowEndsAt })
  }),
  execute: withStaff(publishPermission, async (args, ctx, token) => {
    const id = z.uuid().parse(args.programId)
    const response = await request(prefix + '/' + id + '/publish', token, ctx, 'POST')
    if (!response.ok) return denied(response.status)
    const result = program.safeParse(await response.json())
    if (!result.success || result.data.id !== id || result.data.status !== 'PUBLISHED' ||
      !result.data.checker || result.data.checker.toLowerCase() === result.data.maker.toLowerCase()) return denied(502)
    return Response.json({ id, status: 'PUBLISHED' })
  }),
}

export const campaignForms: OperatorAction[] = [
  lifecycle('admin.form.campaign.submit', 'submit'),
  lifecycle('admin.form.campaign.activate', 'activate'),
  lifecycle('admin.form.campaign.pause', 'pause'),
  lifecycle('admin.form.campaign.resume', 'resume'),
  lifecycle('admin.form.campaign.close', 'close'),
  lifecycle('admin.form.campaign.enrol', 'enrol'),
  publish,
]
