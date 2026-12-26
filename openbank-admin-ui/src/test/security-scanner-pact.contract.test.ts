// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import path from 'node:path'
import { MatchersV3, PactV3, SpecificationVersion } from '@pact-foundation/pact'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', () => ({
  auth: vi.fn(),
}))

import { auth } from '@/auth'
import { GET as getSecurityReport } from '@/app/api/security/route'
import { GET as getIncidents } from '@/app/api/security/incidents/route'

const OPERATOR_TOKEN = 'pact-admin-token'
const REPORT = {
  reportId: '4c0ee5de-5c72-4f5f-a2fc-0fd6e367a513',
  generatedAt: '2026-12-10T09:00:00Z',
  totalServices: 1,
  reachableServices: 1,
  serviceResults: [{
    serviceName: 'account-service',
    serviceUrl: 'http://account-service.accounts.svc:8100',
    scannedAt: '2026-12-10T08:58:11Z',
    reachable: true,
    healthEndpointSecured: true,
    openApiAvailable: true,
    tlsVersion: 'TLSv1.3',
    score: 87,
    grade: 'B',
    criticalCount: 0,
    highCount: 0,
    mediumCount: 1,
    durationMs: 1200,
    headersPresent: {
      'content-security-policy': false,
      'strict-transport-security': true,
    },
    findings: [{
      id: 'finding-pact-1',
      category: 'A05_SECURITY_MISCONFIGURATION',
      severity: 'MEDIUM',
      title: 'Content-Security-Policy header missing',
      description: 'The service does not send a Content-Security-Policy header.',
      remediation: 'Add a restrictive Content-Security-Policy header.',
      cweId: 'CWE-693',
      cvssScore: 5.3,
      endpoint: '/api/v1/accounts',
      evidence: 'header content-security-policy absent',
    }],
  }],
  platformScore: 87,
  platformGrade: 'B',
  criticalFindings: 0,
  highFindings: 0,
  owaspCoverage: {
    A01_BROKEN_ACCESS_CONTROL: 0,
    A02_CRYPTOGRAPHIC_FAILURES: 0,
    A03_INJECTION: 0,
    A04_INSECURE_DESIGN: 0,
    A05_SECURITY_MISCONFIGURATION: 1,
    A06_VULNERABLE_COMPONENTS: 0,
    A07_AUTH_FAILURES: 0,
    A08_SOFTWARE_INTEGRITY_FAILURES: 0,
    A09_LOGGING_MONITORING_FAILURES: 0,
    A10_SSRF: 0,
  },
  complianceStatus: { EBA: true, GDPR: true, PSD2: true },
}
const INCIDENT = {
  id: '2f6c9a1e-7b3d-4e5a-9c8f-1a2b3c4d5e6f',
  title: 'Kafka broker unreachable from payments namespace',
  description: 'The payments-namespace services cannot reach the Kafka broker.',
  category: 'AVAILABILITY',
  severity: 'P2_HIGH',
  status: 'OPEN',
  affectedServices: ['ledger', 'transaction'],
  detectedAt: '2026-12-09T22:14:05Z',
  reportedAt: '2026-12-09T22:15:31Z',
  containedAt: null,
  resolvedAt: null,
  rtoMinutes: null,
  rpoMinutes: null,
  reportedToRegulator: false,
  regulatoryReportId: null,
  assignedTo: 'soc-oncall',
  aggregateRevision: 1,
  createdAt: '2026-12-09T22:15:31Z',
  updatedAt: '2026-12-09T22:15:31Z',
}

// No fixed port: each interaction needs its own origin. fetch pools keep-alive
// connections per origin, so a mock server reusing the previous one's port can be
// sent down the closed server's socket and never receive the request.
function pact(): PactV3 {
  return new PactV3({
    consumer: 'openbank-admin-ui',
    provider: 'openbank-security-scanner',
    dir: path.resolve(process.cwd(), '../pacts'),
    host: '127.0.0.1',
    spec: SpecificationVersion.SPECIFICATION_VERSION_V3,
    logLevel: 'error',
  })
}

const authenticatedHeaders = {
  Accept: 'application/json',
  Authorization: MatchersV3.regex(/^Bearer [A-Za-z0-9._-]+$/, `Bearer ${OPERATOR_TOKEN}`),
}

describe('Admin UI security-scanner consumer contract', () => {
  beforeEach(() => {
    vi.mocked(auth).mockResolvedValue({
      user: { accessToken: OPERATOR_TOKEN, roles: ['ROLE_OPERATOR'] },
    } as never)
    vi.stubEnv('KUBERNETES_SERVICE_HOST', '')
    vi.stubEnv('OPENBANK_SECURITY_REPORT', path.resolve(process.cwd(), 'no-security-report.json'))
  })

  afterEach(() => {
    vi.unstubAllEnvs()
    vi.restoreAllMocks()
  })

  it('fetches the latest report through the production security BFF handler', async () => {
    await pact()
      .given('a completed platform scan report is available')
      .uponReceiving('fetch the latest platform security report')
      .withRequest({ method: 'GET', path: '/api/v1/security/report', headers: authenticatedHeaders })
      .willRespondWith({ status: 200, headers: { 'Content-Type': 'application/json' }, body: REPORT })
      .executeTest(async (server) => {
        vi.stubEnv('SECURITY_SCANNER_URL', server.url)
        const response = await getSecurityReport()
        const body = await response.json()
        expect(response.status).toBe(200)
        expect(body).toMatchObject({
          available: true,
          source: 'scanner',
          scannerStatus: 'available',
          report: { reportId: REPORT.reportId, platformGrade: REPORT.platformGrade },
        })
      })
  })

  it('maps a missing report through the production security BFF handler', async () => {
    await pact()
      .given('no scan report exists yet')
      .uponReceiving('fetch the report before any scan completed')
      .withRequest({ method: 'GET', path: '/api/v1/security/report', headers: authenticatedHeaders })
      .willRespondWith({
        status: 404,
        headers: { 'Content-Type': 'application/json' },
        body: { message: 'No scan completed yet. POST /api/v1/security/scan to trigger.' },
      })
      .executeTest(async (server) => {
        vi.stubEnv('SECURITY_SCANNER_URL', server.url)
        const response = await getSecurityReport()
        // A failed fetch is also 'unreachable'; the detail proves the 404 was received.
        await expect(response.json()).resolves.toMatchObject({
          available: false,
          reason: 'unreachable',
          detail: expect.stringContaining('No scan completed yet'),
        })
      })
  })

  it('pages incidents through the production incidents BFF handler', async () => {
    await pact()
      .given('the ICT incident register holds one open incident')
      .uponReceiving('page the ICT incident register')
      .withRequest({
        method: 'GET',
        path: '/api/v1/ict-incidents',
        query: { limit: '200', offset: '0' },
        headers: authenticatedHeaders,
      })
      .willRespondWith({ status: 200, headers: { 'Content-Type': 'application/json' }, body: [INCIDENT] })
      .executeTest(async (server) => {
        vi.stubEnv('SECURITY_SCANNER_URL', server.url)
        const response = await getIncidents(new Request('http://admin.local/api/security/incidents'))
        const body = await response.json()
        expect(response.status).toBe(200)
        expect(body).toEqual({ available: true, incidents: [{
          ...INCIDENT,
          aggregateRevision: undefined,
        }] })
      })
  })
})
