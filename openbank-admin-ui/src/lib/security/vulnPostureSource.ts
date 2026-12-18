// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Server-only I/O for ADR-0408 D3: Prometheus reads, the baked VEX index and the CISA KEV
// catalogue. All egress happens here, in the BFF (ADR-0056); the browser never sees it.

import { promises as fs } from 'fs'
import path from 'path'
import { promQuery } from '@/lib/live-platform-versions'
import {
  summarisePosture, foldFindings, COVERAGE_GRACE_S,
  type PromSample, type VexIndex, type PostureSummary, type Finding,
} from './vulnPosture'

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
  vulnerabilityRows: 'trivy_vulnerability_id{severity=~"Critical|High|Medium"}',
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

async function settle(query: string): Promise<PromSample[] | null> {
  try { return await promQuery(query) } catch { return null }
}

export async function readPosture(now = Date.now()): Promise<{ summary: PostureSummary; findings: Finding[] }> {
  const [operatorUp, operatorScrapedAt, inventorySize, severityTotal, vulnerabilityRows, reportKeys,
    runningContainers, podOwners, cronJobJobs, vex, kev] = await Promise.all([
    settle(QUERIES.operatorUp), settle(QUERIES.operatorScrapedAt), settle(QUERIES.inventorySize),
    settle(QUERIES.severityTotal), settle(QUERIES.vulnerabilityRows), settle(QUERIES.reportKeys),
    settle(QUERIES.runningContainers), settle(QUERIES.podOwners), settle(QUERIES.cronJobJobs), vexIndex(), kevCatalogue(now),
  ])
  const summary = summarisePosture({
    operatorUp, operatorScrapedAt, inventorySize, severityTotal, vulnerabilityRows, reportKeys,
    runningContainers, podOwners, cronJobJobs, vex, kev, now,
  })
  const findings = (summary.state === 'ok' || summary.state === 'partial') && vulnerabilityRows ? foldFindings(vulnerabilityRows, vex, kev).findings : []
  return { summary, findings }
}
