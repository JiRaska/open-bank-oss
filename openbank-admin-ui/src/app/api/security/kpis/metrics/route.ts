// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { timingSafeEqual } from 'node:crypto'
import { NextResponse } from 'next/server'
import { promises as fs } from 'fs'
import path from 'path'
import { parseSecurityKpis } from '@/lib/security/kpiContract'
import { securityKpiSnapshotReader } from '@/lib/security/kpiSnapshot'

// ── Security KPIs: Prometheus text exposition of the CI-generated snapshot ───
//
// Same source as the sibling JSON route (../route.ts): the weekly
// security-kpis.json published independently by .github/workflows/security-kpis.yml,
// with the image-baked file retained only when no evidence store is configured.
// This endpoint exists because the console is READ-ONLY for humans — the numbers
// had no path into Prometheus, so no alert and no Grafana panel could see them.
// Scraped via servicemonitor-admin-ui.yaml (observability); alerting rules live
// in prometheus-rules-security-kpis.yaml.
//
// House rules honored here:
//   * ADR-0056 graceful degradation: HTTP 200 for authorized scrapes. A missing/corrupt snapshot
//     or an unavailable collector means the series is OMITTED, never rendered as
//     0 — a 0 would read as "no overdue credentials" and silence the very alert
//     (SecurityKpiSnapshotStale) that exists to catch a dead pipeline. Absence is
//     the honest signal.
//   * No new dependency: the text format is a plain string template.
//   * Every series carries the const label team="security" (Alertmanager routes
//     on it), matching the team label on the PrometheusRule alerts.

export const dynamic = 'force-dynamic'
export const revalidate = 0
export const runtime = 'nodejs'

const TEAM_LABEL = '{team="security"}'

interface Gauge {
  labels?: string
  name: string
  help: string
  value: number
}

function isNum(v: unknown): v is number {
  return typeof v === 'number' && Number.isFinite(v)
}

function snapshotFile(): string {
  return process.env.OPENBANK_SECURITY_KPIS
    ?? path.resolve(process.cwd(), 'security-kpis.json')
}

// Extract the gauges that the snapshot actually supports today. Each collector
// degrades independently (`available: false` + reason), so each mapping checks
// its own section and field — a field that is not a finite number is omitted.
// NOT exported: a route module may export only Next.js' Route export fields
// (webpack fails the build on anything else; Turbopack dev tolerates it, which
// is how #3262/#3611 shipped — gate route-exports enforces this).
function gaugesFromSnapshot(snapshot: ReturnType<typeof parseSecurityKpis>): Gauge[] {
  const kpis = snapshot as unknown as Record<string, unknown>
  const out: Gauge[] = []
  const section = (k: string): Record<string, unknown> | null => {
    const s = kpis[k]
    return s && typeof s === 'object' && (s as Record<string, unknown>).available === true
      ? (s as Record<string, unknown>)
      : null
  }
  const push = (name: string, help: string, sec: Record<string, unknown> | null, field: string) => {
    const v = sec?.[field]
    if (isNum(v)) out.push({ name, help, value: v })
  }

  push('openbank_security_kpi_netpol_coverage_pct',
    'Percentage of in-scope components carrying the generated ingress NetworkPolicy.',
    section('netpol'), 'coveragePct')
  push('openbank_security_kpi_dependency_freshness_score',
    'Fleet dependency-freshness score (0-100) from deps-freshness.py against Maven Central.',
    section('freshness'), 'fleetScore')
  push('openbank_security_kpi_credentials_overdue',
    'Static credentials past their declared rotation deadline.',
    section('credentials'), 'overdue')
  push('openbank_security_kpi_credentials_undeclared',
    'Static credentials with no rotation deadline declared.',
    section('credentials'), 'undeclared')
  push('openbank_security_kpi_fuzz_coverage_pct',
    'Percentage of in-scope API-fuzz operations actually exercised by the latest fleet run.',
    section('fuzz'), 'coveragePct')
  push('openbank_security_kpi_fuzz_tested_operations',
    'In-scope API-fuzz operations exercised by the latest fleet run.',
    section('fuzz'), 'tested')
  push('openbank_security_kpi_fuzz_in_scope_operations',
    'API-fuzz operations in scope for the latest fleet run.',
    section('fuzz'), 'inScope')
  push('openbank_security_kpi_threat_models_stale',
    'Money-path threat models untouched for more than 90 days.',
    section('threatModels'), 'staleCount')
  push('openbank_security_kpi_dependabot_oldest_open_days',
    'Age in days of the oldest open Critical/High Dependabot alert.',
    section('mttr'), 'oldestOpenDays')

  if (snapshot.mttr.available && snapshot.mttr.queue) {
    out.push({
      name: 'openbank_security_kpi_dependabot_queue_total',
      help: 'Total queue findings, including zero when the snapshot has no findings.',
      value: snapshot.mttr.queue.reduce((sum, row) => sum + row.open, 0),
    })
    for (const { domain, severity, ownerState, open, overdue } of snapshot.mttr.queue) {
      const labels = `{team="security",domain="${domain}",severity="${severity}",owner_state="${ownerState}"}`
      out.push(
        { name: 'openbank_security_kpi_dependabot_queue_open', help: 'Open Dependabot alerts by routing domain, severity and assignment state.', value: open, labels },
        { name: 'openbank_security_kpi_dependabot_queue_overdue', help: 'Open Dependabot alerts older than 14 days by routing domain, severity and assignment state.', value: overdue, labels },
      )
    }
  }

  // Staleness anchor for SecurityKpiSnapshotStale: when the weekly publisher stops
  // landing, every gauge above freezes at its last value — only this timestamp
  // still says the snapshot is old.
  const generatedAt = kpis.generatedAt
  if (typeof generatedAt === 'string') {
    const ts = Date.parse(generatedAt)
    if (Number.isFinite(ts)) {
      out.push({
        name: 'openbank_security_kpi_generated_timestamp_seconds',
        help: 'Unix timestamp when the security-kpis.json snapshot was generated by CI.',
        value: Math.floor(ts / 1000),
      })
    }
  }
  return out
}

// The ServiceMonitor has its own credential. A browser session cannot authorize a scrape.
export async function GET(request: Request): Promise<NextResponse> {
  const token = process.env.SECURITY_KPI_SCRAPE_TOKEN
  const supplied = Buffer.from(request.headers.get('authorization') ?? '')
  const expected = Buffer.from(`Bearer ${token}`)
  if (!token || supplied.length !== expected.length || !timingSafeEqual(supplied, expected)) {
    return new NextResponse(null, { status: 403, headers: { 'Cache-Control': 'no-store' } })
  }

  let gauges: Gauge[] = []
  const published = await securityKpiSnapshotReader.read()
  if (published.snapshot) {
    // Keep the generated timestamp from the original CI snapshot so Prometheus can
    // alert on age; a current HTTP scrape does not make old evidence fresh.
    gauges = gaugesFromSnapshot(published.snapshot)
  } else if (published.status === 'disabled') {
    try {
      const raw = await fs.readFile(snapshotFile(), 'utf-8')
      gauges = gaugesFromSnapshot(parseSecurityKpis(JSON.parse(raw)))
    } catch {
      // Absent/corrupt snapshot: still 200, with zero series. Prometheus records the
      // target as up with no samples; SecurityKpiSnapshotStale/absent() semantics
      // surface the gap instead of a scrape error storm.
      gauges = []
    }
  }

  const lines: string[] = []
  for (const name of new Set(gauges.map(gauge => gauge.name))) {
    const samples = gauges.filter(gauge => gauge.name === name)
    lines.push(`# HELP ${name} ${samples[0].help}`)
    lines.push(`# TYPE ${name} gauge`)
    for (const sample of samples) {
      lines.push(`${name}${sample.labels ?? TEAM_LABEL} ${sample.value}`)
    }
  }
  return new NextResponse(lines.join('\n') + '\n', {
    status: 200,
    headers: { 'Cache-Control': 'private, no-store', 'Content-Type': 'text/plain; version=0.0.4; charset=utf-8' },
  })
}
