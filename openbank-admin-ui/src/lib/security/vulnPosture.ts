// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408 D3: one live vulnerability count for the whole running estate.
//
// Source: the Trivy Operator's per-CVE metric (`trivy_vulnerability_id`) scraped by the
// cluster Prometheus, i.e. what RUNS, not what was released. A finding is a distinct CVE id
// present in at least one running image, counted once at its highest severity, minus CVEs a
// human VEX verdict (`not_affected` / `fixed`) suppresses for every image it appears in.
//
// The badge has three states and the third one is the point of this module (ADR-0253):
//   ok      counts are backed by a scan inventory that is present and fresh;
//   stale   the operator is not being scraped, or its last scrape is too old;
//   unknown Prometheus is unreachable, or no image has ever been scanned.
// Only `ok` carries counts. A stale or unknown posture never renders as 0.

export type Severity = 'critical' | 'high' | 'medium'
export type PostureState = 'ok' | 'stale' | 'unknown'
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
}

export interface PostureSummary {
  state: PostureState
  counts: Record<Severity, number> | null
  kev: { state: 'ok' | 'unknown'; count: number | null }
  suppressedByVex: number | null
  observedAt: string | null
  source: 'trivy-operator'
  reason: string | null
}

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
  const fleet = vex.fleet[cve]
  if (fleet === 'not_affected' || fleet === 'fixed') return fleet
  for (const c of vexComponentsFor(imageRepository)) {
    const s = vex.components[c]?.[cve]
    if (s === 'not_affected' || s === 'fixed') return s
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

export interface PostureInputs {
  /** `up{job="trivy-operator"}` samples; null = Prometheus unreachable. */
  operatorUp: PromSample[] | null
  /** `timestamp(up{job="trivy-operator"})` samples (seconds). */
  operatorScrapedAt: PromSample[] | null
  /** `count(trivy_image_vulnerabilities)` — scanned-image inventory size. */
  inventorySize: PromSample[] | null
  /** `trivy_vulnerability_id` samples. */
  vulnerabilityRows: PromSample[] | null
  vex: VexIndex
  /** KEV catalogue ids; null when the catalogue could not be read. */
  kev: ReadonlySet<string> | null
  now: number
}

function unknown(reason: string, kevKnown: boolean): PostureSummary {
  return {
    state: 'unknown', counts: null, kev: { state: kevKnown ? 'ok' : 'unknown', count: null },
    suppressedByVex: null, observedAt: null, source: 'trivy-operator', reason,
  }
}

/** Decide the posture. Pure: every input is passed in, so each state is unit-testable. */
export function summarisePosture(i: PostureInputs): PostureSummary {
  const kevKnown = i.kev !== null
  if (i.operatorUp === null || i.operatorScrapedAt === null || i.inventorySize === null || i.vulnerabilityRows === null) {
    return unknown('prometheus-unreachable', kevKnown)
  }
  if (i.operatorUp.length === 0) return unknown('operator-not-scraped', kevKnown)
  const scrapedAtSec = Math.max(...i.operatorScrapedAt.map(s => s.value))
  const observedAt = Number.isFinite(scrapedAtSec) ? new Date(scrapedAtSec * 1000).toISOString() : null
  const scanned = i.inventorySize.reduce((n, s) => n + s.value, 0)
  if (scanned <= 0) return { ...unknown('no-image-scanned-yet', kevKnown), observedAt }
  const up = i.operatorUp.some(s => s.value === 1)
  const fresh = observedAt !== null && i.now - scrapedAtSec * 1000 <= STALE_AFTER_MS
  if (!up || !fresh) {
    return {
      state: 'stale', counts: null, kev: { state: kevKnown ? 'ok' : 'unknown', count: null },
      suppressedByVex: null, observedAt, source: 'trivy-operator',
      reason: !up ? 'operator-down' : 'scrape-older-than-2h',
    }
  }
  const { findings, suppressed } = foldFindings(i.vulnerabilityRows, i.vex, i.kev)
  const counts: Record<Severity, number> = { critical: 0, high: 0, medium: 0 }
  for (const f of findings) counts[f.severity] += 1
  return {
    state: 'ok', counts,
    kev: kevKnown ? { state: 'ok', count: findings.filter(f => f.kev).length } : { state: 'unknown', count: null },
    suppressedByVex: suppressed, observedAt, source: 'trivy-operator', reason: null,
  }
}
