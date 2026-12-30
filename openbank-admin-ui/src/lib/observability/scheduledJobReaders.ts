// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import type { JobOutcome, JobSource, ScheduledJob, ScheduledJobSourceSnapshot, ScheduledJobsSnapshot } from './scheduledJobs'

type Sample = { metric: Record<string, string>; value: [number, string] }

function instant(seconds: number): string | null {
  return Number.isFinite(seconds) && seconds > 0 && seconds < 8.64e12
    ? new Date(seconds * 1000).toISOString()
    : null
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

// Owner-published liveness. The Temporal worker records a conclusive check here,
// including checks with findings. It supplies neither execution history nor a verdict.
async function ownerJobs(signal: AbortSignal): Promise<ScheduledJob[]> {
  const selector = '{workflow=~"analytics-reconciliation|interest-accrual|liveness-sentinel-check",service=~"analytics-sink|interest-service|control-liveness-sentinel"}'
  const age = 'openbank_workflow_last_success_age_seconds' + selector
  const [registered, successes, intervals] = await Promise.all([
    prometheus(`max by (service, workflow) (openbank_workflow_success_recorded${selector})`, signal),
    prometheus(`max by (service, workflow) ((timestamp(${age}) - ${age}) and (openbank_workflow_success_recorded${selector} == 1))`, signal),
    prometheus(`max by (service, workflow) (openbank_workflow_expected_interval_seconds${selector})`, signal),
  ])
  return registered.filter(({ metric }) => (
    (metric.service === 'analytics-sink' && metric.workflow === 'analytics-reconciliation') ||
    (metric.service === 'interest-service' && metric.workflow === 'interest-accrual') ||
    (metric.service === 'control-liveness-sentinel' && metric.workflow === 'liveness-sentinel-check')
  )).map(({ metric }) => {
    const row = metric.service === 'control-liveness-sentinel' && metric.workflow === 'liveness-sentinel-check'
      ? job('TEMPORAL', metric.service, 'LivenessCheckWorkflow')
      : job('QUARKUS', metric.service, metric.workflow)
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
    ...['kube_job_status_start_time', 'kube_job_status_completion_time', 'kube_job_failed',
      'kube_job_complete', 'kube_job_status_active'].map(metric => {
      const condition = metric === 'kube_job_failed' || metric === 'kube_job_complete' ? ',condition="true"' : ''
      return prometheus(`max by(namespace, job_name) (${metric}{namespace="observability"${condition}})${owned}`, signal)
    }),
  ])
  // Multiple kube-state-metrics replicas can report the same allowlisted CronJob.
  return inventory.filter(({ metric }) =>
    metric.namespace === 'observability' && metric.cronjob === 'journey-public-edge').slice(0, 1).map(({ metric }) => {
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

// Cache the two PromQL batches independently. Quarkus and Temporal are projections
// of the same owner metrics. Neither a session nor a policy decision is cached.
interface Batch {
  jobs: ScheduledJob[] | undefined
  observedAt: number
  expiresAt: number
}

function cachedBatch(read: (signal: AbortSignal) => Promise<ScheduledJob[]>) {
  async function refresh(): Promise<Batch> {
    const jobs = await read(AbortSignal.timeout(4500)).catch(() => undefined)
    const observedAt = Date.now()
    const ttl = jobs === undefined ? 15_000 : 60_000
    return { jobs, observedAt, expiresAt: observedAt + ttl }
  }

  let cached: Batch | undefined
  let pending: Promise<Batch> | undefined
  return () => {
    if (cached && Date.now() < cached.expiresAt) return Promise.resolve(cached)
    pending ??= refresh().then(batch => {
      cached = batch
      return batch
    }).finally(() => { pending = undefined })
    return pending
  }
}

const readOwners = cachedBatch(ownerJobs)
const readCron = cachedBatch(kubernetes)

function source(kind: JobSource, batch: Batch): ScheduledJobSourceSnapshot {
  if (batch.jobs === undefined) return { source: kind, state: 'unavailable', jobs: [] }
  const jobs = batch.jobs.filter(row => row.key.source === kind)
  return {
    source: kind, state: jobs.length ? 'available' : 'empty',
    observedAt: new Date(batch.observedAt).toISOString(), jobs,
  }
}

export async function readJobSnapshot(): Promise<ScheduledJobsSnapshot> {
  const [owners, cron] = await Promise.all([readOwners(), readCron()])
  return {
    observedAt: new Date(Math.max(owners.observedAt, cron.observedAt)).toISOString(),
    sources: [source('QUARKUS', owners), source('KUBERNETES', cron), source('TEMPORAL', owners)],
  }
}
