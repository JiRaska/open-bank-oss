// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408: the same findings split by how far a workload sits from the internet. Each zone
// shows everything that runs IN it, so a CVE present in two zones counts in both and the zones
// must never be added up; the distinct total stays in PostureSummary.counts.

import {
  coverageKeys, findingsForCountedPosture, foldFindings, openUnrated,
  type Finding, type PostureInputs, type PromSample, type Severity, type VexIndex,
} from './vulnPosture'
import { imageKey, type ImpactIndex } from './vulnImpact'

export const ZONE_IDS = ['internet', 'staff', 'inside', 'vault'] as const
export type ZoneId = (typeof ZONE_IDS)[number]
/** `unplaced`: the workload is newer than the map, so its distance from the internet is not known. */
export type ZoneKey = ZoneId | 'unplaced'
/** Network rules and workloads change; an older map no longer answers "who can reach it". */
export const ZONE_INDEX_MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000
export const AUDIENCES = ['customer', 'tool', 'edge'] as const
/** Who a public workload serves: customers, our own staff, or everyone as the shared front door. */
export type Audience = (typeof AUDIENCES)[number]
export interface ProtectionCoverage {
  acceptedHttpRoutes: number
  blockingCorazaTargets: number
  failClosedExtAuthTargets: number
}
export interface ZoneIndex { generatedAt: string; zones: Record<string, ZoneId>; audience?: Record<string, Audience>; protection?: ProtectionCoverage }
export const PROTECTION_MAX_AGE_MS = 8 * 60 * 60 * 1000
/** Findings and workload reports for a group. Full scan coverage is measured fleet-wide. */
export interface GroupPosture {
  counts: Record<Severity, number>
  /** null = the KEV catalogue could not be read. */
  kev: number | null
  /** Part of `counts`: present in the image, but no running process had it loaded. Never KEV. */
  bundled: number
  /** Findings no source has rated yet; NOT part of `counts`. */
  unrated: number
  running: number
  scanned: number
  /** True only when the fleet has fresh exact digest and platform scan evidence. */
  fullScanComplete?: boolean
}
export type ZonePosture = GroupPosture & { id: ZoneKey }
export type AudienceSplit = GroupPosture & { id: Audience | 'unassigned' }
export interface ZoneSummary {
  measuredAt: string
  zones: ZonePosture[]
  /** The public zone split by whom it serves; empty when the map does not say. */
  audiences: AudienceSplit[]
  /** Workloads the map does not know yet, with their findings; null when there are none. */
  unplaced: ZonePosture | null
}

/** Stable identity across rollouts: a ReplicaSet drops its hash, a bare Pod its ordinal. */
export function workloadKey(namespace: string, kind: string, name: string): string {
  const stem = kind === 'ReplicaSet' ? name.replace(/-[a-z0-9]{6,10}$/, '') : kind === 'Pod' ? name.replace(/-\d+$/, '') : name
  return `${namespace}/${kind}/${stem}`
}

export function parseZoneIndex(raw: string, now = Date.now()): ZoneIndex | null {
  try {
    const j = JSON.parse(raw) as Partial<ZoneIndex>
    if (!j.generatedAt || !j.zones || typeof j.zones !== 'object') return null
    const age = now - Date.parse(j.generatedAt)
    if (!(age >= -5 * 60 * 1000 && age <= ZONE_INDEX_MAX_AGE_MS)) return null
    const entries = Object.entries(j.zones)
    if (entries.length === 0 || entries.some(([, z]) => !ZONE_IDS.includes(z))) return null
    const audience = Object.fromEntries(Object.entries(j.audience ?? {}).filter(([, a]) => AUDIENCES.includes(a)))
    const p = j.protection
    const protection = age <= PROTECTION_MAX_AGE_MS && p && [p.acceptedHttpRoutes, p.blockingCorazaTargets, p.failClosedExtAuthTargets].every(n => Number.isSafeInteger(n) && n >= 0)
      && p.blockingCorazaTargets <= p.acceptedHttpRoutes && p.failClosedExtAuthTargets <= p.acceptedHttpRoutes ? p : undefined
    return { generatedAt: j.generatedAt, zones: j.zones, audience, ...(protection ? { protection: { acceptedHttpRoutes: protection.acceptedHttpRoutes, blockingCorazaTargets: protection.blockingCorazaTargets, failClosedExtAuthTargets: protection.failClosedExtAuthTargets } } : {}) }
  } catch { return null }
}

/** namespace/workload of everything on the public zone, the form ImpactIndex.exposed uses. */
export function publicWorkloads(ix: ZoneIndex): string[] {
  return Object.keys(ix.zones).filter(k => ix.zones[k] === 'internet').map(k => { const [ns, , name] = k.split('/'); return `${ns}/${name}` })
}

export function zonesOfFinding(f: Finding, ix: ZoneIndex): ZoneKey[] {
  const hit = new Set(f.workloads.map(w => { const [ns, kind, name] = w.split('/'); return ix.zones[workloadKey(ns, kind, name)] }))
  return [...ZONE_IDS.filter(z => hit.has(z)), ...(hit.has(undefined as never) ? ['unplaced' as const] : [])]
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
  i: Pick<PostureInputs, 'vulnerabilityRows' | 'runningContainers' | 'liveContainers' | 'podOwners' | 'retiredReplicaSets' | 'reportKeys' | 'cronJobJobs'>,
  vex: VexIndex, kev: ReadonlySet<string> | null, ix: ZoneIndex | null,
  evidence: ImpactIndex['evidence'] = {}, unratedRows: PromSample[] = [], fullScanComplete = false,
): ZoneSummary | null {
  if (!ix || !i.vulnerabilityRows || !i.runningContainers || !i.podOwners || !i.reportKeys) return null
  const liveContainers = i.liveContainers === undefined ? i.runningContainers : i.liveContainers
  if (liveContainers === null) return null
  const all = findingsForCountedPosture(i.vulnerabilityRows, i.podOwners, liveContainers, i.retiredReplicaSets)
  const liveUnrated = findingsForCountedPosture(unratedRows, i.podOwners, liveContainers, i.retiredReplicaSets)
  const { required, missing } = coverageKeys(i.runningContainers, i.podOwners, i.reportKeys, i.cronJobJobs ?? [])
  const gone = new Set(missing)
  const keyOf = (m: Record<string, string>) => workloadKey(m.namespace ?? '', m.resource_kind ?? '', m.resource_name ?? '')
  const containers = required.map(k => { const [ns, kind, name] = k.split('/'); return { workload: workloadKey(ns, kind, name), scanned: !gone.has(k) } })

  /** Every figure of a group comes from the same membership test, so none can borrow another's. */
  const group = (has: (workload: string) => boolean): GroupPosture => {
    const rows = all.filter(r => has(keyOf(r.metric)))
    const { findings } = foldFindings(rows, vex, kev)
    const unrated = openUnrated(liveUnrated.filter(r => has(keyOf(r.metric))), findings, vex, kev)
    const byId = new Map<string, PromSample[]>()
    for (const r of rows) byId.set(r.metric.vuln_id, [...(byId.get(r.metric.vuln_id) ?? []), r])
    const own = containers.filter(c => has(c.workload))
    return {
      counts: countBySeverity(findings), kev: kev ? [...findings, ...unrated].filter(f => f.kev).length : null,
      bundled: findings.filter(f => bundledOnly(f, byId.get(f.vulnId) ?? [], evidence)).length,
      unrated: unrated.length,
      running: own.length, scanned: own.filter(c => c.scanned).length, fullScanComplete,
    }
  }
  const present = (g: GroupPosture) => g.running + g.unrated + g.counts.critical + g.counts.high + g.counts.medium > 0
  const audience = ix.audience ?? {}
  const unassigned = { id: 'unassigned' as const, ...group(w => ix.zones[w] === 'internet' && !audience[w]) }
  const unplaced = { id: 'unplaced' as const, ...group(w => !ix.zones[w]) }
  return {
    measuredAt: ix.generatedAt,
    zones: ZONE_IDS.map(id => ({ id, ...group(w => ix.zones[w] === id) })),
    unplaced: present(unplaced) ? unplaced : null,
    audiences: Object.keys(audience).length === 0 ? [] : [
      ...AUDIENCES.map(id => ({ id, ...group(w => ix.zones[w] === 'internet' && audience[w] === id) })),
      ...(present(unassigned) ? [unassigned] : []),
    ],
  }
}
