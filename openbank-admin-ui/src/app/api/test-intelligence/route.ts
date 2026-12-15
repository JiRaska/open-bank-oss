// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { promises as fs } from 'fs'
import path from 'path'
import { NextResponse } from 'next/server'
import type { EvidenceObservation, EvidenceState, TestIntelligenceReport } from '@/lib/types/test-intelligence'
import { enforceRuntimeFreshness, runtimeFreshnessState } from '@/lib/test-intelligence-freshness'
import { executionEvidenceTotals } from '@/lib/test-intelligence-execution-evidence.mjs'
import { createSnapshotCache, type SnapshotCache } from '@/lib/evidence/snapshotCache'
import {
  assembleTimingEnabled, createAssembleTiming, noopAssembleTiming, type AssembleTiming,
} from '@/lib/evidence/assembleTiming'
import { createCommitEvidenceReader } from '@/lib/evidence/commitEvidence'
import { loadRunningCommits } from '@/lib/evidence/runningCommits'
import { createEvidenceSnapshotReader, type EvidenceSnapshotResult } from '@/lib/evidence/publishedSnapshot'
import { testIntelligenceSnapshotBaseUrl } from '@/lib/evidence/testIntelligenceSnapshot'
import { testIntelligenceReader } from '@/lib/evidence/testIntelligenceReader'
import { parseTestReadRequest, selectTestReadView } from '@/lib/test-intelligence-delivery'
import { buildEvidenceMeta, etagOf, ifNoneMatchHits, overlayRunningEvidence } from '@/lib/evidence/overlay'
import { loadAiGovernanceSnapshot } from '@/lib/governance/aiGovernanceSnapshot'
import { RUM_SERVICE_NAME as ADMIN_RUM_SERVICE_NAME } from '@/lib/telemetry/rum-service-name'

export const dynamic = 'force-dynamic'

const reportFile = () => process.env.OPENBANK_TEST_INTELLIGENCE
  ?? path.resolve(process.cwd(), 'test-intelligence.json')

const emptyReport = (error: string): TestIntelligenceReport => ({
  schemaVersion: 1,
  collectedAt: new Date(0).toISOString(),
  components: [], contracts: [], mutations: [], performance: [], performanceHistory: [], syntheticJourneys: [], clientExperiences: [], history: [], runHistory: [], testCases: [],
  totals: {
    components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0,
    failingEvidence: 0, missingEvidence: 0, staleEvidence: 0,
  },
  warnings: [error],
})

type PrometheusVector = { status?: string; data?: { result?: { value?: [number, string] }[] } }
type PrometheusLabelVector = { status?: string; data?: { result?: { metric?: Record<string, string>; value?: [number, string] }[] } }
type TempoSearch = { traces?: Array<{ traceID?: string }> }
type TempoTagValues = { tagValues?: Array<{ value?: string }> }
type TempoTrace = {
  batches?: Array<{
    resource?: { attributes?: Array<{ key?: string; value?: { stringValue?: string } }> }
  }>
}
const RUM_CORRELATION_TRACE_LIMIT = 25

// Journey ids arrive from the build-time bundled report, so they are file data reaching an
// outbound Prometheus request. Kubernetes object names are already restricted to this
// alphabet, which makes rejection — never escaping — the correct handling: an id that cannot
// be a cronjob name has no live counterpart to query, and quoting it would hide that.
const KUBERNETES_NAME = /^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$/

function cronjobSelector(journeyId: string): string | null {
  const name = `journey-${journeyId}`
  return KUBERNETES_NAME.test(name) ? name : null
}

function prometheusBase(): string | null {
  if (process.env.SERVICES_HOST === 'container') return 'http://prometheus:9090'
  return process.env.PROMETHEUS_URL ?? null
}

function tempoBase(): string | null {
  if (process.env.SERVICES_HOST === 'container') return 'http://tempo:3200'
  return process.env.TEMPO_URL ?? null
}

async function queryTempoServiceTraces(base: string, serviceName: string): Promise<{ count: number; truncated: boolean; traceIds: string[] } | null> {
  const end = Math.floor(Date.now() / 1000)
  const query = new URLSearchParams({
    tags: `service.name="${serviceName}"`, start: String(end - 7 * 86400), end: String(end), limit: '1000',
  })
  try {
    const response = await fetch(`${base}/api/search?${query}`, {
      headers: { Accept: 'application/json' }, signal: AbortSignal.timeout(8000), cache: 'no-store',
    })
    if (!response.ok) return null
    const payload = await response.json() as TempoSearch
    if (!Array.isArray(payload.traces)) return null
    const traceIds = [...new Set(payload.traces.flatMap(item => item.traceID ? [item.traceID] : []))]
    return { count: traceIds.length, truncated: payload.traces.length >= 1000, traceIds }
  } catch { return null }
}

// Keep mobile attribution explicit: the ecosystem guard protects this live signal from
// being accidentally replaced by a static capability claim while web RUM uses the generic helper.
// Its Tempo selector is service.name="openbank-app".
async function queryTempoMobileTraces(base: string) {
  return queryTempoServiceTraces(base, 'openbank-app')
}

/**
 * A generic `openbank-app` trace proves arrival only. Platform attribution needs the
 * SDK's resource attribute, read from Tempo's tag-values endpoint over the same bounded
 * seven-day window. The response contains only the low-cardinality OS values, never a
 * device, party or trace identifier.
 */
async function queryTempoMobilePlatforms(base: string): Promise<Set<'android' | 'ios'> | null> {
  const end = Math.floor(Date.now() / 1000)
  const query = new URLSearchParams({ start: String(end - 7 * 86400), end: String(end) })
  try {
    const response = await fetch(`${base}/api/v2/search/tag/.os.type/values?${query}`, {
      headers: { Accept: 'application/json' }, signal: AbortSignal.timeout(8000), cache: 'no-store',
    })
    if (!response.ok) return null
    const payload = await response.json() as TempoTagValues
    if (!Array.isArray(payload.tagValues)) return null
    return new Set(payload.tagValues.flatMap(item => item.value === 'android' || item.value === 'ios' ? [item.value] : []))
  } catch { return null }
}

async function queryTempoBackendCorrelation(base: string, traceIds: string[], truncated: boolean, sourceService: string): Promise<{
  inspectedTraces: number; correlatedTraces: number; backendServices: string[]; truncated: boolean
} | null> {
  const inspected = traceIds.slice(0, RUM_CORRELATION_TRACE_LIMIT)
  if (inspected.length === 0) return { inspectedTraces: 0, correlatedTraces: 0, backendServices: [], truncated }
  const observations = await Promise.all(inspected.map(async traceId => {
    try {
      const response = await fetch(`${base}/api/traces/${encodeURIComponent(traceId)}`, {
        headers: { Accept: 'application/json' }, signal: AbortSignal.timeout(3000), cache: 'no-store',
      })
      if (!response.ok) return null
      const trace = await response.json() as TempoTrace
      const services = new Set((trace.batches ?? []).flatMap(batch => (batch.resource?.attributes ?? [])
        .flatMap(attribute => attribute.key === 'service.name' && attribute.value?.stringValue ? [attribute.value.stringValue] : [])))
      const backendServices = [...services].filter(service => service !== sourceService)
      return backendServices
    } catch { return null }
  }))
  const backendServices = [...new Set(observations.flatMap(services => services ?? []))].sort()
  return {
    inspectedTraces: inspected.length,
    correlatedTraces: observations.filter(services => (services?.length ?? 0) > 0).length,
    backendServices,
    truncated: truncated || traceIds.length > inspected.length,
  }
}

type RecentRuns = { rows: Array<{ id: string; state: 'passed' | 'failed'; observedAt: string }>; error: string | null }

/** Deliberately not a bare array — an empty list is ambiguous between "no Job has completed
 *  yet" and "the query failed", and the run-history panel would otherwise render a Prometheus
 *  outage as a journey with no history at all rather than an unavailable read (#7943). */
async function queryPrometheusRuns(base: string, cronjob: string): Promise<RecentRuns> {
  // Status gauges retain value 1 and their query sample timestamp advances on every scrape.
  // Use the completion-time gauge as the value, and attach an explicit result label, otherwise
  // a week-old retained Job is rendered as a run that happened "now" and its state depends on
  // Prometheus retaining the implementation-specific __name__ label in a union response.
  const completed = `kube_job_status_completion_time{namespace="observability",job_name=~"${cronjob}.*"}`
  const query = `label_replace(max by (job_name) (${completed} and on(namespace,job_name) (kube_job_status_succeeded{namespace="observability",job_name=~"${cronjob}.*"} == 1)), "openbank_evidence_state", "passed", "job_name", ".*") or label_replace(max by (job_name) (${completed} and on(namespace,job_name) (kube_job_status_failed{namespace="observability",job_name=~"${cronjob}.*"} == 1)), "openbank_evidence_state", "failed", "job_name", ".*")`
  try {
    const response = await fetch(`${base}/api/v1/query?query=${encodeURIComponent(query)}`, {
      headers: { Accept: 'application/json' }, signal: AbortSignal.timeout(2500), cache: 'no-store',
    })
    if (!response.ok) return { rows: [], error: `prometheus responded ${response.status}` }
    const payload = await response.json() as PrometheusLabelVector
    if (payload.status !== 'success') return { rows: [], error: `prometheus query status ${payload.status}` }
    const rows = (payload.data?.result ?? []).flatMap(item => {
      const id = item.metric?.job_name
      const completedAt = Number(item.value?.[1] ?? 0)
      const state = item.metric?.openbank_evidence_state
      if (!id || !Number.isFinite(completedAt) || completedAt <= 0 || (state !== 'passed' && state !== 'failed')) return []
      const evidenceState: 'passed' | 'failed' = state === 'failed' ? 'failed' : 'passed'
      return [{ id, state: evidenceState, observedAt: new Date(completedAt * 1000).toISOString() }]
    }).sort((left, right) => right.observedAt.localeCompare(left.observedAt)).slice(0, 10)
    return { rows, error: null }
  } catch (e) { return { rows: [], error: String(e) } }
}

function freshnessLimitSeconds(schedule: string | null): number {
  if (!schedule) return 3600
  const everyMinutes = schedule.match(/^\*\/(\d+) \* \* \* \*$/)?.[1]
  if (everyMinutes) return Math.max(900, Number(everyMinutes) * 60 * 3)
  if (/^\d+ \* \* \* \*$/.test(schedule)) return 3 * 3600
  if (/^\d+ \d+ \* \* \*$/.test(schedule)) return 3 * 86400
  return 3600
}

async function queryPrometheus(base: string, query: string): Promise<number | null> {
  try {
    const response = await fetch(`${base}/api/v1/query?query=${encodeURIComponent(query)}`, {
      headers: { Accept: 'application/json' }, signal: AbortSignal.timeout(2500), cache: 'no-store',
    })
    if (!response.ok) return null
    const payload = await response.json() as PrometheusVector
    const raw = payload.data?.result?.[0]?.value?.[1]
    if (payload.status !== 'success' || raw === undefined) return null
    const value = Number(raw)
    return Number.isFinite(value) ? value : null
  } catch { return null }
}

/** The verdict a journey projects onto a covered component, dated by the RUN it describes.
 *  A k6 journey with no live observation (no Prometheus, or no CronJob selector) carries only
 *  the published snapshot's state, which is not a current observation: it projects `unknown`,
 *  never a carried green. The date is the last successful run for a pass and the newest
 *  completed run otherwise — never the query time, which would make every row look fresh. */
function projectedVerdict(journey: TestIntelligenceReport['syntheticJourneys'][number]): Pick<EvidenceObservation, 'state' | 'observedAt'> {
  if (journey.executor === 'github-actions') {
    return { state: runtimeFreshnessState(journey.state, journey.ci?.observedAt), observedAt: journey.ci?.observedAt ?? null }
  }
  if (!journey.live) return { state: 'unknown', observedAt: null }
  const newestRun = [...(journey.live.recentRuns ?? [])].map(run => run.observedAt).sort().at(-1) ?? null
  const observedAt = journey.state === 'passed' ? journey.live.lastSuccessfulAt : newestRun
  return { state: runtimeFreshnessState(journey.state, observedAt), observedAt }
}

async function attachLiveJourneys(report: TestIntelligenceReport, timing: AssembleTiming): Promise<TestIntelligenceReport> {
  const base = prometheusBase()
  const nowSeconds = Date.now() / 1000
  // One span per journey attributes the Prometheus fan-out to the journey that paid it.
  const syntheticJourneys = await Promise.all(report.syntheticJourneys.map(journey => timing.span(`journey.live ${journey.id}`, async () => {
    if (journey.status !== 'active') return journey
    // Browser synthetics run in GitHub Actions, not Kubernetes. Their immutable run envelope is
    // the authoritative verdict; querying a non-existent CronJob would turn valid evidence into
    // a false "not run" result in the operator UI.
    if (journey.executor === 'github-actions') return {
      ...journey,
      state: journey.ci?.state ?? 'not-run' as EvidenceState,
    }
    if (!base) return journey
    const cronjob = cronjobSelector(journey.id)
    if (!cronjob) return journey
    // A failure must remain visible for the same evidence window used to judge a
    // successful run fresh. A fixed 30-minute window made a failed hourly or daily
    // journey look healthy again while its last successful run was still nominally fresh.
    const failureWindowSeconds = freshnessLimitSeconds(journey.schedule)
    const journeyTag = cronjob.slice('journey-'.length)
    const [scheduled, successful, failures, activeJobs, recentRunsResult, worstP95Seconds, worstChecksRate] = await Promise.all([
      queryPrometheus(base, `max(kube_cronjob_status_last_schedule_time{namespace="observability",cronjob="${cronjob}"})`),
      queryPrometheus(base, `max(kube_cronjob_status_last_successful_time{namespace="observability",cronjob="${cronjob}"})`),
      // kube-state-metrics continues exporting terminal Job status until the Job is garbage
      // collected. A historical failed Job therefore remains `1` forever; selecting it with
      // max_over_time makes a later successful schedule look failed. Join on completion time so
      // only a Job which both failed AND completed inside the window is a current failure.
      // An empty vector means no failed Job in the window, not an unavailable Prometheus
      // observation. Preserve that distinction for both the state machine and the UI count.
      queryPrometheus(base, `max((kube_job_status_failed{namespace="observability",job_name=~"${cronjob}.*"} > 0) and on(namespace,job_name) (time() - kube_job_status_completion_time{namespace="observability",job_name=~"${cronjob}.*"} < ${failureWindowSeconds})) or vector(0)`),
      // A reachable Prometheus with no active Jobs must yield zero, not an unavailable value.
      queryPrometheus(base, `sum(kube_job_status_active{namespace="observability",job_name=~"${cronjob}.*"}) or vector(0)`),
      queryPrometheusRuns(base, cronjob),
      // The journey CronJob explicitly enables k6 Prometheus remote-write with p(95).
      // Grafana k6 maps that Trend stat to k6_http_req_duration_p95 and maps its checks
      // Rate to k6_checks_rate.  Take the worst published value inside the same freshness
      // window rather than pretending an absent short-lived k6 series is a zero or a pass.
      queryPrometheus(base, `max(max_over_time(k6_http_req_duration_p95{journey="${journeyTag}"}[${failureWindowSeconds}s]))`),
      queryPrometheus(base, `min(min_over_time(k6_checks_rate{journey="${journeyTag}"}[${failureWindowSeconds}s]))`),
    ])
    const observedAt = new Date().toISOString()
    const freshnessSeconds = successful === null ? null : Math.max(0, nowSeconds - successful)
    const state: EvidenceState = failures !== null && failures > 0 ? 'failed'
      : successful === null && activeJobs !== null && activeJobs > 0 ? 'unknown'
        : successful === null ? 'not-run'
        : freshnessSeconds !== null && freshnessSeconds > freshnessLimitSeconds(journey.schedule) ? 'stale' : 'passed'
    return {
      ...journey, state,
      live: {
        source: 'prometheus' as const, observedAt,
        lastScheduledAt: scheduled === null ? null : new Date(scheduled * 1000).toISOString(),
        lastSuccessfulAt: successful === null ? null : new Date(successful * 1000).toISOString(),
        failuresWithinWindow: failures, failureWindowSeconds, activeJobs, freshnessSeconds,
        recentRuns: recentRunsResult.rows,
        // Null when the query answered — an empty `recentRuns` under a null error really means
        // no Job has completed yet, not that this route failed to ask.
        recentRunsError: recentRunsResult.error,
        performance: {
          source: 'prometheus' as const,
          windowSeconds: failureWindowSeconds,
          // k6's Prometheus remote-write exports durations in SECONDS (public-edge reads ~0.05,
          // i.e. 52 ms). Rendered unconverted, every journey showed "0 ms" or "1 ms".
          worstP95Ms: worstP95Seconds === null ? null : Math.round(worstP95Seconds * 1_000_000) / 1000,
          worstCheckPassRatePercent: worstChecksRate === null ? null : Math.round(worstChecksRate * 10_000) / 100,
        },
      },
    }
  })))
  // A scheduled k6 synthetic is both an availability journey and a measured runtime
  // performance observation. Keep the Kubernetes verdict authoritative for the journey,
  // but surface only actually published k6 metrics in the dedicated Performance view too.
  // This does not turn a missing metric into a green benchmark or duplicate CI artifacts.
  const runtimePerformance = syntheticJourneys.flatMap(journey => {
    const measured = journey.live?.performance
    if (!measured || (measured.worstP95Ms === null && measured.worstCheckPassRatePercent === null)) return []
    return [{
      id: `synthetic-${journey.id}`,
      component: null,
      state: journey.state,
      observedAt: journey.live?.observedAt ?? null,
      source: `runtime-synthetic:${journey.id}`,
      thresholds: 0,
      metrics: {
        p95Ms: measured.worstP95Ms,
        errorRatePercent: null,
        checkPassRatePercent: measured.worstCheckPassRatePercent,
        requests: null,
      },
      detail: `Sandbox synthetic runtime observation over the last ${Math.round(measured.windowSeconds / 60)} minutes; the Kubernetes Job verdict remains authoritative.`,
    }]
  })
  const journeyByControlId = new Map(syntheticJourneys.map(journey => [`synthetic:${journey.id}`, journey]))
  const requiredControls = report.requiredControls?.map(control => {
    if (control.kind !== 'synthetic') return control
    const journey = journeyByControlId.get(control.id)
    if (!journey) return control
    return {
      ...control,
      state: journey.state,
      source: journey.live?.source ?? journey.ci?.run?.url ?? control.source,
      observedAt: journey.live?.observedAt ?? journey.ci?.observedAt ?? control.observedAt,
    }
  })
  // Project every ACTIVE journey's live verdict onto the components it `covers`, so the
  // matrix's synthetic column reads the same state the Synthetics tab does. Without this the
  // column was structurally empty: journeys lived only in their own table (2026-10-31,
  // "synthetic 0/74" with nine journeys running). A planned journey proves nothing and adds
  // no row; a journey whose run never happened projects `not-run`, never a pass.
  const syntheticByComponent = new Map<string, EvidenceObservation[]>()
  for (const journey of syntheticJourneys) {
    if (journey.status !== 'active') continue
    for (const component of journey.covers ?? []) {
      const rows = syntheticByComponent.get(component) ?? []
      rows.push({
        kind: 'synthetic',
        ...projectedVerdict(journey),
        source: `journey:${journey.id}`,
        environment: journey.environment ?? 'sandbox',
        detail: `${journey.title} — ${journey.executor === 'github-actions' ? 'browser synthetic (GitHub Actions)' : 'k6 CronJob in the sandbox cluster'}.`,
      })
      syntheticByComponent.set(component, rows)
    }
  }
  const components = report.components.map(component => {
    const projected = syntheticByComponent.get(component.component)
    if (!projected) return component
    const kept = component.evidence.filter(item => !(item.kind === 'synthetic' && item.source.startsWith('journey:')))
    return { ...component, evidence: [...kept, ...projected] }
  })
  // The freshness pass ran before this projection, so the headline totals must be recomputed
  // over the projected rows too — otherwise a red journey shows in the matrix but not in them.
  const evidence = components.flatMap(component => component.evidence)
  const { componentsWithExecutionEvidence, missingEvidence } = executionEvidenceTotals(components)
  return {
    ...report, components, syntheticJourneys, performance: [...report.performance, ...runtimePerformance],
    ...(requiredControls ? { requiredControls } : {}),
    totals: {
      ...report.totals,
      componentsWithExecutionEvidence,
      failingEvidence: evidence.filter(item => item.state === 'failed').length,
      missingEvidence,
      staleEvidence: evidence.filter(item => item.state === 'stale').length,
      unknownEvidence: evidence.filter(item => item.state === 'unknown').length,
      unresolvedEvidence: evidence.filter(item => ['unknown', 'not-run', 'blocked'].includes(item.state)).length,
      ...(requiredControls ? {
        requiredControlGaps: requiredControls.filter(control => control.state !== 'passed').length,
      } : {}),
    },
  }
}

async function attachLiveClientExperience(report: TestIntelligenceReport, timing: AssembleTiming): Promise<TestIntelligenceReport> {
  const metricsBase = prometheusBase()
  const tracesBase = tempoBase()
  if (!metricsBase && !tracesBase) return report
  const mobile = report.clientExperiences.find(client => client.id === 'openbank-app')
  const admin = report.clientExperiences.find(client => client.id === 'admin-ui')
  if (!mobile && !admin) return report

  // Tempo's span-metrics prove arrival after the hardened, consent-gated RUM gateway.
  // `or vector(0)` distinguishes a reachable Prometheus with no sampled mobile signal
  // from an unavailable query. Zero is normal and must not become a failed CI verdict.
  const [tempoTraces, adminTempoTraces, mobilePlatforms, spanCounterIncrements, errorSpans, adminSpanCounterIncrements, adminErrorSpans, auditScheduled, auditScheduledSuccessful, auditManualSuccessful] = await timing.span('live-client-experience.fanout', () => Promise.all([
    tracesBase ? queryTempoMobileTraces(tracesBase) : Promise.resolve(null),
    tracesBase ? queryTempoServiceTraces(tracesBase, ADMIN_RUM_SERVICE_NAME) : Promise.resolve(null),
    tracesBase ? queryTempoMobilePlatforms(tracesBase) : Promise.resolve(null),
    metricsBase ? queryPrometheus(metricsBase, 'sum(increase(traces_spanmetrics_calls_total{service=~"openbank-app.*"}[7d])) or vector(0)') : Promise.resolve(null),
    metricsBase ? queryPrometheus(metricsBase, 'sum(increase(traces_spanmetrics_calls_total{service=~"openbank-app.*",status_code="STATUS_CODE_ERROR"}[7d])) or vector(0)') : Promise.resolve(null),
    // Exact match, never a prefix regex: `openbank-admin-ui.*` also matches the BFF's own bare
    // "openbank-admin-ui" service.name, which reintroduces the conflation this constant exists
    // to prevent (issue #7536).
    metricsBase ? queryPrometheus(metricsBase, `sum(increase(traces_spanmetrics_calls_total{service="${ADMIN_RUM_SERVICE_NAME}"}[7d])) or vector(0)`) : Promise.resolve(null),
    metricsBase ? queryPrometheus(metricsBase, `sum(increase(traces_spanmetrics_calls_total{service="${ADMIN_RUM_SERVICE_NAME}",status_code="STATUS_CODE_ERROR"}[7d])) or vector(0)`) : Promise.resolve(null),
    metricsBase ? queryPrometheus(metricsBase, 'max(kube_cronjob_status_last_schedule_time{namespace="observability",cronjob="rum-attribute-audit"})') : Promise.resolve(null),
    metricsBase ? queryPrometheus(metricsBase, 'max(kube_job_status_completion_time{namespace="observability",job_name=~"rum-attribute-audit-[0-9]+"})') : Promise.resolve(null),
    metricsBase ? queryPrometheus(metricsBase, 'max(kube_job_status_completion_time{namespace="observability",job_name=~"rum-attribute-audit-manual-.*"})') : Promise.resolve(null),
  ]))
  if (tempoTraces === null && spanCounterIncrements === null && adminTempoTraces === null && adminSpanCounterIncrements === null) return report

  const [backendCorrelations, adminBackendCorrelations] = await timing.span('live-client-experience.correlation', () => Promise.all([
    tempoTraces === null ? Promise.resolve(null)
      : queryTempoBackendCorrelation(tracesBase!, tempoTraces.traceIds, tempoTraces.truncated, 'openbank-app'),
    adminTempoTraces === null ? Promise.resolve(null)
      : queryTempoBackendCorrelation(tracesBase!, adminTempoTraces.traceIds, adminTempoTraces.truncated, ADMIN_RUM_SERVICE_NAME),
  ]))

  const observedAt = new Date().toISOString()
  const sampled = tempoTraces?.count ?? Math.max(0, Math.round(spanCounterIncrements ?? 0))
  const errors = errorSpans === null ? null : Math.max(0, Math.round(errorSpans))
  const source = tempoTraces === null ? 'prometheus' as const : 'tempo' as const
  const countLabel = tempoTraces?.truncated ? `at least ${sampled}` : String(sampled)
  const auditFreshnessSeconds = auditScheduledSuccessful === null ? null : Math.max(0, Date.now() / 1000 - auditScheduledSuccessful)
  const auditState: EvidenceState = auditScheduledSuccessful === null ? 'unknown' : auditFreshnessSeconds !== null && auditFreshnessSeconds > 8 * 86400 ? 'stale' : 'passed'
  const audit = metricsBase ? {
    state: auditState,
    lastScheduledAt: auditScheduled === null ? null : new Date(auditScheduled * 1000).toISOString(),
    lastSuccessfulAt: auditScheduledSuccessful === null ? null : new Date(auditScheduledSuccessful * 1000).toISOString(),
    lastManualSuccessfulAt: auditManualSuccessful === null ? null : new Date(auditManualSuccessful * 1000).toISOString(),
    freshnessSeconds: auditFreshnessSeconds,
    detail: auditScheduledSuccessful === null ? auditScheduled === null
      ? 'RUM attribute audit CronJob was not observable from Prometheus.'
      : 'RUM attribute audit was scheduled but has no recorded successful run.'
      : auditState === 'stale' ? auditManualSuccessful === null
        ? 'RUM attribute audit has no scheduled successful result inside its eight-day freshness window.'
        : 'A manual RUM attribute audit succeeded, but it does not satisfy the missed regular schedule.'
        : 'RUM attribute audit has a current successful result.',
  } : undefined
  const clientExperiences = report.clientExperiences.map(client => client.id === admin?.id ? ({
    ...client,
    rum: {
      ...client.rum,
      state: (adminTempoTraces?.count ?? Math.max(0, Math.round(adminSpanCounterIncrements ?? 0))) > 0 ? 'passed' as const : 'not-run' as const,
      source: adminTempoTraces === null ? 'prometheus' as const : 'tempo' as const,
      observedAt,
      sampledSpansLast7d: adminTempoTraces?.count ?? Math.max(0, Math.round(adminSpanCounterIncrements ?? 0)),
      errorSpansLast7d: adminErrorSpans === null ? null : Math.max(0, Math.round(adminErrorSpans)),
      backendCorrelations: adminBackendCorrelations,
      detail: (adminTempoTraces?.count ?? Math.max(0, Math.round(adminSpanCounterIncrements ?? 0))) > 0
        ? `${adminTempoTraces?.truncated ? 'At least ' : ''}${adminTempoTraces?.count ?? Math.max(0, Math.round(adminSpanCounterIncrements ?? 0))} authenticated Admin UI browser RUM trace(s) reached runtime telemetry in the last 7 days; this is arrival evidence, not a browser-E2E verdict.`
        : 'No authenticated Admin UI browser RUM trace reached runtime telemetry in the last 7 days; this is an explicit absent runtime observation, not a failed browser-E2E test.',
    },
  }) : client.id !== mobile?.id ? client : ({
    ...client,
    rum: {
      ...client.rum,
      state: sampled > 0 ? 'passed' as const : 'not-run' as const,
      source,
      observedAt,
      sampledSpansLast7d: sampled,
      errorSpansLast7d: errors,
      audit,
      backendCorrelations,
      platforms: client.rum.platforms?.map(platform => {
        if (mobilePlatforms === null) return platform
        const runtime = mobilePlatforms.has(platform.platform) ? 'passed' as const : 'not-run' as const
        return {
          ...platform,
          runtime,
          detail: runtime === 'passed'
            ? `${platform.platform} resource attributes reached Tempo in the last 7 days; this is runtime arrival evidence, not a customer-volume estimate or a test verdict.`
            : `No ${platform.platform} resource attribute reached Tempo in the last 7 days; the SDK capability remains separate from runtime arrival.`,
        }
      }),
      detail: sampled > 0
        ? `${countLabel} sampled mobile RUM trace(s) reached Tempo in the last 7 days${errors === null ? '' : `; ${errors} span-metric increment(s) carried an error status`}. This proves telemetry arrival, not customer traffic volume or test success.`
        : 'No sampled mobile RUM span reached Tempo in the last 7 days. Consent is opt-in, so this is an explicit absent runtime observation rather than a failed CI test.',
    },
  }))
  return { ...report, clientExperiences }
}

function attachAiEvalAssurance(report: TestIntelligenceReport): TestIntelligenceReport {
  try {
    const facts = loadAiGovernanceSnapshot().facts as Record<string, unknown>
    const promptCoverage = facts.promptRegistryCoverage as { idsByStatus?: { registered?: unknown } } | undefined
    const evals = facts.evals as Record<string, unknown> | undefined
    const strings = (value: unknown): string[] => Array.isArray(value) && value.every(item => typeof item === 'string') ? value : []
    const registeredCharters = strings(promptCoverage?.idsByStatus?.registered)
    const suiteCharters = strings(evals?.suiteCharters)
    const recordedCharters = strings(evals?.recordedCharters)
    const missingSuiteCharters = strings(evals?.missingSuiteCharters)
    const missingRecordingCharters = strings(evals?.missingRecordingCharters)
    const defaultMinPassRate = typeof evals?.defaultMinPassRate === 'number' ? evals.defaultMinPassRate : 1
    const state: EvidenceState = registeredCharters.length === 0 ? 'unknown'
      : missingSuiteCharters.length || missingRecordingCharters.length ? 'not-run' : 'passed'
    return {
      ...report,
      aiEvalAssurance: {
        state,
        source: typeof evals?.source === 'string' ? evals.source : 'AI governance snapshot',
        defaultMinPassRate,
        registeredCharters,
        suiteCharters,
        recordedCharters,
        missingSuiteCharters,
        missingRecordingCharters,
        detail: state === 'passed'
          ? 'Every registered charter has a versioned eval suite and a recorded offline replay baseline.'
          : 'Eval coverage is incomplete. Missing suites or recordings are explicit governance gaps, not agent runtime failures or CI test results.',
      },
    }
  } catch { return report }
}

type DatasetResult = EvidenceSnapshotResult<TestIntelligenceReport>

function datasetMeta(result: DatasetResult) {
  return {
    status: result.status,
    sourceSha: result.provenance?.sourceSha ?? null,
    runId: result.provenance?.runId ?? null,
    runAttempt: result.provenance?.runAttempt ?? null,
    snapshot: result.provenance?.snapshot ?? null,
    sha256: result.provenance?.sha256 ?? null,
    collectedAt: result.provenance?.collectedAt ?? null,
    expiresAt: result.provenance?.expiresAt ?? null,
    pointerExpired: result.provenance?.pointerExpired ?? null,
    snapshotAgeMs: result.provenance?.snapshotAgeMs ?? null,
    ...(result.error ? { error: result.error } : {}),
  }
}

async function assembleReport(file: string, publishedReader: ReturnType<typeof createEvidenceSnapshotReader<TestIntelligenceReport>>): Promise<{
  report: TestIntelligenceReport; runningKnown: boolean; dataset: ReturnType<typeof datasetMeta>
}> {
  // Per-read timing for the cold assemble (#15004). No-op unless the flag is set, so the
  // steady-state path is unchanged; the emitted line is what tells the warm-up work WHERE
  // the cold seconds are spent, which the issue requires before optimizing.
  const timingEnabled = assembleTimingEnabled()
  const timing = timingEnabled ? createAssembleTiming() : noopAssembleTiming
  const commitReads = { attempted: 0, hit: 0, miss: 0, error: 0, disabled: 0, totalMs: 0, maxMs: 0, slowestComponent: null as string | null }
  const published = await timing.span('published-snapshot.read', () => publishedReader.read())
  const dataset = datasetMeta(published)
  try {
    if (published.status === 'unavailable') {
      const report = emptyReport(`Published Test Intelligence snapshot unavailable: ${published.error ?? 'no validated snapshot'}`)
      return { report, runningKnown: false, dataset }
    }
    // The bundled file read is the fallback when no published snapshot is configured; read
    // and JSON parse are timed separately because the issue asks which of them dominates.
    const parsed = published.snapshot ?? await timing.span('bundled-report.load', async () => {
      const raw = await timing.span('bundled-file.read', () => fs.readFile(file, 'utf8'))
      return timing.measure('bundled-report.parse', () => JSON.parse(raw) as TestIntelligenceReport)
    })
    if (parsed.schemaVersion !== 1 || !Array.isArray(parsed.components)) {
      return { report: emptyReport('Unsupported test-intelligence report schema'), runningKnown: false, dataset }
    }
    const compatible = {
      ...parsed, history: parsed.history ?? [], performanceHistory: parsed.performanceHistory ?? [], runHistory: parsed.runHistory ?? [], testCases: parsed.testCases ?? [], clientExperiences: parsed.clientExperiences ?? [],
      testImpact: parsed.testImpact ?? { schemaVersion: 1, mode: 'shadow', mappingState: 'unknown', selectionState: 'unavailable', declaredByAllRetainedRuns: false, detail: 'This retained report predates the impact contract. No test-to-production mapping is assumed; full suites remain authoritative.' },
      components: parsed.components.map(component => ({
        ...component,
        testInfrastructure: component.testInfrastructure ?? { declared: [], observed: [] },
      })),
    }
    // Running commits come from ONE Kubernetes list call, never from the services (#13201).
    const running = await timing.span('running-commits.load', () => loadRunningCommits().catch(() => null))
    // Cold process, populated store: one store read per component, bounded by the reader's
    // internal concurrency — the fan-out most likely to dominate a cold assemble, so each
    // read is timed and the counts/totals are aggregated into the emitted line.
    const timedCommitRead = timingEnabled ? async (component: string, commit: string) => {
      commitReads.attempted += 1
      const start = Date.now()
      const result = await commitEvidence.read(component, commit)
      const ms = Date.now() - start
      commitReads.totalMs += ms
      if (ms >= commitReads.maxMs) { commitReads.maxMs = ms; commitReads.slowestComponent = component }
      if (result.status === 'hit') commitReads.hit += 1
      else if (result.status === 'miss') commitReads.miss += 1
      else if (result.status === 'error') commitReads.error += 1
      else commitReads.disabled += 1
      timing.record(`commit-evidence.read ${component}`, ms, result.status)
      return result
    } : (component: string, commit: string) => commitEvidence.read(component, commit)
    const joined = await timing.span('overlay-running-evidence', () => overlayRunningEvidence(compatible, running, timedCommitRead))
    const current = timing.measure('runtime-freshness.enforce', () => enforceRuntimeFreshness(joined))
    const [withJourneys, withClientExperience] = await Promise.all([
      timing.span('live-journeys.attach', () => attachLiveJourneys(current, timing)),
      timing.span('live-client-experience.attach', () => attachLiveClientExperience(current, timing)),
    ])
    const report = { ...withJourneys, clientExperiences: withClientExperience.clientExperiences }
    return { report: timing.measure('ai-eval-assurance.attach', () => attachAiEvalAssurance(report)), runningKnown: running !== null, dataset }
  } catch {
    return { report: emptyReport(published.status === 'stale'
      ? `Published Test Intelligence snapshot stale and no usable snapshot was available: ${published.error ?? 'unknown reason'}`
      : 'test-intelligence.json is not bundled'), runningKnown: false, dataset }
  } finally {
    timing.finish({ datasetStatus: dataset.status, commitEvidence: commitReads })
  }
}

// One assembled report per snapshot file, refreshed at most every CACHE_TTL_MS however many
// viewers poll: the Prometheus/Tempo/Kubernetes/store fan-out is paid per TTL, not per request.
const CACHE_TTL_MS = 30_000
const commitEvidence = createCommitEvidenceReader()
type AssembledReport = { report: TestIntelligenceReport; runningKnown: boolean; dataset: ReturnType<typeof datasetMeta> }
const caches = new Map<string, SnapshotCache<AssembledReport>>()
function cacheFor(file: string) {
  const baseUrl = testIntelligenceSnapshotBaseUrl()
  const key = `${file}\0${baseUrl ?? '<disabled>'}`
  let cache = caches.get(key)
  if (!cache) {
    const publishedReader = testIntelligenceReader(baseUrl)
    cache = createSnapshotCache({ load: () => assembleReport(file, publishedReader), ttlMs: CACHE_TTL_MS })
    caches.set(key, cache)
  }
  return cache
}

export async function GET(req: Request): Promise<Response> {
  const requested = parseTestReadRequest(new URL(req.url).searchParams)
  if (!requested) return NextResponse.json({ error: 'invalid_query' }, { status: 400, headers: { 'Cache-Control': 'private, no-store' } })
  const { value, producedAt } = await cacheFor(reportFile()).get()
  const selected = selectTestReadView({ ...value.report, evidence: buildEvidenceMeta(value.report, value.runningKnown, producedAt, value.dataset) }, requested)
  if (!selected.ok) return NextResponse.json({ error: selected.error }, { status: selected.status, headers: { 'Cache-Control': 'private, no-store' } })
  const payload = JSON.stringify(selected.value)
  const etag = etagOf(payload)
  // `no-cache` = always revalidate; an unchanged poll is a bodyless 304.
  const headers = { 'Cache-Control': 'private, no-cache', ETag: etag }
  if (ifNoneMatchHits(req.headers.get('if-none-match') ?? null, etag)) return new Response(null, { status: 304, headers })
  return new NextResponse(payload, { headers: { ...headers, 'Content-Type': 'application/json' } })
}