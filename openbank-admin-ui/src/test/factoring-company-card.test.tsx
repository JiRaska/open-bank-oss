// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import PartyDetailPage from '@/app/parties/[id]/page'
import { CompanyFactoringCard } from '@/components/factoring/company/CompanyFactoringCard'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

const session = vi.hoisted(() => ({ id: '00000000-0000-4000-8000-000000000001', roles: ['ROLE_VIEWER'], operatorId: 'desk-one', error: undefined as string | undefined }))
vi.mock('next/navigation', () => ({
  useParams: () => ({ id: session.id }),
  useRouter: () => ({ back: vi.fn() }),
}))
vi.mock('next-auth/react', () => ({
  useSession: () => ({ data: { user: { roles: session.roles, id: session.operatorId, error: session.error } }, status: 'authenticated' }),
  signIn: vi.fn(),
}))

const facility = { id: '00000000-0000-4000-8000-000000000002', used: '100.00', creditLimit: '400.00' }
const debtor = { debtorIco: '00123456', used: '25.00', creditLimit: '500.00' }
const company = { partyId: session.id, facility, debtor }
const endpoint = `/api/factoring/companies/${session.id}`

function renderDetail(partyType: string, role = 'ROLE_VIEWER') {
  return mountDetail(partyType, role).fetcher
}

function mountDetail(partyType: string, role = 'ROLE_VIEWER') {
  session.operatorId = 'desk-one'
  session.error = undefined
  session.roles = [role]
  const fetcher = vi.fn(async (input: RequestInfo | URL) => {
    const url = String(input)
    if (url.endsWith('/api/v1/parties/' + session.id)) {
      return Response.json({
        id: session.id, partyType, legalName: 'Synthetic Customer', email: 'masked@example.test',
        status: 'ACTIVE', kycStatus: 'APPROVED', piiMasked: true, registrationNumber: '********',
        createdAt: '2026-10-01T08:00:00Z', updatedAt: '2026-10-01T08:00:00Z',
      })
    }
    if (url === endpoint) return Response.json(company)
    return Response.json({}, { status: 404 })
  })
  vi.stubGlobal('fetch', fetcher)
  const { rerender } = render(<LanguageProvider initialLanguage="en"><PartyDetailPage /></LanguageProvider>)
  return { fetcher, rerender }
}

function renderCard(response: Response, language: 'cs' | 'en' = 'en') {
  const fetcher = vi.fn().mockResolvedValueOnce(response)
  vi.stubGlobal('fetch', fetcher)
  render(<LanguageProvider initialLanguage={language}><CompanyFactoringCard partyId={session.id} /></LanguageProvider>)
  return fetcher
}

afterEach(() => { cleanup(); vi.unstubAllGlobals() })

describe('company factoring limits', () => {
  it.each(['COMPANY', 'SOLE_TRADER'])('looks up %s by party ID and links each role to its own invoices', async partyType => {
    const fetcher = renderDetail(partyType)
    const panel = within(await screen.findByRole('region', { name: 'Factoring' }))
    expect(await panel.findByRole('link', { name: 'Sales invoices' })).toHaveAttribute('href', `/factoring?facilityId=${facility.id}`)
    expect(panel.getByRole('link', { name: 'Purchase invoices' })).toHaveAttribute('href', '/factoring?debtorIco=00123456')
    expect(panel.getByRole('img', { name: /Supplier: 25%/ })).toBeVisible()
    expect(panel.getByRole('img', { name: /Buyer: 5%/ })).toBeVisible()
    expect(fetcher.mock.calls.map(([url]) => String(url)).filter(url => url.includes('/factoring'))).toEqual([endpoint])
  })

  it('discards the previous officer’s company view when the session changes', async () => {
    const { fetcher, rerender } = mountDetail('COMPANY')
    const first = await screen.findByRole('region', { name: 'Factoring' })
    await within(first).findByRole('link', { name: 'Sales invoices' })
    session.operatorId = 'desk-two'
    fetcher.mockImplementation(() => new Promise<Response>(() => {}))
    rerender(<LanguageProvider initialLanguage="en"><PartyDetailPage /></LanguageProvider>)
    expect(first).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Sales invoices' })).toBeNull()
    await waitFor(() => expect(fetcher.mock.calls.filter(([url]) => String(url) === endpoint)).toHaveLength(2))
  })

  it('hides company exposure while the officer session has an error', async () => {
    const { fetcher, rerender } = mountDetail('COMPANY')
    const panel = await screen.findByRole('region', { name: 'Factoring' })
    await within(panel).findByRole('link', { name: 'Sales invoices' })
    session.error = 'RefreshAccessTokenError'
    rerender(<LanguageProvider initialLanguage="en"><PartyDetailPage /></LanguageProvider>)
    expect(panel).not.toBeInTheDocument()
    expect(fetcher.mock.calls.filter(([url]) => String(url) === endpoint)).toHaveLength(1)
  })

  it('blocks risk-only accounts at the party guard before loading company data', () => {
    const fetcher = renderDetail('COMPANY', 'ROLE_CREDIT_RISK')
    expect(fetcher).not.toHaveBeenCalled()
    expect(screen.queryByRole('region', { name: 'Factoring' })).not.toBeInTheDocument()
  })

  it.each([['COMPANY', 'ROLE_KYC'], ['INDIVIDUAL', 'ROLE_VIEWER'], ['TRUST', 'ROLE_OPERATOR']])(
    'does not query factoring for %s with %s', async (partyType, role) => {
      const fetcher = renderDetail(partyType, role)
      expect(await screen.findByText('masked@example.test')).toBeVisible()
      expect(screen.queryByRole('region', { name: 'Factoring' })).not.toBeInTheDocument()
      expect(fetcher.mock.calls.some(([url]) => String(url).includes('/factoring'))).toBe(false)
    },
  )

  it('shows only the matched role and preserves the exact currency fraction in Czech', async () => {
    renderCard(Response.json({ ...company, facility: null, debtor: { ...debtor, used: '25.78' } }), 'cs')
    expect(await screen.findByRole('link', { name: 'Přijaté faktury' })).toBeVisible()
    expect(screen.getByText(/25,78/)).toBeVisible()
    expect(screen.getByText(/Vazba na limit dodavatele/)).toBeVisible()
    expect(screen.queryByRole('heading', { name: 'Dodavatel' })).not.toBeInTheDocument()
  })

  it('treats a verified absence as empty, with no route to a wider portfolio', async () => {
    renderCard(Response.json({ ...company, facility: null, debtor: null }))
    expect(await screen.findByText(/No verified link/)).toBeVisible()
    expect(screen.queryByRole('link')).not.toBeInTheDocument()
  })

  it('announces denied access without exposing upstream details or financial links', async () => {
    renderCard(new Response('private failure', { status: 403 }))
    expect(await screen.findByRole('alert')).toHaveTextContent('Factoring access is restricted')
    expect(screen.queryByText('private failure')).not.toBeInTheDocument()
    expect(screen.queryByRole('link')).not.toBeInTheDocument()
  })

  it.each([
    { ...company, partyId: facility.id },
    { ...company, debtor: { ...debtor, debtorIco: '123&view=all' } },
    { ...company, facility: { ...facility, id: '' } },
    { ...company, debtor: { ...debtor, used: 0 } },
  ])('withholds both links on invalid evidence and retries the same party lookup', async raw => {
    const fetcher = renderCard(Response.json(raw))
    const retry = await screen.findByRole('button', { name: 'Try again' })
    expect(screen.queryByRole('link')).not.toBeInTheDocument()
    fetcher.mockResolvedValueOnce(Response.json({ ...company, debtor: null }))
    fireEvent.click(retry)
    expect(await screen.findByRole('link', { name: 'Sales invoices' })).toBeVisible()
    expect(screen.getAllByRole('link')).toHaveLength(1)
    expect(fetcher.mock.calls.map(([url]) => url)).toEqual([endpoint, endpoint])
  })
})
