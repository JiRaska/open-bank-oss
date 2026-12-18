// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Server-only I/O for ADR-0408 D3: Prometheus reads, the baked VEX index and the CISA KEV
// catalogue. All egress happens here, in the BFF (ADR-0056); the browser never sees it.

import { promises as fs } from 'fs'
import path from 'path'
import { promQuery } from '@/lib/live-platform-versions'
import {
  summarisePosture, foldFindings, rateByScore, COVERAGE_GRACE_S,
  type PromSample, type VexIndex, type PostureSummary, type Finding,
} from './vulnPosture'
import { parseZoneIndex, summariseZones, zonesOfFinding, type ZoneIndex, type ZoneKey, type ZoneSummary } from './vulnZones'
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
  // Only the labels the folding reads: the raw series is ~30 MB at today's coverage and grows
  // with it. Titles repeat per workload, so they come once per CVE.
  vulnerabilityRows: 'max by (vuln_id, severity, namespace, resource_kind, resource_name, resource, image_registry, image_repository, image_tag, image_digest, fixed_version) (trivy_vulnerability_id{severity=~"Critical|High|Medium"})',
  titles: 'max by (vuln_id, vuln_title) (trivy_vulnerability_id{severity=~"Critical|High|Medium|Unknown"})',
  // Findings the operator stored without Trivy's severity; rateByScore places those with a score.
  unratedRows: 'max by (vuln_id, vuln_score, namespace, resource_kind, resource_name, resource, image_registry, image_repository, image_tag, image_digest, fixed_version) (trivy_vulnerability_id{severity="Unknown"})',
  severityTotal: 'sum(trivy_image_vulnerabilities{severity=~"Critical|High|Medium"})',
  reportKeys: 'count by (namespace, resource_kind, resource_name, container_name) (trivy_image_vulnerabilities)',
  runningContainers: `kube_pod_container_info and on(namespace, pod) (kube_pod_status_phase{phase="Running"} == 1) and on(namespace, pod) (time() - kube_pod_start_time > ${COVERAGE_GRACE_S})`,
  podOwners: 'kube_pod_owner{owner_is_controller="true"}',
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

/** A slow answer must not read as "posture unknown": the query reads every CVE of every workload. */
const POSTURE_TIMEOUT_MS = 30_000

async function settle(query: string): Promise<PromSample[] | null> {
  try { return await promQuery(query, fetch, POSTURE_TIMEOUT_MS) } catch { return null }
}

/** Agent-extracted preconditions plus measured runtime evidence; null = not assessed. */
export async function impactIndex(): Promise<ImpactIndex | null> {
  try { return parseImpactIndex(await fs.readFile(process.env.OPENBANK_VULN_IMPACT ?? '/config/infra-vulns/vuln-impact.json', 'utf8')) } catch { return null }
}

/** Measured reachability of each workload; null = zones unknown, the badge falls back to totals. */
export async function zoneIndex(): Promise<ZoneIndex | null> {
  try { return parseZoneIndex(await fs.readFile(process.env.OPENBANK_VULN_ZONES ?? '/config/infra-vulns/vuln-zones.json', 'utf8')) } catch { return null }
}

export type AssessedFinding = Finding & { impact: Impact | null; zones: ZoneKey[] }

export interface PostureRead { summary: PostureSummary; findings: AssessedFinding[]; impactAt: string | null; zones: ZoneSummary | null }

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
  const [operatorUp, operatorScrapedAt, inventorySize, severityTotal, ratedRows, reportKeys,
    runningContainers, podOwners, cronJobJobs, vex, kev, noSeverityRows, titles] = await Promise.all([
    settle(QUERIES.operatorUp), settle(QUERIES.operatorScrapedAt), settle(QUERIES.inventorySize),
    settle(QUERIES.severityTotal), settle(QUERIES.vulnerabilityRows), settle(QUERIES.reportKeys),
    settle(QUERIES.runningContainers), settle(QUERIES.podOwners), settle(QUERIES.cronJobJobs), vexIndex(), kevCatalogue(now), settle(QUERIES.unratedRows), settle(QUERIES.titles),
  ])
  const { rated, unrated: unratedRows } = rateByScore(noSeverityRows ?? [])
  const vulnerabilityRows = ratedRows && [...ratedRows, ...rated]
  const summary = summarisePosture({
    operatorUp, operatorScrapedAt, inventorySize, severityTotal, vulnerabilityRows: ratedRows, unratedRows: noSeverityRows, reportKeys,
    runningContainers, podOwners, cronJobJobs, vex, kev, now,
  })
  const counted = summary.state === 'ok' || summary.state === 'partial'
  const zix = counted ? await zoneIndex() : null
  const findings = counted && vulnerabilityRows ? foldFindings(vulnerabilityRows, vex, kev).findings : []
  const titleOf = new Map((titles ?? []).map(r => [r.metric.vuln_id, r.metric.vuln_title]))
  const ix = counted ? await impactIndex() : null
  const zones = summariseZones({ vulnerabilityRows, runningContainers, podOwners, reportKeys, cronJobJobs }, vex, kev, zix, ix?.evidence, unratedRows)
  const places = ix && vulnerabilityRows ? placementsOf(vulnerabilityRows) : null
  const assessed = findings.map(f => ({ ...f, title: titleOf.get(f.vulnId) || f.title, zones: zix ? zonesOfFinding(f, zix) : [], impact: ix && places ? assessImpact(f, places.get(f.vulnId) ?? [], ix) : null }))
  // Only an assessed run reorders: act-now first, then the severity order foldFindings produced.
  if (ix) assessed.sort((a, b) => (a.impact?.priority ?? 9) - (b.impact?.priority ?? 9))
  return { summary, findings: assessed, impactAt: ix?.generatedAt ?? null, zones }
}
