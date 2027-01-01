// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

export type JobSource = 'QUARKUS' | 'KUBERNETES' | 'TEMPORAL'
export type JobOutcome = 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'PARTIAL' | 'SKIPPED' | 'UNKNOWN'

export interface ScheduledJobAttempt {
  id: string
  scheduledAt: string | null
  startedAt: string | null
  finishedAt: string | null
  outcome: JobOutcome
  businessDate?: string | null
  result?: { checked: number; discrepancies: number; status: string }
}

export interface ScheduledJob {
  key: { source: JobSource; owner: string; name: string }
  schedule: string | null
  timeZone: string | null
  paused: boolean | null
  nextRunAt: string | null
  lastSuccessAt: string | null
  expectedIntervalSeconds?: number | null
  attempts: ScheduledJobAttempt[]
}

export interface ScheduledJobSourceSnapshot {
  source: JobSource
  state: 'available' | 'empty' | 'unavailable' | 'unconfigured'
  observedAt?: string
  lastObservedAt?: string
  jobs: ScheduledJob[]
}

export type JobView = 'frontline' | 'operations' | 'platform' | 'oversight' | 'audit'
export type JobDomain = 'interest' | 'channels' | 'analytics' | 'controls'

export interface BankPlan {
  owner: string
  name: string
  kind: 'CronJob' | 'ScheduledBackup' | 'Quarkus' | 'Temporal'
  namespace?: string
  deadline?: number
  concurrency?: string
  liveNext?: number
  livePaused?: boolean
  runs?: { start: number; end?: number; failed: boolean; active: boolean }[]
  nextWindow?: number
  interval?: boolean
  target?: string
  metric?: string
  history?: { at: number; signal: 'success' | 'failure' | 'start' | 'heartbeat' | 'completed' | 'failedStart' }[]
  missingHistory?: boolean
  schedule: string
  zone: string | null
  paused: boolean
  file: string
}

export interface ScheduledJobsSnapshot {
  calendar?: BankPlan[]
  canReconcile?: boolean
  view?: JobView
  audit?: { checked: number; discrepancies: number }
  summaries?: { domain: JobDomain; state: 'review' | 'unknown' | 'ok' }[]
  observedAt: string
  sources: ScheduledJobSourceSnapshot[]
}
