// SPDX-License-Identifier: Apache-2.0
// Protected-account status badge / summary and the front-line client-document hand-over:
// rendered (and fetched) only for the exact permission; failure reads "unknown", never "not protected".

import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import React from 'react'
import { render, screen, cleanup, waitFor, fireEvent } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { hasPermission } from '@/lib/auth/roles'

const session = vi.hoisted(() => ({ roles: [] as string[] }))
vi.mock('next-auth/react', () => ({ useSession: () => ({ data: { user: { roles: session.roles } }, status: 'authenticated' }) }))

import { ProtectedAccountBadge, ProtectionSummary } from '@/components/legal/ProtectionStatus'
import { ClientDocumentHandOver, clientDocumentProblem, CLIENT_DOCUMENT_MAX_BYTES } from '@/components/legal/ClientDocumentHandOver'
import { LegalPanel } from '@/components/party/LegalPanel'

const ACCOUNT = '77777777-7777-4777-8777-777777777777'
const PARTY = '44444444-4444-4444-4444-444444444444'
const REQUEST = '99999999-9999-4999-8999-999999999999'
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
const wrap = (node: React.ReactNode) => render(<LanguageProvider>{node}</LanguageProvider>)
const established = { protected: true, requestId: REQUEST, status: 'ESTABLISHED', designatedAccountId: ACCOUNT, designatedAt: '2026-12-01' }

beforeEach(() => { session.roles = [] })
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals() })

describe('account:protected-status permission', () => {
  it('mirrors the endpoint role set: front-line, four legal roles, compliance, audit; never admin or viewer', () => {
    for (const r of ['ROLE_OPERATOR', 'ROLE_SUPERVISOR', 'ROLE_LEGAL_INTAKE', 'ROLE_LEGAL_OFFICER', 'ROLE_LEGAL_APPROVER', 'ROLE_LEGAL_COUNSEL', 'ROLE_COMPLIANCE', 'ROLE_AUDITOR']) {
      expect(hasPermission([r], 'account:protected-status'), r).toBe(true)
    }
    for (const r of ['ROLE_ADMIN', 'ROLE_VIEWER', 'ROLE_LEGAL_SUPERVISOR', 'ROLE_API']) {
      expect(hasPermission([r], 'account:protected-status'), r).toBe(false)
    }
  })

  it('client-document hand-over is front-line plus intake/officer only', () => {
    for (const r of ['ROLE_OPERATOR', 'ROLE_SUPERVISOR', 'ROLE_LEGAL_INTAKE', 'ROLE_LEGAL_OFFICER']) {
      expect(hasPermission([r], 'account:protected-client-document'), r).toBe(true)
    }
    for (const r of ['ROLE_ADMIN', 'ROLE_VIEWER', 'ROLE_LEGAL_APPROVER', 'ROLE_LEGAL_COUNSEL', 'ROLE_COMPLIANCE', 'ROLE_AUDITOR']) {
      expect(hasPermission([r], 'account:protected-client-document'), r).toBe(false)
    }
  })
})

describe('ProtectedAccountBadge', () => {
  it('renders nothing and fetches nothing without the permission', () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    session.roles = ['ROLE_ADMIN', 'ROLE_VIEWER']
    const { container } = wrap(<ProtectedAccountBadge accountId={ACCOUNT} />)
    expect(container.innerHTML).toBe('')
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('shows the badge for a protected account', async () => {
    session.roles = ['ROLE_OPERATOR']
    const fetchMock = vi.fn(async (url: string) => {
      expect(url).toBe(`/api/svc/account-service/api/v1/accounts/${ACCOUNT}/protection`)
      return json(established)
    })
    vi.stubGlobal('fetch', fetchMock)
    wrap(<ProtectedAccountBadge accountId={ACCOUNT} />)
    expect(await screen.findByTestId('protected-account-badge')).toBeTruthy()
  })

  it('shows no badge when not protected', async () => {
    session.roles = ['ROLE_OPERATOR']
    const fetchMock = vi.fn(async () => json({ protected: false }))
    vi.stubGlobal('fetch', fetchMock)
    wrap(<ProtectedAccountBadge accountId={ACCOUNT} />)
    await waitFor(() => expect(fetchMock).toHaveBeenCalled())
    expect(screen.queryByTestId('protected-account-badge')).toBeNull()
  })
})

describe('ProtectionSummary', () => {
  it('reports a pending request as not protected, and an outage as unknown', async () => {
    session.roles = ['ROLE_COMPLIANCE']
    vi.stubGlobal('fetch', vi.fn(async () => json({ protected: false, requestId: REQUEST, status: 'PENDING_APPROVAL' })))
    wrap(<ProtectionSummary partyId={PARTY} />)
    expect(await screen.findByText(/pending approval/)).toBeTruthy()
    expect(screen.queryByTestId('protected-account-badge')).toBeNull()
    cleanup()
    vi.stubGlobal('fetch', vi.fn(async () => json({ error: 'x' }, 503)))
    wrap(<ProtectionSummary partyId={PARTY} />)
    expect(await screen.findByText(/state unknown|stav neznámý/)).toBeTruthy()
    expect(screen.queryByText(/No protected account|Není chráněný/)).toBeNull()
  })

  it('Customer 360: a front-line holder without legal:view sees only the protection card', async () => {
    session.roles = ['ROLE_SUPERVISOR']
    const fetchMock = vi.fn(async (url: string) => {
      expect(url).toBe(`/api/svc/account-service/api/v1/accounts/parties/${PARTY}/protection`)
      return json(established)
    })
    vi.stubGlobal('fetch', fetchMock)
    wrap(<LegalPanel partyId={PARTY} />)
    expect(await screen.findByTestId('protected-account-badge')).toBeTruthy()
    expect(screen.getByTestId('customer-360-protection')).toBeTruthy()
    expect(screen.queryByTestId('customer-360-legal')).toBeNull()
    expect(fetchMock).toHaveBeenCalledTimes(1)
  })
})

describe('ClientDocumentHandOver', () => {
  it('is hidden without the permission', () => {
    session.roles = ['ROLE_LEGAL_APPROVER', 'ROLE_ADMIN']
    const { container } = wrap(<ClientDocumentHandOver requestId={REQUEST} />)
    expect(container.innerHTML).toBe('')
  })

  it('pre-checks type and size', () => {
    expect(clientDocumentProblem(null)).toBeNull()
    expect(clientDocumentProblem({ size: 10, type: 'application/pdf' })).toBeNull()
    expect(clientDocumentProblem({ size: 10, type: 'text/html' })).toBe('type')
    expect(clientDocumentProblem({ size: CLIENT_DOCUMENT_MAX_BYTES + 1, type: 'image/png' })).toBe('size')
    expect(clientDocumentProblem({ size: 0, type: 'image/png' })).toBe('size')
  })

  it('posts a reference-only hand-over with an idempotency key to the request', async () => {
    session.roles = ['ROLE_OPERATOR']
    const fetchMock = vi.fn(async (_url: string, _init?: RequestInit) => json({ id: 'x', verification: 'UNVERIFIED' }, 201))
    vi.stubGlobal('fetch', fetchMock)
    wrap(<ClientDocumentHandOver requestId={REQUEST} />)
    fireEvent.change(screen.getByLabelText(/Hand-over reference|Reference předání/), { target: { value: 'branch-1' } })
    fireEvent.submit(screen.getByTestId('client-document-hand-over'))
    expect(await screen.findByText(/UNVERIFIED|NEOVĚŘENÝ/)).toBeTruthy()
    const [url, init] = fetchMock.mock.calls[0]
    expect(url).toBe(`/api/svc/account-service/api/v1/protected-account-requests/${REQUEST}/client-documents`)
    expect(init?.method).toBe('POST')
    expect((init?.headers as Record<string, string>)['Idempotency-Key']).toMatch(/^[0-9a-f-]{36}$/)
    expect(JSON.parse(init?.body as string)).toEqual({ kind: 'COURT_LETTER_COPY', reference: 'branch-1' })
  })
})
