// SPDX-License-Identifier: Apache-2.0

import { afterEach, describe, expect, it, vi } from 'vitest'
import React from 'react'
import { cleanup, render, screen } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import NewAccountPage from '@/app/accounts/new/page'

vi.mock('next/navigation', () => ({ useRouter: () => ({ push: vi.fn() }) }))
vi.mock('@/components/auth/AuthGuard', () => ({ AuthGuard: ({ children }: { children: React.ReactNode }) => <>{children}</> }))
vi.mock('@/components/party/PartySearch', () => ({ PartySearch: () => null }))

const row = (n: number, type: string, currency = 'CZK') => ({
  id: `00000000-2222-0000-0000-00000000000${n}`, code: `P${n}`, name: `Product ${n}`, type,
  currency, status: 'ACTIVE', termsAndConditions: [],
})

function openPage(catalogue: unknown[]) {
  vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify(catalogue), {
    status: 200, headers: { 'content-type': 'application/json' },
  })))
  render(<LanguageProvider><NewAccountPage /></LanguageProvider>)
}

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

describe('product choice on the account opening page', () => {
  it('offers the account products of a catalogue that also sells loans', async () => {
    openPage([row(1, 'LOAN'), row(2, 'CURRENT'), row(3, 'TERM_DEPOSIT'), row(4, 'SAVINGS')])

    await screen.findByRole('option', { name: /Product 2 \(P2\)/ })
    expect(screen.getByRole('option', { name: /Product 4 \(P4\)/ })).toBeInTheDocument()
    expect(screen.queryByRole('option', { name: /Product [13]/ })).toBeNull()
    expect(screen.getByRole('status')).toHaveTextContent('Product 3 (P3)')
    expect(screen.queryByText(/Catalog is unavailable/)).toBeNull()
  })

  it('falls back to manual entry when an account product is malformed', async () => {
    openPage([row(1, 'CURRENT', 'czk'), row(2, 'SAVINGS')])

    await screen.findByText(/Catalog is unavailable/)
    expect(screen.queryByRole('option', { name: /Product 2/ })).toBeNull()
  })
})
