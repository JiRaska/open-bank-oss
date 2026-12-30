// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { promises as fs } from 'fs'
import os from 'os'
import path from 'path'
import { createHash } from 'node:crypto'

// /api/security/kpis/metrics — Prometheus text exposition over the same snapshot
// as /api/security/kpis. The invariants that must never blur:
//   * authorized scrapes return HTTP 200, even with no snapshot (scrape target stays up);
//   * unavailable collectors are OMITTED, never emitted as 0 — a 0 would read as
//     "no overdue credentials" and disarm the alerts that consume these series;
//   * every emitted series carries the const team="security" label.

let tmpDir: string

beforeEach(async () => {
  vi.resetModules()
  vi.stubEnv('SECURITY_KPI_SCRAPE_TOKEN', 'test-scrape')
  delete process.env.OPENBANK_EVIDENCE_STORE_URL
  delete process.env.OPENBANK_SECURITY_KPIS_SNAPSHOT_URL
  tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), 'kpis-metrics-'))
})

afterEach(() => {
  delete process.env.OPENBANK_SECURITY_KPIS
  delete process.env.OPENBANK_EVIDENCE_STORE_URL
  delete process.env.OPENBANK_SECURITY_KPIS_SNAPSHOT_URL
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

async function loadGet() {
  const { GET } = await import('@/app/api/security/kpis/metrics/route')
  return () => GET(new Request('https://example.test/api/security/kpis/metrics', {
    headers: { Authorization: 'Bearer test-scrape' },
  }))
}

async function scrape(fileContents: string | null): Promise<{ status: number; body: string; contentType: string }> {
  const file = path.join(tmpDir, 'security-kpis.json')
  if (fileContents === null) {
    process.env.OPENBANK_SECURITY_KPIS = path.join(tmpDir, 'does-not-exist.json')
  } else {
    await fs.writeFile(file, fileContents)
    process.env.OPENBANK_SECURITY_KPIS = file
  }
  const res = await (await loadGet())()
  return { status: res.status, body: await res.text(), contentType: res.headers.get('content-type') ?? '' }
}

const FULL_SNAPSHOT = {
  generatedAt: '2026-09-07T10:52:32.817696+00:00',
  netpol: { available: true, covered: 60, total: 75, coveragePct: 80, gateGreen: true },
  freshness: { available: true, fleetScore: 100, scoredModules: 3, unknownModules: 24 },
  credentials: { available: true, totalSecrets: 168, staticSecrets: 161, withDeadline: 3, overdue: 0, undeclared: 158, overdueFound: false },
  fuzz: { available: true, inScope: 26, tested: 26, coveragePct: 100, totalExercised: 4, excludedCount: 1, run: 'https://example/run/1', runDate: '2026-09-07' },
  threatModels: { available: true, moneyPathTotal: 23, withModel: 23, missing: [], staleCount: 0, oldestDays: 28 },
  mttr: { available: false, reason: 'dependabot alerts API answered 403' },
}

describe('GET /api/security/kpis/metrics', () => {
  it('requires its own scrape credential even with a browser cookie', async () => {
    const { GET } = await import('@/app/api/security/kpis/metrics/route')
    const request = (authorization: string) => new Request('https://example.test/api/security/kpis/metrics', {
      headers: { authorization, cookie: 'session=demo' },
    })
    for (const header of ['', 'Bearer test-denied', 'Bearer wrong']) {
      expect((await GET(request(header))).status).toBe(403)
    }
    vi.stubEnv('SECURITY_KPI_SCRAPE_TOKEN', '')
    expect((await GET(request('Bearer test-scrape'))).status).toBe(403)
  })

  it('scrapes the independently published snapshot using its original timestamp', async () => {
    const collectedAt = new Date(Date.now() - 60_000).toISOString()
    const snapshot = { ...FULL_SNAPSHOT, generatedAt: collectedAt }
    const bytes = JSON.stringify(snapshot)
    const sha256 = createHash('sha256').update(bytes).digest('hex')
    const pointer = {
      schemaVersion: 1, snapshot: `snapshots/125-1-${sha256}.json`, sha256,
      sourceSha: 'c'.repeat(40), runId: 125, runAttempt: 1, collectedAt,
      expiresAt: new Date(Date.now() + 2 * 864e5).toISOString(), complete: true,
    }
    process.env.OPENBANK_EVIDENCE_STORE_URL = 'https://evidence.example/store'
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL | Request) => String(input).endsWith('/current.json')
      ? Response.json(pointer)
      : new Response(bytes, { status: 200 })))

    const res = await (await loadGet())()
    const body = await res.text()
    expect(res.status).toBe(200)
    expect(body).toContain(`openbank_security_kpi_generated_timestamp_seconds{team="security"} ${Math.floor(Date.parse(collectedAt) / 1000)}`)
    expect(body).toContain('openbank_security_kpi_netpol_coverage_pct{team="security"} 80')
  })

  it('exposes every available KPI as a labelled gauge with HELP/TYPE', async () => {
    const { status, body, contentType } = await scrape(JSON.stringify(FULL_SNAPSHOT))
    expect(status).toBe(200)
    expect(contentType).toContain('text/plain')
    expect(contentType).toContain('version=0.0.4')

    for (const [metric, value] of [
      ['openbank_security_kpi_netpol_coverage_pct', 80],
      ['openbank_security_kpi_dependency_freshness_score', 100],
      ['openbank_security_kpi_credentials_overdue', 0],
      ['openbank_security_kpi_credentials_undeclared', 158],
      ['openbank_security_kpi_fuzz_coverage_pct', 100],
      ['openbank_security_kpi_fuzz_tested_operations', 26],
      ['openbank_security_kpi_fuzz_in_scope_operations', 26],
      ['openbank_security_kpi_threat_models_stale', 0],
    ] as const) {
      expect(body).toContain(`# TYPE ${metric} gauge`)
      expect(body).toContain(`${metric}{team="security"} ${value}`)
    }
    // generatedAt converts to whole seconds.
    const ts = Math.floor(Date.parse('2026-09-07T10:52:32.817696+00:00') / 1000)
    expect(body).toContain(`openbank_security_kpi_generated_timestamp_seconds{team="security"} ${ts}`)
  })

  it('omits the dependabot gauge while the MTTR collector is unavailable — never a 0', async () => {
    const { body } = await scrape(JSON.stringify(FULL_SNAPSHOT))
    expect(body).not.toContain('openbank_security_kpi_dependabot_oldest_open_days')
  })

  it('emits the dependabot gauge when MTTR data exists', async () => {
    const snapshot = {
      ...FULL_SNAPSHOT,
      mttr: { available: true, severityScope: 'critical+high', fixedCount: 4, medianFixDays: 3.5, openCount: 2, oldestOpenDays: 21 },
    }
    const { body } = await scrape(JSON.stringify(snapshot))
    expect(body).toContain('openbank_security_kpi_dependabot_oldest_open_days{team="security"} 21')
  })

  it('omits any section whose collector degraded, keeping the rest', async () => {
    const snapshot = {
      ...FULL_SNAPSHOT,
      credentials: { available: false, reason: 'collector output unparsable' },
      freshness: { available: false, reason: 'no scored modules (Maven Central outage?)' },
    }
    const { status, body } = await scrape(JSON.stringify(snapshot))
    expect(status).toBe(200)
    expect(body).not.toContain('openbank_security_kpi_credentials_overdue')
    expect(body).not.toContain('openbank_security_kpi_credentials_undeclared')
    expect(body).not.toContain('openbank_security_kpi_dependency_freshness_score')
    expect(body).toContain('openbank_security_kpi_netpol_coverage_pct')
    expect(body).toContain('openbank_security_kpi_generated_timestamp_seconds')
  })

  it('withholds the whole snapshot when one collector claims malformed evidence', async () => {
    const snapshot = {
      ...FULL_SNAPSHOT,
      netpol: { available: true, coveragePct: 'eighty' },
    }
    const { body } = await scrape(JSON.stringify(snapshot))
    expect(body).not.toContain('openbank_security_kpi_netpol_coverage_pct')
    expect(body).not.toContain('openbank_security_kpi_dependency_freshness_score')
    expect(body).not.toContain('NaN')
  })

  it('absent snapshot file is still HTTP 200 with no series', async () => {
    const { status, body } = await scrape(null)
    expect(status).toBe(200)
    expect(body).not.toContain('openbank_security_kpi_')
  })

  it('corrupt snapshot file is still HTTP 200 with no series', async () => {
    const { status, body } = await scrape('{not json')
    expect(status).toBe(200)
    expect(body).not.toContain('openbank_security_kpi_')
  })

  it('withholds every gauge when the snapshot timestamp is missing or unparseable', async () => {
    const { generatedAt: _omit, ...rest } = FULL_SNAPSHOT
    const { body } = await scrape(JSON.stringify(rest))
    expect(body).not.toContain('openbank_security_kpi_generated_timestamp_seconds')
    expect(body).not.toContain('openbank_security_kpi_netpol_coverage_pct')
    const { body: badTs } = await scrape(JSON.stringify({ ...FULL_SNAPSHOT, generatedAt: 'not-a-date' }))
    expect(badTs).not.toContain('openbank_security_kpi_generated_timestamp_seconds')
  })
})
