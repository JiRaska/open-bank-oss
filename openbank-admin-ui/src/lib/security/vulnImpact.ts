// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408: does a finding matter HERE? An advisory view beside the raw count, never a
// suppression: only a human VEX verdict removes a CVE from the count.
//
// The agent extracts preconditions from the advisory, with verbatim quotes. This module decides
// from those plus measured runtime evidence. The agent cannot clear a finding by assertion.

import type { Finding, PromSample } from './vulnPosture'

export type Platform = 'any' | '32bit-only' | 'windows-only' | 'macos-only' | 'x86-only' | 'other-arch-only'
export interface ImpactFacts {
  platform?: Platform; platformVerified?: boolean; feature?: string; featureVerified?: boolean
  attacker?: string; impact?: string; whyCs?: string
}
export type Usage = 'in-use' | 'not-loaded' | 'unknown'
export interface ImpactIndex {
  generatedAt: string
  /** Architectures of the nodes the evidence was measured on. */
  architectures: string[]
  facts: Record<string, ImpactFacts>
  /** image key -> package -> usage, measured in a running container of exactly that image. */
  evidence: Record<string, Record<string, Usage>>
  epss: Record<string, number>
  /** namespace/workload (without the ReplicaSet hash) behind a public route. Exact, never a prefix:
   *  `iam/keycloak` is public, `iam/keycloak-db-1` is not. */
  exposed: string[]
}
export type Verdict = 'affects' | 'conditional' | 'unverified' | 'dormant' | 'not_applicable'
export interface Impact {
  verdict: Verdict
  /** 1 act now, 2 plan, 3 verify, 4 low; null = does not apply to this platform. */
  priority: 1 | 2 | 3 | 4 | null
  raised: boolean
  kev: boolean; epss: number | null; exposed: boolean
  usage: Record<Usage, number>
  facts: ImpactFacts | null
}

export function imageKey(m: Record<string, string>): string {
  return `${m.image_repository}@${m.image_digest || m.image_tag}`
}

export interface Placement { image: string; pkg: string; workload: string }

export function placementsOf(rows: PromSample[]): Map<string, Placement[]> {
  const out = new Map<string, Placement[]>()
  for (const { metric: m } of rows) {
    if (!m.vuln_id) continue
    const list = out.get(m.vuln_id) ?? []
    list.push({ image: imageKey(m), pkg: m.resource ?? '', workload: `${m.namespace}/${m.resource_name}` })
    out.set(m.vuln_id, list)
  }
  return out
}

/** True only for a quote-verified restriction to a platform none of our nodes run (Linux, 64-bit). */
function platformExcludes(f: ImpactFacts | undefined, arch: string[]): boolean {
  if (!f?.platformVerified || arch.length === 0) return false
  if (f.platform === 'windows-only' || f.platform === 'macos-only') return true
  if (f.platform === '32bit-only') return arch.every(a => a === 'arm64' || a === 'amd64')
  if (f.platform === 'x86-only') return arch.every(a => a === 'arm64')
  return false
}

export function assessImpact(f: Pick<Finding, 'vulnId' | 'severity' | 'kev' | 'unrated'>, places: Placement[], ix: ImpactIndex): Impact {
  const facts = ix.facts[f.vulnId]
  // Worst case per image: one loaded package of an image makes that image "in use".
  const perImage = new Map<string, Usage>()
  for (const p of places) {
    const u: Usage = ix.evidence[p.image]?.[p.pkg] ?? 'unknown'
    const prev = perImage.get(p.image)
    if (!prev || u === 'in-use' || (u === 'unknown' && prev === 'not-loaded')) perImage.set(p.image, u)
  }
  const usage: Record<Usage, number> = { 'in-use': 0, 'not-loaded': 0, unknown: 0 }
  for (const u of perImage.values()) usage[u] += 1
  // Exposure counts only where the code is (or may be) in use, not for a dormant copy.
  const exposed = places.some(p => perImage.get(p.image) !== 'not-loaded'
    && [p.workload, p.workload.replace(/-[a-z0-9]{6,10}$/, ''), p.workload.replace(/-\d+$/, '')].some(w => ix.exposed.includes(w)))
  const epss = ix.epss[f.vulnId] ?? null
  let verdict: Verdict
  if (platformExcludes(facts, ix.architectures)) verdict = 'not_applicable'
  else if (usage['in-use'] > 0) verdict = facts?.featureVerified && facts.feature ? 'conditional' : 'affects'
  else if (usage.unknown > 0 || perImage.size === 0) verdict = 'unverified'
  else verdict = 'dormant'

  const exploited = f.kev || (epss !== null && epss >= 0.5)
  let priority: Impact['priority']
  if (verdict === 'not_applicable') priority = null
  // Known exploitation outranks severity and "not loaded right now".
  else if (f.kev || (exploited && verdict !== 'dormant')) priority = 1
  else if (verdict === 'dormant') priority = 4
  else if (verdict === 'unverified') priority = 3
  // An unrated CVE is not a medium finding. The fold placeholder must not set the priority.
  else if (f.unrated) priority = 3
  else if (verdict === 'affects' && exposed && f.severity === 'critical') priority = 1
  else priority = f.severity === 'medium' ? 3 : 2
  return { verdict, priority, raised: priority === 1 && (f.unrated || f.severity !== 'critical'), kev: f.kev, epss, exposed, usage, facts: facts ?? null }
}

/** Parse the published index; anything malformed means "no assessment", never "no impact". */
export function parseImpactIndex(raw: string): ImpactIndex | null {
  try {
    const j = JSON.parse(raw) as Partial<ImpactIndex>
    if (!j.generatedAt || !j.facts || !j.evidence || !Array.isArray(j.architectures)) return null
    if (!Array.isArray(j.exposed ?? []) || typeof (j.epss ?? {}) !== 'object') return null
    return { generatedAt: j.generatedAt, architectures: j.architectures, facts: j.facts, evidence: j.evidence, epss: j.epss ?? {}, exposed: j.exposed ?? [] }
  } catch { return null }
}
