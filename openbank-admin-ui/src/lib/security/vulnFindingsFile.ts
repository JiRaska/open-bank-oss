// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Reads the file the vuln-findings CronJob writes
// (openbank-infra/gitops/components/infra-vuln-scanner/vuln-findings.yaml, ADR-0408 D3).

import { gunzipSync } from 'zlib'
import type { PromSample } from './vulnPosture'

/** Past this age the findings no longer describe what runs, so the posture is unknown. */
export const FINDINGS_MAX_AGE_MS = 26 * 60 * 60 * 1000

type Row = [string, string, string, number | null, string]
interface FindingsFile {
  version: number
  generatedAt: string
  workloads: [string, string, string, number][]
  rows: Row[]
  /** `findings` are indexes into `rows`, each stored as the difference from the one before. */
  images: { image: [string, string, string, string]; findings: number[] }[]
  titles: Record<string, string>
}

export interface FindingsRead { rated: PromSample[]; noSeverity: PromSample[]; titles: Map<string, string>; generatedAt: string }

/** null = no usable findings: unreadable, of another version, empty, too old or dated ahead. */
export function parseFindingsFile(gz: Buffer, now = Date.now()): FindingsRead | null {
  try {
    const j = JSON.parse(gunzipSync(gz).toString('utf8')) as FindingsFile
    const at = Date.parse(j.generatedAt), age = now - at
    if (j.version !== 1 || !(age >= -5 * 60 * 1000 && age <= FINDINGS_MAX_AGE_MS) || j.workloads.length === 0) return null
    const rated: PromSample[] = [], noSeverity: PromSample[] = []
    for (const [namespace, resource_kind, resource_name, index] of j.workloads) {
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
    return { rated, noSeverity, titles: new Map(Object.entries(j.titles ?? {})), generatedAt: j.generatedAt }
  } catch { return null }
}
