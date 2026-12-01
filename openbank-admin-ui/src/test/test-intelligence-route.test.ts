// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest'
import { mkdtempSync, rmSync, writeFileSync } from 'fs'
import { tmpdir } from 'os'
import path from 'path'
import { createHash } from 'node:crypto'
import { workspaceCase, workspaceReport } from '../../e2e/fixtures/test-intelligence-workspace'
import { TEST_INTELLIGENCE_SNAPSHOT_MAX_BYTES } from '@/lib/evidence/testIntelligenceSnapshot'
vi.mock('server-only', () => ({}))

const dirs: string[] = []
afterEach(() => {
  delete process.env.OPENBANK_TEST_INTELLIGENCE
  delete process.env.PROMETHEUS_URL
  delete process.env.TEMPO_URL
  delete process.env.OPENBANK_TEST_INTELLIGENCE_STALE_AFTER_DAYS
    delete process.env.OPENBANK_EVIDENCE_STORE_URL
    delete process.env.OPENBANK_TEST_INTELLIGENCE_SNAPSHOT_URL
  vi.useRealTimers()
  vi.unstubAllGlobals()
  dirs.splice(0).forEach(dir => rmSync(dir, { recursive: true, force: true }))
})

describe('GET /api/test-intelligence', () => {
  it('serves bounded views with snapshot binding while retaining the full default contract', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-views-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    const report = workspaceReport({ collectedAt: new Date().toISOString() })
    writeFileSync(file, JSON.stringify(report))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    const { GET } = await import('@/app/api/test-intelligence/route')
    const get = (query: string) => GET(new Request(`http://admin.test/api/test-intelligence${query}`))
    const overview = await (await get('?view=overview')).json()
    expect(overview.view).toBe('overview')
    expect(overview).not.toHaveProperty('testCases')
    expect(overview.components[0].cells.unit.state).toBe('passed')
    const list = await (await get(`?view=component&component=${workspaceCase.component}&collectedAt=${encodeURIComponent(report.collectedAt)}`)).json()
    expect(list.tests).toHaveLength(1)
    expect(list.tests[0]).not.toHaveProperty('recentRuns')
    expect(list.tests[0]).not.toHaveProperty('lastRun')
    const detail = await (await get(`?view=case&component=${workspaceCase.component}&fingerprint=${workspaceCase.fingerprint}`)).json()
    expect(detail.testCase).toEqual(workspaceCase)
    expect((await get(`?view=case&component=${workspaceCase.component}&fingerprint=${workspaceCase.fingerprint}&collectedAt=2000-01-01T00:00:00Z`)).status).toBe(409)
    expect((await get('?view=component&component=../invalid')).status).toBe(400)
    expect((await (await get('')).json()).testCases).toEqual([workspaceCase])
  })

  it('projects retained browser verdicts into required controls without Prometheus', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-browser-control-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    const observedAt = new Date().toISOString()
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: observedAt,
      components: [], contracts: [], mutations: [], performance: [], syntheticJourneys: [
        {
          id: 'admin-ui-sso-boundary', title: 'SSO', status: 'active', state: 'unknown',
          executor: 'github-actions', severity: 'ticket', schedule: '13 */2 * * *',
          environment: 'sandbox', covers: [], falsifies: 'break auth', blocker: null,
          ci: {
            state: 'passed', observedAt, detail: '2/2 variants passed',
            run: { id: '123', attempt: 1, branch: 'main', commit: 'abc', workflow: 'Admin UI browser synthetic', url: 'https://example.test/run/123', observedAt },
          },
        },
        {
          id: 'public-edge', title: 'Edge', status: 'active', state: 'unknown',
          executor: 'kubernetes-cronjob', severity: 'page', schedule: '*/5 * * * *',
          environment: 'sandbox', covers: [], falsifies: 'break edge', blocker: null,
        },
      ],
      requiredControls: [
        { id: 'synthetic:admin-ui-sso-boundary', component: null, kind: 'synthetic', state: 'unknown', reason: 'SSO', source: null, observedAt: null },
        { id: 'synthetic:public-edge', component: null, kind: 'synthetic', state: 'unknown', reason: 'Edge', source: null, observedAt: null },
      ],
      clientExperiences: [], history: [], runHistory: [], testCases: [],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0, requiredControls: 2, requiredControlGaps: 2 },
      warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file

    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.syntheticJourneys.map((journey: { state: string }) => journey.state)).toEqual(['passed', 'unknown'])
    expect(body.requiredControls.map((control: { state: string }) => control.state)).toEqual(['passed', 'unknown'])
    expect(body.requiredControls[0].observedAt).toBe(observedAt)
    expect(body.totals.requiredControlGaps).toBe(1)
  })

  it('serves a valid versioned snapshot without changing its evidence states', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-route-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-08-22T00:00:00.000Z',
      components: [{ component: 'openbank-ledger-service', released: true, moneyPath: true, evidence: [], coverage: { state: 'not-run' } }],
      contracts: [], mutations: [], performance: [], syntheticJourneys: [], history: [],
      totals: { components: 1, componentsWithExecutionEvidence: 0, moneyPathComponents: 1, failingEvidence: 0, missingEvidence: 1, staleEvidence: 0 },
      warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.schemaVersion).toBe(1)
    expect(body.components[0].coverage.state).toBe('not-run')
    expect(body.totals.missingEvidence).toBe(1)
    expect(body.performanceHistory).toEqual([])
    expect(body.testImpact).toMatchObject({
      mode: 'shadow', mappingState: 'unknown', selectionState: 'unavailable', declaredByAllRetainedRuns: false,
    })
  })

  it('returns explicit unavailable evidence when the bundle is absent', async () => {
    process.env.OPENBANK_TEST_INTELLIGENCE = '/does/not/exist.json'
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.components).toEqual([])
    expect(body.warnings[0]).toMatch(/not bundled/i)
  })

  it('serves a full retained testcase roster with provenance beyond the shared 2 MiB default', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-published-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    const local = { schemaVersion: 1, collectedAt: new Date().toISOString(), components: [], contracts: [], mutations: [], performance: [], performanceHistory: [], syntheticJourneys: [], clientExperiences: [], history: [], runHistory: [], testCases: [], totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [] }
    writeFileSync(file, JSON.stringify(local))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    const collectedAt = new Date().toISOString()
    const snapshot = {
      ...local, collectedAt,
      testCases: Array.from({ length: 2000 }, (_, index) => ({
        ...workspaceCase, component: 'openbank-ledger-service', fingerprint: `capacity-${index}`, observations: 10,
        recentRuns: Array.from({ length: 10 }, (_, runIndex) => ({ state: 'passed', durationMs: 12, run: { ...workspaceCase.lastRun!, id: String(101 - runIndex), url: `https://github.com/JiRaska/open-bank-oss/actions/runs/${101 - runIndex}`, observedAt: new Date(Date.parse(workspaceCase.lastObservedAt) - runIndex * 60_000).toISOString() } })),
      })),
      components: [{ component: 'openbank-ledger-service', released: true, moneyPath: true, evidence: [], coverage: { state: 'not-run', observedAt: null, source: null, lines: { covered: 0, missed: 0, percentage: null }, branches: { covered: 0, missed: 0, percentage: null } }, testInfrastructure: { declared: [], observed: [] } }],
      totals: { ...local.totals, components: 1, moneyPathComponents: 1, missingEvidence: 1 },
    }
    const bytes = JSON.stringify(snapshot)
    expect(Buffer.byteLength(bytes)).toBeGreaterThan(2 * 1024 * 1024)
    expect(Buffer.byteLength(bytes)).toBeLessThan(TEST_INTELLIGENCE_SNAPSHOT_MAX_BYTES)
    const sha256 = createHash('sha256').update(bytes).digest('hex')
    const sourceSha = 'a'.repeat(40)
    const base = 'https://snapshot.example/admin-ui/test-intelligence'
    const snapshotKey = `snapshots/123-1-${sha256}.json`
    process.env.OPENBANK_TEST_INTELLIGENCE_SNAPSHOT_URL = base
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => String(input).endsWith('/current.json')
      ? Response.json({ schemaVersion: 1, snapshot: snapshotKey, sha256, sourceSha, runId: 123, runAttempt: 1, collectedAt, expiresAt: new Date(Date.now() + 86_400_000).toISOString(), complete: true })
      : new Response(bytes, { status: 200, headers: { 'content-type': 'application/json' } })))

    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()

    expect(body.components.map((item: { component: string }) => item.component)).toEqual(['openbank-ledger-service'])
    expect(body.testCases).toHaveLength(2000)
    const { readTestExplanationSource } = await import('@/lib/evidence/testExplanationSource')
    expect((await readTestExplanationSource())?.testCases).toHaveLength(2000)
    // Overview and AI reuse the already validated immutable source, not another download.
    const overviewResponse = await GET(new Request('http://admin.test/api/test-intelligence?view=overview'))
    const overview = await overviewResponse.json()
    expect(overview).not.toHaveProperty('testCases')
    expect(Buffer.byteLength(JSON.stringify(overview))).toBeLessThan(64 * 1024)
    const unchanged = await GET(new Request('http://admin.test/api/test-intelligence?view=overview', { headers: { 'if-none-match': overviewResponse.headers.get('etag')! } }))
    expect(unchanged.status).toBe(304)
    expect(await unchanged.text()).toBe('')
    expect(fetch).toHaveBeenCalledTimes(2)
    expect(body.evidence).toMatchObject({
      source: 'published-snapshot',
      dataset: { status: 'ready', sourceSha, runId: 123, runAttempt: 1, snapshot: snapshotKey, sha256, collectedAt },
    })
  })

  it('does not disguise a configured published-source outage with the bundled report', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-published-outage-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({ schemaVersion: 1, collectedAt: new Date().toISOString(), components: [{ component: 'openbank-ledger-service' }], contracts: [], mutations: [], performance: [], history: [], totals: { components: 1 }, warnings: [] }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.OPENBANK_TEST_INTELLIGENCE_SNAPSHOT_URL = 'https://outage.example/admin-ui/test-intelligence'
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('network unavailable')))

    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()

    expect(body.components).toEqual([])
    expect(body.evidence).toMatchObject({ source: 'unavailable', dataset: { status: 'unavailable' } })
    expect(body.warnings.join(' ')).toMatch(/published Test Intelligence snapshot unavailable/i)
  })

  it('does not promote an unobserved contract declaration into runtime execution evidence', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-runtime-evidence-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: new Date().toISOString(),
      components: [
        {
          component: 'openbank-alpha-service', released: true, moneyPath: false,
          evidence: [{ kind: 'contract', state: 'unknown', observedAt: null, source: 'pacts/alpha.json', environment: 'ci' }],
          coverage: { state: 'not-run' },
        },
        {
          component: 'openbank-beta-service', released: true, moneyPath: false,
          evidence: [{
            kind: 'unit', state: 'skipped', observedAt: new Date().toISOString(), source: 'junit', environment: 'ci',
            counts: { discovered: 1, executed: 0, passed: 0, failed: 0, skipped: 1, errors: 0 },
          }],
          coverage: { state: 'not-run' },
        },
        {
          component: 'openbank-gamma-service', released: true, moneyPath: false,
          evidence: [{ kind: 'integration', state: 'not-run', observedAt: new Date().toISOString(), source: 'junit', environment: 'ci' }],
          coverage: { state: 'not-run' },
        },
        {
          component: 'openbank-delta-service', released: true, moneyPath: false,
          evidence: [{ kind: 'integration', state: 'blocked', observedAt: new Date().toISOString(), source: 'junit', environment: 'ci' }],
          coverage: { state: 'not-run' },
        },
      ],
      contracts: [], mutations: [], performance: [], syntheticJourneys: [], history: [],
      totals: { components: 4, componentsWithExecutionEvidence: 1, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 3, staleEvidence: 0 },
      warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()

    expect(body.components.map((component: { evidence: Array<{ state: string }> }) => component.evidence[0].state))
      .toEqual(['unknown', 'skipped', 'not-run', 'blocked'])
    expect(body.totals).toMatchObject({
      components: 4, componentsWithExecutionEvidence: 1, missingEvidence: 3,
    })
  })

  it('ages a deployed successful snapshot at request time while preserving failures and recomputing totals', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-runtime-freshness-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    const evidence = (kind: 'unit' | 'integration' | 'trace', state: 'passed' | 'failed', observedAt = '2020-01-01T00:00:00.000Z') => ({
      kind, state, observedAt, source: 'run:v1', environment: 'ci',
    })
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2020-01-01T00:00:00.000Z',
      components: [{
        component: 'openbank-ledger-service', released: true, moneyPath: true,
        evidence: [evidence('unit', 'passed'), evidence('integration', 'failed'), evidence('trace', 'passed', '2999-01-01T00:00:00.000Z')],
        coverage: { state: 'passed', observedAt: '2020-01-01T00:00:00.000Z', source: 'kover', lines: { covered: 1, missed: 0, percentage: 100 }, branches: { covered: 1, missed: 0, percentage: 100 } },
        testInfrastructure: { declared: [], observed: [] },
      }],
      contracts: [{ consumer: 'openbank-ledger-service', provider: 'openbank-balance-service', pactFile: 'ledger-balance.json', state: 'passed', observedAt: '2020-01-01T00:00:00.000Z', interactions: 1 }],
      mutations: [{ component: 'openbank-ledger-service', state: 'passed', observedAt: '2020-01-01T00:00:00.000Z', total: 1, killed: 1, survived: 0, noCoverage: 0, score: 100 }],
      performance: [{ id: 'old-perf', component: 'openbank-ledger-service', state: 'passed', observedAt: '2020-01-01T00:00:00.000Z', source: 'perf.js', thresholds: 1 }],
      syntheticJourneys: [{ id: 'edge', title: 'Edge', status: 'active', state: 'unknown', severity: 'page', schedule: '*/5 * * * *', environment: 'sandbox', covers: [], falsifies: 'Break it', blocker: null, ci: { state: 'passed', observedAt: '2020-01-01T00:00:00.000Z', detail: 'old pass', run: { id: '1', attempt: 1, commit: 'abc', branch: 'main', workflow: 'Synthetic', url: 'https://github.com/JiRaska/open-bank-oss/actions/runs/1' } } }],
      clientExperiences: [{ id: 'openbank-app', title: 'App', surface: 'mobile', platforms: ['android'], evidence: [evidence('unit', 'passed')], rum: { state: 'not-run', policy: 'consent-gated', detail: 'none', observedAt: null }, blocker: null }],
      history: [], runHistory: [], testCases: [],
      totals: { components: 1, componentsWithExecutionEvidence: 1, moneyPathComponents: 1, failingEvidence: 99, missingEvidence: 99, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.OPENBANK_TEST_INTELLIGENCE_STALE_AFTER_DAYS = '1'
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()

    expect(body.components[0].evidence).toEqual(expect.arrayContaining([
      expect.objectContaining({ kind: 'unit', state: 'stale' }),
      expect.objectContaining({ kind: 'integration', state: 'failed' }),
      expect.objectContaining({ kind: 'trace', state: 'unknown' }),
    ]))
    expect(body.components[0].coverage.state).toBe('stale')
    expect(body.contracts[0].state).toBe('stale')
    expect(body.mutations[0].state).toBe('stale')
    expect(body.performance[0].state).toBe('stale')
    expect(body.syntheticJourneys[0].ci.state).toBe('stale')
    expect(body.clientExperiences[0].evidence[0].state).toBe('stale')
    expect(body.totals).toMatchObject({ failingEvidence: 1, missingEvidence: 0, staleEvidence: 1, unknownEvidence: 1, unresolvedEvidence: 1 })
  })

  it('keeps mobile CI separate and attaches consent-gated RUM arrival evidence', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-rum-route-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-08-23T00:00:00.000Z', components: [], contracts: [], mutations: [], performance: [], syntheticJourneys: [], history: [], runHistory: [], testCases: [],
      clientExperiences: [{ id: 'openbank-app', title: 'OpenBank customer app', surface: 'mobile', platforms: ['android', 'ios'], evidence: [], rum: {
        state: 'unknown', policy: 'consent-gated', detail: 'static capability', observedAt: null,
        platforms: [
          { platform: 'android', capability: 'passed', runtime: 'unknown', detail: 'generic arrival is not Android proof' },
          { platform: 'ios', capability: 'passed', runtime: 'unknown', detail: 'generic arrival is not iOS proof' },
        ],
      }, blocker: null }],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.PROMETHEUS_URL = 'http://prometheus.test'
    process.env.TEMPO_URL = 'http://tempo.test'
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const url = new URL(String(input))
      if (url.hostname === 'tempo.test') {
        if (url.pathname === '/api/search') {
          expect(url.searchParams.get('limit')).toBe('1000')
          const service = url.searchParams.get('tags')
          expect(['service.name="openbank-app"', 'service.name="openbank-admin-ui-browser"']).toContain(service)
          return new Response(JSON.stringify({ traces: service === 'service.name="openbank-app"' ? Array.from({ length: 12 }, (_, index) => ({ traceID: `trace-${index}` })) : [] }), { status: 200 })
        }
        if (url.pathname === '/api/v2/search/tag/.os.type/values') {
          return new Response(JSON.stringify({ tagValues: [{ value: 'ios' }, { value: 'linux' }] }), { status: 200 })
        }
        return new Response(JSON.stringify({ batches: [] }), { status: 200 })
      }
      const query = url.searchParams.get('query') ?? ''
      const value = query.includes('STATUS_CODE_ERROR')
        ? '2'
        : query.includes('rum-attribute-audit-manual-')
          ? String(Math.floor(Date.now() / 1000))
          : '1'
      return new Response(JSON.stringify({ status: 'success', data: { result: [{ value: [1, value] }] } }), { status: 200 })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.clientExperiences[0].rum).toMatchObject({
      state: 'passed', policy: 'consent-gated', source: 'tempo', sampledSpansLast7d: 12, errorSpansLast7d: 2,
    })
    expect(body.clientExperiences[0].rum.detail).toContain('12 sampled mobile RUM trace(s)')
    expect(body.clientExperiences[0].rum.audit).toMatchObject({
      state: 'stale',
      lastScheduledAt: new Date(1000).toISOString(),
      lastSuccessfulAt: new Date(1000).toISOString(),
    })
    expect(body.clientExperiences[0].rum.audit.lastManualSuccessfulAt).not.toBeNull()
    expect(body.clientExperiences[0].rum.audit.detail).toContain('manual RUM attribute audit succeeded')
    expect(body.clientExperiences[0].rum.platforms).toEqual([
      expect.objectContaining({ platform: 'android', capability: 'passed', runtime: 'not-run' }),
      expect.objectContaining({ platform: 'ios', capability: 'passed', runtime: 'passed' }),
    ])
    expect(body.clientExperiences[0].rum.backendCorrelations).toEqual({ inspectedTraces: 12, correlatedTraces: 0, backendServices: [], truncated: false })
    expect(body.clientExperiences[0].evidence).toEqual([])
  })

  it('reports a bounded mobile-to-backend trace correlation without promoting it to a test verdict', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-rum-correlation-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-08-26T00:00:00.000Z', components: [], contracts: [], mutations: [], performance: [], syntheticJourneys: [], history: [], runHistory: [], testCases: [],
      clientExperiences: [{ id: 'openbank-app', title: 'OpenBank customer app', surface: 'mobile', platforms: ['android'], evidence: [], rum: { state: 'unknown', policy: 'consent-gated', detail: 'static capability', observedAt: null }, blocker: null }],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.TEMPO_URL = 'http://tempo.test'
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const url = new URL(String(input))
      if (url.pathname === '/api/search') return new Response(JSON.stringify({ traces: [{ traceID: 'mobile-only' }, { traceID: 'mobile-backend' }] }), { status: 200 })
      if (url.pathname.endsWith('/mobile-only')) return new Response(JSON.stringify({ batches: [{ resource: { attributes: [{ key: 'service.name', value: { stringValue: 'openbank-app' } }] } }] }), { status: 200 })
      return new Response(JSON.stringify({ batches: [{ resource: { attributes: [{ key: 'service.name', value: { stringValue: 'openbank-app' } }] } }, { resource: { attributes: [{ key: 'service.name', value: { stringValue: 'openbank-copilot-service' } }] } }] }), { status: 200 })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.clientExperiences[0].rum).toMatchObject({ state: 'passed', backendCorrelations: { inspectedTraces: 2, correlatedTraces: 1, backendServices: ['openbank-copilot-service'], truncated: false } })
  })

  it('starts independent journey and RUM correlation reads without serializing their timeouts', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-runtime-fanout-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: new Date().toISOString(), components: [], contracts: [], mutations: [], performance: [], history: [], runHistory: [], testCases: [],
      syntheticJourneys: [{ id: 'public-edge', title: 'Public edge', status: 'active', state: 'unknown', severity: 'page', schedule: '*/5 * * * *', environment: 'sandbox', covers: [], falsifies: 'Break the edge.', blocker: null }],
      clientExperiences: [
        { id: 'openbank-app', title: 'OpenBank customer app', surface: 'mobile', platforms: ['android'], evidence: [], rum: { state: 'unknown', policy: 'consent-gated', detail: 'static capability', observedAt: null }, blocker: null },
        { id: 'admin-ui', title: 'OpenBank Admin UI', surface: 'web', platforms: ['web'], evidence: [], rum: { state: 'unknown', policy: 'authenticated', detail: 'static capability', observedAt: null }, blocker: null },
      ],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.PROMETHEUS_URL = 'http://prometheus.test'
    process.env.TEMPO_URL = 'http://tempo.test'
    const started: string[] = []
    let openGate!: () => void
    const gate = new Promise<void>(resolve => { openGate = resolve })
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const url = new URL(String(input))
      if (url.pathname === '/api/search') {
        const mobile = url.searchParams.get('tags') === 'service.name="openbank-app"'
        return Response.json({ traces: [{ traceID: mobile ? 'mobile' : 'browser' }] })
      }
      if (url.pathname === '/api/v2/search/tag/.os.type/values') return Response.json({ tagValues: [] })
      if (url.pathname === '/api/traces/mobile' || url.pathname === '/api/traces/browser') {
        started.push(`${url.pathname.endsWith('mobile') ? 'mobile' : 'browser'}-correlation`)
        await gate
        return Response.json({ batches: [] })
      }
      if ((url.searchParams.get('query') ?? '').includes('cronjob="journey-public-edge"')) {
        started.push('journey')
        await gate
      }
      return Response.json({ status: 'success', data: { result: [] } })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const pending = GET(new Request('http://admin.test/api/test-intelligence'))
    try {
      await vi.waitFor(() => {
        expect(started).toEqual(expect.arrayContaining(['journey', 'mobile-correlation', 'browser-correlation']))
      }, { timeout: 250, interval: 5 })
    } finally {
      openGate()
    }
    const body = await (await pending).json()
    expect(body.clientExperiences).toHaveLength(2)
    expect(body.syntheticJourneys[0].state).toBe('not-run')
  })

  it('projects authenticated Admin UI browser RUM and its backend correlation separately from mobile RUM', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-admin-rum-route-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-08-28T00:00:00.000Z', components: [], contracts: [], mutations: [], performance: [], syntheticJourneys: [], history: [], runHistory: [], testCases: [],
      clientExperiences: [{ id: 'admin-ui', title: 'OpenBank Admin UI', surface: 'web', platforms: ['web'], evidence: [], rum: { state: 'unknown', policy: 'authenticated', detail: 'static capability', observedAt: null }, blocker: null }],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.TEMPO_URL = 'http://tempo.test'
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const url = new URL(String(input))
      if (url.pathname === '/api/search') {
        // The browser exporter's own service.name (issue #7536) — distinct from the BFF's
        // "openbank-admin-ui", or this query could never tell inbound proxy traffic apart
        // from a real exported browser span.
        expect(url.searchParams.get('tags')).toBe('service.name="openbank-admin-ui-browser"')
        return new Response(JSON.stringify({ traces: [{ traceID: 'browser-backend' }] }), { status: 200 })
      }
      // The fetched trace carries the BFF's span (a real backend the browser correlated
      // through) alongside a downstream service — neither is the browser's own service.name,
      // so both must surface as backend correlations now that the two identities differ.
      return new Response(JSON.stringify({ batches: [{ resource: { attributes: [{ key: 'service.name', value: { stringValue: 'openbank-admin-ui' } }] } }, { resource: { attributes: [{ key: 'service.name', value: { stringValue: 'openbank-copilot-service' } }] } }] }), { status: 200 })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.clientExperiences[0].rum).toMatchObject({
      state: 'passed', policy: 'authenticated', source: 'tempo', sampledSpansLast7d: 1,
      backendCorrelations: { inspectedTraces: 1, correlatedTraces: 1, backendServices: ['openbank-admin-ui', 'openbank-copilot-service'], truncated: false },
    })
    expect(body.clientExperiences[0].rum.detail).toContain('authenticated Admin UI browser RUM trace')
  })

  it('does not let inbound BFF traffic satisfy browser RUM arrival evidence', async () => {
    // Falsifies #7536: before the fix, both the BFF's own OTel SDK and the browser RUM
    // exporter emitted service.name="openbank-admin-ui", so a Tempo/Prometheus query for
    // "openbank-admin-ui" was satisfied by every proxied request — including the 307 every
    // unauthenticated route answers — regardless of whether a browser ever exported a span.
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-admin-rum-bff-only-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-08-28T00:00:00.000Z', components: [], contracts: [], mutations: [], performance: [], syntheticJourneys: [], history: [], runHistory: [], testCases: [],
      clientExperiences: [{ id: 'admin-ui', title: 'OpenBank Admin UI', surface: 'web', platforms: ['web'], evidence: [], rum: { state: 'unknown', policy: 'authenticated', detail: 'static capability', observedAt: null }, blocker: null }],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.PROMETHEUS_URL = 'http://prometheus.test'
    process.env.TEMPO_URL = 'http://tempo.test'
    const promQueries: string[] = []
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const url = new URL(String(input))
      if (url.hostname === 'tempo.test') {
        if (url.pathname === '/api/search') return new Response(JSON.stringify({ traces: [] }), { status: 200 })
        return new Response(JSON.stringify({ batches: [] }), { status: 200 })
      }
      const query = url.searchParams.get('query') ?? ''
      promQueries.push(query)
      // Simulates only the BFF exporting spans (bare "openbank-admin-ui", no "-browser" suffix)
      // — the shape every unauthenticated request produces via the otel-bootstrap.cjs preload.
      const matchesBffOnly = /service=~?"openbank-admin-ui\.?\*?"/.test(query) && !query.includes('browser')
      return new Response(JSON.stringify({ status: 'success', data: { result: matchesBffOnly ? [{ value: [1, '400'] }] : [] } }), { status: 200 })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.clientExperiences[0].rum).toMatchObject({ state: 'not-run', sampledSpansLast7d: 0 })
    expect(body.clientExperiences[0].rum.detail).toContain('No authenticated Admin UI browser RUM trace')
    // The admin span-counter query must select the browser's distinct identity by EXACT match,
    // never a prefix regex like `openbank-admin-ui.*` — that shape also matches the bare BFF name.
    const adminSpanQueries = promQueries.filter(q => q.includes('traces_spanmetrics_calls_total') && q.includes('admin-ui'))
    expect(adminSpanQueries.length).toBeGreaterThan(0)
    for (const q of adminSpanQueries) {
      expect(q).toContain('service="openbank-admin-ui-browser"')
      expect(q).not.toMatch(/service=~"openbank-admin-ui\.\*"/)
    }
  })

  it('projects each active journey verdict onto the components it covers, and never a planned one', async () => {
    // The fixture's evidence is dated 2026-10-31 and the route ages evidence against the clock
    // (OPENBANK_TEST_INTELLIGENCE_STALE_AFTER_DAYS). Read against the real clock the verdict turns
    // 'stale' a fortnight later and the test fails on a date, not on a defect. Pin the clock to a
    // day after the fixture; only Date is faked, so fetch and timers still run.
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-11-01T00:00:00.000Z'))
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-synthetic-matrix-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    // Relative to now: a fixed date ages past the journey's freshness limit and turns 'stale'.
    const passedAt = new Date(Date.now() - 60_000).toISOString()
    const component = (name: string) => ({ component: name, released: true, moneyPath: false, evidence: [],
      coverage: { state: 'unknown', observedAt: null, source: 'none', environment: 'ci' }, testInfrastructure: { declared: [], observed: [] } })
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-10-31T00:00:00.000Z', contracts: [], mutations: [], performance: [], history: [], runHistory: [], testCases: [], clientExperiences: [],
      components: [component('openbank-fx-service'), component('openbank-admin-ui'), component('openbank-account-service')],
      syntheticJourneys: [
        { id: 'fx-rates-read', title: 'FX', status: 'active', state: 'unknown', severity: 'page', schedule: '*/10 * * * *', environment: 'sandbox', covers: ['openbank-fx-service'], falsifies: 'x', blocker: null },
        { id: 'admin-operator-access', title: 'Operator', status: 'active', state: 'unknown', severity: 'page', executor: 'github-actions', schedule: '13 */2 * * *', environment: 'sandbox', covers: ['openbank-admin-ui'], falsifies: 'x', blocker: null,
          ci: { state: 'passed', observedAt: passedAt } },
        { id: 'sepa-credit-transfer', title: 'SEPA', status: 'planned', state: 'blocked', severity: 'page', schedule: null, environment: 'sandbox', covers: ['openbank-account-service'], falsifies: 'x', blocker: '#4348' },
      ],
      totals: { components: 3, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.PROMETHEUS_URL = 'http://prometheus.test'
    const now = Date.now() / 1000
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const query = new URL(String(input)).searchParams.get('query') ?? ''
      // fx: a Job failed inside the window and none ever succeeded.
      const payload = query.includes('kube_job_status_failed')
        ? { status: 'success', data: { result: [{ value: [now, '1'] }] } }
        : query.includes('kube_cronjob_status_last_schedule_time')
          ? { status: 'success', data: { result: [{ value: [now, String(now)] }] } }
          : { status: 'success', data: { result: [] } }
      return new Response(JSON.stringify(payload), { status: 200 })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    const synthetic = (name: string) => body.components.find((c: { component: string }) => c.component === name)
      .evidence.filter((e: { kind: string }) => e.kind === 'synthetic')
    expect(synthetic('openbank-fx-service')).toEqual([expect.objectContaining({ state: 'failed', source: 'journey:fx-rates-read' })])
    expect(synthetic('openbank-admin-ui')).toEqual([expect.objectContaining({ state: 'passed', source: 'journey:admin-operator-access', observedAt: passedAt })])
    expect(synthetic('openbank-account-service')).toEqual([])
    // The headline totals must count a projected failure, and a k6 row is dated by its run,
    // never by the Prometheus query time (no completed run in this fixture => null).
    expect(body.totals.failingEvidence).toBe(1)
    expect(synthetic('openbank-fx-service')[0].observedAt).toBeNull()
  })

  it('never projects a carried snapshot verdict for a k6 journey with no live observation', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-synthetic-carried-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-10-31T00:00:00.000Z', contracts: [], mutations: [], performance: [], history: [], runHistory: [], testCases: [], clientExperiences: [],
      components: [{ component: 'openbank-fx-service', released: true, moneyPath: false, evidence: [],
        coverage: { state: 'unknown', observedAt: null, source: 'none', environment: 'ci' }, testInfrastructure: { declared: [], observed: [] } }],
      syntheticJourneys: [{ id: 'fx-rates-read', title: 'FX', status: 'active', state: 'passed', severity: 'page', schedule: '*/10 * * * *', environment: 'sandbox', covers: ['openbank-fx-service'], falsifies: 'x', blocker: null }],
      totals: { components: 1, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    delete process.env.PROMETHEUS_URL
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    const rows = body.components[0].evidence.filter((e: { kind: string }) => e.kind === 'synthetic')
    expect(rows).toEqual([expect.objectContaining({ state: 'unknown', observedAt: null, source: 'journey:fx-rates-read' })])
  })

  it('does not treat a retained historical failed Job as a current synthetic failure', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-synthetic-route-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-08-25T00:00:00.000Z', components: [], contracts: [], mutations: [], performance: [], history: [], runHistory: [], testCases: [], clientExperiences: [],
      syntheticJourneys: [{ id: 'public-edge', title: 'Public edge', status: 'active', state: 'unknown', severity: 'page', schedule: '*/5 * * * *', environment: 'sandbox', covers: [], falsifies: 'Break the edge.', blocker: null }],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.PROMETHEUS_URL = 'http://prometheus.test'
    const now = Date.now() / 1000
    const queries: string[] = []
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const query = new URL(String(input)).searchParams.get('query') ?? ''
      queries.push(query)
      const payload = query.includes('kube_job_status_failed')
        ? { status: 'success', data: { result: [{ value: [now, '0'] }] } }
        : query.includes('kube_job_status_completion_time')
        ? { status: 'success', data: { result: [] } }
        : query.includes('kube_cronjob_status_last_successful_time') || query.includes('kube_cronjob_status_last_schedule_time')
          ? { status: 'success', data: { result: [{ value: [now, String(now)] }] } }
          : { status: 'success', data: { result: [] } }
      return new Response(JSON.stringify(payload), { status: 200 })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.syntheticJourneys[0].state).toBe('passed')
    expect(body.syntheticJourneys[0].live.failuresWithinWindow).toBe(0)
    expect(queries.some(query => query.includes('kube_job_status_completion_time'))).toBe(true)
    expect(queries.some(query => query.includes('< 900'))).toBe(true)
    expect(queries.some(query => query.includes('kube_job_status_failed') && query.includes('or vector(0)'))).toBe(true)
    expect(queries.some(query => query.includes('max_over_time(kube_job_status_failed'))).toBe(false)
  })

  it('uses Kubernetes completion time, not the Prometheus scrape time, for recent synthetic runs', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-synthetic-run-history-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-08-25T00:00:00.000Z', components: [], contracts: [], mutations: [], performance: [], history: [], runHistory: [], testCases: [], clientExperiences: [],
      syntheticJourneys: [{ id: 'public-edge', title: 'Public edge', status: 'active', state: 'unknown', severity: 'page', schedule: '*/5 * * * *', environment: 'sandbox', covers: [], falsifies: 'Break the edge.', blocker: null }],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.PROMETHEUS_URL = 'http://prometheus.test'
    const now = Date.now() / 1000
    const completed = Math.floor(now - 120)
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const query = new URL(String(input)).searchParams.get('query') ?? ''
      const payload = query.includes('openbank_evidence_state')
        ? { status: 'success', data: { result: [{ metric: { job_name: 'journey-public-edge-123', openbank_evidence_state: 'passed' }, value: [now, String(completed)] }] } }
        : query.includes('kube_job_status_completion_time')
          ? { status: 'success', data: { result: [] } }
          : { status: 'success', data: { result: [{ value: [now, String(now)] }] } }
      return new Response(JSON.stringify(payload), { status: 200 })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.syntheticJourneys[0].live.recentRuns).toEqual([
      { id: 'journey-public-edge-123', state: 'passed', observedAt: new Date(completed * 1000).toISOString() },
    ])
  })

  it('names a failed recent-runs query instead of rendering it as an empty run history (#7943)', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-synthetic-recent-runs-failure-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-08-25T00:00:00.000Z', components: [], contracts: [], mutations: [], performance: [], history: [], runHistory: [], testCases: [], clientExperiences: [],
      syntheticJourneys: [{ id: 'public-edge', title: 'Public edge', status: 'active', state: 'unknown', severity: 'page', schedule: '*/5 * * * *', environment: 'sandbox', covers: [], falsifies: 'Break the edge.', blocker: null }],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.PROMETHEUS_URL = 'http://prometheus.test'
    const now = Date.now() / 1000
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const query = new URL(String(input)).searchParams.get('query') ?? ''
      // Prometheus is reachable and every other query answers; only the recent-runs query fails.
      if (query.includes('kube_job_status_completion_time')) {
        return new Response('boom', { status: 500 })
      }
      return new Response(JSON.stringify({ status: 'success', data: { result: [{ value: [now, String(now)] }] } }), { status: 200 })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    // An empty list here is ambiguous with "no runs happened yet" — the failure must be named.
    expect(body.syntheticJourneys[0].live.recentRuns).toEqual([])
    expect(body.syntheticJourneys[0].live.recentRunsError).toMatch(/prometheus responded 500/)
  })

  it('projects k6 remote-write performance as bounded supplementary evidence', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-synthetic-performance-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-08-26T00:00:00.000Z', components: [], contracts: [], mutations: [], performance: [], history: [], runHistory: [], testCases: [], clientExperiences: [],
      syntheticJourneys: [{ id: 'public-edge', title: 'Public edge', status: 'active', state: 'unknown', severity: 'page', schedule: '*/5 * * * *', environment: 'sandbox', covers: [], falsifies: 'Break the edge.', blocker: null }],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.PROMETHEUS_URL = 'http://prometheus.test'
    const now = Date.now() / 1000
    const queries: string[] = []
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const query = new URL(String(input)).searchParams.get('query') ?? ''
      queries.push(query)
      const value = query.includes('k6_http_req_duration_p95') ? '1.8348'
        : query.includes('k6_checks_rate') ? '0.997'
          : query.includes('kube_job_status_completion_time') ? undefined : String(now)
      return new Response(JSON.stringify({ status: 'success', data: { result: value === undefined ? [] : [{ value: [now, value] }] } }), { status: 200 })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.syntheticJourneys[0]).toMatchObject({
      state: 'passed',
      live: { performance: { source: 'prometheus', windowSeconds: 900, worstP95Ms: 1834.8, worstCheckPassRatePercent: 99.7 } },
    })
    expect(body.performance).toEqual(expect.arrayContaining([expect.objectContaining({
      id: 'synthetic-public-edge', state: 'passed', source: 'runtime-synthetic:public-edge', thresholds: 0,
      metrics: { p95Ms: 1834.8, errorRatePercent: null, checkPassRatePercent: 99.7, requests: null },
    })]))
    expect(queries.some(query => query.includes('max_over_time(k6_http_req_duration_p95{journey="public-edge"}[900s])'))).toBe(true)
    expect(queries.some(query => query.includes('min_over_time(k6_checks_rate{journey="public-edge"}[900s])'))).toBe(true)
  })

  it('keeps an unavailable k6 metric explicit rather than converting it into performance success', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-synthetic-performance-absent-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-08-26T00:00:00.000Z', components: [], contracts: [], mutations: [], performance: [], history: [], runHistory: [], testCases: [], clientExperiences: [],
      syntheticJourneys: [{ id: 'public-edge', title: 'Public edge', status: 'active', state: 'unknown', severity: 'page', schedule: '*/5 * * * *', environment: 'sandbox', covers: [], falsifies: 'Break the edge.', blocker: null }],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.PROMETHEUS_URL = 'http://prometheus.test'
    const now = Date.now() / 1000
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const query = new URL(String(input)).searchParams.get('query') ?? ''
      const result = query.includes('k6_http_req_duration_p95') || query.includes('k6_checks_rate')
        ? []
        : query.includes('kube_job_status_failed')
          ? [{ value: [now, '0'] }]
          : [{ value: [now, String(now)] }]
      return new Response(JSON.stringify({ status: 'success', data: { result } }), { status: 200 })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.syntheticJourneys[0]).toMatchObject({
      state: 'passed',
      live: { performance: { worstP95Ms: null, worstCheckPassRatePercent: null } },
    })
    expect(body.performance).toEqual([])
  })

  it('shows a first scheduled Job still running as unresolved instead of claiming it was not run', async () => {
    const dir = mkdtempSync(path.join(tmpdir(), 'test-intelligence-synthetic-running-'))
    dirs.push(dir)
    const file = path.join(dir, 'report.json')
    writeFileSync(file, JSON.stringify({
      schemaVersion: 1, collectedAt: '2026-08-25T00:00:00.000Z', components: [], contracts: [], mutations: [], performance: [], history: [], runHistory: [], testCases: [], clientExperiences: [],
      syntheticJourneys: [{ id: 'public-edge', title: 'Public edge', status: 'active', state: 'unknown', severity: 'page', schedule: '*/5 * * * *', environment: 'sandbox', covers: [], falsifies: 'Break the edge.', blocker: null }],
      totals: { components: 0, componentsWithExecutionEvidence: 0, moneyPathComponents: 0, failingEvidence: 0, missingEvidence: 0, staleEvidence: 0 }, warnings: [],
    }))
    process.env.OPENBANK_TEST_INTELLIGENCE = file
    process.env.PROMETHEUS_URL = 'http://prometheus.test'
    const now = Date.now() / 1000
    vi.stubGlobal('fetch', vi.fn(async (input: string | URL) => {
      const query = new URL(String(input)).searchParams.get('query') ?? ''
      const payload = query.includes('kube_job_status_active')
        ? { status: 'success', data: { result: [{ value: [now, '1'] }] } }
        : query.includes('kube_job_status_completion_time')
          ? { status: 'success', data: { result: [] } }
          : { status: 'success', data: { result: [] } }
      return new Response(JSON.stringify(payload), { status: 200 })
    }))
    const { GET } = await import('@/app/api/test-intelligence/route')
    const body = await (await GET(new Request('http://admin.test/api/test-intelligence'))).json()
    expect(body.syntheticJourneys[0]).toMatchObject({ state: 'unknown', live: { activeJobs: 1, lastSuccessfulAt: null } })
  })
})
