// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { Suspense } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import FactoringPage from '@/app/factoring/page'
import FactoringInvoicePage from '@/app/factoring/invoices/[id]/page'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

const navigation = vi.hoisted(() => ({ query: '', replace: vi.fn() }))
vi.mock('next/navigation', () => ({
  useSearchParams: () => new URLSearchParams(navigation.query),
  useRouter: () => ({ replace: navigation.replace }),
}))
vi.mock('@/components/auth/AuthGuard', () => ({ AuthGuard: ({ children }: { children: React.ReactNode }) => children }))
vi.mock('@/lib/auth/useAuth', () => ({ useAuth: () => ({ hasPermission: () => true }) }))

const facilityId = '00000000-0000-4000-8000-000000000003'
const debtorIco = '00123456'
const invoice = {
  id: 'invoice-1', facilityId, sellerId: 'Synthetic Supplier', debtorIco, invoiceNumber: 'DEMO-1',
  originalValue: '100.00', outstandingValue: '100.00', fundedAmount: '80.00', collectedAmount: '0.00',
  creditedAmount: '0.00', recourseAmount: '0.00', dueDate: '2026-12-31', status: 'FUNDED',
}

function show(query: string) {
  navigation.query = query
  const fetcher = vi.fn(async (_url: string) => Response.json({ items: [{ receivable: invoice }], hasMore: false }))
  vi.stubGlobal('fetch', fetcher)
  const page = () => <LanguageProvider initialLanguage="en"><FactoringPage /></LanguageProvider>
  const view = render(page())
  const navigate = (next: string) => {
    navigation.query = next
    view.rerender(page())
  }
  return { fetcher, navigate }
}

afterEach(() => { cleanup(); vi.unstubAllGlobals(); navigation.replace.mockClear() })

describe('company invoice work list', () => {
  it.each([`facilityId=${facilityId}`, `debtorIco=${debtorIco}`])('keeps %s in status, search, clear, and detail navigation', async scope => {
    const { fetcher, navigate } = show(scope)
    const link = await screen.findByRole('link', { name: invoice.invoiceNumber })
    expect(link).toHaveAttribute('href', `/factoring/invoices/invoice-1?${scope}`)
    expect(screen.getByRole('link', { name: 'Show entire portfolio' })).toHaveAttribute('href', '/factoring')
    expect(screen.queryByRole('tab')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'New invoice' })).not.toBeInTheDocument()

    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'FUNDED' } })
    expect(navigation.replace).toHaveBeenLastCalledWith(`/factoring?${scope}&view=FUNDED`, { scroll: false })
    navigate(`${scope}&view=FUNDED`)
    const input = await screen.findByRole('textbox')
    fireEvent.change(input, { target: { value: 'DEMO 1' } })
    fireEvent.submit(input.closest('form')!)
    expect(navigation.replace).toHaveBeenLastCalledWith(`/factoring?${scope}&view=FUNDED&search=DEMO+1`, { scroll: false })
    navigate(`${scope}&view=FUNDED&search=DEMO+1`)
    expect(await screen.findByRole('link', { name: invoice.invoiceNumber })).toHaveAttribute(
      'href', `/factoring/invoices/invoice-1?${scope}&view=FUNDED&search=DEMO+1`,
    )
    fireEvent.click(screen.getByRole('button', { name: 'Clear filter' }))
    expect(navigation.replace).toHaveBeenLastCalledWith(`/factoring?${scope}`, { scroll: false })
    const requests = fetcher.mock.calls.map(([url]) => new URL(url, 'https://example.test'))
    const [key, value] = scope.split('=')
    expect(requests.every(url => url.pathname.endsWith('/receivables') && url.searchParams.get(key) === value)).toBe(true)
    expect(requests.at(-1)?.searchParams.get('search')).toBe('DEMO 1')
    expect(requests.at(-1)?.searchParams.get('status')).toBe('FUNDED')
  })

  it('returns from invoice detail to the exact scoped address', async () => {
    navigation.query = `facilityId=${facilityId}&view=FUNDED&search=DEMO+1`
    vi.stubGlobal('fetch', vi.fn(async () => new Response(null, { status: 404 })))
    await act(async () => {
      render(
        <LanguageProvider initialLanguage="en">
          <Suspense fallback={null}><FactoringInvoicePage params={Promise.resolve({ id: invoice.id })} /></Suspense>
        </LanguageProvider>,
      )
    })
    expect(await screen.findByRole('link', { name: 'Back to factoring' })).toHaveAttribute('href', `/factoring?${navigation.query}`)
  })

  it.each([
    'facilityId=', 'facilityId=not-a-uuid', 'debtorIco=123', 'debtorIco=12345678&debtorIco=12345678',
    `facilityId=${facilityId}&debtorIco=${debtorIco}`, 'debtorIco=12345678&tab=payments', 'debtoriCo=12345678',
    'debtorIco=12345678&view=unknown',
  ])('makes no portfolio request on a malformed link %s', async query => {
    const { fetcher } = show(query)
    expect(await screen.findByText('Invalid invoice selection')).toBeVisible()
    expect(fetcher).not.toHaveBeenCalled()
  })

  it('rejects a page from a service that ignored the requested scope', async () => {
    show('debtorIco=87654321')
    expect(await screen.findByRole('button', { name: 'Try again' })).toBeVisible()
    expect(screen.queryByText(invoice.invoiceNumber)).not.toBeInTheDocument()
  })
})
