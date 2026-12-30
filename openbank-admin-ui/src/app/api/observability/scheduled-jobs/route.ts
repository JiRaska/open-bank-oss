// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { resolveInClusterService } from '@/lib/discovery'
import type { ScheduledJob } from '@/lib/observability/scheduledJobs'
import { auth } from '@/auth'
import { pathAllowedByRoles } from '@/lib/auth/roles'
import { NextResponse } from 'next/server'
import { jobAccess, projectJobs } from '@/lib/observability/jobAccess'
import { readJobSnapshot } from '@/lib/observability/scheduledJobReaders'

export const dynamic = 'force-dynamic'

// The recorder counts a completed comparison even on DRIFT. Only relay the operator's
// identity to the owning service, and project aggregate results without record identifiers.
async function reconciliation(row: ScheduledJob, token: string, signal: AbortSignal) {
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
  row.attempts = [{
    result: { checked: aggregatesChecked, discrepancies: driftCount, status },
    id: `recon-${start}`, startedAt: new Date(start).toISOString(), finishedAt: new Date(end).toISOString(),
    // A scheduled comparison returned its final report. DRIFT is a business finding.
    scheduledAt: null, outcome: 'SUCCEEDED',
  }]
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

  const evidence = new URL(request.url).searchParams.has('evidence')
  if (evidence && view !== 'audit') return reply({ error: 'forbidden' }, 403)
  const snapshot = await readJobSnapshot()
  const response = projectJobs(snapshot, view)
  if (evidence) {
    // No operator response, delegated identity or owner report is ever in the shared snapshot.
    const row = snapshot.sources.flatMap(item => item.jobs).find(job =>
      job.key.owner === 'analytics-sink' && job.key.name === 'analytics-reconciliation')
    if (row) {
      const owned: ScheduledJob = { ...row, attempts: [] }
      await reconciliation(owned, session.user.accessToken, AbortSignal.timeout(1200)).catch(() => undefined)
      const report = owned.attempts.at(0)?.result
      if (report) {
        response.audit = { checked: report.checked, discrepancies: report.discrepancies }
        const summary = response.summaries?.find(item => item.domain === 'analytics')
        if (summary) summary.state = report.status === 'DRIFT' ? 'review' : 'ok'
      }
    }
  }
  return reply(response)
}
