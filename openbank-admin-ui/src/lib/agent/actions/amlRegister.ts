// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import {
  AML_RISK_LEVELS, AML_STATUSES, caseAgeHours, compareWorkQueue, parseAmlCase, parseAmlCases, type AmlCase,
} from '@/lib/aml/amlCaseContract'
import { isApprovalId } from '@/lib/approvals/operator'
import { serverSvcUrl } from '@/lib/services/bff'
import { failure } from './checker'
import { withStaff } from './staff'
import type { ActionContext, OperatorAction } from './contract'

// Preserve the same snapshot and principal as the register. AmlCaseResource
// applies mayRead *after* paging and deliberately masks hidden cases as 404.
// Never fetch another page or join a party to fill gaps in the visible slice.
function load(token: string, context: ActionContext, id?: string) {
  const path = '/api/v1/aml/cases' + (id ? '/' + id : '')
  return fetch(serverSvcUrl('aml-service', 'aml', 8117, path), {
    method: 'GET', headers: { Authorization: 'Bearer ' + token }, cache: 'no-store', redirect: 'error',
    signal: AbortSignal.any([context.signal, AbortSignal.timeout(8000)]),
  })
}

// Project from the validated native contract. Even a future service field
// containing report text, a reason or a person's identifier cannot flow out.
function metadata(row: AmlCase, now: Date) {
  return {
    id: row.id, status: row.status, riskLevel: row.riskLevel,
    assigned: !!row.assignedAnalyst, ageHours: caseAgeHours(row.createdAt, now),
  }
}

const queue: OperatorAction = {
  name: 'admin.approvals.amlQueue', path: '/aml', permission: 'compliance:view', effect: 'read',
  description: 'Read visible AML case status and risk metadata. Filters and ordering apply to the native register snapshot.',
  fields: {
    status: { type: 'string', enum: AML_STATUSES, description: 'Filter by current case state' },
    riskLevel: { type: 'string', enum: AML_RISK_LEVELS, description: 'Filter by current risk level' },
    unassigned: { type: 'boolean', description: 'Include only cases without an assigned analyst' },
    oldestFirst: { type: 'boolean', description: 'Order by age instead of work queue priority' },
    limit: { type: 'integer', minimum: 1, maximum: 50, description: 'Maximum matching cases from the visible snapshot' },
  },
  execute: withStaff('compliance:view', async (args, context, token) => {
    const response = await load(token, context)
    if (response.status !== 200) return failure(response.ok ? 502 : response.status)
    let rows: AmlCase[]
    try {
      rows = parseAmlCases(await response.json())
    } catch {
      return failure(502)
    }
    const ids = new Set(rows.map(row => row.id.toLowerCase()))
    if (ids.size !== rows.length || rows.some(row => !isApprovalId(row.id))) return failure(502)
    const matches = rows.filter(row => (!args.status || row.status === args.status)
      && (!args.riskLevel || row.riskLevel === args.riskLevel) && (!args.unassigned || !row.assignedAnalyst))
    matches.sort(args.oldestFirst ? (a, b) => Date.parse(a.createdAt) - Date.parse(b.createdAt) : compareWorkQueue)
    const now = new Date()
    const items = matches.slice(0, Number(args.limit ?? 50)).map(row => metadata(row, now))
    return Response.json({ items, snapshotCount: rows.length, matchedCount: matches.length, truncated: items.length < matches.length })
  }),
}

const detail: OperatorAction = {
  name: 'admin.approvals.amlCase', path: '/aml', permission: 'compliance:view', effect: 'read',
  description: 'Inspect the current status, risk level, assignment state and age of one accessible AML case.',
  fields: { id: { type: 'string', required: true, format: 'uuid', description: 'AML case UUID' } },
  execute: withStaff('compliance:view', async ({ id }, context, token) => {
    if (typeof id !== 'string' || !isApprovalId(id)) return failure(400)
    const response = await load(token, context, id)
    if (response.status !== 200) return failure(response.ok ? 502 : response.status)
    try {
      const row = parseAmlCase(await response.json())
      if (row.id !== id) return failure(502)
      return Response.json(metadata(row, new Date()))
    } catch {
      return failure(502)
    }
  }),
}

export const amlRegister: OperatorAction[] = [queue, detail]
