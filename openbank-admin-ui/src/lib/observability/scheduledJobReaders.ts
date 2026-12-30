// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import type { JobOutcome, JobSource, ScheduledJob, ScheduledJobSourceSnapshot } from './scheduledJobs'

type Sample = { metric: Record<string, string>; value: [number, string] }

function instant(seconds: number): string | null {
  return Number.isFinite(seconds) && seconds > 0 && seconds < 8.64e12
    ? new Date(seconds * 1000).toISOString()
    : null
}

function timestamp(value: string | undefined): string | null {
  return instant(Date.parse(value ?? '') / 1000)
}

function job(source: JobSource, owner: string, name: string): ScheduledJob {
  return { key: { source, owner, name }, schedule: null, timeZone: null, paused: null,
    nextRunAt: null, lastSuccessAt: null, attempts: [] }
}

async function json<T>(url: string, signal: AbortSignal): Promise<T> {
  const response = await fetch(url, { signal, cache: 'no-store', redirect: 'error' })
  if (!response.ok) throw new Error('Scheduled job source request failed')
  return await response.json() as T
}

async function prometheus(query: string, signal: AbortSignal): Promise<Sample[]> {
  const base = process.env.PROMETHEUS_URL
    ?? (process.env.SERVICES_HOST === 'container' ? 'http://prometheus:9090' : 'http://localhost:9090')
  const result = await json<{ status: string; data?: { result: Sample[] } }>(
    `${base}/api/v1/query?query=${encodeURIComponent(query)}`, signal,
  )
  if (result.status !== 'success' || !Array.isArray(result.data?.result)) {
    throw new Error('Invalid Prometheus vector')
  }
  return result.data.result
}

async function quarkus(signal: AbortSignal): Promise<ScheduledJob[]> {
  const selector = '{workflow=~"analytics-reconciliation|interest-accrual"}'
  const age = 'openbank_workflow_last_success_age_seconds' + selector
  const [registered, successes, intervals] = await Promise.all([
    prometheus(`max by (service, workflow) (openbank_workflow_success_recorded${selector})`, signal),
    prometheus(`max by (service, workflow) ((timestamp(${age}) - ${age}) and (openbank_workflow_success_recorded == 1))`, signal),
    prometheus(`max by (service, workflow) (openbank_workflow_expected_interval_seconds${selector})`, signal),
  ])
  return registered.map(({ metric }) => {
    const row = job('QUARKUS', metric.service, metric.workflow)
    const read = (samples: Sample[]) => Number(samples.find(sample =>
      sample.metric.service === metric.service && sample.metric.workflow === metric.workflow)?.value[1])
    row.lastSuccessAt = instant(read(successes))
    const interval = read(intervals)
    row.expectedIntervalSeconds = Number.isFinite(interval) && interval > 0 ? interval : null
    return row
  })
}

async function kubernetes(signal: AbortSignal): Promise<ScheduledJob[]> {
  const selector = '{namespace="observability",cronjob="journey-public-edge"}'
  const owned = ' * on(namespace, job_name) group_left(owner_name) max by(namespace, job_name, owner_name) (kube_job_owner{namespace="observability",owner_kind="CronJob",owner_name="journey-public-edge",owner_is_controller="true"})'
  const [inventory, paused, next, success, start, end, failed, complete, active] = await Promise.all([
    ...['kube_cronjob_info', 'kube_cronjob_spec_suspend', 'kube_cronjob_next_schedule_time',
      'kube_cronjob_status_last_successful_time'].map(metric => prometheus(metric + selector, signal)),
    ...['kube_job_status_start_time', 'kube_job_status_completion_time', 'kube_job_failed{condition="true"}',
      'kube_job_complete{condition="true"}', 'kube_job_status_active'].map(metric =>
      prometheus(`max by(namespace, job_name) (${metric})${owned}`, signal)),
  ])
  // Multiple kube-state-metrics replicas can report the same allowlisted CronJob.
  return inventory.slice(0, 1).map(({ metric }) => {
    const row = job('KUBERNETES', metric.namespace, metric.cronjob)
    const read = (samples: Sample[]) => Number(samples.find(sample =>
      sample.metric.namespace === metric.namespace && sample.metric.cronjob === metric.cronjob)?.value[1])
    row.schedule = metric.schedule || null
    row.timeZone = metric.timezone || metric.time_zone || null
    const suspended = read(paused)
    row.paused = Number.isFinite(suspended) ? suspended === 1 : null
    row.nextRunAt = row.paused ? null : instant(read(next))
    row.lastSuccessAt = instant(read(success))
    const ids = new Set([...start, ...end, ...failed, ...complete, ...active].map(sample => sample.metric.job_name))
    row.attempts = [...ids].map(id => {
      const value = (samples: Sample[]) => Number(samples.find(sample => sample.metric.job_name === id)?.value[1])
      let outcome: JobOutcome = 'UNKNOWN'
      if (value(failed) === 1) outcome = 'FAILED'
      else if (value(complete) === 1) outcome = 'SUCCEEDED'
      else if (value(active) > 0) outcome = 'RUNNING'
      return { id, scheduledAt: null, startedAt: instant(value(start)), finishedAt: instant(value(end)), outcome }
    }).sort((a, b) => (b.startedAt ?? '').localeCompare(a.startedAt ?? '')).slice(0, 10)
    return row
  })
}

interface TemporalSchedule {
  schedule: {
    spec: { cronString?: string[]; timezoneName?: string }
    state?: { paused?: boolean }
  }
  info?: {
    futureActionTimes?: string[]
    recentActions?: {
      scheduleTime?: string
      actualTime?: string
      startWorkflowResult?: { workflowId?: string; runId?: string }
      startWorkflowStatus?: string
    }[]
  }
}

const temporalStatuses: Partial<Record<string, JobOutcome>> = {
  WORKFLOW_EXECUTION_STATUS_RUNNING: 'RUNNING',
  WORKFLOW_EXECUTION_STATUS_COMPLETED: 'SUCCEEDED',
  WORKFLOW_EXECUTION_STATUS_FAILED: 'FAILED',
  WORKFLOW_EXECUTION_STATUS_TERMINATED: 'FAILED',
  WORKFLOW_EXECUTION_STATUS_CANCELED: 'SKIPPED',
  WORKFLOW_EXECUTION_STATUS_TIMED_OUT: 'FAILED',
}

interface Execution {
  execution: { workflowId: string; runId: string }
  type: { name: string }
  startTime: string
  closeTime?: string
  status: string
}

// LivenessCheckScheduler dispatches detached executions. The operator path uses different IDs.
async function scheduledChecks(base: string, namespace: string, signal: AbortSignal): Promise<ScheduledJob[]> {
  const params = new URLSearchParams({ query: "WorkflowType = 'LivenessCheckWorkflow'", pageSize: '50' })
  const { executions = [] } = await json<{ executions?: Execution[] }>(
    `${base}/api/v1/namespaces/${encodeURIComponent(namespace)}/workflows?${params}`, signal,
  )
  const row = job('TEMPORAL', namespace, 'LivenessCheckWorkflow')
  row.attempts = executions.filter(run => run.type.name === row.key.name &&
    /^liveness-check-scheduled-\d{4}-\d{2}-\d{2}$/.test(run.execution.workflowId))
    .map((run): ScheduledJob['attempts'][number] => ({
      id: run.execution.runId, scheduledAt: null, startedAt: timestamp(run.startTime),
      finishedAt: timestamp(run.closeTime), outcome: temporalStatuses[run.status] ?? 'UNKNOWN',
    }))
    .sort((a, b) => (b.startedAt ?? '').localeCompare(a.startedAt ?? '')).slice(0, 10)
  row.lastSuccessAt = row.attempts.find(run => run.outcome === 'SUCCEEDED' && run.finishedAt)?.finishedAt ?? null
  return row.attempts.length ? [row] : []
}

async function temporal(base: string, namespace: string, schedule: string, signal: AbortSignal): Promise<ScheduledJob[]> {
  const native = await json<TemporalSchedule>(
    `${base.replace(/\/$/, '')}/api/v1/namespaces/${encodeURIComponent(namespace)}/schedules/${encodeURIComponent(schedule)}`,
    signal,
  )
  const row = job('TEMPORAL', namespace, schedule)
  row.schedule = native.schedule.spec.cronString?.join(' · ') || null
  row.timeZone = native.schedule.spec.timezoneName || 'UTC'
  row.paused = native.schedule.state?.paused ?? false
  row.nextRunAt = row.paused ? null : timestamp(native.info?.futureActionTimes?.[0])
  row.attempts = (native.info?.recentActions ?? []).slice(-10).reverse().flatMap(action => {
    const id = action.startWorkflowResult?.runId
    if (!id) return []
    return [{ id, scheduledAt: timestamp(action.scheduleTime), startedAt: timestamp(action.actualTime),
      finishedAt: null, outcome: temporalStatuses[action.startWorkflowStatus ?? ''] ?? 'UNKNOWN' }]
  })
  return [row]
}

async function snapshot(source: JobSource, read: () => Promise<ScheduledJob[]>): Promise<ScheduledJobSourceSnapshot> {
  try {
    const jobs = await read()
    return { source, state: jobs.length ? 'available' : 'empty', jobs }
  } catch {
    return { source, state: 'unavailable', jobs: [] }
  }
}

export function readScheduledJobSources(signal: AbortSignal): Promise<ScheduledJobSourceSnapshot[]> {
  const base = process.env.OPENBANK_SCHEDULED_JOBS_TEMPORAL_URL
  const namespace = process.env.OPENBANK_SCHEDULED_JOBS_TEMPORAL_NAMESPACE
  const schedule = process.env.OPENBANK_SCHEDULED_JOBS_TEMPORAL_SCHEDULE
  return Promise.all([
    snapshot('QUARKUS', () => quarkus(signal)),
    snapshot('KUBERNETES', () => kubernetes(signal)),
    base && namespace
      ? snapshot('TEMPORAL', () => schedule
        ? temporal(base, namespace, schedule, signal)
        : scheduledChecks(base.replace(/\/$/, ''), namespace, signal))
      : { source: 'TEMPORAL', state: 'unconfigured', jobs: [] },
  ])
}
