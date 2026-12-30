// SPDX-License-Identifier: Apache-2.0
import { readdirSync } from 'node:fs'
import { describe, expect, it, vi } from 'vitest'
import { ROLES, pathAllowedByRoles } from '@/lib/auth/roles'
import { visibleNavigation } from '@/lib/navigation/catalog'

const auth = vi.hoisted(() => vi.fn())
vi.mock('@/auth', () => ({ auth }))

// Include new pages and handlers automatically, even if a more specific permission is added.
function routes(root: string, file: string) {
  return readdirSync('src/app/' + root, { recursive: true, encoding: 'utf8' })
    .filter(name => name === file || name.endsWith('/' + file))
    .map(name => ('/' + root + '/' + name.slice(0, -file.length)).replace(/\/$/, ''))
}

const pages = [...routes('security', 'page.tsx'), '/docs/cluster', '/docs/zero-trust', '/docs/threat-models', '/system/inventory', '/docs/control-tower', '/system/readiness']
const apis = [...routes('api/security', 'route.ts'), ...routes('api/sbom', 'route.ts'), '/api/cluster/topology', '/api/services/[name]/sbom', '/api/prod-readiness']
const denied = [
  [], [ROLES.DEMO], [ROLES.VIEWER, ROLES.DEMO], [ROLES.OPERATOR], [ROLES.VIEWER],
  [ROLES.ADMIN, ROLES.DEMO],
  [ROLES.DEMO, ROLES.ADMIN, ROLES.OPERATOR, ROLES.POSTURE_REPORTS_VIEWER],
]

describe('security evidence requires an administrator', () => {
  it.each([...pages, ...apis])('guards %s at the proxy', path => {
    expect(pathAllowedByRoles(path, [ROLES.ADMIN])).toBe(true)
    for (const roles of denied) expect(pathAllowedByRoles(path, roles)).toBe(false)
  })

  it('defaults new security routes to admin and keeps demo denied with other grants', () => {
    for (const prefix of ['/security', '/api/security', '/api/sbom']) {
      const future = prefix + '/future/report'
      expect(pathAllowedByRoles(future, [ROLES.ADMIN])).toBe(true)
      expect(pathAllowedByRoles(future, Object.values(ROLES))).toBe(false)
    }
  })

  it('keeps individual service inventories under the same policy', () => {
    expect(pathAllowedByRoles('/api/services/example/sbom', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/services/example/sbom', [ROLES.ADMIN])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/ledger-service/q/openbank/sbom', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/ledger-service/q/openbank/sbom', [ROLES.OPERATOR])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/ledger-service/q/openbank/sbom', [ROLES.ADMIN])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/ledger-service/q/openbank/%252e%252e/openbank/sbom', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/ledger-service/q/openbank/%73bom', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/ledger-service/q/openbank/%25252525252E%25252525252E/openbank/sbom', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/ledger-service/q/openbank/sbom%00', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/ledger-service/q/openbank/sbom%20', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/%70rod-readiness', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/prod-readiness%00', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/prod-readiness ', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/system/%72eadiness', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/%70yrra/summary', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/%74empo/api/search', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/%70rometheus/api/v1/query', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/ledger-service/api/v1/accounts', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/security-scanner-service/api/v1/security/report', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/security-scanner-service/api/v1/ict-incidents', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/security-scanner-service/api/v1/security/report', [ROLES.ADMIN])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/security-scanner-service/q/health', [ROLES.DEMO])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/audit-service/api/v1/audit/integrity', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/audit-service/api/v1/audit/integrity', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/audit-service/api/v1/audit/integrity', [ROLES.AUDITOR])).toBe(true)
    expect(pathAllowedByRoles('/audit', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/vuln-intel-watcher/api/v1/vuln-intel-watcher/findings', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/vuln-intel-watcher/api/v1/vuln-intel-watcher/findings', [ROLES.ADMIN])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/agent-service/agent/chat', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/agent-service/agent/chat', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/agent-service/agent/chat', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/agent-service/mcp', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/agent-service/api/v1/proposals', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/agent/chat', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/agent/mcp', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/agent/credit-officer', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/agent/credit-officer', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/aml-service/api/v1/aml/cases', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/kyc-service/api/v1/kyc/cases', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/kyc-service/api/v1/kyc/cases', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/lending-service/api/v1/lending/risk/decisions', [ROLES.CREDIT_RISK])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/lending-service/api/v1/lending/loans/active', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/lending-service/api/v1/lending/loans/active', [ROLES.VIEWER])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/finrep-service/api/v1/finrep/periods', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/account-service/api/v1/protected-account-requests', [ROLES.OPERATOR, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/account-service/api/v1/accounts/a1/protection', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/card-processing-service/api/v1/card-tokens/card/c1', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/communication-service/api/v2/personas/customer-copilot/editor-state', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/legal-process-service/api/v1/legal-cases', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/settlement-service/api/v1/settlements/s1', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/settlement-service/api/v1/settlements/s1', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/cards/tokens', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/cards/tokens', [ROLES.VIEWER])).toBe(true)
    expect(pathAllowedByRoles('/cards/disputes', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/cards/disputes', [ROLES.VIEWER])).toBe(true)
    expect(pathAllowedByRoles('/kyc', [ROLES.OPERATOR, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/kyc', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/pid', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/legal-process/protected-accounts', [ROLES.OPERATOR, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/legal-process/protected-accounts', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/legal-protected-accounts/p1', [ROLES.OPERATOR, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/legal-protected-accounts/p1', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/regulatory/statutory-returns', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/regulatory/statutory-returns', [ROLES.VIEWER])).toBe(true)
    expect(pathAllowedByRoles('/regulatory/submissions', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/notifications', [ROLES.OPERATOR, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/iaops/cases', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/anacredit-service/api/v1/anacredit', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/wealth-service/api/v1/wealth', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/sanctions', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/sanctions', [ROLES.VIEWER])).toBe(true)
    expect(pathAllowedByRoles('/api/sanctions/checks', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/sanctions-service/api/v1/sanctions/hits', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/dispute-service/api/v1/disputes', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/party-service/api/v1/parties/p/aml-profile', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/document-service/api/v1/documents', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/party-service/api/v1/parties/p/documents', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/party-service/api/v1/parties/p/documents/f1/content', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/party-service/api/v1/parties/p/gdpr-export', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/party-service/api/v1/parties/p/payees', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/party-service/api/v1/parties', [ROLES.VIEWER, ROLES.DEMO])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/party-service/api/v1/parties/p', [ROLES.VIEWER, ROLES.DEMO])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/party-service/api/v1/parties/search', [ROLES.VIEWER, ROLES.DEMO])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/party-service/api/v1/parties/p/kyc-status', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/party-service/api/v1/parties/approvals', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/campaign-service/api/v1/campaigns', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/campaign-service/api/v1/audiences', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/campaigns', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/campaigns', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/campaigns', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/audiences', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/delegations/party/p1', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/delegations/party/p1', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/sca/approvals/a1', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/sca/approvals/a1', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/referral-programs', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/incentives', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/parties/mcp-passkey-age-policy', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/parties/p1/mcp-native-passkey-age-exception', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/parties/mcp-passkey-age-policy', [ROLES.ADMIN])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/tax-reporting-service/api/v1/tax/filings', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/sca-service/api/v1/sca/approvals', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/pid-service/api/v1/parties', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/kyb-service/api/v1/kyb/cases', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/notification-service/api/v1/notifications', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/notification-service/api/v1/devices', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/statement-service/api/v1/statements', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/card-issuance-service/api/v1/card-disputes', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/context-service/api/v1/context/aml-cases/c1', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/operational-resilience', [ROLES.COMPLIANCE, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/operational-resilience', [ROLES.COMPLIANCE])).toBe(true)
    expect(pathAllowedByRoles('/api/iaops/cases', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/iaops/cases', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/iaops/kill-switch', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/devops/insights', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/flaky-test-hunter/findings', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/dispute-service/api/v1/complaints', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/compliance/trace', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/compliance/controls', [ROLES.COMPLIANCE])).toBe(true)
    expect(pathAllowedByRoles('/api/approvals/pending', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/approvals/pending', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/approvals/pending', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/iaops/agents/compliance-officer', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/iaops/agents/compliance-officer', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/disputes', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/disputes', [ROLES.COMPLIANCE])).toBe(true)
    expect(pathAllowedByRoles('/api/context/aml-cases/c1', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/feedback/screen-feedback', [ROLES.OPERATOR, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/feedback/screen-feedback', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/delegation-role-presets', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/closings/runs', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/closings/runs', [ROLES.VIEWER])).toBe(true)
    expect(pathAllowedByRoles('/api/customer-360/p1', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/reporting', [ROLES.COMPLIANCE, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/regulatory/returns/r1', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/admin-elevation/pending', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/admin-elevation/pending', [ROLES.ADMIN])).toBe(true)
    expect(pathAllowedByRoles('/api/loyalty', [ROLES.VIEWER, ROLES.DEMO])).toBe(true)
    expect(pathAllowedByRoles('/api/loyalty/party/p1', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/loyalty/party/p1', [ROLES.VIEWER])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/operator-approval-service/api/v1/approvals', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/customer-edge/api/v1/customer', [ROLES.VIEWER, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/svc/treasury-service/api/v1/treasury/deals', [ROLES.ADMIN, ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/domestic-payments', [ROLES.VIEWER, ROLES.DEMO])).toBe(true)
    expect(pathAllowedByRoles('/api/svc/party-service/api/v1/parties', [ROLES.VIEWER, ROLES.DEMO])).toBe(true)
  })

  it('hides the destinations in navigation and keeps demo system access', () => {
    for (const roles of denied) {
      expect(visibleNavigation(roles).filter(item => pages.includes(item.href))).toEqual([])
    }
    expect(pathAllowedByRoles('/system/health', [ROLES.DEMO])).toBe(true)
    expect(pathAllowedByRoles('/observability', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/prometheus/api/v1/query', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/pyrra/summary', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/pyrra/summary', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/api/tempo/api/search', [ROLES.DEMO])).toBe(false)
    expect(pathAllowedByRoles('/api/tempo/api/search', [ROLES.OPERATOR])).toBe(true)
    expect(pathAllowedByRoles('/observability', [ROLES.OPERATOR])).toBe(true)
  })

  it('denies demo PromQL even when the observability page stays on system:view for operators', async () => {
    const { NextRequest } = await import('next/server')
    const { GET } = await import('../app/api/prometheus/[...path]/route')
    auth.mockResolvedValue({ user: { roles: [ROLES.VIEWER, ROLES.DEMO] } })
    const deniedResponse = await GET(
      new NextRequest('https://example.test/api/prometheus/api/v1/query?query=up'),
      { params: Promise.resolve({ path: ['api', 'v1', 'query'] }) },
    )
    expect(deniedResponse.status).toBe(403)
    auth.mockResolvedValue({ user: { roles: [ROLES.OPERATOR] } })
    const fetchMock = vi.fn(async () => new Response('{"status":"success"}', { status: 200, headers: { 'Content-Type': 'application/json' } }))
    vi.stubGlobal('fetch', fetchMock)
    const allowed = await GET(
      new NextRequest('https://example.test/api/prometheus/api/v1/query?query=up'),
      { params: Promise.resolve({ path: ['api', 'v1', 'query'] }) },
    )
    expect(allowed.status).toBe(200)
    vi.unstubAllGlobals()
  })

  it('denies demo compliance trace and controls in the handler', async () => {
    const { GET: trace } = await import('../app/api/compliance/trace/route')
    const { GET: controls } = await import('../app/api/compliance/controls/route')
    auth.mockResolvedValue({ user: { roles: [ROLES.ADMIN, ROLES.DEMO] } })
    expect((await trace(new Request('https://example.test/api/compliance/trace'))).status).toBe(403)
    expect((await controls()).status).toBe(403)
    auth.mockResolvedValue({ user: { roles: [ROLES.COMPLIANCE] } })
    expect((await trace(new Request('https://example.test/api/compliance/trace'))).status).toBe(200)
    expect((await controls()).status).toBe(200)
  })

  // The metrics handler checks the ServiceMonitor credential in its own suite.
  it.each(apis.filter(path => path !== '/api/security/kpis/metrics'))('checks %s in the handler', async path => {
    const modulePath = `../app${path}/route.ts`
    const handlers = await import(/* @vite-ignore */ modulePath)
    const methods = Object.keys(handlers).filter(key => ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD'].includes(key))
    expect(methods.length).toBeGreaterThan(0)
    for (const method of methods) {
      for (const roles of denied) {
        auth.mockResolvedValue({ user: { roles, accessToken: 'test-only' } })
        const response = await handlers[method](new Request('https://example.test' + path, { method }))
        expect(response.status, roles.join(',')).toBe(403)
      }
    }
  })
})
