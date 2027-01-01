// SPDX-License-Identifier: Apache-2.0
// The person who approves a protected-account request sees who filed it and which account was entered.
// A request stored without a filer reads "unknown"; a missing value is never left blank.

import { afterEach, describe, expect, it, vi } from 'vitest'
import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

vi.mock('next-auth/react', () => ({
  useSession: () => ({ data: { user: { name: 'approver', roles: ['ROLE_LEGAL_APPROVER'] } }, status: 'authenticated' }),
}))

import ProtectedAccountsPage from '@/app/legal-process/protected-accounts/page'

const REQUEST = '99999999-9999-4999-8999-999999999999'
const ENFORCED = '11111111-1111-4111-8111-111111111111'
const pending = {
  id: REQUEST, partyId: REQUEST, status: 'PENDING_APPROVAL', requestedOn: '2026-12-01', dueBy: '2026-12-20',
  operationalDueBy: '2026-12-18', courtNoticeLate: false, withdrawalPending: false, establishedLate: false,
  courtNoticeRecordedBy: 'intake', proposedBy: 'officer',
}

async function openPending(extra: object) {
  vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ ...pending, ...extra }), {
    status: 200, headers: { 'content-type': 'application/json' },
  })))
  render(<LanguageProvider><ProtectedAccountsPage /></LanguageProvider>)
  fireEvent.change(screen.getByLabelText(/UUID žádosti|Request UUID/), { target: { value: REQUEST } })
  fireEvent.submit(screen.getByRole('form', { name: /Otevřít žádost|Open request/ }))
  // The values must be on the screen where the decision is taken.
  expect(await screen.findByRole('button', { name: /Schválit návrh|Approve proposal/ })).toBeTruthy()
}
const valueOf = (term: RegExp) => screen.getByText(term).nextElementSibling?.textContent
const FILER = /^(Žádost zaznamenal|Request filed by)$/
const ACCOUNT = /^(UUID postiženého účtu v žádosti|Enforced account UUID on the request)$/

afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals() })

describe('protected-account approval view', () => {
  it('shows the filer and the entered account next to the approval', async () => {
    await openPending({ requestedBy: 'front-desk', enforcedAccountId: ENFORCED })
    expect(valueOf(FILER)).toBe('front-desk')
    expect(valueOf(ACCOUNT)).toBe(ENFORCED)
  })

  it.each([
    ['null', { requestedBy: null, enforcedAccountId: null }],
    ['absent', {}],
  ])('says so when the values are %s', async (_name, extra) => {
    await openPending(extra)
    expect(valueOf(FILER)).toMatch(/^(Neznámé|Unknown)$/)
    expect(valueOf(ACCOUNT)).toMatch(/^(Nezadáno|Not entered)$/)
  })

  it('still offers the approval to the person who filed the request', async () => {
    await openPending({ requestedBy: 'approver', enforcedAccountId: ENFORCED })
    expect(valueOf(FILER)).toBe('approver')
  })
})
