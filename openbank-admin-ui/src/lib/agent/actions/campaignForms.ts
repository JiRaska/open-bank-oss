// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { createHash } from 'node:crypto'
import { z } from 'zod'
import { principalNameFromToken } from '@/lib/auth/principal'
import { hasPermission, ROLES, type Permission } from '@/lib/auth/roles'
import { serverSvcUrl } from '@/lib/services/bff'
import { referralServiceUrl } from '@/lib/referrals/createDraft'
import { withStaff, independent } from './staff'
import { campaignAdmission } from './batch'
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

function request(url: string, token: string, ctx: ActionContext, method: 'GET' | 'POST' | 'PUT', payload?: object) {
  return fetch(url, {
    method, signal: ctx.signal, cache: 'no-store', redirect: 'error',
    headers: {
      authorization: 'Bearer ' + token, 'x-request-id': ctx.requestId,
      ...(method !== 'GET' ? { 'idempotency-key': ctx.requestId } : {}),
      ...(payload ? { 'content-type': 'application/json' } : {}),
    },
    body: payload ? JSON.stringify(payload) : undefined,
  })
}

const transitions = {
  submit: { from: ['DRAFT'], to: 'PENDING_APPROVAL', description: 'Submit one campaign draft for independent approval.' },
  activate: { from: ['PENDING_APPROVAL'], to: 'ACTIVE', description: 'Independently activate an approved audience and delivery plan.' },
  pause: { from: ['ACTIVE'], to: 'PAUSED', description: 'Pause delivery and scheduled admission for one active campaign.' },
  resume: { from: ['PAUSED'], to: 'ACTIVE', description: 'Resume the approved journey and its delivery schedule.' },
  close: { from: ['ACTIVE', 'PAUSED'], to: 'CLOSED', description: 'Permanently close one campaign and stop future delivery.' },
}

type Transition = keyof typeof transitions
function campaignUrl(id: string, action?: Transition | 'duplicate') {
  const path = '/api/v1/campaigns/' + z.uuid().parse(id) + (action ? '/' + action : '')
  return serverSvcUrl('campaign-service', 'campaign', 8128, path)
}

function revision(data: unknown) {
  return createHash('sha256').update(JSON.stringify(data)).digest('hex')
}

// Status, staff and time change on a transition. The approved definition cannot.
// Hash the entire definition, including variables and paths omitted from the console.
function definition(raw: Record<string, unknown>) {
  const copy = { ...raw }
  for (const key of ['state', 'updatedAt', 'approvedBy']) delete copy[key]
  return revision(copy)
}

function approved(row: z.infer<typeof campaign>) {
  return !!row.approvedBy && row.createdBy.toLowerCase() !== row.approvedBy.toLowerCase()
}

function lifecycle(name: string, action: Transition): OperatorAction {
  const permission: Permission = action === 'submit' ? 'campaign:submit' : action === 'activate' ? 'campaign:activate' : 'campaign:create'
  const transition = transitions[action]
  return {
    name, permission, path: '/campaigns', description: transition.description,
    effect: action === 'activate' ? 'decide' : action === 'submit' ? 'propose' : 'submit',
    fields: { campaignId: target },
    retype: action === 'close' ? 'campaignId' : undefined,
    allowed: roles => hasPermission(roles, 'campaign:view'),
    review: withStaff(permission, async (args, ctx, token) => {
      const id = String(args.campaignId)
      const res = await request(campaignUrl(id), token, ctx, 'GET')
      if (!res.ok) return denied(res.status)
      const raw = await res.json()
      const current = campaign.safeParse(raw)
      if (!current.success || current.data.id !== id || !transition.from.includes(current.data.state)) return denied(409)
      const { createdBy, approvedBy, ...summary } = current.data
      if (action === 'submit' || action === 'activate') {
        if (approvedBy || (action === 'activate' && !independent(createdBy, token, ctx))) return denied(403)
      } else if (!approved(current.data)) return denied(403)
      return Response.json({
        ...summary, targetState: transition.to, revision: revision(raw), definition: definition(raw),
        approval: revision(approvedBy ?? null), href: '/campaigns/' + id,
      })
    }),
    execute: withStaff(permission, async (args, ctx, token) => {
      const id = String(args.campaignId)
      const evidence = ctx.reviewed
      if (evidence?.id !== id || evidence.targetState !== transition.to || !transition.from.includes(String(evidence.state))) {
        return denied(409)
      }
      const res = await request(campaignUrl(id, action), token, ctx, 'POST')
      if (!res.ok) return denied(res.status)
      if (res.status !== 200) return denied(502)
      const body = await res.json()
      const result = campaign.safeParse(body)
      if (!result.success || result.data.id !== id || result.data.state !== transition.to
        || definition(body) !== evidence.definition) return denied(502)
      const { state, approvedBy } = result.data
      if (action === 'activate') {
        if (!approved(result.data) || approvedBy !== principalNameFromToken(token)) return denied(502)
      } else if (revision(approvedBy ?? null) !== evidence.approval) return denied(502)
      return Response.json({ id, state })
    }),
  }
}

// The studio consumes a service-owned marketing catalogue. A caller supplies
// field values and ordered catalogue keys, never templates, recipients or actors.
const content = z.object({
  template: actor, channel: z.enum(['EMAIL', 'PUSH', 'BANNER']),
  variables: z.enum(['offerTitle', 'offerText', 'ctaText']).array().min(1).max(3),
  inAppSurface: actor.nullish(),
})
const text = (description: string, maxLength: number, required = true): ActionField =>
  ({ type: 'string', required, description, maxLength })
const draftFields: Record<string, ActionField> = {
  name: text('Campaign name', 120),
  goal: text('Business goal', 400),
  productKind: { ...text('Mandatory product classification for the consent gate', 24), enum: ['NONE', 'UNSECURED', 'SECURED', 'REVOLVING'] },
  segmentName: text('Published segment key', 128),
  segmentVersion: { type: 'integer', minimum: 1, maximum: 2147483647, required: true, description: 'Immutable segment version' },
  templates: {
    type: 'array', items: { type: 'string' }, maxItems: 5, required: true,
    description: 'One to five distinct template IDs from Campaign Studio in sending order, sharing approved copy',
  },
  offerTitle: text('Public offer headline, also used on lock screens. No personal data.', 100),
  offerText: text('Approved offer copy when the templates require it', 1000, false),
  ctaText: text('Call to action when the templates require it', 80, false),
  spacingSeconds: { type: 'integer', minimum: 0, maximum: 2592000, description: 'Delay between successive steps in seconds' },
  maxSendsPerParty: { type: 'integer', minimum: 1, maximum: 5, description: 'Per-party delivery cap' },
  conversionRule: text('Conversion catalogue key', 80, false),
  holdoutPercent: { type: 'integer', minimum: 0, maximum: 50, description: 'Control percentage. Requires a conversion rule.' },
  cadence: text('Schedule catalogue key. Omit for manual or triggered entry.', 80, false),
  trigger: text('Trigger catalogue key. Omit for manual or scheduled entry.', 80, false),
  referralProgramId: { ...target, required: false, description: 'Published referral program UUID' },
}

type Input = Record<string, unknown>
function validDefinition(args: Input) {
  if (!Array.isArray(args.templates) || !args.templates.length || args.templates.length > 5) return false
  const keys = [args.segmentName, args.cadence, args.trigger, args.conversionRule, ...(args.templates as string[])]
  const publicCopy = [args.name, args.goal, args.offerTitle, args.offerText, args.ctaText]
  return !keys.some(key => key !== undefined && !/^[a-zA-Z0-9._:-]{1,128}$/.test(String(key)))
    && publicCopy.every(value => !value || (typeof value === 'string' && value === value.trim() && !/[<>\p{Cc}]/u.test(value)))
    && !(args.trigger && args.cadence) && (!args.holdoutPercent || !!args.conversionRule)
    && args.templates.length >= Number(args.maxSendsPerParty ?? 1)
    && (args.templates.length > 1 || !args.spacingSeconds)
}

function draftBody(args: Input, catalog: z.infer<typeof content>[]) {
  const copy = { offerTitle: args.offerTitle, offerText: args.offerText, ctaText: args.ctaText }
  const steps = []
  const used = new Set<string>()
  for (const template of args.templates as string[]) {
    const matches = catalog.filter(row => row.template === template)
    if (matches.length !== 1) return null
    const { channel, variables, inAppSurface } = matches[0]
    if (new Set(variables).size !== variables.length || variables.some(key => !copy[key])) return null
    if (channel === 'PUSH' && (variables.length !== 1 || variables[0] !== 'offerTitle')) return null
    for (const key of variables) used.add(key)
    steps.push({
      order: steps.length + 1, template, channel, delaySeconds: steps.length ? args.spacingSeconds ?? 0 : 0,
      variables: Object.fromEntries(variables.map(key => [key, copy[key]])),
      ...(inAppSurface ? { inAppSurface } : {}),
    })
  }
  if (Object.entries(copy).some(([key, value]) => value && !used.has(key))) return null
  return {
    name: args.name, goal: args.goal, productKind: args.productKind,
    segmentName: args.segmentName, segmentVersion: args.segmentVersion, steps,
    ...(args.maxSendsPerParty ? { stopCondition: { maxSendsPerParty: args.maxSendsPerParty } } : {}),
    ...(args.cadence ? { schedule: { cadence: args.cadence } } : {}),
    trigger: args.trigger, conversionRule: args.conversionRule, holdoutPercent: args.holdoutPercent ?? 0,
    referralProgramId: args.referralProgramId,
  }
}

const makerPermission = 'campaign:create'
const draftSettings = {
  permission: makerPermission, path: '/campaigns/new', effect: 'propose',
  allowed: (roles: string[]) => hasPermission(roles, 'campaign:view'),
} as const

async function sourceCampaign(id: string, ctx: ActionContext, token: string) {
  const response = await request(campaignUrl(id), token, ctx, 'GET')
  if (!response.ok) return denied(response.status)
  const raw = await response.json()
  const parsed = campaign.safeParse(raw)
  if (!parsed.success || parsed.data.id !== id) return denied(409)
  return { row: parsed.data, revision: revision(raw) }
}

function authorDraft(revise: boolean): OperatorAction {
  return {
    ...draftSettings,
    name: revise ? 'admin.form.campaign.reviseDraft' : 'admin.form.campaign.createDraft',
    description: revise
      ? 'Replace the entire definition of your draft with a linear journey. All previous branches, experiments and linked offers are removed.'
      : 'Create a maker-owned linear campaign draft using approved templates. Submission and independent activation are separate.',
    fields: revise ? {
      ...draftFields, campaignId: target, expectedUpdatedAt: text('Exact updatedAt of your draft', 64),
      replaceDefinition: { type: 'boolean', required: true, description: 'Explicitly replace the entire definition' },
    } : draftFields,
    validate: args => validDefinition(args) && (!revise || args.replaceDefinition === true),
    review: withStaff(makerPermission, async (args, ctx, token) => {
      if (!validDefinition(args) || (revise && args.replaceDefinition !== true)) return denied(400)
      let previous = null
      if (revise) {
        const source = await sourceCampaign(String(args.campaignId), ctx, token)
        if (source instanceof Response) return source
        if (source.row.state !== 'DRAFT' || source.row.approvedBy || source.row.updatedAt !== args.expectedUpdatedAt) return denied(409)
        if (source.row.createdBy !== principalNameFromToken(token)) return denied(403)
        const { id, name, updatedAt, segmentRef } = source.row
        previous = { id, name, updatedAt, segmentRef, revision: source.revision }
      }
      const url = serverSvcUrl('campaign-service', 'campaign', 8128, '/api/v1/campaigns/templates')
      const response = await request(url, token, ctx, 'GET')
      if (!response.ok) return denied(response.status)
      const draft = draftBody(args, content.array().parse(await response.json()))
      if (!draft) return denied(409)
      return Response.json({ previous, draft, targetState: 'DRAFT', requiresIndependentActivation: true })
    }),
    execute: withStaff(makerPermission, async (args, ctx, token) => {
      const draft = ctx.reviewed?.draft
      const previous = ctx.reviewed?.previous
      if (!draft || typeof draft !== 'object' || (revise && (!previous || typeof previous !== 'object'
        || !('id' in previous) || previous.id !== args.campaignId))) return denied(409)
      const url = revise ? campaignUrl(String(args.campaignId)) : serverSvcUrl('campaign-service', 'campaign', 8128, '/api/v1/campaigns')
      const response = await request(url, token, ctx, revise ? 'PUT' : 'POST', draft)
      if (!response.ok) return denied(response.status)
      if (response.status !== (revise ? 200 : 201)) return denied(502)
      const result = campaign.safeParse(await response.json())
      if (!result.success || result.data.state !== 'DRAFT' || result.data.approvedBy || result.data.createdBy !== principalNameFromToken(token)
        || (revise && result.data.id !== args.campaignId) || result.data.segmentRef.name !== args.segmentName
        || result.data.segmentRef.version !== args.segmentVersion || result.data.productKind !== args.productKind
        || result.data.name !== args.name || result.data.goal !== args.goal
        || result.data.holdoutPercent !== (args.holdoutPercent ?? 0)
        || revision(result.data.steps.map(step => step.template)) !== revision(args.templates)) return denied(502)
      const { id, state, updatedAt } = result.data
      return Response.json({ id, state, updatedAt })
    }),
  }
}

const duplicate: OperatorAction = {
  ...draftSettings, name: 'admin.form.campaign.duplicate', path: '/campaigns',
  description: 'Copy one campaign as a new, unapproved draft. The original remains in its current state.',
  fields: { campaignId: target },
  review: withStaff(makerPermission, async (args, ctx, token) => {
    const source = await sourceCampaign(String(args.campaignId), ctx, token)
    if (source instanceof Response) return source
    const { createdBy, approvedBy, ...summary } = source.row
    return Response.json({ ...summary, revision: source.revision, targetState: 'DRAFT', ownerRevision: revision([createdBy, approvedBy]) })
  }),
  execute: withStaff(makerPermission, async (args, ctx, token) => {
    const id = String(args.campaignId)
    if (ctx.reviewed?.id !== id) return denied(409)
    const result = await request(campaignUrl(id, 'duplicate'), token, ctx, 'POST')
    if (!result.ok) return denied(result.status)
    if (result.status !== 201) return denied(502)
    const stored = campaign.safeParse(await result.json())
    if (!stored.success || stored.data.id === id || stored.data.state !== 'DRAFT' || stored.data.approvedBy
      || stored.data.createdBy !== principalNameFromToken(token) || stored.data.productKind !== ctx.reviewed.productKind
      || revision(stored.data.segmentRef) !== revision(ctx.reviewed.segmentRef)
      || revision(stored.data.steps) !== revision(ctx.reviewed.steps)) return denied(502)
    return Response.json({ id: stored.data.id, state: 'DRAFT' })
  }),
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
  authorDraft(false), authorDraft(true), duplicate,
  lifecycle('admin.form.campaign.submit', 'submit'),
  lifecycle('admin.form.campaign.activate', 'activate'),
  lifecycle('admin.form.campaign.pause', 'pause'),
  lifecycle('admin.form.campaign.resume', 'resume'),
  lifecycle('admin.form.campaign.close', 'close'),
  { ...campaignAdmission, name: 'admin.form.campaign.enrol' },
  publish,
]
