// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { createHash } from 'node:crypto'
import { z } from 'zod'
import { ROLES } from '@/lib/auth/roles'
import { parseMerchantCataloguePage, parseUnmatchedMerchantDescriptors } from '@/lib/merchants/merchantCatalogueContract'
import { serverSvcUrl } from '@/lib/services/bff'
import { withStaff } from './staff'
import type { ActionContext, ActionField, OperatorAction } from './contract'

// MerchantCatalogResource is the public statement-enrichment dictionary, not
// an acquiring or customer record. Keep the service's OPA checks and bank scope.
const path = '/merchants'
const permission = 'transactions:view'
const writers = (roles: string[]) => roles.includes(ROLES.OPERATOR) || roles.includes(ROLES.ADMIN)
const readers = (roles: string[]) => writers(roles) || roles.includes(ROLES.VIEWER)
const unavailable = (status: number) => Response.json({ error: 'merchant_unavailable' }, { status })
const field = (description: string, maxLength: number, required = true): ActionField =>
  ({ type: 'string', required, description, maxLength })
const selector = field('Exact normalized descriptor key from the catalogue or worklist', 120)
const town = field('Exact folded alphanumeric town token from the acquiring descriptor', 60)
const expected = field('Revision from the merchant or site list. Use NEW only for an absent target.', 64)
const existing = { ...expected, description: 'Existing revision from the current list' }
const page: ActionField = { type: 'integer', minimum: 0, maximum: 9999, description: 'Zero-based page number. Defaults to zero.' }
const address = { city: field('Public location name', 120, false), country: field('ISO alpha-2 country', 2, false) }
const coords = { lat: field('Latitude in decimal degrees', 12), lon: field('Longitude in decimal degrees', 12) }
const geo = z.enum(['CITY', 'EXACT'])
const revision = z.string().regex(/^[a-f0-9]{64}$/)
const key = z.string().max(120).regex(/^[A-Z0-9]+$/).refine(raw => /[A-Z]/.test(raw) && !/\d{7}/.test(raw))
const cityToken = z.string().max(60).regex(/^[A-Z][A-Z0-9]*$/)
const label = (size: number) => z.string().min(1).max(size).refine(s =>
  s === s.trim() && !/[\p{Cc}\p{Cf}]/u.test(s) && !s.includes('://'))
const lat = z.number().finite().min(-90).max(90)
const lon = z.number().finite().min(-180).max(180)
const stamp = z.iso.datetime({ offset: true })
const location = z.object({
  descriptorKey: key, cityToken, lat, lon, city: label(120).nullish(), country: z.string().regex(/^[A-Z]{2}$/).nullish(),
  precision: geo, terminalId: label(64).nullish(), source: label(120).nullish(), updatedAt: stamp,
}).refine(row => row.precision !== 'EXACT' || !!row.terminalId)
const descriptor = z.object({ descriptorKey: key, expectedRevision: revision, page: z.int().min(0).max(9999).optional() })
const entry = descriptor.extend({ expectedRevision: z.union([revision, z.literal('NEW')]) })
const coord = (shape: typeof lat) => z.string().regex(/^-?(?:0|[1-9]\d{0,2})(?:\.\d{1,7})?$/).transform(Number).pipe(shape)
const place = { city: label(120).optional(), country: z.string().regex(/^[A-Z]{2}$/).optional() }
const merchantDraft = entry.extend({
  ...place, cleanName: label(160), category: label(40).refine(value => value === value.toUpperCase()).optional(), lat: coord(lat).optional(), lon: coord(lon).optional(),
}).strict().refine(row => (row.lat === undefined) === (row.lon === undefined))
const branchDraft = entry.extend({
  ...place, cityToken, lat: coord(lat), lon: coord(lon), precision: geo,
  terminalId: z.string().regex(/^[A-Za-z0-9_-]{1,64}$/).optional(),
}).strict().refine(row => (row.precision === 'EXACT') === !!row.terminalId)
const merchantDelete = descriptor.strict()
const branchDelete = descriptor.extend({ cityToken }).strict()
const logoDelete = descriptor.extend({ contentHash: revision }).strict()

type Input = Record<string, unknown>
type Bound = { ctx: ActionContext; token: string }
const stampOf = (item: unknown) => createHash('sha256').update(JSON.stringify(item)).digest('hex')
const base = '/api/v1/merchants'
const pageSize = 25
const listSize = 200

function upstream({ ctx, token }: Bound, suffix: string, method: 'GET' | 'PUT' = 'GET', body?: Input) {
  ctx.signal.throwIfAborted()
  return fetch(serverSvcUrl('transaction-service', 'payments', 8102, base + suffix), {
    method, cache: 'no-store', redirect: 'error', signal: ctx.signal,
    headers: {
      authorization: 'Bearer ' + token, 'X-Request-Id': ctx.requestId,
      ...(method !== 'GET' ? { 'Idempotency-Key': ctx.requestId } : {}),
      ...(body ? { 'Content-Type': 'application/json' } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  })
}

async function get(session: Bound, suffix: string) {
  const result = await upstream(session, suffix)
  if (result.status !== 200) return unavailable(result.ok ? 502 : result.status)
  return result.json() as Promise<unknown>
}

async function pageOf(session: Bound, index: number, size: number) {
  const result = await get(session, '?page=' + index + '&size=' + size)
  if (result instanceof Response) return result
  const parsed = parseMerchantCataloguePage(result, size)
  if (!Number.isSafeInteger(parsed.total) || parsed.data.length !== Math.max(0, Math.min(size, parsed.total - index * size)) ||
    new Set(parsed.data.map(row => row.descriptorKey)).size !== parsed.data.length) return unavailable(502)
  return parsed
}

type Row = ReturnType<typeof parseMerchantCataloguePage>['data'][number]
type Site = z.infer<typeof location>

function catalogueView(row: Row) {
  const { descriptorKey, cleanName, category, city, country, lat, lon, geoPrecision, updatedAt, logoContentHash } = row
  return {
    descriptorKey, cleanName, category, city, country, lat, lon, geoPrecision, updatedAt,
    hasLogo: !!logoContentHash, logoContentHash: revision.safeParse(logoContentHash).success ? logoContentHash : null,
    revision: stampOf(row),
  }
}

function siteView(row: Site) {
  const { descriptorKey, cityToken, city, country, lat, lon, precision, updatedAt } = row
  return { descriptorKey, cityToken, city, country, lat, lon, precision, updatedAt, hasTerminal: !!row.terminalId, revision: stampOf(row) }
}

async function sites(session: Bound, descriptorKey: string) {
  const result = await get(session, '/' + key.parse(descriptorKey) + '/locations')
  if (result instanceof Response) return result
  const checked = location.array().max(250).safeParse(result)
  if (!checked.success || checked.data.some(row => row.descriptorKey !== descriptorKey) ||
    new Set(checked.data.map(row => row.cityToken)).size !== checked.data.length) return unavailable(502)
  return checked.data
}

const read = { path, permission, allowed: readers, effect: 'read' } as const
const merchantReads: OperatorAction[] = [
  {
    ...read, name: 'admin.form.merchant.list', description: 'Read one page of public merchant labels and observed revisions.',
    fields: { page },
    execute: withStaff(permission, async (args, ctx, token) => {
      if (!readers(ctx.roles)) return unavailable(403)
      const index = Number(args.page ?? 0)
      const result = await pageOf({ ctx, token }, index, pageSize)
      if (result instanceof Response) return result
      return Response.json({ page: index, total: result.total, rows: result.data.map(catalogueView) })
    }),
  },
  {
    ...read, name: 'admin.form.merchant.unmatched', description: 'Show up to 25 unresolved merchant descriptors and counts without transaction details.',
    fields: {},
    execute: withStaff(permission, async (_, ctx, token) => {
      if (!readers(ctx.roles)) return unavailable(403)
      const result = await get({ ctx, token }, '/unmatched?limit=25')
      if (result instanceof Response) return result
      const rows = parseUnmatchedMerchantDescriptors(result)
      if (rows.length > 25) return unavailable(502)
      return Response.json({ rows: rows.filter(row => key.safeParse(row.descriptorKey).success) })
    }),
  },
  {
    ...read, name: 'admin.form.merchant.locations', description: 'Read one merchant’s town locations, confidence and revision without terminal IDs.',
    fields: { descriptorKey: selector }, validate: args => key.safeParse(args.descriptorKey).success,
    execute: withStaff(permission, async ({ descriptorKey }, ctx, token) => {
      if (!readers(ctx.roles)) return unavailable(403)
      const result = await sites({ ctx, token }, String(descriptorKey))
      return result instanceof Response ? result : Response.json({ sites: result.map(siteView) })
    }),
  },
  {
    ...read, name: 'admin.form.merchant.logoSources', description: 'Check whether the service permits operator-managed logo sources. Never fetch a URL.',
    fields: {},
    execute: withStaff(permission, async (_, ctx, token) => {
      if (!readers(ctx.roles)) return unavailable(403)
      const result = await get({ ctx, token }, '/logo-sources')
      if (result instanceof Response) return result
      const parsed = z.object({ enabled: z.boolean(), allowedHosts: z.array(z.string()).max(250) }).safeParse(result)
      return parsed.success ? Response.json({ enabled: parsed.data.enabled, allowedSourceCount: parsed.data.allowedHosts.length }) : unavailable(502)
    }),
  },
]

type Mutation = 'save' | 'remove' | 'siteSave' | 'siteRemove' | 'logoRemove'

// The native catalogue has a paged list, not a row GET. Never infer absence
// from one arbitrary page. Require a complete bounded read for a NEW key.
async function current(session: Bound, code: string, expected: string, index: number) {
  if (expected === 'NEW' && index !== 0) return unavailable(409)
  const result = await pageOf(session, index, expected === 'NEW' ? listSize : pageSize)
  if (result instanceof Response) return result
  const item = result.data.find(row => row.descriptorKey === code)
  if (!item && (result.total > listSize || expected !== 'NEW')) return unavailable(409)
  if (item && (!item.updatedAt || (expected !== 'SITE' && stampOf(item) !== expected))) return unavailable(409)
  return item ?? null
}

async function inspect(action: Mutation, args: Input, session: Bound) {
  if (!writers(session.ctx.roles)) return unavailable(403)
  const code = key.parse(args.descriptorKey)
  const siteChange = action === 'siteSave' || action === 'siteRemove'
  const entry = await current(session, code, siteChange ? 'SITE' : String(args.expectedRevision), Number(args.page ?? 0))
  if (entry instanceof Response) return entry
  if (action === 'save') {
    // The operator form cannot edit provenance or precise device evidence.
    // Avoid replacing any row carrying data this narrow DTO cannot preserve.
    if (entry?.logoUrl || entry?.geoPrecision === 'EXACT') return unavailable(409)
    return Response.json({ before: entry ? catalogueView(entry) : null, change: entry ? 'REPLACE_LABEL' : 'ADD_LABEL' })
  }
  if (!entry) return unavailable(409)
  if (action === 'logoRemove') {
    if (!entry.logoContentHash || entry.logoContentHash !== args.contentHash) return unavailable(409)
    return Response.json({
      before: catalogueView(entry), submission: 'BLOCKED',
      reason: 'Logo removal requires an atomic check of the reviewed content hash.',
    })
  }
  const locations = await sites(session, code)
  if (locations instanceof Response) return locations
  const before = catalogueView(entry)
  if (action === 'remove') {
    // Report dependencies before any catalogue deletion can be considered.
    if (locations.length || entry.logoContentHash || entry.logoUrl) return unavailable(409)
    return Response.json({
      before, dependentSites: 0, submission: 'BLOCKED',
      reason: 'Deletion requires an atomic revision check and refusal of dependent locations and logos.',
    })
  }
  const found = locations.find(row => row.cityToken === args.cityToken)
  if (found && (stampOf(found) !== args.expectedRevision || !found.updatedAt || found.source ||
    (action === 'siteSave' && found.terminalId && found.terminalId !== args.terminalId))) return unavailable(409)
  if (action === 'siteRemove') {
    if (!found) return unavailable(409)
    return Response.json({
      merchant: before, before: siteView(found), submission: 'BLOCKED',
      reason: 'Location removal requires an atomic check of the reviewed town revision.',
    })
  }
  if (!found && args.expectedRevision !== 'NEW') return unavailable(409)
  return Response.json({ merchant: before, before: found ? siteView(found) : null, change: found ? 'REPLACE_SITE' : 'ADD_SITE' })
}

function mutation(name: string, action: Mutation, description: string, extra: Record<string, ActionField>): OperatorAction {
  const input = {
    save: merchantDraft, siteSave: branchDraft, remove: merchantDelete, siteRemove: branchDelete, logoRemove: logoDelete,
  }[action]
  // A read immediately before an unconditional deletion cannot guard
  // against concurrent replacements. Expose inspection only for every delete.
  if (action !== 'save' && action !== 'siteSave') {
    return {
      name, permission, path, allowed: writers, effect: 'read', description,
      fields: { descriptorKey: selector, page, expectedRevision: existing, ...extra },
      validate: args => input.safeParse(args).success,
      execute: withStaff(permission, async (args, ctx, token) => {
        if (!input.safeParse(args).success) return unavailable(400)
        return inspect(action, args, { ctx, token })
      }),
    }
  }
  return {
    name, permission, path, allowed: writers, effect: 'submit', description,
    fields: { descriptorKey: selector, page, expectedRevision: expected, ...extra },
    retype: 'descriptorKey',
    validate: args => input.safeParse(args).success,
    review: withStaff(permission, async (args, ctx, token) => {
      if (!input.safeParse(args).success) return unavailable(400)
      return inspect(action, args, { ctx, token })
    }),
    execute: withStaff(permission, async (args, ctx, token) => {
      if (!writers(ctx.roles) || !ctx.reviewed || !input.safeParse(args).success) return unavailable(403)
      const session = { ctx, token }
      // The service owns key-unique PUT. It has no conditional
      // version parameter. Repeat evidence immediately before the single write.
      const current = await inspect(action, args, session)
      if (!current.ok) return current
      if (JSON.stringify(await current.json()) !== JSON.stringify(ctx.reviewed)) return unavailable(409)
      const root = '/' + key.parse(args.descriptorKey)
      const suffix = action === 'save' ? root : root + '/locations/' + cityToken.parse(args.cityToken)
      if (action === 'siteSave') {
        const { lat, lon, city, country, precision, terminalId } = branchDraft.parse(args)
        const response = await upstream(session, suffix, 'PUT', {
          lat, lon, city: city ?? null, country: country ?? null, precision, terminalId: terminalId ?? null,
        })
        if (response.status !== 200 && response.status !== 201) return unavailable(response.ok ? 502 : response.status)
        const rows = await sites(session, String(args.descriptorKey))
        if (rows instanceof Response) return unavailable(502)
        const result = rows.find(row => row.cityToken === args.cityToken)
        if (!result || result.lat !== lat || result.lon !== lon || result.precision !== precision ||
          (result.terminalId ?? null) !== (terminalId ?? null) || (result.city ?? null) !== (city ?? null)
          || (result.country ?? null) !== (country ?? null)) return unavailable(502)
        return Response.json(siteView(result))
      }
      const { cleanName, category, city, country, lat, lon } = merchantDraft.parse(args)
      const body = { cleanName, category: category ?? null, city: city ?? null, country: country ?? null,
        lat: lat ?? null, lon: lon ?? null }
      const response = await upstream(session, suffix, 'PUT', body)
      if (response.status !== 200 && response.status !== 201) return unavailable(response.ok ? 502 : response.status)
      const result = parseMerchantCataloguePage({ data: [await response.json()], total: 1 }, 1).data[0]
      if (result.descriptorKey !== args.descriptorKey || !result.updatedAt ||
        Object.entries(body).some(([field, value]) => result[field as keyof typeof result] !== value)) return unavailable(502)
      return Response.json(catalogueView(result))
    }),
  }
}

export const merchantForms: OperatorAction[] = [
  ...merchantReads,
  mutation('admin.form.merchant.save', 'save', 'Replace one complete catalogue label. Omitted values clear old details. Retype the descriptor.',
    {
      cleanName: field('Public trading name', 160), category: field('Uppercase category', 40, false), ...address,
      lat: { ...coords.lat, required: false }, lon: { ...coords.lon, required: false },
    }),
  mutation('admin.form.merchant.siteSave', 'siteSave', 'Set one town location. EXACT needs its payment terminal. Retype the descriptor.',
    { cityToken: town, ...coords, ...address, precision: { ...field('Verified location precision', 5), enum: ['CITY', 'EXACT'] },
      terminalId: field('Nonpersonal terminal identifier required for EXACT', 64, false) }),
  mutation('admin.form.merchant.remove', 'remove', 'Inspect a catalogue deletion. Deletion is blocked without an atomic revision and dependency check.', {}),
  mutation('admin.form.merchant.siteRemove', 'siteRemove', 'Inspect a town location. Removal is blocked until the service can bind its revision.', { cityToken: town }),
  mutation('admin.form.merchant.logoRemove', 'logoRemove', 'Inspect the current stored logo. Removal is blocked until the service can bind its content hash.',
    { contentHash: field('Current stored logo hash', 64) }),
]
