// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { resolveInClusterService } from '@/lib/discovery'
import { readFile } from 'node:fs/promises'
import { auth } from '@/auth'
import { pathAllowedByRoles } from '@/lib/auth/roles'
import { NextResponse } from 'next/server'
import { jobAccess, jobSummaryState, projectJobs } from '@/lib/observability/jobAccess'
import { readJournal } from '@/lib/observability/runJournal'
import type { BankPlan } from '@/lib/observability/scheduledJobs'
import { readBankHistory } from '@/lib/observability/bankHistory'
import { readJobSnapshot } from '@/lib/observability/scheduledJobReaders'

export const dynamic = 'force-dynamic'

// The recorder counts a completed comparison even on DRIFT. Only relay the operator's
// identity to the owning service, and project aggregate results without record identifiers.
async function reconciliation(token: string, signal: AbortSignal) {
  const target = await resolveInClusterService('analytics-sink')
  if (target.state !== 'found' || target.service.scaledToZero) return
  const response = await fetch(`${target.baseUrl}/api/v1/analytics/reconciliation/last`, {
    headers: { authorization: `Bearer ${token}` }, signal, cache: 'no-store', redirect: 'error',
  })
  if (response.status !== 200) return
  const { trigger, startedAt, finishedAt, aggregatesChecked, driftCount, status } = await response.json()
  const start = Date.parse(startedAt)
  const end = Date.parse(finishedAt)
  if (trigger !== 'scheduled' || !Number.isFinite(start) || !(end >= start) || end > Date.now() ||
      aggregatesChecked < 0 || driftCount < 0 || !Number.isSafeInteger(aggregatesChecked) || !Number.isSafeInteger(driftCount) ||
      !['IN_SYNC', 'DRIFT'].includes(status)) return
  return { checked: aggregatesChecked, discrepancies: driftCount, status, finishedAt: end }
}

function reply(data: unknown, status = 200) {
  return NextResponse.json(data, { status, headers: { 'Cache-Control': 'private, no-store', Vary: 'Cookie' } })
}

export async function GET(request: Request) {
  const session = await auth()
  if (!session?.user?.accessToken || session.user.error) return reply({ error: 'unauthorized' }, 401)
  const roles = session.user.roles ?? []
  if (!pathAllowedByRoles('/api/observability/scheduled-jobs', roles)) return reply({ error: 'forbidden' }, 403)
  const view = await jobAccess(roles).catch(() => undefined)
  if (view === undefined) return reply({ error: 'policy_unavailable' }, 503)
  if (!view) return reply({ error: 'forbidden' }, 403)

  const platformAdmin = view === 'platform' && roles.includes('ROLE_ADMIN')
  const calendarAccess = view === 'operations' || platformAdmin
  const evidence = new URL(request.url).searchParams.has('evidence')
  if (evidence && view !== 'audit') return reply({ error: 'forbidden' }, 403)
  const params = new URL(request.url).searchParams
  if (params.has('journal')) {
    if (!calendarAccess) return reply({ error: 'forbidden' }, 403)
    try {
      const inventory: BankPlan[] = JSON.parse(await readFile('bank-schedule.json', 'utf8'))
      const plan = inventory.find(row => (row.kind === 'Temporal' || row.kind === 'Quarkus') &&
        row.kind === params.get('kind') && row.name === params.get('journal') && row.owner === params.get('owner'))
      if (!plan) return reply({ error: 'unknown_job' }, 404)
      return reply(await readJournal(plan, params.get('before'), params.get('related'), inventory))
    } catch { return reply({ error: 'journal_unavailable' }, 503) }
  }
  const snapshot = await readJobSnapshot()
  const response = projectJobs(snapshot, view)
  if (calendarAccess && request.headers.get('x-job-calendar') === 'include') {
    response.canReconcile = platformAdmin
    const data = await readFile('bank-schedule.json', 'utf8').catch(() => undefined)
    if (data) response.calendar = await readBankHistory(JSON.parse(data))
  }
  if (evidence) {
    // No operator response, delegated identity or owner report is ever in the shared snapshot.
    const row = snapshot.sources.flatMap(item => item.jobs).find(job =>
      job.key.owner === 'analytics-sink' && job.key.name === 'analytics-reconciliation')
    if (row) {
      const report = await reconciliation(session.user.accessToken, AbortSignal.timeout(1200)).catch(() => undefined)
      if (report) {
        response.audit = { checked: report.checked, discrepancies: report.discrepancies }
        const summary = response.summaries?.find(item => item.domain === 'analytics')
        if (summary) summary.state = jobSummaryState(row, Date.now(), report)
      }
    }
  }
  return reply(response)
}

// One fixed, owner-authorized manual comparison. Never forward a client-selected job or payload.
export async function POST(request: Request) {
  if (request.headers.get('sec-fetch-site') !== 'same-origin' ||
      request.headers.get('x-job-action') !== 'reconcile' || request.headers.get('content-type') !== 'application/json') {
    return reply({ error: 'invalid_request' }, 400)
  }
  const session = await auth()
  if (!session?.user?.accessToken || session.user.error) return reply({ error: 'unauthorized' }, 401)
  const roles = session.user.roles ?? []
  if (!roles.includes('ROLE_ADMIN') || !pathAllowedByRoles('/api/observability/scheduled-jobs', roles)) {
    return reply({ error: 'forbidden' }, 403)
  }
  const view = await jobAccess(roles).catch(() => undefined)
  if (view === undefined) return reply({ error: 'policy_unavailable' }, 503)
  if (view !== 'platform') return reply({ error: 'forbidden' }, 403)
  try {
    const target = await resolveInClusterService('analytics-sink')
    if (target.state !== 'found' || target.service.scaledToZero) return reply({ error: 'unavailable' }, 503)
    const result = await fetch(`${target.baseUrl}/api/v1/analytics/reconciliation/run`, {
      method: 'POST', headers: { authorization: `Bearer ${session.user.accessToken}` },
      redirect: 'error', cache: 'no-store', signal: AbortSignal.timeout(15000),
    })
    if (result.status === 403 || result.status === 409) return reply({ error: 'rejected' }, result.status)
    if (result.status === 200) {
      const { trigger, status } = await result.json()
      if (trigger === 'manual' && ['IN_SYNC', 'DRIFT'].includes(status)) return reply({ status }, 200)
    }
  } catch {
    // A timed-out comparison may already have run. Never replay it automatically.
  }
  return reply({ error: 'unconfirmed' }, 502)
}
