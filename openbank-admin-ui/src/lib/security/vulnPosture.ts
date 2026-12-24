// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408 D3: one live vulnerability count for the whole running estate.
//
// Source: the Trivy Operator's reports, folded hourly into a file (vulnFindingsFile.ts), i.e. what RUNS, not what was released. A finding is a distinct CVE id
// present in at least one running image, counted once at its highest severity, minus CVEs a
// human VEX verdict (`not_affected` / `fixed`) suppresses for every image it appears in.
// The findings file keeps every VulnerabilityReport, including ReplicaSets scaled to zero, so
// counts, the detail list and the zone map drop a non-ReplicaSet report whose controlling pod
// is gone, and drop a ReplicaSet report only with positive retirement evidence.
//
// The badge has three states and the third one is the point of this module (ADR-0253):
//   ok      counts are backed by a fresh inventory covering every running container;
//   partial fresh, but some running containers have no report yet: counts are a LOWER
//           bound and are labelled as such (never shown as the whole truth);
//   stale   the operator is not being scraped, or its last scrape is too old;
//   unknown Prometheus is unreachable, nothing was scanned, or the inputs disagree.
// stale and unknown carry no counts. A posture that is not backed by data never renders as 0.
//
// VEX: only `not_affected` suppresses. `fixed` is release-scoped (remediated in THAT
// version); a pod still running an older build is exactly the case this count exists for.

export type Severity = 'critical' | 'high' | 'medium'
export type PostureState = 'ok' | 'partial' | 'stale' | 'unknown'
export type VexStatus = 'not_affected' | 'fixed' | 'affected' | 'under_investigation'

export const STALE_AFTER_MS = 2 * 60 * 60 * 1000

export interface PromSample { metric: Record<string, string>; value: number }

export interface VexIndex {
  generatedAt?: string
  /** CVE -> status for every component (`_fleet.vex.json`). */
  fleet: Record<string, VexStatus>
  /** component (e.g. `account-service`) -> CVE -> status. */
  components: Record<string, Record<string, VexStatus>>
}

export interface Finding {
  vulnId: string
  severity: Severity
  kev: boolean
  title: string | null
  fixedVersions: string[]
  images: string[]
  workloads: string[]
  vex: VexStatus | null
  /** No source has rated this CVE. `severity` is then only the fold placeholder, never a rating. */
  unrated?: boolean
}

export interface PostureSummary {
  state: PostureState
  counts: Record<Severity, number> | null
  /** Open findings no source has rated; NOT part of `counts`. null when counts are not shown. */
  unrated: number | null
  kev: { state: 'ok' | 'unknown'; count: number | null }
  suppressedByVex: number | null
  observedAt: string | null
  source: 'trivy-operator'
  reason: string | null
  /** Running containers (older than the grace period) with and without a report. */
  coverage: { running: number; scanned: number } | null
}

/** Pods younger than this are not yet expected to have a report. */
export const COVERAGE_GRACE_S = 60 * 60

const SEVERITY_RANK: Record<Severity, number> = { medium: 1, high: 2, critical: 3 }

export function normaliseSeverity(raw: string | undefined): Severity | null {
  const s = (raw ?? '').toLowerCase()
  return s === 'critical' || s === 'high' || s === 'medium' ? s : null
}

/** `openbank-account-service` -> candidate VEX component names, most specific first. */
export function vexComponentsFor(imageRepository: string): string[] {
  const base = imageRepository.split('/').pop() ?? imageRepository
  const name = base.replace(/^openbank-/, '')
  const out = [name]
  if (name.endsWith('-service')) out.push(name.slice(0, -'-service'.length))
  else out.push(`${name}-service`)
  return out
}

/** A verdict that takes the CVE off the actionable count for this image. */
function suppressesFor(vex: VexIndex, cve: string, imageRepository: string): VexStatus | null {
  const repo = imageRepository.split('/').pop() ?? imageRepository
  // _fleet.vex.json describes the openbank base layer; third-party images do not inherit it.
  if (repo.startsWith('openbank-') && vex.fleet[cve] === 'not_affected') return 'not_affected'
  for (const c of vexComponentsFor(imageRepository)) {
    if (vex.components[c]?.[cve] === 'not_affected') return 'not_affected'
  }
  return null
}

function imageRef(m: Record<string, string>): string {
  const repo = m.image_repository ?? 'unknown'
  const reg = m.image_registry ? `${m.image_registry}/` : ''
  const tag = m.image_tag ? `:${m.image_tag}` : ''
  return `${reg}${repo}${tag}`
}

/**
 * Place findings stored without a severity by their CVSS score. The operator writes UNKNOWN when
 * Trivy names no severity source (aquasecurity/trivy-operator#3022), yet the report holds only
 * what Trivy itself rated medium or above, so medium is the floor. No score: stays unrated.
 */
export function rateByScore(rows: PromSample[]): { rated: PromSample[]; unrated: PromSample[] } {
  const rated: PromSample[] = []
  const unrated: PromSample[] = []
  for (const r of rows) {
    const score = Number(r.metric.vuln_score)
    if (!(score > 0)) { unrated.push(r); continue }
    const severity = score >= 9 ? 'Critical' : score >= 7 ? 'High' : 'Medium'
    rated.push({ ...r, metric: { ...r.metric, severity } })
  }
  return { rated, unrated }
}

/**
 * Fold per-(workload, container, CVE) samples into one finding per CVE. A CVE is suppressed
 * only when EVERY image carrying it has a not_affected/fixed verdict: one unexplained image
 * keeps it on the board.
 */
export function foldFindings(rows: PromSample[], vex: VexIndex, kev: ReadonlySet<string> | null): {
  findings: Finding[]
  suppressed: number
} {
  type Acc = Finding & { unsuppressedImages: number }
  const byId = new Map<string, Acc>()
  for (const r of rows) {
    const m = r.metric
    const vulnId = m.vuln_id
    const severity = normaliseSeverity(m.severity)
    if (!vulnId || !severity) continue
    let f = byId.get(vulnId)
    if (!f) {
      f = {
        vulnId, severity, kev: kev?.has(vulnId) ?? false, title: m.vuln_title ?? null,
        fixedVersions: [], images: [], workloads: [], vex: null, unsuppressedImages: 0,
      }
      byId.set(vulnId, f)
    }
    if (SEVERITY_RANK[severity] > SEVERITY_RANK[f.severity]) f.severity = severity
    const image = imageRef(m)
    if (!f.images.includes(image)) {
      f.images.push(image)
      const verdict = suppressesFor(vex, vulnId, m.image_repository ?? '')
      if (verdict) f.vex = verdict
      else f.unsuppressedImages += 1
    }
    const workload = `${m.namespace ?? '?'}/${m.resource_kind ?? '?'}/${m.resource_name ?? '?'}`
    if (!f.workloads.includes(workload)) f.workloads.push(workload)
    if (m.fixed_version && !f.fixedVersions.includes(m.fixed_version)) f.fixedVersions.push(m.fixed_version)
  }
  const findings: Finding[] = []
  let suppressed = 0
  for (const { unsuppressedImages, ...f } of byId.values()) {
    if (unsuppressedImages === 0) { suppressed += 1; continue }
    if (f.vex && unsuppressedImages > 0) f.vex = null
    findings.push(f)
  }
  findings.sort((a, b) =>
    Number(b.kev) - Number(a.kev)
    || SEVERITY_RANK[b.severity] - SEVERITY_RANK[a.severity]
    || b.images.length - a.images.length
    || a.vulnId.localeCompare(b.vulnId))
  return { findings, suppressed }
}

/**
 * Open CVEs without any severity that `open` does not already hold. Compare with the open
 * findings, never with the raw rows: a CVE that VEX cleared in one image may be open in another.
 */
export function openUnrated(unrated: PromSample[], open: Finding[], vex: VexIndex, kev: ReadonlySet<string> | null): Finding[] {
  const known = new Set(open.map(f => f.vulnId))
  const rows = unrated.filter(r => !known.has(r.metric.vuln_id)).map(r => ({ ...r, metric: { ...r.metric, severity: 'Medium' } }))
  // Medium is only the fold key: an unknown severity is dropped by foldFindings. The flag is the rating.
  return foldFindings(rows, vex, kev).findings.map(f => ({ ...f, unrated: true }))
}

export interface PostureInputs {
  /** `up{job="trivy-operator"}` samples; null = Prometheus unreachable. */
  operatorUp: PromSample[] | null
  /** `timestamp(up{job="trivy-operator"})` samples (seconds). */
  operatorScrapedAt: PromSample[] | null
  /** `count(trivy_image_vulnerabilities)` — scanned-image inventory size. */
  inventorySize: PromSample[] | null
  /** `sum(trivy_image_vulnerabilities{severity=~"Critical|High|Medium"})`: the per-image totals. */
  severityTotal: PromSample[] | null
  /** One sample per finding and workload, from the findings file. */
  vulnerabilityRows: PromSample[] | null
  /** Containers with a report, from the same file as the findings: one scanned later is not covered yet. */
  reportKeys: PromSample[] | null
  /** Running, past-grace containers: `kube_pod_container_info` joined to running pods older than the grace. */
  runningContainers: PromSample[] | null
  /**
   * Running containers with no coverage grace. The live-finding filter uses this set so a just-started
   * Pod that Trivy reports under itself keeps its CVEs. Omitted tests fall back to [runningContainers].
   */
  liveContainers?: PromSample[] | null
  /** `kube_pod_owner` samples (pod -> controlling owner). */
  podOwners: PromSample[] | null
  /** ReplicaSets with zero desired and actual replicas. */
  retiredReplicaSets?: PromSample[] | null
  /** `kube_job_owner{owner_kind="CronJob"}`: Jobs a CronJob owns (Trivy does not scan these). */
  cronJobJobs: PromSample[] | null
  vex: VexIndex
  /** KEV catalogue ids; null when the catalogue could not be read. */
  kev: ReadonlySet<string> | null
  /** Findings stored without a severity, as scraped. [rateByScore] places those with a score. */
  unratedRows: PromSample[] | null
  /** When the findings file was written. */
  findingsAt: string | null
  now: number
}

/** The file is hourly; this leaves room for one missed run. */
export const FINDINGS_STALE_AFTER_MS = 3 * 60 * 60 * 1000

/** Namespaces the operator is configured not to scan (excludeNamespaces in gitops/apps/trivy-operator.yaml). */
export const UNSCANNED_NAMESPACES = new Set(['arc-runners', 'kube-node-lease'])
/** Owner kinds Trivy reports under the owner; any other owner (or none) reports as the Pod. */
const REPORTED_OWNER_KINDS = new Set(['ReplicaSet', 'ReplicationController', 'DaemonSet', 'StatefulSet', 'Job'])

/**
 * Running containers that have no vulnerability report. Trivy keys a report by the pod's
 * controlling owner for ReplicaSet/DaemonSet/StatefulSet/Job and by the Pod itself otherwise
 * (e.g. CNPG instance pods, owned by a Cluster CR).
 */
export function coverageOf(runningContainers: PromSample[], podOwners: PromSample[], reportKeys: PromSample[],
  cronJobJobs: PromSample[] = []): {
  running: number; scanned: number; missing: string[]
} {
  const { required, missing } = coverageKeys(runningContainers, podOwners, reportKeys, cronJobJobs)
  return { running: required.length, scanned: required.length - missing.length, missing }
}

/** The `namespace/kind/name/container` keys behind [coverageOf]. */
export function coverageKeys(runningContainers: PromSample[], podOwners: PromSample[], reportKeys: PromSample[],
  cronJobJobs: PromSample[] = []): { required: string[]; missing: string[] } {
  const owner = new Map<string, { kind: string; name: string } | null>()
  const cronOwned = new Set(cronJobJobs.filter(j => j.metric.owner_kind === 'CronJob').map(j => `${j.metric.namespace}/${j.metric.job_name}`))
  for (const o of podOwners) {
    const m = o.metric
    if (m.owner_is_controller !== 'true') continue
    // Trivy skips Jobs a CronJob owns (and only those): their pods are not required.
    if (m.owner_kind === 'Job' && cronOwned.has(`${m.namespace}/${m.owner_name}`)) { owner.set(`${m.namespace}/${m.pod}`, null); continue }
    if (!REPORTED_OWNER_KINDS.has(m.owner_kind ?? '')) continue
    owner.set(`${m.namespace}/${m.pod}`, { kind: m.owner_kind, name: m.owner_name })
  }
  const reported = new Set(reportKeys.map(r =>
    `${r.metric.namespace}/${r.metric.resource_kind}/${r.metric.resource_name}/${r.metric.container_name}`))
  const required = new Set<string>()
  for (const c of runningContainers) {
    const m = c.metric
    if (!m.namespace || !m.pod || !m.container || UNSCANNED_NAMESPACES.has(m.namespace)) continue
    const key = `${m.namespace}/${m.pod}`
    if (owner.get(key) === null) continue
    const o = owner.get(key) ?? { kind: 'Pod', name: m.pod }
    required.add(`${m.namespace}/${o.kind}/${o.name}/${m.container}`)
  }
  const missing = [...required].filter(k => !reported.has(k)).sort()
  return { required: [...required], missing }
}

/** Remove only ReplicaSets positively observed as retired. Owner-map absence is not evidence. */
export function findingsExcludingRetiredReplicaSets(
  rows: PromSample[], podOwners: PromSample[] | null, retiredReplicaSets?: PromSample[] | null,
): PromSample[] {
  if (!podOwners || podOwners.length === 0 || !retiredReplicaSets?.length) return rows
  const retired = new Set(retiredReplicaSets.filter(r => r.value === 0 && r.metric.namespace && r.metric.replicaset)
    .map(r => `${r.metric.namespace}/${r.metric.replicaset}`))
  for (const owner of podOwners) {
    const m = owner.metric
    // A pod can appear before the next ReplicaSet scrape. Any matching observation vetoes retirement.
    if (m.owner_kind === 'ReplicaSet' && m.namespace && m.owner_name) retired.delete(`${m.namespace}/${m.owner_name}`)
  }
  for (const sample of retiredReplicaSets) {
    if (sample.value !== 0) retired.delete(`${sample.metric.namespace}/${sample.metric.replicaset}`)
  }
  return rows.filter(r => r.metric.resource_kind !== 'ReplicaSet'
    || !retired.has(`${r.metric.namespace}/${r.metric.resource_name}`))
}

/**
 * Workloads that still have a controlling pod. Coverage waits out [COVERAGE_GRACE_S]; this set
 * must not, or a just-rolled Critical would disappear for an hour. An empty owner map cannot
 * tell a retired ReplicaSet from a live one, so callers keep every row in that case.
 * Coverage keys a running pod with no reported-kind controller as the Pod itself; those
 * pods often have no `kube_pod_owner` series, so the running-container inventory is the
 * live set for them.
 */
export function liveWorkloadKeys(podOwners: PromSample[], runningContainers: PromSample[] = []): Set<string> {
  const live = new Set<string>()
  const reportedController = new Set<string>()
  for (const o of podOwners) {
    const m = o.metric
    if (m.owner_is_controller !== 'true' || !m.namespace || !m.pod) continue
    if (REPORTED_OWNER_KINDS.has(m.owner_kind ?? '') && m.owner_name) {
      live.add(`${m.namespace}/${m.owner_kind}/${m.owner_name}`)
      reportedController.add(`${m.namespace}/${m.pod}`)
    } else live.add(`${m.namespace}/Pod/${m.pod}`)
  }
  for (const c of runningContainers) {
    const m = c.metric
    if (!m.namespace || !m.pod || UNSCANNED_NAMESPACES.has(m.namespace)) continue
    if (!reportedController.has(`${m.namespace}/${m.pod}`)) live.add(`${m.namespace}/Pod/${m.pod}`)
  }
  return live
}

/** Findings whose workload still has a pod. With no owner map the rows stay as written. */
export function findingsOnLiveWorkloads(rows: PromSample[], podOwners: PromSample[] | null,
  runningContainers: PromSample[] | null = null): PromSample[] {
  if (!podOwners || podOwners.length === 0) return rows
  const live = liveWorkloadKeys(podOwners, runningContainers ?? [])
  return rows.filter(r => live.has(`${r.metric.namespace ?? ''}/${r.metric.resource_kind ?? ''}/${r.metric.resource_name ?? ''}`))
}

/**
 * Counted findings: a ReplicaSet leaves only with positive retirement evidence, and any other
 * workload leaves when it no longer has a live pod. Missing retirement evidence keeps the ReplicaSet.
 */
export function findingsForCountedPosture(
  rows: PromSample[], podOwners: PromSample[] | null, liveContainers: PromSample[] | null = null,
  retiredReplicaSets?: PromSample[] | null,
): PromSample[] {
  const kept = findingsExcludingRetiredReplicaSets(rows, podOwners, retiredReplicaSets)
  if (!podOwners || podOwners.length === 0) return kept
  const live = liveWorkloadKeys(podOwners, liveContainers ?? [])
  return kept.filter(r => r.metric.resource_kind === 'ReplicaSet'
    || live.has(`${r.metric.namespace ?? ''}/${r.metric.resource_kind ?? ''}/${r.metric.resource_name ?? ''}`))
}

function unknown(reason: string, kevKnown: boolean, observedAt: string | null = null): PostureSummary {
  return {
    state: 'unknown', counts: null, unrated: null, kev: { state: kevKnown ? 'ok' : 'unknown', count: null },
    suppressedByVex: null, observedAt, source: 'trivy-operator', reason, coverage: null,
  }
}

/** Decide the posture. Pure: every input is passed in, so each state is unit-testable. */
export function summarisePosture(i: PostureInputs): PostureSummary {
  const kevKnown = i.kev !== null
  const liveContainers = i.liveContainers === undefined ? i.runningContainers : i.liveContainers
  if (i.operatorUp === null || i.operatorScrapedAt === null || i.inventorySize === null
    || i.severityTotal === null || i.runningContainers === null || liveContainers === null
    || i.podOwners === null || i.cronJobJobs === null) {
    return unknown('prometheus-unreachable', kevKnown)
  }
  if (i.vulnerabilityRows === null || i.unratedRows === null || i.reportKeys === null || i.findingsAt === null) return unknown('findings-unavailable', kevKnown)
  // One state per input (ADR-0408 D3), first match wins:
  //   1. scrape target absent (scaled to 0, removed)   -> unknown
  //   2. target present, no up == 1 sample (failing)   -> stale, whatever the window holds
  //   3. no successful scrape in the 3h window         -> unknown
  //   4. last successful scrape older than 2h          -> stale
  //   5. findings file older than 3h                   -> stale
  if (i.operatorUp.length === 0) return unknown('operator-not-scraped', kevKnown)
  const scrapedAtSec = i.operatorScrapedAt.length ? Math.max(...i.operatorScrapedAt.map(s => s.value)) : NaN
  // What is shown is as old as its oldest part.
  const observedAt = Number.isFinite(scrapedAtSec) ? new Date(Math.min(scrapedAtSec * 1000, Date.parse(i.findingsAt))).toISOString() : null
  const stale = (reason: string): PostureSummary => ({
    state: 'stale', counts: null, unrated: null, kev: { state: kevKnown ? 'ok' : 'unknown', count: null },
    suppressedByVex: null, observedAt, source: 'trivy-operator', reason, coverage: null,
  })
  if (!i.operatorUp.some(s => s.value === 1)) return stale('operator-down')
  if (observedAt === null) return unknown('operator-not-scraped', kevKnown)
  if (i.now - scrapedAtSec * 1000 > STALE_AFTER_MS) return stale('scrape-older-than-2h')
  if (!(i.now - Date.parse(i.findingsAt) <= FINDINGS_STALE_AFTER_MS)) return stale('findings-older-than-3h')
  const scanned = i.inventorySize.reduce((n, s) => n + s.value, 0)
  if (scanned <= 0) return unknown('no-image-scanned-yet', kevKnown, observedAt)
  // If images report findings but the file has none, counting the rows would read as a clean zero.
  const totalFindings = i.severityTotal.reduce((n, s) => n + s.value, 0)
  if (totalFindings > 0 && i.vulnerabilityRows.length === 0) {
    return unknown('findings-without-rows', kevKnown, observedAt)
  }
  const cov = coverageOf(i.runningContainers, i.podOwners, i.reportKeys, i.cronJobJobs)
  if (cov.running === 0) return unknown('no-running-inventory', kevKnown, observedAt)
  const { rated, unrated } = rateByScore(findingsForCountedPosture(i.unratedRows, i.podOwners, liveContainers, i.retiredReplicaSets))
  const counted = [...findingsForCountedPosture(i.vulnerabilityRows, i.podOwners, liveContainers, i.retiredReplicaSets), ...rated]
  const { findings, suppressed } = foldFindings(counted, i.vex, i.kev)
  const noSeverity = openUnrated(unrated, findings, i.vex, i.kev)
  const counts: Record<Severity, number> = { critical: 0, high: 0, medium: 0 }
  for (const f of findings) counts[f.severity] += 1
  const complete = cov.scanned === cov.running
  return {
    state: complete ? 'ok' : 'partial', counts, unrated: noSeverity.length,
    kev: kevKnown ? { state: 'ok', count: [...findings, ...noSeverity].filter(f => f.kev).length } : { state: 'unknown', count: null },
    suppressedByVex: suppressed, observedAt, source: 'trivy-operator',
    reason: complete ? null : `${cov.running - cov.scanned}-of-${cov.running}-containers-unscanned`,
    coverage: { running: cov.running, scanned: cov.scanned },
  }
}
