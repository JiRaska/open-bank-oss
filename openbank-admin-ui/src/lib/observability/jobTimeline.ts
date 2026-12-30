// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import type { ScheduledJob, ScheduledJobAttempt, ScheduledJobsSnapshot } from './scheduledJobs'

// Operator triage, independent of scheduler dispatch priority.
export function category({ source, name }: ScheduledJob['key']) {
  switch ([source, name].join('/')) {
    case 'QUARKUS/interest-accrual': return { domain: 'interest', impact: 'direct' } as const
    case 'QUARKUS/analytics-reconciliation': return { domain: 'analytics', impact: 'internal' } as const
    case 'KUBERNETES/journey-public-edge': return { domain: 'channels', impact: 'indirect' } as const
    case 'TEMPORAL/LivenessCheckWorkflow': return { domain: 'controls', impact: 'internal' } as const
    default: return { domain: 'unknown', impact: 'unknown' } as const
  }
}

export function durationMs(run?: ScheduledJobAttempt) {
  if (!run?.startedAt || !run.finishedAt) return null
  const ms = Date.parse(run.finishedAt) - Date.parse(run.startedAt)
  return ms >= 0 ? ms : null
}

// The allowlisted CronJob's GitOps max-success-age-seconds includes retry
// slack. Keep this distinct from its five-minute schedule and avoid extra queries.
export function successBudgetSeconds(row: ScheduledJob) {
  if (row.key.source === 'KUBERNETES') {
    return row.key.owner === 'observability' && row.key.name === 'journey-public-edge' ? 1800 : null
  }
  return row.expectedIntervalSeconds
}

export function jobFlags(job: ScheduledJob, now: number) {
  const latest = job.attempts[0]
  const failed = latest?.outcome === 'FAILED' || latest?.outcome === 'PARTIAL'
  const running = job.attempts.some(run => run.outcome === 'RUNNING')
  const paused = job.paused === true
  const budget = successBudgetSeconds(job)
  const overdue = !paused && !!job.lastSuccessAt && !!budget &&
    now - Date.parse(job.lastSuccessAt) > budget * 1000
  const drift = latest?.result?.status === 'DRIFT'
  return { failed, overdue, running, paused, drift }
}

export function attention(job: ScheduledJob, now: number) {
  const flags = jobFlags(job, now)
  if (flags.failed || flags.overdue || flags.drift) return 1
  if (category(job.key).impact === 'direct') return 2
  if (flags.paused || flags.running || !job.lastSuccessAt) return 2
  return 3
}

export function clipAttempt(run: ScheduledJobAttempt, from: number, now: number) {
  const start = Math.max(from, Date.parse(run.startedAt ?? ''))
  const end = run.outcome === 'RUNNING' ? now : Math.min(now, Date.parse(run.finishedAt ?? ''))
  return start < end ? { start, end } : null
}

// Compare actual, half-open intervals only. Neither display width nor a success
// timestamp with no start can establish that two jobs ran together.
export function overlaps(jobs: ScheduledJob[], from: number, now: number) {
  const spans = jobs.flatMap(job => job.attempts.flatMap(run => {
    const interval = clipAttempt(run, from, now)
    return interval ? [{ job, ...interval }] : []
  }))
  const windows: { start: number; end: number; keys: ScheduledJob['key'][] }[] = []
  for (const [index, a] of spans.entries()) {
    for (const b of spans.slice(index + 1)) {
      const start = Math.max(a.start, b.start)
      const end = Math.min(a.end, b.end)
      if (start < end) windows.push({ start, end, keys: [a.job.key, b.job.key] })
    }
  }
  return windows.sort((a, b) => b.start - a.start)
}

export function retainSnapshots(next: ScheduledJobsSnapshot,
  previous?: ScheduledJobsSnapshot) {
  if (next.view !== previous?.view || next.view === 'audit') return next
  return { ...next, sources: next.sources.map(source => {
    const prior = previous?.sources.find(item => item.source === source.source)
    if (source.state !== 'unavailable' || !prior?.jobs.length) return source
    return { ...source, lastObservedAt: prior.lastObservedAt ?? prior.observedAt ?? previous?.observedAt, jobs: prior.jobs }
  }) }
}
