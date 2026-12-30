// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0234 — the identity-aware edge gate.
//
// This route is not called by a browser: nginx calls it as an `auth_request`
// sub-request and reads ONLY the status code. That makes the status contract the
// entire security boundary, and it fails in a direction no page test would
// notice — nginx maps anything that is not 2xx/401/403 to a 500, so a redirect
// or a thrown error turns "deny" into "the dashboard is down", and a stray 200
// on an unknown tool turns the allow-list into a pass-through.
//
// The file-level assertions at the bottom exist because the two halves of the
// boundary live in different repos-worth of file types: the Ingress hard-codes
// `?tool=` and the route owns the allow-list keyed by it. Nothing else compares
// them, so a path added to one and not the other would only be discovered by
// trying it.

import { existsSync, readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { NextRequest } from 'next/server'
import { parseAllDocuments } from 'yaml'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', () => ({ auth: vi.fn() }))

import { auth } from '@/auth'
import { PERMISSIONS } from '@/lib/auth/roles'

async function route() {
  return import('@/app/api/gate/route')
}

const req = (qs: string) => new NextRequest(`http://localhost/api/gate${qs}`)

const session = (roles: string[], error?: string) =>
  ({ user: { accessToken: 't', roles, error } }) as never

describe('GET /api/gate — nginx auth_request contract', () => {
  beforeEach(() => vi.resetModules())
  afterEach(() => vi.restoreAllMocks())

  it('204s an operator for a known tool', async () => {
    vi.mocked(auth).mockResolvedValue(session(['ROLE_OPERATOR']))
    const res = await (await route()).GET(req('?tool=grafana'))
    expect(res.status).toBe(204)
    // A body on a 204 is a protocol error, and nginx would be reading it for nothing.
    expect(await res.text()).toBe('')
  })

  it('204s an admin for a known tool', async () => {
    vi.mocked(auth).mockResolvedValue(session(['ROLE_ADMIN']))
    expect((await (await route()).GET(req('?tool=grafana'))).status).toBe(204)
  })

  it('401s with no session', async () => {
    vi.mocked(auth).mockResolvedValue(null as never)
    expect((await (await route()).GET(req('?tool=grafana'))).status).toBe(401)
  })

  it('401s when the Keycloak refresh has failed', async () => {
    vi.mocked(auth).mockResolvedValue(session(['ROLE_ADMIN'], 'RefreshAccessTokenError'))
    expect((await (await route()).GET(req('?tool=grafana'))).status).toBe(401)
  })

  it('401s — not 500 — when the session decode throws', async () => {
    // Fail CLOSED. A thrown session must not become an nginx 500 that reads as
    // "the tool is broken", and must never fall through to an allow.
    vi.mocked(auth).mockRejectedValue(new Error('jwt decrypt failed'))
    expect((await (await route()).GET(req('?tool=grafana'))).status).toBe(401)
  })

  it('403s an authenticated user without the permission', async () => {
    vi.mocked(auth).mockResolvedValue(session(['ROLE_VIEWER']))
    expect((await (await route()).GET(req('?tool=grafana'))).status).toBe(403)
  })

  it('403s the public demo account on alertmanager despite ROLE_ADMIN', async () => {
    // Alertmanager has no role model: its UI is its API, so anything that can load
    // the page can silence or expire alerts platform-wide. There is no read-only
    // Alertmanager to offer a public account, so it is denied outright.
    vi.mocked(auth).mockResolvedValue(session(['ROLE_ADMIN', 'ROLE_OPERATOR', 'ROLE_DEMO']))
    expect((await (await route()).GET(req('?tool=alertmanager'))).status).toBe(403)
  })

  it.each(['grafana', 'pyrra'])(
    'still ADMITS the demo account to %s — a greyed-out console is the worse outcome',
    async tool => {
      // Deliberate: the demo exists so a visitor sees a working platform. It is held
      // to least privilege INSIDE each tool instead — Grafana pins ROLE_DEMO to
      // Viewer (no Explore). Pyrra stays reachable; its PrometheusService bodies
      // are inspected for ROLE_DEMO.
      // If this ever flips to 403, the demo silently starts looking broken.
      vi.mocked(auth).mockResolvedValue(session(['ROLE_ADMIN', 'ROLE_OPERATOR', 'ROLE_DEMO']))
      expect((await (await route()).GET(req(`?tool=${tool}`))).status).toBe(204)
    },
  )

  it('403s the demo account on Grafana security dashboards when nginx forwards the original URI', async () => {
    vi.mocked(auth).mockResolvedValue(session(['ROLE_VIEWER', 'ROLE_DEMO']))
    const denied = new NextRequest('http://localhost/api/gate?tool=grafana', {
      headers: { 'x-original-uri': '/tools/grafana/d/openbank-security-kpis' },
    })
    expect((await (await route()).GET(denied)).status).toBe(403)
    const allowed = new NextRequest('http://localhost/api/gate?tool=grafana', {
      headers: { 'x-original-uri': '/tools/grafana/d/openbank-slo' },
    })
    expect((await (await route()).GET(allowed)).status).toBe(204)
  })

  it('403s an unknown tool even for an admin', async () => {
    // The allow-list is what makes an Ingress path added without a gate entry
    // fail closed. If this ever returns 204 the allow-list is decorative.
    vi.mocked(auth).mockResolvedValue(session(['ROLE_ADMIN']))
    expect((await (await route()).GET(req('?tool=glitchtip'))).status).toBe(403)
    expect((await (await route()).GET(req('?tool='))).status).toBe(403)
    expect((await (await route()).GET(req(''))).status).toBe(403)
  })

  it('never answers with a status nginx would map to 500', async () => {
    // nginx auth_request accepts 2xx, propagates 401/403, and turns EVERYTHING
    // else — including a 302 to the login page — into a 500.
    const cases: [string, string[] | null][] = [
      ['?tool=grafana', ['ROLE_ADMIN']],
      ['?tool=grafana', ['ROLE_VIEWER']],
      ['?tool=grafana', null],
      ['?tool=nope', ['ROLE_ADMIN']],
      ['', null],
    ]
    for (const [qs, roles] of cases) {
      vi.mocked(auth).mockResolvedValue(roles ? session(roles) : (null as never))
      const res = await (await route()).GET(req(qs))
      expect([204, 401, 403], `${qs} / ${roles}`).toContain(res.status)
      expect(res.headers.get('location'), `${qs} must not redirect`).toBeNull()
    }
  })
})

// ADR-0324 Phase 2 — the same gate, answered in Envoy Gateway's ext_authz contract.
// Envoy appends the original request path to the SecurityPolicy's `extAuth.http.path`
// (`/api/gate/<tool>`), treats ONLY a 200 as allow, and forwards a denial's status and
// headers to the browser verbatim. So: 200 / 302-to-login / 403, never 204.
async function envoyRoute() {
  return import('@/app/api/gate/[tool]/[[...uri]]/route')
}
const envoyReq = (path: string, method = 'GET', body?: string) =>
  new NextRequest(`http://admin.open-bank.tech${path}`, body ? { method, body } : { method })
const ctx = (tool: string) => ({ params: Promise.resolve({ tool }) })

describe('/api/gate/<tool>/<uri> — Envoy ext_authz contract', () => {
  beforeEach(() => vi.resetModules())
  afterEach(() => vi.restoreAllMocks())

  it('answers 200, not 204, for an entitled operator', async () => {
    // Envoy's HTTP ext_authz treats every status but 200 as a DENIAL and relays it to
    // the client: a 204 here reached the browser as an empty 204 and the tool was never
    // called (measured against envoy v1.39.1, the proxy Envoy Gateway v1.9.1 pins).
    vi.mocked(auth).mockResolvedValue(session(['ROLE_OPERATOR']))
    const res = await (await envoyRoute()).GET(envoyReq('/api/gate/grafana/tools/grafana/d/x'), ctx('grafana'))
    expect(res.status).toBe(200)
    expect(res.headers.get('location')).toBeNull()
  })

  it('302s an unauthenticated request to login, carrying the deep link', async () => {
    // The auth-signin equivalent: Envoy relays this Location to the browser.
    vi.mocked(auth).mockResolvedValue(null as never)
    const res = await (await envoyRoute()).GET(
      envoyReq('/api/gate/grafana/tools/grafana/d/abc?orgId=1&from=now-1h'), ctx('grafana'))
    expect(res.status).toBe(302)
    expect(res.headers.get('location')).toBe(
      '/auth/login?callbackUrl=' + encodeURIComponent('/tools/grafana/d/abc?orgId=1&from=now-1h'))
    expect(res.headers.get('cache-control')).toBe('no-store')
  })

  it('302s when the Keycloak refresh failed or the session decode throws — fail closed', async () => {
    vi.mocked(auth).mockResolvedValue(session(['ROLE_ADMIN'], 'RefreshAccessTokenError'))
    expect((await (await envoyRoute()).GET(envoyReq('/api/gate/grafana/tools/grafana/'), ctx('grafana'))).status).toBe(302)
    vi.mocked(auth).mockRejectedValue(new Error('jwt decrypt failed'))
    expect((await (await envoyRoute()).GET(envoyReq('/api/gate/grafana/tools/grafana/'), ctx('grafana'))).status).toBe(302)
  })

  it.each([
    ['another tool', '/api/gate/grafana/tools/alertmanager/'],
    ['the console', '/api/gate/grafana/dashboard'],
    ['a protocol-relative URL', '/api/gate/grafana//evil.example/x'],
    ['a prefix look-alike', '/api/gate/grafana/tools/grafanax'],
  ])('never turns the deep link into a redirect to %s', async (_, path) => {
    // The URI arrives from the browser; it may only send the operator back to the tool
    // the policy named.
    vi.mocked(auth).mockResolvedValue(null as never)
    const res = await (await envoyRoute()).GET(envoyReq(path), ctx('grafana'))
    expect(res.status).toBe(302)
    expect(res.headers.get('location')).toBe('/auth/login')
  })

  it('403s the demo account on Grafana security KPI and SOC dashboards, and still admits other boards', async () => {
    vi.mocked(auth).mockResolvedValue(session(['ROLE_VIEWER', 'ROLE_DEMO']))
    const envoy = await envoyRoute()
    expect((await envoy.GET(envoyReq('/api/gate/grafana/tools/grafana/'), ctx('grafana'))).status).toBe(200)
    expect((await envoy.GET(envoyReq('/api/gate/grafana/tools/grafana/d/openbank-slo'), ctx('grafana'))).status).toBe(200)
    expect((await envoy.GET(envoyReq('/api/gate/grafana/tools/grafana/d/openbank-security-kpis'), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq('/api/gate/grafana/tools/grafana/d-solo/openbank-soc'), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/api/dashboards/uid/openbank-security-kpis'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/d/%6Fpenbank-security-kpis'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/d/openbank-security-kpis%00'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/d/openbank-security-kpis%20'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/d/openbank-security-kpis;x'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/d/openbank-security-kpis%3Bx'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/d/%256Fpenbank-security-kpis'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/d/%25252525256Fpenbank-security-kpis'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/api/dashboards/uid/%6Fpenbank-security-kpis'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/%61lerting/list'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/apis/dashboard.grafana.app/v1beta1/namespaces/default/%64ashboards'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/api/datasources/proxy/3/api/search?tags=service.name%3Dopenbank-app'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/api/datasources/proxy/3/api/traces/abc'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/api/datasources/proxy/3/querier/api/traces/abc'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/api/dashboard/snapshots'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/public-dashboards/tok123'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/api/public/dashboards/tok123'),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/public/dashboards/tok123/panels/1/query', 'POST', ''),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(
      envoyReq('/api/gate/grafana/tools/grafana/d/openbank-security-kpis-evil'),
      ctx('grafana'),
    )).status).toBe(200)
    vi.mocked(auth).mockResolvedValue(session(['ROLE_OPERATOR']))
    expect((await envoy.GET(envoyReq('/api/gate/grafana/tools/grafana/d/openbank-security-kpis'), ctx('grafana'))).status).toBe(200)
  })

  it('403s the demo account when Grafana query APIs ask for security KPI or SOC series', async () => {
    vi.mocked(auth).mockResolvedValue(session(['ROLE_VIEWER', 'ROLE_DEMO']))
    const envoy = await envoyRoute()
    const sloQuery = JSON.stringify({
      queries: [{ expr: 'sum(rate(http_server_requests_seconds_count[5m]))', datasource: { uid: 'prometheus' } }],
    })
    const kpiQuery = JSON.stringify({
      queries: [{ expr: 'openbank_security_kpi_dependabot_queue_total', datasource: { uid: 'prometheus' } }],
    })
    const ageQuery = JSON.stringify({
      queries: [{ expr: 'time() - max(openbank_security_kpi_generated_timestamp_seconds)', datasource: { uid: 'prometheus' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', sloQuery),
      ctx('grafana'),
    )).status).toBe(200)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', ageQuery),
      ctx('grafana'),
    )).status).toBe(200)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', kpiQuery),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/%64s/query', 'POST', ''),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/%61pi/ds/query', 'POST', ''),
      ctx('grafana'),
    )).status).toBe(403)
    const escapedKpiQuery = '{"queries":[{"expr":"openbank_security_kpi_\\u006eetpol_coverage_pct"}]}'
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', escapedKpiQuery),
      ctx('grafana'),
    )).status).toBe(403)
    const teamQuery = JSON.stringify({
      queries: [{ expr: '{team="security"}', datasource: { uid: 'prometheus' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', teamQuery),
      ctx('grafana'),
    )).status).toBe(403)
    const nameRegexQuery = JSON.stringify({
      queries: [{ expr: '{__name__=~".+_netpol_coverage_pct"}', datasource: { uid: 'prometheus' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', nameRegexQuery),
      ctx('grafana'),
    )).status).toBe(403)
    const falcoRegexQuery = JSON.stringify({
      queries: [{ expr: '{namespace=~"falco"}', datasource: { uid: 'loki' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', falcoRegexQuery),
      ctx('grafana'),
    )).status).toBe(403)
    const kyvernoQuery = JSON.stringify({
      queries: [{ expr: 'sum(rate(kyverno_admission_requests_total[5m]))', datasource: { uid: 'prometheus' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', kyvernoQuery),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/query?query=openbank_security_kpi_netpol_coverage_pct',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/apis/dashboard.grafana.app/v1beta1/namespaces/default/dashboards/openbank-soc',
    ), ctx('grafana'))).status).toBe(403)
    const securityPrefixQuery = JSON.stringify({
      queries: [{ expr: '{__name__=~"openbank_security_.*"}', datasource: { uid: 'prometheus' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', securityPrefixQuery),
      ctx('grafana'),
    )).status).toBe(403)
    const auditPrefixQuery = JSON.stringify({
      queries: [{ expr: '{__name__=~"openbank_audit_.*"}', datasource: { uid: 'prometheus' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', auditPrefixQuery),
      ctx('grafana'),
    )).status).toBe(403)
    const cnpgNameQuery = JSON.stringify({
      queries: [{ expr: '{__name__=~"cnpg_.+"}', datasource: { uid: 'prometheus' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', cnpgNameQuery),
      ctx('grafana'),
    )).status).toBe(403)
    const tempoQuery = JSON.stringify({
      queries: [{
        queryType: 'traceql',
        query: '{ resource.service.name="openbank-app" }',
        datasource: { type: 'tempo', uid: 'tempo' },
      }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', tempoQuery),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/tempo/api/search?q=%7B%7D',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/apis/dashboard.grafana.app/v1beta1/namespaces/default/dashboards',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/dashboards/id/12',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/d/openbank-rum',
    ), ctx('grafana'))).status).toBe(200)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/apis/dashboard.grafana.app/v0alpha1/namespaces/default/search?query=*',
    ), ctx('grafana'))).status).toBe(200)
    vi.mocked(auth).mockResolvedValue(session(['ROLE_OPERATOR']))
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', kpiQuery),
      ctx('grafana'),
    )).status).toBe(200)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', tempoQuery),
      ctx('grafana'),
    )).status).toBe(200)
  })

  it('403s the demo account on remaining Grafana selector bypasses and Pyrra PromQL', async () => {
    vi.mocked(auth).mockResolvedValue(session(['ROLE_VIEWER', 'ROLE_DEMO']))
    const envoy = await envoyRoute()
    const teamRegexQuery = JSON.stringify({
      queries: [{ expr: '{team=~"sec.*"}', datasource: { uid: 'prometheus' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', teamRegexQuery),
      ctx('grafana'),
    )).status).toBe(403)
    const jobOnlyQuery = JSON.stringify({
      queries: [{ expr: '{job="observability/openbank-services"}', datasource: { uid: 'prometheus' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', jobOnlyQuery),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/query?query=%7Bjob%3D%22observability%2Fopenbank-services%22%7D',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/loki/loki/api/v1/query_range?query=%7Bnamespace%3D%22pension%22%7D',
    ), ctx('grafana'))).status).toBe(200)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/query?query=sum%20by%20(pod)%20(jvm_memory_used_bytes%7Bnamespace%3D%22pension%22%7D)',
    ), ctx('grafana'))).status).toBe(200)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/loki/loki/api/v1/query_range?query=%7Bnamespace%3D%22falco%22%7D',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/2/loki/api/v1/query_range?query=%7Bnamespace%3D%22pension%22%7D',
    ), ctx('grafana'))).status).toBe(200)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/label/__name__/values',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/metadata',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/labels',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/1/api/v1/metadata',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/status/tsdb',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/1/api/v1/status/tsdb',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/targets',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/targets/metadata',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/metadataX/%252e%252e/metadata',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/uid/prometheus/resources/api/v1/metadataX/%252e%252e/metadata',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/metadataX/%25252525252E%25252525252E/metadata',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/uid/prometheus/resources/api/v1/metadata',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/uid/prometheus/resources/api/v1/labels',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/uid/prometheus/resources/api/v1/label/__name__/values',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/uid/prometheus/resources/api/v1/status/tsdb',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/uid/prometheus/resources/api/v1/targets/metadata',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/uid/prometheus/resources/api/v1/label/cluster/values',
    ), ctx('grafana'))).status).toBe(200)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/apis/prometheus.datasource.grafana.app/v0alpha1/namespaces/default/datasources/prometheus/resources/api/v1/metadata',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/uid/loki/resources/loki/api/v1/query_range?query=%7Bnamespace%3D%22pension%22%7D',
    ), ctx('grafana'))).status).toBe(200)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/uid/tempo/resources/api/search',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/datasources/uid/prometheus/resources/api/v1/query', 'POST', ''),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/label/cluster/values',
    ), ctx('grafana'))).status).toBe(200)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/query_exemplars?query=up',
    ), ctx('grafana'))).status).toBe(200)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/query_exemplars?query=openbank_security_kpi_netpol_coverage_pct',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/query?query=%7Bnamespace%3D%22audit%22%7D&note=%2Floki%2Fapi%2F',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/query?query=' +
        encodeURIComponent('count(ALERTS{alertstate="firing",alertname!~"Security.*|AuditChain.*|Falco.*|Kyverno.*"}) or vector(0)'),
    ), ctx('grafana'))).status).toBe(200)
    const lokiPadQuery = JSON.stringify({
      queries: [{
        expr: '{namespace="observability",job="observability/openbank-services"}',
        legendFormat: '/loki/api/',
        datasource: { uid: 'prometheus' },
      }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', lokiPadQuery),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/query', 'POST', ''),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/query?query=%7Bnamespace%3D%22audit%22%7D&note=%7C',
    ), ctx('grafana'))).status).toBe(403)
    const legendPathPad = JSON.stringify({
      queries: [{
        expr: '{namespace="audit"}',
        legendFormat: '/tools/grafana/api/datasources/proxy/uid/loki/',
        datasource: { uid: 'prometheus' },
      }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', legendPathPad),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', JSON.stringify({
        queries: [{ expr: '{namespace="pension"}', datasource: { uid: 'loki' } }],
      })),
      ctx('grafana'),
    )).status).toBe(200)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', JSON.stringify({
        queries: [{ expr: '{namespace="audit"}', datasource: { uid: 'loki' } }],
      })),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', JSON.stringify({
        queries: [{ expr: '{namespace="observability"} | json', datasource: { uid: 'loki' } }],
      })),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', JSON.stringify({
        queries: [{ expr: '{namespace="pension"}', datasource: 'loki' }],
      })),
      ctx('grafana'),
    )).status).toBe(200)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', JSON.stringify({
        datasource: { uid: 'loki', type: 'loki' },
        queries: [{ expr: '{namespace="pension"}' }],
      })),
      ctx('grafana'),
    )).status).toBe(200)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', JSON.stringify({
        datasource: { uid: 'prometheus' },
        queries: [{ expr: '{namespace="audit"}' }],
      })),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/query?query=' +
        encodeURIComponent(encodeURIComponent('{namespace="audit"}')),
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/loki/loki/api/v1/query_range?query=' +
        encodeURIComponent(encodeURIComponent('{namespace="pension"}')),
    ), ctx('grafana'))).status).toBe(200)
    const daemonsetRegexQuery = JSON.stringify({
      queries: [{ expr: 'kube_daemonset_status_number_ready{daemonset=~"fal.+"}', datasource: { uid: 'prometheus' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', daemonsetRegexQuery),
      ctx('grafana'),
    )).status).toBe(403)
    const falcoRegexQuery = JSON.stringify({
      queries: [{ expr: '{namespace=~"fal.+"}', datasource: { uid: 'loki' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', falcoRegexQuery),
      ctx('grafana'),
    )).status).toBe(403)
    const falcoJobQuery = JSON.stringify({
      queries: [{ expr: '{job="falco"}', datasource: { uid: 'loki' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', falcoJobQuery),
      ctx('grafana'),
    )).status).toBe(403)
    const lokiBoardQuery = JSON.stringify({
      queries: [{
        expr: '{namespace="pension"} |~ "(?i)error|exception"',
        legendFormat: '{{pod}}',
        datasource: { uid: 'loki' },
      }],
    })
    const pensionHeapQuery = JSON.stringify({
      queries: [{
        expr: 'sum by (pod) (jvm_memory_used_bytes{namespace="pension",area="heap"})',
        legendFormat: '{{pod}}',
        datasource: { uid: 'prometheus' },
      }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', pensionHeapQuery),
      ctx('grafana'),
    )).status).toBe(200)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', lokiBoardQuery),
      ctx('grafana'),
    )).status).toBe(200)
    const pyrraPath = '/api/gate/pyrra/tools/pyrra/prometheus.v1.PrometheusService/Query'
    expect((await envoy.POST(
      envoyReq(pyrraPath, 'POST', JSON.stringify({ query: 'openbank_security_kpi_netpol_coverage_pct' })),
      ctx('pyrra'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq(pyrraPath, 'POST', JSON.stringify({ query: 'sum(rate(http_server_requests_seconds_count[5m]))' })),
      ctx('pyrra'),
    )).status).toBe(200)
    expect((await envoy.POST(envoyReq(pyrraPath, 'POST', ''), ctx('pyrra'))).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/pyrra/tools/pyrra/prometheus.v1.PrometheusService/QueryRange', 'POST', JSON.stringify({ query: '{job="observability/openbank-services"}' })),
      ctx('pyrra'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/pyrra/tools/pyrra/prometheus.v1.prometheusservice/Query', 'POST', JSON.stringify({ query: 'openbank_audit_chain_intact' })),
      ctx('pyrra'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/pyrra/tools/pyrra/prometheus.v1.Prometheus%53ervice/Query', 'POST', JSON.stringify({ query: 'openbank_audit_chain_intact' })),
      ctx('pyrra'),
    )).status).toBe(403)
    const falcoPipeline = JSON.stringify({
      queries: [{ expr: '{pod!~"nomatch"} | json', datasource: { uid: 'loki' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', falcoPipeline),
      ctx('grafana'),
    )).status).toBe(403)
    const kyvernoLogs = JSON.stringify({
      queries: [{ expr: '{namespace="kyverno"} | json', datasource: { uid: 'loki' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', kyvernoLogs),
      ctx('grafana'),
    )).status).toBe(403)
    const backtickNs = JSON.stringify({
      queries: [{ expr: '{namespace=~`.*`} | json', datasource: { uid: 'loki' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', backtickNs),
      ctx('grafana'),
    )).status).toBe(403)
    const alertsFiring = JSON.stringify({
      queries: [{ expr: 'ALERTS{alertstate="firing"}', datasource: { uid: 'prometheus' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', alertsFiring),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq(pyrraPath, 'POST', JSON.stringify({ query: 'ALERTS{alertstate="firing"}' })),
      ctx('pyrra'),
    )).status).toBe(403)
    const nocAlerts = JSON.stringify({
      queries: [{
        expr: 'ALERTS{alertstate="firing",alertname!~"Security.*|AuditChain.*|Falco.*|Kyverno.*"}',
        datasource: { uid: 'prometheus' },
      }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', nocAlerts),
      ctx('grafana'),
    )).status).toBe(200)
    const alertsUnion = JSON.stringify({
      queries: [{
        expr: 'ALERTS{alertstate="firing"} or ALERTS{alertstate="firing",alertname!~"Security.*|AuditChain.*|Falco.*|Kyverno.*"}',
        datasource: { uid: 'prometheus' },
      }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', alertsUnion),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq(pyrraPath, 'POST', JSON.stringify({
        query: 'ALERTS{alertstate="firing"} or ALERTS{alertstate="firing",alertname!~"Security.*|AuditChain.*|Falco.*|Kyverno.*"}',
      })),
      ctx('pyrra'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', JSON.stringify({
        queries: [{
          expr: 'ALERTS{alertstate=~\'firing|alertname!~"Security.*|AuditChain.*|Falco.*|Kyverno.*"\'}',
          datasource: { uid: 'prometheus' },
        }],
      })),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', JSON.stringify({
        queries: [{
          expr: 'ALERTS{alertname=~\'.*|alertname!~"Security.*|AuditChain.*|Falco.*|Kyverno.*"\'}',
          datasource: { uid: 'prometheus' },
        }],
      })),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq(pyrraPath, 'POST', JSON.stringify({
        query: 'ALERTS{alertstate=~\'firing|alertname!~"Security.*|AuditChain.*|Falco.*|Kyverno.*"\'}',
      })),
      ctx('pyrra'),
    )).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/alerting/list',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/api/datasources/proxy/uid/prometheus/api/v1/alerts',
    ), ctx('grafana'))).status).toBe(403)
    expect((await envoy.GET(envoyReq(
      '/api/gate/grafana/tools/grafana/d/openbank-noc',
    ), ctx('grafana'))).status).toBe(200)
    const rumServiceQuery = JSON.stringify({
      queries: [{
        expr: 'sum by (span_name) (rate(traces_spanmetrics_calls_total{service=~"$app.*"}[5m]))',
        legendFormat: '{{span_name}}',
        datasource: { uid: 'prometheus' },
      }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', rumServiceQuery),
      ctx('grafana'),
    )).status).toBe(200)
    const filenameCatchAll = JSON.stringify({
      queries: [{ expr: '{filename=~".+"} | json', datasource: { uid: 'loki' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', filenameCatchAll),
      ctx('grafana'),
    )).status).toBe(403)
    const kyvernoAppLogs = JSON.stringify({
      queries: [{ expr: '{app="kyverno"} | json', datasource: { uid: 'loki' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', kyvernoAppLogs),
      ctx('grafana'),
    )).status).toBe(403)
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', ''),
      ctx('grafana'),
    )).status).toBe(403)
    const falcoCatchAll = JSON.stringify({
      queries: [{ expr: '{namespace!="kube-system"}', datasource: { uid: 'loki' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', falcoCatchAll),
      ctx('grafana'),
    )).status).toBe(403)
    const allowedNsRegex = JSON.stringify({
      queries: [{ expr: '{namespace=~"sanctions|aml|kyc", level=~"(?i)(warn|warning|error)"}', datasource: { uid: 'loki' } }],
    })
    expect((await envoy.POST(
      envoyReq('/api/gate/grafana/tools/grafana/api/ds/query', 'POST', allowedNsRegex),
      ctx('grafana'),
    )).status).toBe(200)
    expect((await envoy.GET(envoyReq('/api/gate/pyrra/tools/pyrra/'), ctx('pyrra'))).status).toBe(200)
    vi.mocked(auth).mockResolvedValue(session(['ROLE_OPERATOR']))
    expect((await envoy.POST(
      envoyReq(pyrraPath, 'POST', JSON.stringify({ query: 'openbank_security_kpi_netpol_coverage_pct' })),
      ctx('pyrra'),
    )).status).toBe(200)
  })

  it('403s the demo account on alertmanager and an unknown tool — never a login loop', async () => {
    vi.mocked(auth).mockResolvedValue(session(['ROLE_ADMIN', 'ROLE_OPERATOR', 'ROLE_DEMO']))
    const am = await (await envoyRoute()).GET(envoyReq('/api/gate/alertmanager/tools/alertmanager/'), ctx('alertmanager'))
    expect(am.status).toBe(403)
    vi.mocked(auth).mockResolvedValue(session(['ROLE_ADMIN']))
    const unknown = await (await envoyRoute()).GET(envoyReq('/api/gate/glitchtip/tools/glitchtip/'), ctx('glitchtip'))
    expect(unknown.status).toBe(403)
    // An inherited Object property is not a tool.
    const proto = await (await envoyRoute()).GET(envoyReq('/api/gate/constructor/x'), ctx('constructor'))
    expect(proto.status).toBe(403)
  })

  it('answers every method — Envoy checks with the ORIGINAL method', async () => {
    // Grafana and Alertmanager POST/PUT/DELETE through the same route; a missing handler
    // would be a 405 denial on every write.
    const mod = await envoyRoute()
    vi.mocked(auth).mockResolvedValue(session(['ROLE_OPERATOR']))
    for (const m of ['GET', 'HEAD', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS'] as const) {
      const res = await mod[m](envoyReq('/api/gate/grafana/tools/grafana/api/x', m), ctx('grafana'))
      expect(res.status, m).toBe(200)
    }
  })

  it('agrees with the nginx contract on every decision', async () => {
    // One decision, two spellings: allow 204|200, unauthenticated 401|302, forbidden 403|403.
    const spell: Record<number, number> = { 204: 200, 401: 302, 403: 403 }
    const cases: [string, string[] | null][] = [
      ['grafana', ['ROLE_ADMIN']], ['grafana', ['ROLE_VIEWER']], ['grafana', null],
      ['alertmanager', ['ROLE_ADMIN', 'ROLE_DEMO']], ['pyrra', ['ROLE_OPERATOR']], ['nope', ['ROLE_ADMIN']],
    ]
    for (const [tool, roles] of cases) {
      vi.mocked(auth).mockResolvedValue(roles ? session(roles) : (null as never))
      const nginx = (await (await route()).GET(req(`?tool=${tool}`))).status
      const envoy = (await (await envoyRoute()).GET(envoyReq(`/api/gate/${tool}/tools/${tool}/`), ctx(tool))).status
      expect(envoy, `${tool} / ${roles}`).toBe(spell[nginx])
    }
  })
})

describe('ADR-0234 wiring — the halves of the boundary agree', () => {
  // The allow-list lives in the shared decision module both edge contracts call.
  const routeSrc = readFileSync('src/lib/auth/toolGate.ts', 'utf8')
  const ingressSrc = readFileSync(
    '../openbank-infra/gitops/components/admin-ui/tools-gate.yaml', 'utf8',
  )
  const sidebarSrc = readFileSync('src/lib/navigation/catalog.ts', 'utf8')

  // Every ?tool= the Ingress asks about must exist in the route's allow-list.
  // Case-INSENSITIVE character class on purpose. With `[a-z0-9-]+` a typo'd
  // `?tool=grafanaX` still captures the `grafana` prefix, so this assertion
  // passed against an Ingress that pointed at a tool the gate does not know —
  // caught only by feeding it that exact input.
  const ingressTools = [...ingressSrc.matchAll(/\/api\/gate\?tool=([A-Za-z0-9_-]+)/g)].map(m => m[1])
  const gateTools = [...routeSrc.matchAll(/^\s{2}([A-Za-z0-9_-]+):\s*"/gm)].map(m => m[1])

  it('the Ingress asks about at least one tool', () => {
    // Guards the two assertions below from passing vacuously if the regex or the
    // annotation format drifts.
    expect(ingressTools.length).toBeGreaterThan(0)
    expect(gateTools.length).toBeGreaterThan(0)
  })

  it.each(ingressTools)('the gate knows tool %s', tool => {
    expect(gateTools).toContain(tool)
  })

  it('includes /api/gate for selective slash handling while bypassing auth and pre-auth surfaces', () => {
    const proxy = readFileSync('src/proxy.ts', 'utf8')
    const matcher = proxy
      .replace(/\/\/.*$/gm, '')
      .match(/matcher:\s*\[([\s\S]*?)\]/)?.[1]
    expect(matcher, 'middleware config.matcher not found').toBeDefined()
    expect(matcher).toMatch(/\(\?\!_next\/static\|_next\/image\)/)
    expect(matcher).not.toMatch(/api\/gate/)
    // The authorization route owns its session/permission decision; the proxy
    // must skip its auth redirect and leave its original trailing slash intact.
    expect(proxy).toMatch(/pathname === "\/api\/gate" \|\| pathname\.startsWith\("\/api\/gate\/"\)[\s\S]{0,100}NextResponse\.next\(\)/)
    // These were previously excluded from the matcher and remain explicitly
    // unauthenticated after it is broadened for canonical trailing-slash redirects.
    expect(proxy).toMatch(/pathname\.startsWith\("\/brand\/"\)/)
    expect(proxy).toMatch(/pathname === "\/api\/auth" \|\| pathname\.startsWith\("\/api\/auth\/"\)/)
  })

  // Every tool, not just the first one. A gate wider than the nav hides access
  // nobody can find; a gate narrower than the nav renders a link that 403s. This
  // loops over the gate's own allow-list rather than naming tools, so adding a
  // tool without a Sidebar entry fails here instead of shipping.
  it.each(ingressTools)('the Sidebar link and the gate agree on the permission for %s', tool => {
    const navPerm = sidebarSrc.match(
      new RegExp(`href: '/tools/${tool}'[^}]*?permission: '([^']+)'`),
    )?.[1]
    const gatePerm = routeSrc.match(new RegExp(`\\b${tool}:\\s*"([^"]+)"`))?.[1]
    expect(navPerm, `no Sidebar entry for /tools/${tool}`).toBeDefined()
    expect(gatePerm, `no gate entry for ${tool}`).toBeDefined()
    expect(navPerm).toBe(gatePerm)
    expect(Object.keys(PERMISSIONS)).toContain(gatePerm)
  })

  it('every Sidebar tool link has a gate entry', () => {
    // The other direction: a nav link pointing at a /tools path the gate does not
    // know is a dead link — the gate denies an unknown tool with 403 by design.
    // Only `external` links are served by the edge; the rest must be pages of this app.
    const navLinks = [...sidebarSrc.matchAll(/href: '\/tools\/([A-Za-z0-9_-]+)'([^}]*)/g)]
    const navTools = navLinks.filter(m => m[2].includes('external: true')).map(m => m[1])
    for (const [, tool] of navLinks.filter(m => !navTools.includes(m[1]))) {
      expect(existsSync(`src/app/tools/${tool}/page.tsx`), `/tools/${tool} is neither external nor a page`).toBe(true)
    }
    expect(navTools.length).toBeGreaterThan(0)
    expect([...new Set(navTools)].sort()).toEqual([...new Set(ingressTools)].sort())
  })

  it('Pyrra browser query links use the existing protected Grafana root and provisioned proxy datasource', () => {
    const pyrra = parseAllDocuments(readFileSync('../openbank-infra/gitops/components/pyrra/deployments.yaml', 'utf8'))
      .map(document => document.toJS())
      .find(document => document?.kind === 'Deployment' && document.metadata.name === 'pyrra-api')
    const args = pyrra.spec.template.spec.containers.find((container: { name: string }) => container.name === 'pyrra').args as string[]
    const option = (name: string) => {
      const values = args.filter(argument => argument.startsWith(`--${name}=`))
      expect(values, `Pyrra needs exactly one ${name}`).toHaveLength(1)
      return values[0].slice(name.length + 3)
    }
    const stack = parseAllDocuments(readFileSync('../openbank-infra/gitops/apps/kube-prometheus-stack.yaml', 'utf8'))
      .map(document => document.toJS()).find(document => document?.kind === 'Application' && document.metadata.name === 'kube-prometheus-stack')
    const grafana = stack.spec.source.helm.valuesObject.grafana
    const root = option('grafana-external-url')
    expect(root).toBe(grafana['grafana.ini'].server.root_url)
    expect(new URL(root).pathname).toBe('/tools/grafana')
    // Pinned Pyrra appends /explore itself; a trailing slash would duplicate the separator.
    expect(root.endsWith('/')).toBe(false)
    expect(option('grafana-external-org-id')).toBe('1')
    const datasource = grafana.additionalDataSources.find((item: { uid: string }) => item.uid === option('grafana-external-datasource-id'))
    expect(datasource).toMatchObject({ type: 'prometheus', access: 'proxy' })
    expect(args.some(argument => argument.startsWith('--prometheus-external-url='))).toBe(false)
    // Changing the browser destination must not send server queries through the session gate.
    expect(new URL(option('prometheus-url')).hostname.endsWith('.svc')).toBe(true)
  })

  it('every dashboard that publishes security KPI values is on the demo Grafana deny list', () => {
    const dashDir = '../openbank-infra/gitops/components/observability'
    const denied = [...routeSrc.matchAll(/"openbank-[a-z0-9-]+"/g)].map(m => m[0].slice(1, -1))
    const files = readdirSync(dashDir).filter(name => name.startsWith('dashboard-') && name.endsWith('.yaml'))
    const valueSeries = /openbank_security_kpi_(?!generated_timestamp_seconds)/
    for (const file of files) {
      const src = readFileSync(join(dashDir, file), 'utf8')
      if (!valueSeries.test(src)) continue
      const uid = src.match(/"uid":\s*"([^"]+)"/)?.[1]
      expect(uid, `${file} missing dashboard uid`).toBeDefined()
      expect(denied, `${file} uid ${uid} must be denied to ROLE_DEMO`).toContain(uid)
    }
    expect(denied).toContain('openbank-security-kpis')
    expect(denied).toContain('openbank-soc')
  })

  it('Grafana pins ROLE_DEMO to Viewer, and tests it BEFORE the admin role', () => {
    // jmespath `||` short-circuits, so order IS the mechanism: placed after the
    // ROLE_ADMIN test this never fires and the public account lands as a Grafana
    // Admin with Explore over Prometheus, Loki and Tempo.
    const kps = readFileSync('../openbank-infra/gitops/apps/kube-prometheus-stack.yaml', 'utf8')
    const expr = kps.match(/role_attribute_path: (.*)/)?.[1]
    expect(expr, 'role_attribute_path not found').toBeDefined()
    expect(expr).toMatch(/ROLE_DEMO/)
    expect(expr!.indexOf('ROLE_DEMO')).toBeLessThan(expr!.indexOf('ROLE_ADMIN'))
    expect(expr).toMatch(/ROLE_DEMO'\)\s*&&\s*'Viewer'/)
  })

  // ADR-0324 Phase 2: the same boundary on the Envoy Gateway. The SecurityPolicy's
  // `extAuth.http.path` is what names the tool there, so it has to agree with the gate and
  // the Ingress exactly as the Ingress's `?tool=` does.
  describe('the Envoy Gateway SecurityPolicies (httproute-tools-gate.yaml)', () => {
    const docs = parseAllDocuments(
      readFileSync('../openbank-infra/gitops/components/observability/httproute-tools-gate.yaml', 'utf8'),
    ).map(d => d.toJS()).filter(Boolean)
    const policies = docs.filter(d => d.kind === 'SecurityPolicy')
    const routes = docs.filter(d => d.kind === 'HTTPRoute')

    it('declares one policy and one route per Ingress tool', () => {
      // Guards the per-policy assertions below from passing over an empty list.
      expect(policies.length).toBe(ingressTools.length)
      expect(routes.length).toBe(ingressTools.length)
    })

    it.each(ingressTools)('%s: its route is gated by a policy naming the same tool', tool => {
      const route = routes.find(r =>
        r.spec.rules.some((rule: { matches?: { path?: { value?: string } }[] }) =>
          (rule.matches ?? []).some(m => m.path?.value === `/tools/${tool}`)))
      expect(route, `no HTTPRoute for /tools/${tool}`).toBeDefined()
      const policy = policies.find(p =>
        p.spec.targetRefs.some((t: { kind: string; name: string }) =>
          t.kind === 'HTTPRoute' && t.name === route.metadata.name))
      expect(policy, `no SecurityPolicy targets ${route.metadata.name}`).toBeDefined()
      expect(policy.spec.extAuth.http.path).toBe(`/api/gate/${tool}`)
      expect(gateTools).toContain(tool)
      if (tool === 'grafana' || tool === 'pyrra') {
        expect(policy.spec.extAuth.bodyToExtAuth?.maxRequestBytes).toBe(1048576)
      } else {
        expect(policy.spec.extAuth.bodyToExtAuth).toBeUndefined()
      }
    })

    it.each(policies.map(p => [p.metadata.name, p]))(
      '%s forwards the session cookie, fails closed and copies nothing to the backend',
      (_, p) => {
        const ext = p.spec.extAuth
        expect(ext.headersToExtAuth.map((h: string) => h.toLowerCase())).toContain('cookie')
        expect(ext.failOpen).not.toBe(true)
        // The identity-header trust model ADR-0234 rejects, as auth-response-headers on nginx.
        expect(ext.http.headersToBackend).toBeUndefined()
        expect(ext.http.backendRefs).toEqual([{ name: 'admin-ui', namespace: 'admin-ui', port: 3000 }])
      },
    )

    it('no route rewrites the sub-path the tools are configured to serve', () => {
      expect(JSON.stringify(routes)).not.toMatch(/URLRewrite/)
    })
  })

  it('the Ingress does not forward gate response headers into the upstream', () => {
    // ADR-0234 rejects the identity-header trust model outright: auth-response-headers
    // is how it would creep back in.
    expect(ingressSrc).not.toMatch(/^\s*nginx\.ingress\.kubernetes\.io\/auth-response-headers:/m)
  })

  it('the Ingress does not strip the sub-path Grafana is configured to serve', () => {
    // root_url carries /tools/grafana and serve_from_sub_path is true, so a
    // rewrite-target here would break every asset on the page.
    expect(ingressSrc).not.toMatch(/rewrite-target/)
  })

  it('grafana-tools is still the only ExternalName Service in gitops', () => {
    // `.trivyignore` carries AVD-KSV-0108 for this one Service, and a trivyignore
    // entry is REPO-WIDE — it would silently exempt the next ExternalName Service
    // anyone adds. KSV-0108 exists for CVE-2020-8554, where a Service pointing
    // OUTSIDE the cluster lets a namespace-scoped actor intercept traffic to an
    // arbitrary external IP; the suppression is only honest while every
    // ExternalName in the tree points in-cluster, as this one does.
    //
    // So assert the COUNT, not merely that ours exists. A second ExternalName
    // fails here and forces a decision instead of inheriting the exemption.
    const root = '../openbank-infra/gitops'
    const walk = (dir: string): string[] =>
      readdirSync(dir, { withFileTypes: true }).flatMap(e => {
        const p = join(dir, e.name)
        if (e.isDirectory()) return walk(p)
        return /\.ya?ml$/.test(e.name) ? [p] : []
      })

    const files = walk(root)
    // Guard against a vacuous pass if the path or the walk ever breaks.
    expect(files.length).toBeGreaterThan(100)

    const withExternalName = files.filter(f =>
      /^\s*type:\s*ExternalName\s*$/m.test(readFileSync(f, 'utf8')),
    )
    expect(withExternalName).toEqual([join(root, 'components/admin-ui/tools-gate.yaml')])
  })
})
