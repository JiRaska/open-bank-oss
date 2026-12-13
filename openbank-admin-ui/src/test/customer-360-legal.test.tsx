// SPDX-License-Identifier: Apache-2.0
// Customer 360 legal panel: hidden (and silent on the network) without legal:view, party-scoped
// case matching, honest "not available" for restrictions, and the protected-account 403 mapping.

import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import React from 'react'
import { render, screen, cleanup, waitFor } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

const session = vi.hoisted(() => ({ roles: [] as string[] }))
vi.mock('next-auth/react', () => ({ useSession: () => ({ data: { user: { roles: session.roles } }, status: 'authenticated' }) }))

import { LegalPanel } from '@/components/party/LegalPanel'
import { protectedFailureText } from '@/lib/legal/ui'

const PARTY = '44444444-4444-4444-4444-444444444444'
const OTHER = '55555555-5555-4555-8555-555555555555'
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
const legalCase = (caseId: string, reference: string, subject: string) => ({
  caseId, reference, restricted: false, revision: 1, assignee: null, createdAt: '2026-12-01T00:00:00Z',
  instruments: [{
    caseId, instrumentId: '66666666-6666-4666-8666-666666666666', revision: 1, digest: 'd', actorSubject: 'a',
    recordedAt: '2026-12-01T00:00:00Z', verification: { status: 'VERIFIED' },
    snapshot: { kind: 'SEIZURE', jurisdiction: 'CZ', authorityReference: 'r', triggerAt: '2026-12-01T00:00:00Z', subjectPartyId: subject },
  }],
})
const renderPanel = () => render(<LanguageProvider><LegalPanel partyId={PARTY} /></LanguageProvider>)

beforeEach(() => { session.roles = [] })
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals() })

describe('Customer 360 legal panel', () => {
  it('renders nothing and calls nothing without a legal role', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    // ADMIN and VIEWER hold neither legal:view nor account:protected-status (ADR-0397 D5).
    for (const roles of [[], ['ROLE_ADMIN'], ['ROLE_VIEWER'], ['ROLE_ADMIN', 'ROLE_VIEWER']]) {
      session.roles = roles
      const { container } = renderPanel()
      expect(container.innerHTML, roles.join(',')).toBe('')
      cleanup()
    }
    expect(screen.queryByTestId('customer-360-legal')).toBeNull()
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('shows only cases whose instrument names this party, and states restriction unavailability', async () => {
    session.roles = ['ROLE_LEGAL_OFFICER']
    const fetchMock = vi.fn(async (url: string) => {
      if (url === '/api/legal-process/cases?offset=0') return json({
        items: [legalCase('11111111-1111-4111-8111-111111111111', 'EX-MINE', PARTY), legalCase('22222222-2222-4222-8222-222222222222', 'EX-OTHER', OTHER)],
        hasMore: false,
      })
      if (url === `/api/svc/account-service/api/v1/accounts?partyId=${PARTY}`) return json({ error: 'forbidden' }, 403)
      if (url === `/api/svc/account-service/api/v1/accounts/parties/${PARTY}/protection`) return json({
        protected: true, requestId: '99999999-9999-4999-8999-999999999999', status: 'ESTABLISHED',
        designatedAccountId: '77777777-7777-4777-8777-777777777777', designatedAt: '2026-12-01',
      })
      throw new Error('unexpected ' + url)
    })
    vi.stubGlobal('fetch', fetchMock)
    renderPanel()
    expect(await screen.findByText('EX-MINE')).toBeTruthy()
    expect(screen.queryByText('EX-OTHER')).toBeNull()
    await waitFor(() => expect(screen.getAllByText(/Not available for your roles|Pro vaše role nedostupné/).length).toBe(1))
    expect(await screen.findByTestId('protected-account-badge')).toBeTruthy()
    expect(screen.queryByText(/by-party read|podle party/)).toBeNull()
  })

  it('lists restricted accounts from account standing', async () => {
    session.roles = ['ROLE_LEGAL_COUNSEL', 'ROLE_OPERATOR']
    vi.stubGlobal('fetch', vi.fn(async (url: string) => url.startsWith('/api/legal-process')
      ? json({ items: [], hasMore: false })
      : json({ data: [
        { id: '77777777-7777-4777-8777-777777777777', standing: { mayDebit: false, mayCredit: true, restrictionReason: 'ACCOUNT_RESTRICTED' } },
        { id: '88888888-8888-4888-8888-888888888888', standing: { mayDebit: true, mayCredit: true, restrictionReason: null } },
      ] })))
    renderPanel()
    expect(await screen.findByText('77777777-7777-4777-8777-777777777777')).toBeTruthy()
    expect(screen.queryByText('88888888-8888-4888-8888-888888888888')).toBeNull()
  })
})

describe('protected-account failure mapping', () => {
  const t = (_cs: string, en: string) => en
  it('maps only FOUR_EYES_SAME_IDENTITY to the maker/checker message', () => {
    expect(protectedFailureText(t, 403, { code: 'FOUR_EYES_SAME_IDENTITY' })).toMatch(/different person/)
    expect(protectedFailureText(t, 403, {})).toMatch(/not permitted/)
    expect(protectedFailureText(t, 403, { code: 'FORBIDDEN' })).toMatch(/not permitted/)
    expect(protectedFailureText(t, 409, { refusal: 'VERSION_CONFLICT' })).toMatch(/changed meanwhile/)
  })
})
