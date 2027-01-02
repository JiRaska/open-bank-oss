// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { z } from 'zod'
import { principalNameFromToken } from '@/lib/auth/principal'
import { serverSvcUrl } from '@/lib/services/bff'
import { confirmed, failure } from './checker'
import { independent, withStaff } from './staff'
import type { ActionContext, ActionField, OperatorAction } from './contract'

// The service pins a closed, immutable segment DSL by name and Kotlin Int
// version. A catalogue label or an unversioned segment cannot select a proposal.
const namePattern = /^[a-z0-9][a-z0-9-]{0,127}$/
const version = z.number().int().positive().max(2147483647)
const summary = z.object({
  name: z.string().regex(namePattern), version, rules: z.array(z.string().trim().min(1)).min(1),
  createdBy: z.string().trim().min(1), approvedBy: z.string().nullish(),
  state: z.enum(['DRAFT', 'PENDING_APPROVAL', 'APPROVED']),
})
const field: ActionField = {
  type: 'string', required: true, maxLength: 139, description: 'Immutable segment name@version from the audience queue',
}

export function audienceKey(value: unknown) {
  if (typeof value !== 'string' || value.length > 139) return null
  const parts = value.split('@')
  if (parts.length !== 2 || !namePattern.test(parts[0]) || !/^[1-9][0-9]{0,9}$/.test(parts[1])) return null
  const number = Number(parts[1])
  return version.safeParse(number).success ? { name: parts[0], version: number } : null
}

async function catalogue(token: string, context: ActionContext, key: NonNullable<ReturnType<typeof audienceKey>>, approve = false) {
  const base = '/api/v1/audiences'
  const path = approve ? base + '/' + key.name + '/' + key.version + '/approve' : base
  const headers = new Headers({ Authorization: 'Bearer ' + token })
  if (approve) headers.set('Idempotency-Key', context.requestId)
  return fetch(serverSvcUrl('campaign-service', 'campaign', 8128, path), {
    method: approve ? 'POST' : 'GET', headers, cache: 'no-store', redirect: 'error',
    signal: AbortSignal.any([context.signal, AbortSignal.timeout(5000)]),
  })
}

const review = withStaff('campaign:activate', async ({ id }, context, token) => {
  const key = audienceKey(id)
  if (!key) return failure(400)
  const response = await catalogue(token, context, key)
  if (!response.ok) return failure(response.status)
  const rows = summary.array().safeParse(await response.json().catch(() => null))
  if (!rows.success) return failure(502)
  const matches = rows.data.filter(row => row.name === key.name && row.version === key.version)
  if (matches.length !== 1 || matches[0].state !== 'PENDING_APPROVAL' || matches[0].approvedBy != null) return failure(409)
  const { createdBy, rules } = matches[0]
  if (!independent(createdBy, token, context)) return failure(403)
  return Response.json({ id, ...key, maker: createdBy, rules, status: 'PENDING_APPROVAL', href: '/segments' })
})

export const audienceDecision: OperatorAction = {
  name: 'admin.approvals.audienceDecision', effect: 'decide', permission: 'campaign:activate', path: '/segments',
  description: 'Independently approve a submitted audience after reviewing the exact immutable rules and version.',
  fields: { id: field },
  validate: args => !!audienceKey(args.id),
  review,
  execute: withStaff('campaign:activate', async (args, context, token) => {
    const key = audienceKey(args.id)
    const checker = principalNameFromToken(token)
    if (!key || !checker) return failure(403)
    const evidence = await review(args, context)
    if (!evidence.ok || !await confirmed(evidence, context) || context.signal.aborted) return failure(evidence.ok ? 409 : evidence.status)
    const response = await catalogue(token, context, key, true)
    if (!response.ok) return failure(response.status)
    const result = summary.safeParse(await response.json().catch(() => null))
    const rules = context.reviewed?.rules
    if (!result.success || result.data.state !== 'APPROVED' || result.data.approvedBy !== checker
      || result.data.name !== key.name || result.data.version !== key.version || result.data.createdBy !== context.reviewed?.maker
      || !Array.isArray(rules) || result.data.rules.length !== rules.length
      || !result.data.rules.every((rule, index) => rule === rules[index])
      || !independent(result.data.createdBy, token, context)) return failure(502)
    return Response.json({ id: args.id, status: result.data.state })
  }),
}
