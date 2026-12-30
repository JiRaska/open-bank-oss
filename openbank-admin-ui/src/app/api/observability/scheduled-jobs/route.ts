// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { resolveInClusterService } from '@/lib/discovery'
import type { ScheduledJob } from '@/lib/observability/scheduledJobs'
import { auth } from '@/auth'
import { pathAllowedByRoles } from '@/lib/auth/roles'
import { NextResponse } from 'next/server'
import { readScheduledJobSources } from '@/lib/observability/scheduledJobReaders'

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
  if (trigger !== 'scheduled' || !Number.isFinite(start) || !(end >= start) ||
      !Number.isSafeInteger(aggregatesChecked) || !Number.isSafeInteger(driftCount) ||
      !['IN_SYNC', 'DRIFT'].includes(status)) return
  row.attempts = [{
    result: { checked: aggregatesChecked, discrepancies: driftCount, status },
    id: `recon-${start}`, startedAt: new Date(start).toISOString(), finishedAt: new Date(end).toISOString(),
    // A scheduled comparison returned its final report. DRIFT is a business finding.
    scheduledAt: null, outcome: 'SUCCEEDED',
  }]
}

export async function GET() {
  const session = await auth()
  if (!session?.user) return NextResponse.json({ error: 'unauthorized' }, { status: 401 })
  if (!pathAllowedByRoles('/api/observability/scheduled-jobs', session.user.roles ?? [])) {
    return NextResponse.json({ error: 'forbidden' }, { status: 403 })
  }
  const signal = AbortSignal.timeout(6000)
  const sources = await readScheduledJobSources(signal)
  const row = sources.find(item => item.source === 'QUARKUS')?.jobs.find(job =>
    job.key.owner === 'analytics-sink' && job.key.name === 'analytics-reconciliation')
  if (row && session.user.accessToken && !session.user.error) {
    // An absent or restricted audit result must not discard the liveness sample.
    await reconciliation(row, session.user.accessToken, signal).catch(() => undefined)
  }
  return NextResponse.json({ observedAt: new Date().toISOString(), sources }, {
    headers: { 'Cache-Control': 'private, no-store' },
  })
}
