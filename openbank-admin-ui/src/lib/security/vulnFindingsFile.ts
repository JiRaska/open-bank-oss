// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Reads the file the vuln-findings CronJob writes
// (openbank-infra/gitops/components/infra-vuln-scanner/vuln-findings.yaml, ADR-0408 D3).

import { gunzipSync } from 'zlib'
import type { PromSample } from './vulnPosture'

type Row = [string, string, string, number | null, string]
interface FindingsFile {
  version: number
  generatedAt: string
  /** namespace, kind, name, index into `images`, container */
  workloads: [string, string, string, number, string][]
  rows: Row[]
  /** `findings` are indexes into `rows`, each stored as the difference from the one before. */
  images: { image: [string, string, string, string]; findings: number[] }[]
  titles: Record<string, string>
  digestCoverage?: DigestCoverage
  exactScanCoverage?: ExactScanCoverage
}

export interface DigestCoverage { running: number; scanned: number; unknownDigest: number; complete: boolean }
export interface ExactScanCoverage {
  running: number
  scanned: number
  unknownIdentity: number
  complete: boolean
  cacheAvailable: boolean
  oldestReportAt: string | null
  oldestDatabaseUpdatedAt: string | null
}
export interface FindingsRead { rated: PromSample[]; noSeverity: PromSample[]; reportKeys: PromSample[]; titles: Map<string, string>; generatedAt: string; digestCoverage: DigestCoverage | null; exactScanCoverage: ExactScanCoverage | null }

function exactCoverage(value: unknown, generatedAt: number): ExactScanCoverage | null {
  if (!value || typeof value !== 'object') return null
  const p = value as ExactScanCoverage
  if (![p.running, p.scanned, p.unknownIdentity].every(n => Number.isSafeInteger(n) && n >= 0)
    || p.scanned + p.unknownIdentity > p.running
    || typeof p.cacheAvailable !== 'boolean'
    || (!p.cacheAvailable && p.scanned !== 0)
    || p.complete !== (p.cacheAvailable && p.running > 0 && p.scanned === p.running && p.unknownIdentity === 0)) return null
  const timestamp = (at: unknown) => typeof at === 'string' && Date.parse(at) <= generatedAt + 5 * 60 * 1000
  if (p.complete ? !timestamp(p.oldestReportAt) || !timestamp(p.oldestDatabaseUpdatedAt)
    : p.oldestReportAt !== null || p.oldestDatabaseUpdatedAt !== null) return null
  return {
    running: p.running, scanned: p.scanned, unknownIdentity: p.unknownIdentity,
    complete: p.complete, cacheAvailable: p.cacheAvailable,
    oldestReportAt: p.oldestReportAt, oldestDatabaseUpdatedAt: p.oldestDatabaseUpdatedAt,
  }
}

/**
 * null = no usable findings: unreadable, of another version, empty or dated ahead.
 * summarisePosture judges the age.
 */
export function parseFindingsFile(gz: Buffer, now = Date.now()): FindingsRead | null {
  try {
    const j = JSON.parse(gunzipSync(gz).toString('utf8')) as FindingsFile
    const at = Date.parse(j.generatedAt), age = now - at
    if (j.version !== 1 || !(age >= -5 * 60 * 1000) || j.workloads.length === 0) return null
    const rated: PromSample[] = [], noSeverity: PromSample[] = [], reportKeys: PromSample[] = []
    for (const [namespace, resource_kind, resource_name, index, container_name] of j.workloads) {
      reportKeys.push({ metric: { namespace, resource_kind, resource_name, container_name }, value: 1 })
      const { image: [image_registry, image_repository, image_tag, image_digest], findings } = j.images[index]
      let n = 0
      for (const step of findings) {
        n += step
        const [vuln_id, resource, severity, score, fixed_version] = j.rows[n]
        const metric: Record<string, string> = { vuln_id, severity, namespace, resource_kind, resource_name, resource, image_registry, image_repository, image_tag, image_digest, fixed_version }
        if (severity === 'Unknown') metric.vuln_score = score === null ? '' : String(score)
        ;(severity === 'Unknown' ? noSeverity : rated).push({ metric, value: 1 })
      }
    }
    const dc = j.digestCoverage
    const digestCoverage = dc && [dc.running, dc.scanned, dc.unknownDigest].every(n => Number.isSafeInteger(n) && n >= 0)
      && dc.scanned + dc.unknownDigest <= dc.running && dc.complete === (dc.running > 0 && dc.scanned === dc.running && dc.unknownDigest === 0)
      ? dc : null
    return { digestCoverage, exactScanCoverage: exactCoverage(j.exactScanCoverage, at), rated, noSeverity, reportKeys, titles: new Map(Object.entries(j.titles ?? {})), generatedAt: j.generatedAt }
  } catch { return null }
}
