// SPDX-License-Identifier: Apache-2.0

import { afterEach, describe, expect, it, vi } from 'vitest'
import React from 'react'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import NewAccountPage from '@/app/accounts/new/page'

vi.mock('next/navigation', () => ({ useRouter: () => ({ push: vi.fn() }) }))
vi.mock('@/components/auth/AuthGuard', () => ({ AuthGuard: ({ children }: { children: React.ReactNode }) => <>{children}</> }))
vi.mock('@/components/party/PartySearch', () => ({ PartySearch: () => null }))

const row = (n: number, type: string, currency = 'CZK') => ({
  id: `00000000-2222-0000-0000-00000000000${n}`, code: `P${n}`, name: `Product ${n}`, type,
  currency, status: 'ACTIVE', termsAndConditions: [],
})

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), {
  status, headers: { 'content-type': 'application/json' },
})

const studioId = (n: number) => `00000000-4444-3000-8000-00000000000${n}`
const DEPOSIT = 'org.openbank.banking.deposit'
const specification = (n: number, schema = DEPOSIT) => ({
  id: studioId(n), code: `S${n}`, schemaRef: { id: schema, version: 3 }, createdAt: '2026-12-19T00:00:00Z', revision: 0,
})
const offering = (n: number, countries: string[] = ['CZ']) => ({
  id: `00000000-5555-0000-0000-00000000000${n}`, specificationId: studioId(n), code: `S${n}`, revision: 0,
  market: { brands: [], segments: [], channels: [], countries, locales: [] },
})
const published = (n: number) => ({ ...row(n, 'SAVINGS'), id: studioId(n), code: `S${n}`, name: `Studio ${n}` })

interface Studio {
  specifications?: unknown[] | number
  offerings?: unknown[]
  byId?: Record<string, () => Response | Promise<Response>>
}

function openPage(catalogue: unknown[] | number, { specifications = [], offerings = [], byId = {} }: Studio = {}) {
  const fetcher = vi.fn(async (input: RequestInfo | URL) => {
    const url = String(input)
    if (url.includes('/api/v1/products?')) return typeof catalogue === 'number' ? json({}, catalogue) : json(catalogue)
    if (url.includes('/api/v2/specifications')) return typeof specifications === 'number' ? json({}, specifications) : json(specifications)
    if (url.includes('/api/v2/offerings')) return json(offerings)
    const id = url.split('/api/v1/products/')[1]
    return byId[id]?.() ?? json({ error: 'not found' }, 404)
  })
  vi.stubGlobal('fetch', fetcher)
  render(<LanguageProvider><NewAccountPage /></LanguageProvider>)
  return fetcher
}

const INCOMPLETE = /Not every Product Studio product could be loaded/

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
    expect(screen.getByText(/Product 3 \(P3\)/)).toHaveAttribute('role', 'status')
    expect(screen.queryByText(/Catalog is unavailable/)).toBeNull()
  })

  it('falls back to manual entry when an account product is malformed', async () => {
    openPage([row(1, 'CURRENT', 'czk'), row(2, 'SAVINGS')])

    await screen.findByText(/Catalog is unavailable/)
    expect(screen.queryByRole('option', { name: /Product 2/ })).toBeNull()
  })

  it('offers a product that exists only as a revision published in Product Studio', async () => {
    openPage([row(2, 'CURRENT')], {
      specifications: [specification(1), specification(2)],
      offerings: [offering(1), offering(2)],
      // S2 has no published revision, so its v1 read answers 404.
      byId: { [studioId(1)]: () => json(published(1)) },
    })

    const option = await screen.findByRole('option', { name: /Studio 1 \(S1\) · CZK/ })
    expect(option).toHaveValue(studioId(1))
    expect(screen.getByRole('option', { name: /Product 2 \(P2\)/ })).toBeInTheDocument()
    expect(screen.queryByRole('option', { name: /S2/ })).toBeNull()
    expect(screen.queryByText(INCOMPLETE)).toBeNull()

    fireEvent.change(screen.getByLabelText(/Product ID/), { target: { value: studioId(1) } })
    expect(screen.getByLabelText(/Account type/i)).toHaveValue('SAVINGS')
  })

  it('asks only for deposits that the domestic route accepts', async () => {
    const fetcher = openPage([row(2, 'CURRENT')], {
      specifications: [specification(1), specification(2, 'org.openbank.banking.loan'), specification(3), specification(4)],
      offerings: [offering(1, []), offering(2), offering(3, ['SK']), { ...offering(4), code: 'OTHER' }],
      byId: { [studioId(1)]: () => json(published(1)) },
    })

    await screen.findByRole('option', { name: /Studio 1/ })
    const reads = fetcher.mock.calls.map(([url]) => String(url)).filter(url => url.includes('/api/v1/products/'))
    expect(reads).toHaveLength(1)
    expect(reads[0]).toContain(studioId(1))
  })

  it('says the list may be incomplete when one Studio product cannot be read, and keeps the rest', async () => {
    openPage([row(2, 'CURRENT')], {
      specifications: [specification(1), specification(2)],
      offerings: [offering(1), offering(2)],
      byId: { [studioId(1)]: () => json(published(1)), [studioId(2)]: () => json({}, 503) },
    })

    await screen.findByText(INCOMPLETE)
    expect(screen.getByRole('option', { name: /Studio 1/ })).toBeInTheDocument()
    expect(screen.getByRole('option', { name: /Product 2/ })).toBeInTheDocument()
  })

  it('says that Studio products are still loading and keeps a choice made meanwhile', async () => {
    let answer = (_: Response) => {}
    const fetcher = openPage([row(2, 'CURRENT')], {
      specifications: [specification(1)], offerings: [offering(1)],
      byId: { [studioId(1)]: () => new Promise<Response>(resolve => { answer = resolve }) },
    })

    await screen.findByText(/Loading more products from Product Studio/)
    const select = screen.getByLabelText(/Product ID/)
    fireEvent.change(select, { target: { value: row(2, 'CURRENT').id } })
    await waitFor(() => expect(fetcher.mock.calls.some(([url]) => String(url).includes(studioId(1)))).toBe(true))
    answer(json(published(1)))

    await screen.findByRole('option', { name: /Studio 1/ })
    expect(select).toHaveValue(row(2, 'CURRENT').id)
    expect(screen.queryByText(/Loading more products/)).toBeNull()
  })

  it('refuses an answer about another product', async () => {
    openPage([row(2, 'CURRENT')], {
      specifications: [specification(1)], offerings: [offering(1)],
      byId: { [studioId(1)]: () => json(published(3)) },
    })

    await screen.findByText(INCOMPLETE)
    expect(screen.queryByRole('option', { name: /Studio 3/ })).toBeNull()
  })

  it('keeps the ordinary products when Product Studio cannot be listed', async () => {
    openPage([row(2, 'CURRENT')], { specifications: 503 })

    await screen.findByText(INCOMPLETE)
    expect(screen.getByRole('option', { name: /Product 2/ })).toBeInTheDocument()
    expect(screen.queryByText(/Catalog is unavailable/)).toBeNull()
  })
})
