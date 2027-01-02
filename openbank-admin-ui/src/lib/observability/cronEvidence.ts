// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import type { BankPlan } from './scheduledJobs'

// Preserve the controller and job dimensions until after joining the individual observations.
// A 15-minute sample of the newest job loses intervening runs and short-lived jobs.
const owner = 'max by(namespace,job_name,owner_name) (max_over_time(kube_job_owner{owner_kind="CronJob",owner_is_controller="true"}[24h]))'
function jobs(series: string) {
  return 'max by(namespace,job_name) (' + series + ') * on(namespace,job_name) group_left(owner_name) ' + owner
}
const queries = {
  start: jobs('max_over_time(kube_job_status_start_time[24h])'),
  end: jobs('max_over_time(kube_job_status_completion_time[24h])'),
  failed: jobs('max_over_time(kube_job_failed{condition="true"}[24h])'),
  active: jobs('kube_job_status_active'),
  next: 'max by(namespace,cronjob) (kube_cronjob_next_schedule_time)',
  paused: 'max by(namespace,cronjob) (kube_cronjob_spec_suspend)',
}
type Field = keyof typeof queries
type Sample = { metric: Record<string, string>; value: [number, string] }
type Data = Partial<Record<Field, Sample[]>>

export function attachCronEvidence(entries: BankPlan[], data: Data, now: number) {
  const plans = new Map(entries.filter(row => row.kind === 'CronJob').map(row => [row.namespace + '/' + row.name, row]))
  const runs = new Map<string, { plan: BankPlan; fields: Partial<Record<Field, number>> }>()
  for (const field of Object.keys(queries) as Field[]) {
    for (const { metric, value } of data[field] ?? []) {
      const key = metric.namespace + '/' + (metric.owner_name ?? metric.cronjob)
      const plan = plans.get(key)
      const n = Number(value[1])
      if (!plan || !Number.isFinite(n)) continue
      if (field === 'paused') plan.livePaused = n === 1
      else if (field === 'next') {
        if (n * 1000 >= now && n < 8.64e12) plan.liveNext = n * 1000
      } else if (metric.job_name) {
        const id = key + '/' + metric.job_name
        const run = runs.get(id) ?? { plan, fields: {} as Partial<Record<Field, number>> }
        run.fields[field] = n
        runs.set(id, run)
      }
    }
  }
  for (const plan of plans.values()) {
    if (plan.livePaused !== false) delete plan.liveNext
    plan.missingHistory = Object.keys(queries).some(key => !data[key as Field])
  }
  for (const { plan, fields } of runs.values()) {
    const start = Number(fields.start) * 1000
    const end = Number(fields.end) * 1000
    const active = Number(fields.active) > 0
    if (!(start > 0 && start <= now) || (!active && start < now - 86400000 && !(end >= now - 86400000))) continue
    plan.runs ??= []
    plan.runs.push({ start, end: end >= start && end <= now ? end : undefined, failed: fields.failed === 1, active })
  }
  for (const plan of plans.values()) {
    plan.runs?.sort((a, b) => b.start - a.start)
    plan.history = plan.runs?.flatMap(run => [
      { at: run.start, signal: run.failed ? 'failedStart' as const : 'start' as const },
      ...(run.end && !run.failed ? [{ at: run.end, signal: 'completed' as const }] : []),
    ])
  }
}

let cache: { minute: number; data: Promise<Data> } | undefined
export async function cronEvidence(now: number) {
  const minute = Math.floor(now / 60000)
  if (cache?.minute === minute) return cache.data
  const base = process.env.PROMETHEUS_URL
    ?? (process.env.SERVICES_HOST === 'container' ? 'http://prometheus:9090' : 'http://localhost:9090')
  const data = Promise.all(Object.entries(queries).map(async ([field, query]) => {
    try {
      const response = await fetch(base + '/api/v1/query?' + new URLSearchParams({ query }), {
        cache: 'no-store', redirect: 'error', signal: AbortSignal.timeout(4500),
      })
      if (!response.ok) return [field, undefined]
      const body = await response.json()
      return [field, body.status === 'success' && Array.isArray(body.data?.result) ? body.data.result : undefined]
    } catch { return [field, undefined] }
  })).then(Object.fromEntries)
  cache = { minute, data }
  return data
}
