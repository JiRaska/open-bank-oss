// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { createHash } from 'node:crypto'
import { z } from 'zod'
import { FINREP_LAYOUTS, parseFinrepPackage } from '@/components/regulatory/reportForms'
import { principalNameFromToken } from '@/lib/auth/principal'
import { hasPermission } from '@/lib/auth/roles'
import { serverSvcUrl } from '@/lib/services/bff'
import { independent, withStaff } from './staff'
import type { ActionContext, ActionField, OperatorAction } from './contract'

const permission = 'finrep-submissions:operate'
const access = {
  path: '/regulatory/submissions', permission,
  allowed: (roles: string[]) => hasPermission(roles, 'submission-register:view'),
} as const
const base = '/api/v1/finrep/submissions'
const templates = Object.keys(FINREP_LAYOUTS)
const hash = z.string().regex(/^[0-9a-f]{64}$/)
const named = z.string().min(1).max(256).refine(name => name.trim() === name && name.toLowerCase() !== 'unknown')
const instant = z.iso.datetime({ offset: true })
const key = z.object({
  templateId: z.enum(templates), referencePeriod: z.iso.date(), revision: z.int().positive().max(2147483647),
})
const submission = key.extend({
  id: z.uuid(), state: z.enum(['DRAFT', 'VALIDATION_FAILED', 'PACKAGED', 'APPROVED']),
  createdBy: named, createdAt: instant,
  reportingFrameworkVersion: named.nullish(), taxonomyVersion: named.nullish(),
  packageHash: hash.nullish(), packagedBy: named.nullish(), packagedAt: instant.nullish(),
  approvedBy: named.nullish(), approvedAt: instant.nullish(), submittedAt: instant.nullish(),
  validationFailedAt: instant.nullish(), validationFailedBy: named.nullish(),
  transportReference: z.string().nullish(), acknowledgedAt: instant.nullish(),
})
type Row = z.infer<typeof submission>
const id: ActionField = { type: 'string', required: true, format: 'uuid', description: 'Existing FINREP submission UUID' }
const denied = (status: number) => Response.json({ error: 'submission_unavailable' }, { status })
const operator = (token: string) => named.safeParse(principalNameFromToken(token))
function sameKey(first: z.infer<typeof key>, second: z.infer<typeof key>) {
  return first.referencePeriod === second.referencePeriod && first.revision === second.revision && first.templateId === second.templateId
}
const sameRevision = (before: Row, after: Row) => before.id === after.id && before.createdAt === after.createdAt
  && before.createdBy === after.createdBy && sameKey(before, after)

function request(ctx: ActionContext, token: string, suffix: string, write = false, body?: object) {
  return fetch(serverSvcUrl('finrep-service', 'finrep', 8140, base + suffix), {
    method: write ? 'POST' : 'GET', cache: 'no-store', redirect: 'error', signal: ctx.signal,
    headers: {
      authorization: 'Bearer ' + token, 'x-request-id': ctx.requestId,
      ...(write && { 'idempotency-key': ctx.requestId }), ...(body && { 'content-type': 'application/json' }),
    },
    body: body && JSON.stringify(body),
  })
}

async function parse(response: Response) {
  if (!response.ok) return denied(response.status)
  if (response.status !== 200 && response.status !== 201) return denied(502)
  const parsed = submission.safeParse(await response.json().catch(() => null))
  if (!parsed.success || parsed.data.submittedAt || parsed.data.transportReference || parsed.data.acknowledgedAt) return denied(502)
  return parsed.data
}

function draft(row: Row) {
  return !row.packageHash && !row.packagedBy && !row.packagedAt && !row.approvedBy && !row.approvedAt
    && (row.state === 'DRAFT' || (row.state === 'VALIDATION_FAILED' && row.validationFailedAt && row.validationFailedBy))
}

function packaged(row: Row) {
  return row.state === 'PACKAGED' && row.packageHash && row.packagedBy && row.packagedAt
    && row.reportingFrameworkVersion && row.taxonomyVersion && !row.approvedBy && !row.approvedAt
}

const open: OperatorAction = {
  ...access, name: 'admin.form.finrep.open', effect: 'propose',
  description: 'Open a single FINREP draft under its unique template, period and revision. Existing revisions are never replaced.',
  fields: {
    templateId: { type: 'string', required: true, enum: templates, description: 'Native FINREP template' },
    referencePeriod: { type: 'string', required: true, format: 'date', description: 'Reporting period end' },
    revision: { type: 'integer', required: true, minimum: 1, maximum: 2147483647, description: 'Positive revision number' },
  },
  review: withStaff(permission, async (args, _ctx, token) => {
    if (!operator(token).success || !key.strict().safeParse(args).success) return denied(400)
    return Response.json({ key: args, consequence: 'Open or locate this revision. Preparation and approval are separate decisions.' })
  }),
  execute: withStaff(permission, async (args, ctx, token) => {
    const input = key.strict().safeParse(args)
    const actor = operator(token)
    const inspected = key.strict().safeParse(ctx.reviewed?.key)
    if (!actor.success || !input.success || !inspected.success || !sameKey(input.data, inspected.data)) return denied(409)
    const response = await request(ctx, token, '', true, input.data)
    const row = await parse(response)
    if (row instanceof Response) return row
    if (!sameKey(row, input.data)) return denied(502)
    const created = response.status === 201
    if (created && (row.createdBy !== actor.data || row.state !== 'DRAFT' || !draft(row))) return denied(502)
    return Response.json({ id: row.id, state: row.state, created }, { status: response.status })
  }),
}

// The native register serves an immutable package by revision UUID. Keep frozen
// figures in the human snapshot only. Never accept a body or a URL from a tool.
async function evidence(ctx: ActionContext, token: string, row: Row) {
  const response = await request(ctx, token, '/' + row.id + '/package')
  if (!response.ok) return denied(response.status)
  if (response.status !== 200 || !row.packageHash || response.headers.get('x-content-sha256') !== row.packageHash
    || Number(response.headers.get('content-length')) > 64_000
    || !response.headers.get('content-type')?.startsWith('text/plain')) return denied(502)
  const text = await response.text()
  if (text.length > 64_000 || createHash('sha256').update(text).digest('hex') !== row.packageHash) return denied(502)
  const report = parseFinrepPackage(text)
  if (!report || report.templateId !== row.templateId || report.period !== row.referencePeriod
    || report.revision !== String(row.revision) || report.framework !== row.reportingFrameworkVersion
    || report.taxonomy !== row.taxonomyVersion || !report.dpm.trim() || !report.cells.length
    || report.cells.length > 500) return denied(502)
  return Response.json({ row, report, consequence: 'Attest these frozen figures as a second person. Filing is separate.' })
}

function disposition(approve: boolean) {
  const review = withStaff(permission, async (args, ctx, token) => {
    const target = z.uuid().safeParse(args.submissionId)
    if (!target.success || !operator(token).success) return denied(403)
    const response = await request(ctx, token, '/' + target.data)
    if (response.status !== 200) return denied(response.ok ? 502 : response.status)
    const row = await parse(response)
    if (row instanceof Response) return row
    if (row.id !== target.data) return denied(409)
    if (!approve) {
      if (!draft(row)) return denied(409)
      return Response.json({ row, consequence: 'Run preflight and freeze current data. A refusal may record validation failure.' })
    }
    if (!packaged(row) || row.packageHash !== args.packageHash || !row.packagedBy) return denied(409)
    if (!independent(row.createdBy, token, ctx) || !independent(row.packagedBy, token, ctx)) return denied(403)
    return evidence(ctx, token, row)
  })

  return {
    ...access, review,
    execute: withStaff(permission, async (args, ctx, token) => {
      const prior = submission.safeParse(ctx.reviewed?.row)
      const actor = operator(token)
      if (!actor.success || !prior.success || prior.data.id !== args.submissionId) return denied(409)
      const row = prior.data
      if (approve) {
        if (!packaged(row) || !row.packagedBy || row.packageHash !== args.packageHash || !ctx.reviewed?.report) return denied(409)
        if (!independent(row.createdBy, token, ctx) || !independent(row.packagedBy, token, ctx)) return denied(403)
      } else if (!draft(row)) return denied(409)

      // The dispatcher just re-read the reviewed row. FINREP atomically changes
      // its state and forbids self-approval. A packaged revision cannot be edited.
      const suffix = approve ? '/approve' : '/package'
      const response = await request(ctx, token, '/' + row.id + suffix, true)
      if (response.status !== 200) return denied(response.ok ? 502 : response.status)
      const saved = await parse(response)
      if (saved instanceof Response) return saved
      if (!sameRevision(row, saved)) return denied(502)
      if (approve) {
        if (saved.state !== 'APPROVED' || saved.approvedBy !== actor.data || !saved.approvedAt
          || saved.packageHash !== row.packageHash || saved.packagedBy !== row.packagedBy
          || saved.packagedAt !== row.packagedAt || saved.reportingFrameworkVersion !== row.reportingFrameworkVersion
          || saved.taxonomyVersion !== row.taxonomyVersion) return denied(502)
      } else if (!packaged(saved) || saved.packagedBy !== actor.data) return denied(502)
      return Response.json({ id: saved.id, state: saved.state, packageHash: saved.packageHash })
    }),
  }
}

export const regulatoryForms: OperatorAction[] = [
  open,
  {
    ...disposition(false), name: 'admin.form.finrep.package', effect: 'propose', fields: { submissionId: id },
    description: 'Preflight and freeze a draft FINREP revision for independent attestation.',
  },
  {
    ...disposition(true), name: 'admin.approvals.finrepApprove', effect: 'decide', retype: 'packageHash',
    description: 'Independently attest one frozen FINREP package after checking its figures and retyping the exact SHA-256.',
    fields: {
      submissionId: id,
      packageHash: { type: 'string', required: true, minLength: 64, maxLength: 64, description: 'Frozen package SHA-256 from the register' },
    },
    validate: args => hash.safeParse(args.packageHash).success,
  },
]
