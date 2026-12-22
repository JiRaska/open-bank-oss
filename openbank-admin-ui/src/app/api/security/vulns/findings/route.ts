// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408 D3: the finding list behind the top-bar count. Gated by vulns:detail here and in
// ROUTE_PREFIXES: which images carry which CVE is reconnaissance material.

import { NextResponse } from 'next/server'
import { promises as fs } from 'fs'
import { parseRemediationMetrics } from '@/lib/security/remediationMetrics'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'
import { readPosture, type AssessedFinding } from '@/lib/security/vulnPostureSource'
import { ZONE_IDS } from '@/lib/security/vulnZones'

export const dynamic = 'force-dynamic'
export const revalidate = 0
export const runtime = 'nodejs'

const MAX_FINDINGS = 2000

/** Over ALL findings, so the tiles do not change when the list is truncated. */
function countImpact(findings: AssessedFinding[]) {
  const c = { act: 0, plan: 0, verify: 0, low: 0, notApplicable: 0 }
  for (const { impact } of findings) {
    if (!impact) continue
    c[impact.priority === null ? 'notApplicable' : (['act', 'plan', 'verify', 'low'] as const)[impact.priority - 1]] += 1
  }
  return c
}

async function remediationMetrics() {
  try {
    return parseRemediationMetrics(await fs.readFile('/config/infra-vulns/remediation-metrics.json', 'utf8'))
  } catch {
    return null
  }
}

export async function GET() {
  if (!hasPermission((await auth())?.user?.roles ?? [], 'vulns:detail')) return NextResponse.json({ error: 'forbidden' }, { status: 403 })
  const [{ summary, findings, impactAt, zones, protection, digestCoverage, exactScanCoverage }, remediation] = await Promise.all([readPosture(), remediationMetrics()])
  return NextResponse.json(
    {
      summary, findings: findings.slice(0, MAX_FINDINGS), truncated: findings.length > MAX_FINDINGS,
      impactAt, impactCounts: impactAt ? countImpact(findings) : null, zones, protection, digestCoverage, exactScanCoverage, remediation,
      actByZone: impactAt ? Object.fromEntries([...ZONE_IDS, 'unplaced' as const].map(z => [z, findings.filter(f => f.impact?.priority === 1 && f.zones.includes(z)).length])) : null,
    },
    { headers: { 'Cache-Control': 'no-store' } },
  )
}
