// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest'
import { act, fireEvent, render, renderHook, screen } from '@testing-library/react'
import { useCommand } from '@/components/factoring/api'
import { receivableSchema, type Overview } from '@/components/factoring/contracts'
import { Attention } from '@/components/factoring/PortfolioOverview'
import { FactoringUnavailable } from '@/components/factoring/shared'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

const overview: Overview = {
  businessDate: '2026-12-18', stages: [], accountingFailed: 0, accountingInProgress: 0,
  overdue: { count: 0, amount: '0.00' }, unallocatedCash: { count: 0, amount: '0.00' },
}
const receivable = {
  id: 'i', facilityId: 'f', sellerId: 'S', debtorIco: '12345678', invoiceNumber: 'A', originalValue: '1.00', outstandingValue: '1.00', fundedAmount: '0.00',
  collectedAmount: '0.00', creditedAmount: '0.00', recourseAmount: '0.00', dueDate: '2026-12-31', status: 'VERIFIED',
}
afterEach(() => vi.unstubAllGlobals())

describe('attention', () => {
  it('says plainly that nothing needs solving, and lists only real problems', () => {
    const none = vi.fn()
    const view = render(<LanguageProvider><Attention overview={overview} view="all" onView={none} onPayments={none} /></LanguageProvider>)
    expect(screen.getByRole('status')).toHaveTextContent(/No problems to solve|Žádný problém/)
    view.rerender(<LanguageProvider><Attention overview={{ ...overview, accountingInProgress: 3 }} view="all" onView={none} onPayments={none} /></LanguageProvider>)
    expect(screen.getByRole('status')).toHaveTextContent(/(Being booked now|Právě se účtuje): 3/)
    const onView = vi.fn()
    view.rerender(<LanguageProvider><Attention overview={{ ...overview, accountingFailed: 2 }} view="all" onView={onView} onPayments={none} /></LanguageProvider>)
    expect(screen.getAllByRole('button')).toHaveLength(1)
    fireEvent.click(screen.getByRole('button'))
    expect(onView).toHaveBeenCalledWith('failed')
  })
})

describe('a service version without the overviews', () => {
  it('is named as such and shows no raw status', () => {
    render(<LanguageProvider><FactoringUnavailable kind="not_found" feature="x" onRetry={() => {}} /></LanguageProvider>)
    expect(screen.getByText(/no such overview yet|přehled ještě neumí/)).toBeInTheDocument()
    expect(document.body.textContent).not.toMatch(/404|HTTP/)
  })
})

describe('commands', () => {
  it('reuse the key after an unknown outcome and take a new one after a definite answer', async () => {
    const answers = [new Response('', { status: 503 }), new Response(JSON.stringify(receivable)), new Response(JSON.stringify(receivable))]
    const fetchMock = vi.fn(async (..._args: unknown[]) => answers.shift()!)
    vi.stubGlobal('fetch', fetchMock)
    const { result } = renderHook(() => useCommand())
    const send = () => act(() => result.current('/receivables/i/verification', {}, receivableSchema))
    await send(); await send(); await send()
    const keys = fetchMock.mock.calls.map(call => (call[1] as { headers: Record<string, string> }).headers['idempotency-key'])
    expect(keys[0]).toBe(keys[1])
    expect(keys[2]).not.toBe(keys[1])
  })

  it('take a new key once a reload shows the lost command was done', async () => {
    const fetchMock = vi.fn(async (..._args: unknown[]) => new Response('', { status: 503 }))
    vi.stubGlobal('fetch', fetchMock)
    const { result } = renderHook(() => useCommand())
    const credit = (bookings: number) => act(() => result.current('/receivables/i/credit-notes', { amount: '5.00' }, receivableSchema, bookings))
    await credit(1); await credit(1); await credit(2)
    const keys = fetchMock.mock.calls.map(call => (call[1] as { headers: Record<string, string> }).headers['idempotency-key'])
    expect(keys[0]).toBe(keys[1])
    expect(keys[2]).not.toBe(keys[1])
  })

  it('say an expired sign-in is not a missing permission', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status: 401 })))
    const { result } = renderHook(() => useCommand())
    expect(await result.current('/receipts', {}, receivableSchema)).toMatchObject({ ok: false, kind: 'signed_out' })
  })
})
