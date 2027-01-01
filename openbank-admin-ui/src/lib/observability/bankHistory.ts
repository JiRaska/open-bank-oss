// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import type { BankPlan } from './scheduledJobs'

// Fixed, aggregate queries only. No workflow IDs, arguments or job payloads leave Prometheus.
const cronOwner = ' * on(namespace,job_name) group_left(owner_name) max by(namespace,job_name,owner_name) (kube_job_owner{owner_kind="CronJob",owner_is_controller="true"})'
const queries = {
  start: 'max by(namespace,owner_name) (max by(namespace,job_name) (kube_job_status_start_time)' + cronOwner + ')',
  failedStart: 'max by(namespace,owner_name) ((max by(namespace,job_name) (kube_job_status_start_time) and on(namespace,job_name) max by(namespace,job_name) (kube_job_failed{condition="true"} == 1))' + cronOwner + ')',
  completed: 'max by(namespace,owner_name) (max by(namespace,job_name) (kube_job_status_completion_time)' + cronOwner + ')',
  heartbeat: 'max by(service,workflow) ((timestamp(openbank_workflow_last_success_age_seconds) - openbank_workflow_last_success_age_seconds) and (openbank_workflow_success_recorded == 1))',
  success: 'sum by(service,workflow) (increase(openbank_workflow_run_duration_seconds_count{outcome="success"}[15m])) or sum by(workflow_type) (increase(temporal_workflow_completed_total[15m]))',
  failure: 'sum by(service,workflow) (increase(openbank_workflow_run_duration_seconds_count{outcome="failure"}[15m])) or sum by(workflow_type) (increase(temporal_workflow_failed_total[15m]))',
}

type Series = { metric: Record<string, string>; values: [number, string][] }
type Signal = keyof typeof queries
const step = 900

async function range(query: string, end: number): Promise<Series[]> {
  const base = process.env.PROMETHEUS_URL
    ?? (process.env.SERVICES_HOST === 'container' ? 'http://prometheus:9090' : 'http://localhost:9090')
  const params = new URLSearchParams({ query, start: String(end - 95 * step), end: String(end), step: String(step) })
  const response = await fetch(base + '/api/v1/query_range?' + params, {
    signal: AbortSignal.timeout(4000), cache: 'no-store', redirect: 'error',
  })
  if (!response.ok) throw new Error('History unavailable')
  const body = await response.json()
  if (body.status !== 'success' || !Array.isArray(body.data?.result)) throw new Error('Invalid history')
  return body.data.result
}

function key(plan: BankPlan) {
  if (plan.kind === 'CronJob') return 'cron/' + plan.namespace + '/' + plan.name
  if (plan.kind === 'Temporal') return 'temporal/' + plan.name
  if (plan.metric) return 'workflow/' + plan.owner + '/' + plan.metric
}

export function projectHistory(plans: BankPlan[], batches: Partial<Record<Signal, Series[]>>, end: number) {
  const index = new Map<string, BankPlan | null>()
  for (const plan of plans) {
    const id = key(plan)
    if (!id) continue
    index.set(id, index.has(id) ? null : plan)
    plan.missingHistory = plan.kind === 'CronJob' ? !batches.start || !batches.failedStart || !batches.completed :
      !batches.success || !batches.failure || (plan.kind === 'Quarkus' && !batches.heartbeat)
  }
  for (const signal of Object.keys(queries) as Signal[]) {
    for (const { metric, values } of batches[signal] ?? []) {
      const cron = signal === 'start' || signal === 'failedStart' || signal === 'completed'
      const id = cron ? 'cron/' + metric.namespace + '/' + metric.owner_name :
        metric.workflow_type ? 'temporal/' + metric.workflow_type : 'workflow/' + metric.service + '/' + metric.workflow
      const plan = index.get(id)
      if (!plan || !Array.isArray(values)) continue
      let previous = 0
      for (const [timestamp, value] of values) {
        if (!(Number(value) > 0)) continue
        const at = cron || signal === 'heartbeat' ? Number(value) : timestamp
        if (!(at > end - 86400 && at <= end) || at - previous < 1) continue
        previous = at
        plan.history ??= []
        plan.history.push({ at: Math.floor(at) * 1000, signal })
      }
    }
  }
  return plans
}

let cache: { end: number; data: Promise<Partial<Record<Signal, Series[]>>> } | undefined
export async function readBankHistory(plans: BankPlan[]) {
  const end = Math.floor(Date.now() / 60000) * 60
  if (!cache || cache.end !== end) {
    const data = Promise.all((Object.keys(queries) as Signal[]).map(async signal =>
      [signal, await range(queries[signal], end).catch(() => undefined)] as const))
    cache = { end, data: data.then(Object.fromEntries) }
  }
  return projectHistory(plans, await cache.data, end)
}
