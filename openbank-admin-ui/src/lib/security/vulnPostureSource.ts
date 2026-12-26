// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Server-only I/O for ADR-0408 D3: Prometheus for scanner health and coverage, the findings file,
// the baked VEX index and the CISA KEV catalogue. All egress happens here, in the BFF (ADR-0056); the browser never sees it.

import { promises as fs } from 'fs'
import path from 'path'
import { promQuery } from '@/lib/live-platform-versions'
import {
  summarisePosture, foldFindings, findingsForCountedPosture, openUnrated, rateByScore, COVERAGE_GRACE_S,
  type PromSample, type VexIndex, type PostureSummary, type Finding,
} from './vulnPosture'
import { parseZoneIndex, publicWorkloads, summariseZones, zonesOfFinding, type ZoneIndex, type ZoneKey, type ZoneSummary, type ProtectionCoverage } from './vulnZones'
import { parseFindingsFile, type FindingsRead, type DigestCoverage, type ExactScanCoverage } from './vulnFindingsFile'
import { assessImpact, parseImpactIndex, placementsOf, type Impact, type ImpactIndex } from './vulnImpact'

export const KEV_URL = 'https://www.cisa.gov/sites/default/files/feeds/known_exploited_vulnerabilities.json'
const KEV_TTL_MS = 60 * 60 * 1000
/** Past this age a cached catalogue no longer answers "is it actively exploited". */
const KEV_MAX_AGE_MS = 24 * 60 * 60 * 1000

export const QUERIES = {
  operatorUp: 'up{job="trivy-operator"}',
  // Last SUCCESSFUL scrape within 3h. A failed scrape writes up=0 with a fresh timestamp, so
  // filter up == 1; and an instant query only looks back ~5m, so a subquery is what lets the
  // 2h staleness threshold actually be reached instead of collapsing to "not scraped".
  operatorScrapedAt: 'max(max_over_time(timestamp(up{job="trivy-operator"} == 1)[3h:1m]))',
  inventorySize: 'count(trivy_image_vulnerabilities)',
  severityTotal: 'sum(trivy_image_vulnerabilities{severity=~"Critical|High|Medium"})',
  runningContainers: `kube_pod_container_info and on(namespace, pod) (kube_pod_status_phase{phase="Running"} == 1) and on(namespace, pod) (time() - kube_pod_start_time > ${COVERAGE_GRACE_S})`,
  // Live findings must not wait out coverage grace, or a just-started ownerless Pod loses its CVEs for an hour.
  liveContainers: 'kube_pod_container_info and on(namespace, pod) (kube_pod_status_phase{phase="Running"} == 1)',
  podOwners: 'kube_pod_owner{owner_is_controller="true"}',
  retiredReplicaSets: 'max by (namespace, replicaset) (kube_replicaset_status_replicas) == 0 and on(namespace, replicaset) (max by (namespace, replicaset) (kube_replicaset_spec_replicas) == 0)',
  cronJobJobs: 'kube_job_owner{owner_kind="CronJob"}',
} as const

let kevCache: { ids: Set<string>; fetchedAt: number } | null = null

export async function kevCatalogue(now = Date.now(), fetchImpl: typeof fetch = fetch): Promise<ReadonlySet<string> | null> {
  if (kevCache && now - kevCache.fetchedAt < KEV_TTL_MS) return kevCache.ids
  try {
    const controller = new AbortController()
    const timer = setTimeout(() => controller.abort(), 10_000)
    try {
      const res = await fetchImpl(process.env.OPENBANK_KEV_URL ?? KEV_URL, { signal: controller.signal, cache: 'no-store' })
      if (!res.ok) throw new Error(`kev ${res.status}`)
      const json = await res.json() as { vulnerabilities?: { cveID?: string }[] }
      const ids = new Set((json.vulnerabilities ?? []).map(v => v.cveID).filter((v): v is string => Boolean(v)))
      if (ids.size === 0) throw new Error('kev catalogue empty')
      kevCache = { ids, fetchedAt: now }
      return ids
    } finally {
      clearTimeout(timer)
    }
  } catch {
    return kevCache && now - kevCache.fetchedAt < KEV_MAX_AGE_MS ? kevCache.ids : null
  }
}

const EMPTY_VEX: VexIndex = { fleet: {}, components: {} }

export async function vexIndex(): Promise<VexIndex> {
  const file = process.env.OPENBANK_VEX_INDEX ?? path.resolve(process.cwd(), 'vex-index.json')
  try {
    const parsed = JSON.parse(await fs.readFile(file, 'utf8')) as VexIndex
    return { fleet: parsed.fleet ?? {}, components: parsed.components ?? {}, generatedAt: parsed.generatedAt }
  } catch {
    // No index means no suppression: the count is then an upper bound, never an undercount.
    return EMPTY_VEX
  }
}

/** A slow answer must not read as "posture unknown". */
const POSTURE_TIMEOUT_MS = 15_000

async function settle(query: string): Promise<PromSample[] | null> {
  try { return await promQuery(query, fetch, POSTURE_TIMEOUT_MS) } catch { return null }
}

/** Every finding of every workload; null = unknown, never "none". */
async function findingsFile(now: number): Promise<FindingsRead | null> {
  try { return parseFindingsFile(await fs.readFile(process.env.OPENBANK_VULN_FINDINGS ?? '/config/infra-vulns/vuln-findings.json.gz'), now) } catch { return null }
}

/** Agent-extracted preconditions plus measured runtime evidence; null = not assessed. */
export async function impactIndex(): Promise<ImpactIndex | null> {
  try { return parseImpactIndex(await fs.readFile(process.env.OPENBANK_VULN_IMPACT ?? '/config/infra-vulns/vuln-impact.json', 'utf8')) } catch { return null }
}

/** Measured reachability of each workload; null = zones unknown, the badge falls back to totals. */
export async function zoneIndex(now = Date.now()): Promise<ZoneIndex | null> {
  try { return parseZoneIndex(await fs.readFile(process.env.OPENBANK_VULN_ZONES ?? '/config/infra-vulns/vuln-zones.json', 'utf8'), now) } catch { return null }
}

export type AssessedFinding = Finding & { impact: Impact | null; zones: ZoneKey[] }

export interface PostureRead { summary: PostureSummary; findings: AssessedFinding[]; impactAt: string | null; zones: ZoneSummary | null; protection: (ProtectionCoverage & { observedAt: string }) | null; digestCoverage: (DigestCoverage & { observedAt: string }) | null; exactScanCoverage: (ExactScanCoverage & { observedAt: string }) | null }

/** Reports change at most daily per image and the badge refreshes every 5 minutes. */
const READ_TTL_MS = 5 * 60_000
/** Past this age an earlier read is no longer served while a new one runs. */
const READ_MAX_AGE_MS = 15 * 60_000
let shared: { at: number; read: Promise<PostureRead> } | null = null

let refreshing: Promise<PostureRead> | null = null

/** One read for everyone: the badge is on every page. Only a counted posture is kept. */
export function readPosture(now = Date.now()): Promise<PostureRead> {
  const age = shared ? now - shared.at : Infinity
  if (shared && age < READ_TTL_MS) return shared.read
  refreshing ??= refresh(now)
  if (shared && age < READ_MAX_AGE_MS) {
    refreshing.catch(() => {})
    return shared.read
  }
  return refreshing
}

async function refresh(now: number): Promise<PostureRead> {
  try {
    const read = await loadPosture(now)
    if (read.summary.counts !== null) shared = { at: now, read: Promise.resolve(read) }
    return read
  } finally { refreshing = null }
}

async function loadPosture(now: number): Promise<PostureRead> {
  const [operatorUp, operatorScrapedAt, inventorySize, severityTotal, file,
    runningContainers, liveContainers, podOwners, retiredReplicaSets, cronJobJobs, vex, kev] = await Promise.all([
    settle(QUERIES.operatorUp), settle(QUERIES.operatorScrapedAt), settle(QUERIES.inventorySize),
    settle(QUERIES.severityTotal), findingsFile(now),
    settle(QUERIES.runningContainers), settle(QUERIES.liveContainers), settle(QUERIES.podOwners),
    settle(QUERIES.retiredReplicaSets), settle(QUERIES.cronJobJobs), vexIndex(), kevCatalogue(now),
  ])
  const ratedRows = file?.rated ?? null, noSeverityRows = file?.noSeverity ?? null, reportKeys = file?.reportKeys ?? null
  const liveRated = ratedRows && findingsForCountedPosture(ratedRows, podOwners, liveContainers, retiredReplicaSets)
  const liveNoSeverity = noSeverityRows && findingsForCountedPosture(noSeverityRows, podOwners, liveContainers, retiredReplicaSets)
  const { rated, unrated: unratedRows } = rateByScore(liveNoSeverity ?? [])
  const vulnerabilityRows = liveRated && [...liveRated, ...rated]
  const summary = summarisePosture({
    operatorUp, operatorScrapedAt, inventorySize, severityTotal, vulnerabilityRows: ratedRows, unratedRows: noSeverityRows, reportKeys,
    runningContainers, liveContainers, podOwners, retiredReplicaSets, cronJobJobs, vex, kev, findingsAt: file?.generatedAt ?? null, now,
  })
  const counted = summary.state === 'ok' || summary.state === 'partial'
  const zix = counted ? await zoneIndex(now) : null
  const ratedFindings = counted && vulnerabilityRows ? foldFindings(vulnerabilityRows, vex, kev).findings : []
  // The zone map already counts these. The detail list has to name the same CVEs, or a selected zone opens empty.
  const findings = counted ? [...ratedFindings, ...openUnrated(unratedRows, ratedFindings, vex, kev)] : []
  // Same queue as the rated fold: KEV first. An unrated CVE stays behind a rated one of equal exploitation.
  const rank = { medium: 1, high: 2, critical: 3 } as const
  findings.sort((a, b) => Number(b.kev) - Number(a.kev)
    || Number(!!a.unrated) - Number(!!b.unrated)
    || rank[b.severity] - rank[a.severity]
    || a.vulnId.localeCompare(b.vulnId))
  const impact = counted ? await impactIndex() : null
  // The zone map is measured every few hours; the list in the impact index dates from its own run.
  const ix = impact && zix ? { ...impact, exposed: publicWorkloads(zix) } : impact
  const zones = summariseZones({ vulnerabilityRows, runningContainers, liveContainers, podOwners, retiredReplicaSets, reportKeys, cronJobJobs }, vex, kev, zix, ix?.evidence, unratedRows,
    file?.digestCoverage?.complete === true && file?.exactScanCoverage?.complete === true)
  const placeRows = vulnerabilityRows ? [...vulnerabilityRows, ...unratedRows] : null
  const places = ix && placeRows ? placementsOf(placeRows) : null
  const assessed = findings.map(f => ({ ...f, title: file?.titles.get(f.vulnId) || f.title, zones: zix ? zonesOfFinding(f, zix) : [], impact: ix && places ? assessImpact(f, places.get(f.vulnId) ?? [], ix) : null }))
  // Only an assessed run reorders: act-now first, then the severity order foldFindings produced.
  if (ix) assessed.sort((a, b) => (a.impact?.priority ?? 9) - (b.impact?.priority ?? 9))
  return {
    summary, findings: assessed, impactAt: ix?.generatedAt ?? null, zones,
    protection: zix?.protection ? { ...zix.protection, observedAt: zix.generatedAt } : null,
    digestCoverage: counted && file?.digestCoverage ? { ...file.digestCoverage, observedAt: file.generatedAt } : null,
    exactScanCoverage: counted && file?.exactScanCoverage ? { ...file.exactScanCoverage, observedAt: file.generatedAt } : null,
  }
}
