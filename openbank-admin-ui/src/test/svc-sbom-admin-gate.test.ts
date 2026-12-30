// SPDX-License-Identifier: Apache-2.0

import { beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'

const auth = vi.hoisted(() => vi.fn())
vi.mock('@/auth', () => ({ auth }))
vi.mock('@/lib/discovery', () => ({
  inCluster: () => false,
  resolveInClusterService: async () => ({ state: 'not_found' }),
}))

describe('generic BFF SBOM relay', () => {
  beforeEach(() => {
    vi.resetModules()
  })

  it('denies demo and operator sessions before fetching CycloneDX', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    const { GET } = await import('@/app/api/svc/[service]/[...path]/route')
    const req = new NextRequest('http://localhost/api/svc/ledger-service/q/openbank/sbom')
    const ctx = { params: Promise.resolve({ service: 'ledger-service', path: ['q', 'openbank', 'sbom'] }) }

    auth.mockResolvedValue({ user: { roles: ['ROLE_VIEWER', 'ROLE_DEMO'], accessToken: 'tok' } })
    expect((await GET(req, ctx)).status).toBe(403)
    auth.mockResolvedValue({ user: { roles: ['ROLE_OPERATOR'], accessToken: 'tok' } })
    expect((await GET(req, ctx)).status).toBe(403)
    expect(fetchMock).not.toHaveBeenCalled()
    vi.unstubAllGlobals()
  })

  it('denies demo traversal and encoded SBOM segments before the relay fetch', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    const { GET } = await import('@/app/api/svc/[service]/[...path]/route')
    auth.mockResolvedValue({ user: { roles: ['ROLE_VIEWER', 'ROLE_DEMO'], accessToken: 'tok' } })

    const paths = [
      ['q', 'openbank', '%2e%2e', 'openbank', 'sbom'],
      ['q', 'openbank', '..', 'openbank', 'sbom'],
      ['q', 'openbank', '%252e%252e', 'openbank', 'sbom'],
      ['q', 'openbank', '%73bom'],
      ['q', 'openbank', '%2573bom'],
      ['q', 'openbank', '%25252525252E%25252525252E', 'openbank', 'sbom'],
      ['q', 'openbank', '%2525252525252E%2525252525252E', 'openbank', 'sbom'],
      ['q', 'openbank', 'sbom%00'],
      ['q', 'openbank', 'sbom\0'],
      ['q', 'openbank', '%73bom%00'],
      ['q', 'openbank', 'sbom%2500'],
      ['q', 'openbank', 'sbom%20'],
      ['q', 'openbank', 'sbom '],
      ['q', 'openbank', 'sbom%09'],
      ['q', 'openbank', 'sbom\t'],
      ['q', 'openbank', 'sbom%0a'],
      ['q', 'openbank', 'sbom\n'],
      ['q', 'openbank', 'sbom\r'],
      ['q', 'openbank', 'sbom;x=1'],
      ['q', 'openbank', 'sbom?x'],
      ['q', 'openbank', 'sbom#x'],
      ['q', 'openbank', 'sbom%3Fx'],
      ['q', 'openbank', 'sbom%23x'],
      ['q', 'openbank', 'sbom%3Bx=1'],
    ]
    for (const path of paths) {
      const req = new NextRequest(`http://localhost/api/svc/ledger-service/${path.join('/')}`)
      const ctx = { params: Promise.resolve({ service: 'ledger-service', path }) }
      expect((await GET(req, ctx)).status).toBe(403)
    }
    expect(fetchMock).not.toHaveBeenCalled()
    auth.mockResolvedValue({ user: { roles: ['ROLE_OPERATOR'], accessToken: 'tok' } })
    for (const path of [
      ['q', 'openbank', 'sbom;x=1'],
      ['q', 'openbank', 'sbom?x'],
      ['q', 'openbank', 'sbom#x'],
      ['q', 'openbank', 'sbom%3Fx'],
      ['q', 'openbank', 'sbom%23x'],
      ['q', 'openbank', 'sbom%3Bx=1'],
    ]) {
      const req = new NextRequest(`http://localhost/api/svc/ledger-service/${path.join('/')}`)
      const ctx = { params: Promise.resolve({ service: 'ledger-service', path }) }
      expect((await GET(req, ctx)).status).toBe(403)
    }
    expect(fetchMock).not.toHaveBeenCalled()
    vi.unstubAllGlobals()
  })

  it('fetches the canonical SBOM path for an administrator after collapsing traversal', async () => {
    const fetchMock = vi.fn(async () => new Response('{"bomFormat":"CycloneDX"}', {
      status: 200,
      headers: { 'content-type': 'application/json' },
    }))
    vi.stubGlobal('fetch', fetchMock)
    const { GET } = await import('@/app/api/svc/[service]/[...path]/route')
    auth.mockResolvedValue({ user: { roles: ['ROLE_ADMIN'], accessToken: 'tok' } })
    const path = ['q', 'openbank', '%2e%2e', 'openbank', 'sbom']
    const req = new NextRequest('http://localhost/api/svc/ledger-service/q/openbank/%252e%252e/openbank/sbom')
    const ctx = { params: Promise.resolve({ service: 'ledger-service', path }) }
    expect((await GET(req, ctx)).status).toBe(200)
    expect(fetchMock).toHaveBeenCalledWith(
      'http://localhost:8101/q/openbank/sbom',
      expect.anything(),
    )
    vi.unstubAllGlobals()
  })

  it('denies demo sessions on scanner and audit evidence relayed through /api/svc', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    const { GET } = await import('@/app/api/svc/[service]/[...path]/route')
    auth.mockResolvedValue({ user: { roles: ['ROLE_ADMIN', 'ROLE_DEMO'], accessToken: 'tok' } })

    const cases = [
      { service: 'security-scanner-service', path: ['api', 'v1', 'security', 'report'] },
      { service: 'security-scanner-service', path: ['api', 'v1', 'ict-incidents'] },
      { service: 'audit-service', path: ['api', 'v1', 'audit', 'integrity'] },
      { service: 'vuln-intel-watcher', path: ['api', 'v1', 'vuln-intel-watcher', 'findings'] },
      { service: 'agent-service', path: ['agent', 'chat'] },
      { service: 'agent-service', path: ['agent', 'models'] },
      { service: 'agent-service', path: ['mcp'] },
      { service: 'agent-service', path: ['api', 'v1', 'proposals'] },
      { service: 'agent-service', path: ['api', 'v1', 'redteam-findings'] },
      { service: 'aml-service', path: ['api', 'v1', 'aml', 'cases'] },
      { service: 'kyc-service', path: ['api', 'v1', 'kyc', 'cases'] },
      { service: 'fraud-service', path: ['api', 'v1', 'fraud', 'review-queue'] },
      { service: 'lending-service', path: ['api', 'v1', 'lending', 'risk', 'decisions'] },
      { service: 'agent-service', path: ['agent', 'credit-officer', 'capability'] },
      { service: 'agent-service', path: ['agent', 'resilience', 'capability'] },
      { service: 'sanctions-service', path: ['api', 'v1', 'sanctions', 'hits'] },
      { service: 'dispute-service', path: ['api', 'v1', 'disputes'] },
      { service: 'party-service', path: ['api', 'v1', 'parties', 'p1', 'aml-profile'] },
      { service: 'party-service', path: ['api', 'v1', 'parties', 'p1', 'pii-reveal'] },
      { service: 'pid-service', path: ['api', 'v1', 'parties', 'cases'] },
      { service: 'lending-service', path: ['api', 'v1', 'lending', 'applications', 'a1', 'evidence'] },
      { service: 'lending-service', path: ['api', 'v1', 'lending', 'loans', 'active'] },
      { service: 'finrep-service', path: ['api', 'v1', 'finrep', 'periods'] },
      { service: 'account-service', path: ['api', 'v1', 'protected-account-requests'] },
      { service: 'card-processing-service', path: ['api', 'v1', 'card-tokens', 'card', 'c1'] },
      { service: 'legal-process-service', path: ['api', 'v1', 'legal-cases'] },
      { service: 'settlement-service', path: ['api', 'v1', 'settlements', 's1'] },
      { service: 'anacredit-service', path: ['api', 'v1', 'anacredit'] },
      { service: 'wealth-service', path: ['api', 'v1', 'wealth'] },
      { service: 'kyc-service', path: ['api', 'v1'] },
      { service: 'kyc-service', path: ['api', 'v1', 'parties'] },
      { service: 'account-service', path: ['api', 'v1', 'parties'] },
      { service: 'ap2-service', path: ['api', 'v1'] },
      { service: 'pension-service', path: ['api', 'v2', 'pension', 'contracts'] },
      { service: 'lending-service', path: ['api', 'v1'] },
      { service: 'document-service', path: ['api', 'v1', 'documents'] },
      { service: 'consent-service', path: ['api', 'v1', 'consents'] },
      { service: 'context-service', path: ['api', 'v1', 'context', 'aml-cases', 'c1'] },
      { service: 'operational-resilience-service', path: ['api', 'v1', 'entities'] },
      { service: 'dispute-service', path: ['api', 'v1', 'complaints'] },
      { service: 'party-service', path: ['api', 'v1', 'parties', 'p1', 'documents'] },
      { service: 'party-service', path: ['api', 'v1', 'parties', 'p1', 'documents', 'f1', 'content'] },
      { service: 'party-service', path: ['api', 'v1', 'parties', 'p1', 'gdpr-export'] },
      { service: 'party-service', path: ['api', 'v1', 'parties', 'p1', 'payees'] },
      { service: 'pid-service', path: ['api', 'v1', 'parties'] },
      { service: 'kyb-service', path: ['api', 'v1', 'kyb', 'cases'] },
      { service: 'notification-service', path: ['api', 'v1', 'notifications'] },
      { service: 'notification-service', path: ['api', 'v1', 'devices'] },
      { service: 'statement-service', path: ['api', 'v1', 'statements'] },
      { service: 'card-issuance-service', path: ['api', 'v1', 'card-disputes'] },
      { service: 'party-service', path: ['api', 'v1', 'parties', 'p1', 'kyc-status'] },
      { service: 'party-service', path: ['api', 'v1', 'parties', 'approvals'] },
      { service: 'campaign-service', path: ['api', 'v1', 'campaigns'] },
      { service: 'campaign-service', path: ['api', 'v1', 'audiences'] },
      { service: 'delegation-service', path: ['api', 'v1', 'delegations'] },
      { service: 'tax-reporting-service', path: ['api', 'v1', 'tax', 'filings'] },
      { service: 'sca-service', path: ['api', 'v1', 'sca', 'approvals'] },
    ]
    for (const item of cases) {
      const req = new NextRequest(`http://localhost/api/svc/${item.service}/${item.path.join('/')}`)
      const ctx = { params: Promise.resolve({ service: item.service, path: item.path }) }
      expect((await GET(req, ctx)).status).toBe(403)
    }
    expect(fetchMock).not.toHaveBeenCalled()
    vi.unstubAllGlobals()
  })

  it('denies demo writes on an otherwise open board relay', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    const { POST } = await import('@/app/api/svc/[service]/[...path]/route')
    auth.mockResolvedValue({ user: { roles: ['ROLE_ADMIN', 'ROLE_DEMO'], accessToken: 'tok' } })
    const req = new NextRequest('http://localhost/api/svc/account-service/api/v1/accounts', { method: 'POST', body: '{}' })
    const ctx = { params: Promise.resolve({ service: 'account-service', path: ['api', 'v1', 'accounts'] }) }

    expect((await POST(req, ctx)).status).toBe(403)
    expect(fetchMock).not.toHaveBeenCalled()
    vi.unstubAllGlobals()
  })
})
