// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408: the same findings split by how far a workload sits from the internet. Each zone
// shows everything that runs IN it, so a CVE present in two zones counts in both and the zones
// must never be added up; the distinct total stays in PostureSummary.counts.

import {
  coverageKeys, foldFindings,
  type Finding, type PostureInputs, type PromSample, type Severity, type VexIndex,
} from './vulnPosture'
import { imageKey, type ImpactIndex } from './vulnImpact'

export const ZONE_IDS = ['internet', 'staff', 'inside', 'vault'] as const
export type ZoneId = (typeof ZONE_IDS)[number]
export const AUDIENCES = ['customer', 'tool', 'edge'] as const
/** Who a public workload serves: customers, our own staff, or everyone as the shared front door. */
export type Audience = (typeof AUDIENCES)[number]
export interface ZoneIndex { generatedAt: string; zones: Record<string, ZoneId>; audience?: Record<string, Audience> }
export interface AudienceSplit { id: Audience; counts: Record<Severity, number>; kev: number | null }
export interface ZonePosture {
  id: ZoneId
  counts: Record<Severity, number>
  /** null = the KEV catalogue could not be read. */
  kev: number | null
  /** Part of `counts`: present in the image, but no running process had it loaded. Never KEV. */
  bundled: number
  /** Findings no source has rated yet; NOT part of `counts`. null = could not be read. */
  unrated: number | null
  running: number
  scanned: number
}
export interface ZoneSummary {
  measuredAt: string
  zones: ZonePosture[]
  /** The public zone split by whom it serves. */
  audiences: AudienceSplit[]
  /** Running containers of workloads the zone map does not know yet. */
  unplaced: number
}

/** Stable identity across rollouts: a ReplicaSet drops its hash, a bare Pod its ordinal. */
export function workloadKey(namespace: string, kind: string, name: string): string {
  const stem = kind === 'ReplicaSet' ? name.replace(/-[a-z0-9]{6,10}$/, '') : kind === 'Pod' ? name.replace(/-\d+$/, '') : name
  return `${namespace}/${kind}/${stem}`
}

export function parseZoneIndex(raw: string): ZoneIndex | null {
  try {
    const j = JSON.parse(raw) as Partial<ZoneIndex>
    if (!j.generatedAt || !j.zones || typeof j.zones !== 'object') return null
    const entries = Object.entries(j.zones)
    if (entries.length === 0 || entries.some(([, z]) => !ZONE_IDS.includes(z))) return null
    const audience = Object.fromEntries(Object.entries(j.audience ?? {}).filter(([, a]) => AUDIENCES.includes(a)))
    return { generatedAt: j.generatedAt, zones: j.zones, audience }
  } catch { return null }
}

const zoneOfRow = (m: Record<string, string>, ix: ZoneIndex): ZoneId | undefined =>
  ix.zones[workloadKey(m.namespace ?? '', m.resource_kind ?? '', m.resource_name ?? '')]

export function zonesOfFinding(f: Finding, ix: ZoneIndex): ZoneId[] {
  const hit = new Set(f.workloads.map(w => { const [ns, kind, name] = w.split('/'); return ix.zones[workloadKey(ns, kind, name)] }))
  return ZONE_IDS.filter(z => hit.has(z))
}

function countBySeverity(findings: Finding[]): Record<Severity, number> {
  const counts: Record<Severity, number> = { critical: 0, high: 0, medium: 0 }
  for (const f of findings) counts[f.severity] += 1
  return counts
}

/** Every copy of the finding was measured as not loaded. One loaded or unmeasured copy is enough to say no. */
function bundledOnly(f: Finding, rows: PromSample[], evidence: ImpactIndex['evidence']): boolean {
  return !f.kev && rows.length > 0 && rows.every(r => evidence[imageKey(r.metric)]?.[r.metric.resource ?? ''] === 'not-loaded')
}

export function summariseZones(
  i: Pick<PostureInputs, 'vulnerabilityRows' | 'runningContainers' | 'podOwners' | 'reportKeys' | 'cronJobJobs'>,
  vex: VexIndex, kev: ReadonlySet<string> | null, ix: ZoneIndex | null,
  evidence: ImpactIndex['evidence'] = {}, unratedRows: PromSample[] | null = null,
): ZoneSummary | null {
  if (!ix || !i.vulnerabilityRows || !i.runningContainers || !i.podOwners || !i.reportKeys) return null
  const { required, missing } = coverageKeys(i.runningContainers, i.podOwners, i.reportKeys, i.cronJobJobs ?? [])
  const gone = new Set(missing)
  const rows = new Map<ZoneId, PromSample[]>(ZONE_IDS.map(z => [z, []]))
  for (const r of i.vulnerabilityRows) { const z = zoneOfRow(r.metric, ix); if (z) rows.get(z)!.push(r) }
  const unrated = new Map<ZoneId, Set<string>>(ZONE_IDS.map(z => [z, new Set()]))
  for (const r of unratedRows ?? []) { const z = zoneOfRow(r.metric, ix); if (z && r.metric.vuln_id) unrated.get(z)!.add(r.metric.vuln_id) }
  const running: Record<ZoneId, number> = { internet: 0, staff: 0, inside: 0, vault: 0 }
  const scanned: Record<ZoneId, number> = { internet: 0, staff: 0, inside: 0, vault: 0 }
  let unplaced = 0
  for (const k of required) {
    const [ns, kind, name] = k.split('/')
    const z = ix.zones[workloadKey(ns, kind, name)]
    if (!z) { unplaced += 1; continue }
    running[z] += 1
    if (!gone.has(k)) scanned[z] += 1
  }
  return {
    measuredAt: ix.generatedAt, unplaced,
    audiences: AUDIENCES.map(id => {
      const own = rows.get('internet')!.filter(r => ix.audience?.[workloadKey(r.metric.namespace ?? '', r.metric.resource_kind ?? '', r.metric.resource_name ?? '')] === id)
      const { findings } = foldFindings(own, vex, kev)
      return { id, counts: countBySeverity(findings), kev: kev ? findings.filter(f => f.kev).length : null }
    }),
    zones: ZONE_IDS.map(id => {
      const { findings } = foldFindings(rows.get(id)!, vex, kev)
      const byId = new Map<string, PromSample[]>()
      for (const r of rows.get(id)!) byId.set(r.metric.vuln_id, [...(byId.get(r.metric.vuln_id) ?? []), r])
      return { id, counts: countBySeverity(findings), bundled: findings.filter(f => bundledOnly(f, byId.get(f.vulnId) ?? [], evidence)).length,
        unrated: unratedRows ? unrated.get(id)!.size : null, kev: kev ? findings.filter(f => f.kev).length : null, running: running[id], scanned: scanned[id] }
    }),
  }
}
