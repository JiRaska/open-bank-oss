// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { category, jobFlags } from './jobTimeline'
import type { JobDomain, JobView, ScheduledJob, ScheduledJobsSnapshot } from './scheduledJobs'

// Pilot domain assignments are explicit. No arbitrary service, label or expression comes
// from the request. OPA chooses a single projection, never a union of fields.
const customer = ['interest', 'channels'] as const
const oversight = ['analytics', 'controls'] as const
const all = [...customer, ...oversight]
const scopes: Record<JobView, readonly JobDomain[]> = {
  frontline: customer, operations: all, platform: all, oversight, audit: oversight,
}

export async function jobAccess(roles: string[]): Promise<JobView | null> {
  const response = await fetch('http://127.0.0.1:8181/v1/data/openbank/scheduled_jobs/view', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ input: { roles } }), signal: AbortSignal.timeout(350),
    cache: 'no-store', redirect: 'error',
  })
  if (!response.ok) throw new Error('Job policy unavailable')
  const { result } = await response.json()
  if (result === 'deny') return null
  if (typeof result !== 'string' || !Object.hasOwn(scopes, result)) throw new Error('Invalid job policy')
  return result as JobView
}

function status(row: ScheduledJob, now: number): 'review' | 'unknown' | 'ok' {
  const flags = jobFlags(row, now)
  if (flags.failed || flags.overdue || flags.paused || flags.drift) return 'review'
  if (flags.running || !row.lastSuccessAt || row.key.name === 'analytics-reconciliation') return 'unknown'
  return 'ok'
}

export function projectJobs(snapshot: ScheduledJobsSnapshot, view: JobView): ScheduledJobsSnapshot {
  const domains = scopes[view]
  if (view === 'operations') {
    const sources = snapshot.sources.map(source => {
      const jobs = source.jobs.filter(row => domains.some(domain => category(row.key).domain === domain))
      return { ...source, jobs }
    })
    return { observedAt: snapshot.observedAt, view, sources }
  }

  // Positive allowlist: never spread an upstream object into a summary response.
  const rows = snapshot.sources.flatMap(item => item.jobs)
  const summaries = domains.map(domain => {
    const row = rows.find(item => category(item.key).domain === domain)
    return { domain, state: row ? status(row, Date.parse(snapshot.observedAt)) : 'unknown' as const }
  })
  return { observedAt: snapshot.observedAt, view, sources: [], summaries }
}
