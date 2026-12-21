// SPDX-License-Identifier: Apache-2.0
import { Suspense } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act, fireEvent, render, screen } from '@testing-library/react'
import FactoringInvoicePage from '@/app/factoring/invoices/[id]/page'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

vi.mock('@/components/auth/AuthGuard', () => ({ AuthGuard: ({ children }: { children: React.ReactNode }) => children }))
vi.mock('@/lib/auth/useAuth', () => ({
  useAuth: () => ({ accessToken: null, roles: ['ROLE_OPERATOR'], hasPermission: () => true }),
}))

const invoice = {
  id: 'i', facilityId: 'f', sellerId: 'S', debtorIco: '12345678', invoiceNumber: 'A', originalValue: '100.00', outstandingValue: '100.00', fundedAmount: '80.00',
  collectedAmount: '0.00', creditedAmount: '0.00', recourseAmount: '0.00', dueDate: '2026-12-31', status: 'FUNDED',
}
const booking = (id: string, kind: string, status: string) => ({
  id, receivableId: 'i', sourceId: 'i', kind, status, amount: '80.00', entryDate: '2026-12-18', transactionId: 't', journalId: null, recordOnlyId: null, failure: null,
})
const event = (type: string, n: number) => ({ id: String(n), type, actor: 'alice', occurredAt: '2026-12-18T10:00:00Z', details: '' })

let operations: unknown[] | null
let events: unknown[]
let postResponse: unknown
let posts: { path: string; key: string }[]

const page = (params: Promise<{id: string}>) => <LanguageProvider><Suspense fallback={null}><FactoringInvoicePage params={params} /></Suspense></LanguageProvider>
async function show() {
  const params = Promise.resolve({ id: 'i' })
  let view!: ReturnType<typeof render>
  await act(async () => { view = render(page(params)) })
  await settle()
  return view
}

function delayedResponse() {
  let resolve!: (value: Response) => void
  const promise = new Promise<Response>(done => { resolve = done })
  return { promise, resolve }
}
const settle = () => act(async () => { await vi.advanceTimersByTimeAsync(0) })
const click = async (name: RegExp) => { fireEvent.click(screen.getByRole('button', { name })); await settle() }

beforeEach(() => {
  vi.useFakeTimers()
  posts = []
  postResponse = undefined
  events = [event('FUNDED', 1)]
  vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
    const url = String(input)
    if (init?.method === 'POST') {
      posts.push({ path: url, key: (init.headers as Record<string, string>)['idempotency-key'] })
      return postResponse === undefined ? new Response('', { status: 503 }) : Response.json(postResponse)
    }
    if (url.includes('/accounting-operations')) return operations ? Response.json(operations) : new Response('', { status: 500 })
    return Response.json(url.includes('/events') ? events : invoice)
  }))
})
afterEach(() => { vi.useRealTimers(); vi.unstubAllGlobals() })

describe('the invoice page', () => {
  it('isolates a new invoice from old data and a pending old refresh', async () => {
    const old = delayedResponse()
    const next = delayedResponse()
    let oldReads = 0
    vi.stubGlobal('fetch', vi.fn(async (input: string) => {
      const url = String(input)
      if (url.includes('/events')) return Response.json([])
      if (url.includes('/accounting-operations')) return url.includes('/receivables/i/') ? Response.json([booking('a', 'FUNDING', 'PENDING')]) : Response.json([])
      if (url.includes('/receivables/i')) return oldReads++ === 0 ? Response.json(invoice) : old.promise
      return next.promise
    }))
    const { rerender } = await show()
    expect(screen.getByRole('heading', { name: /Invoice A|Faktura A/ })).toBeInTheDocument()
    await act(async () => { await vi.advanceTimersByTimeAsync(5_000) })
    const nextParams = Promise.resolve({ id: 'j' })
    await act(async () => { rerender(page(nextParams)) })
    await settle()
    expect(screen.queryByRole('heading', { name: /Invoice A|Faktura A/ })).toBeNull()
    expect(screen.queryByRole('button', { name: /Match a payment|Přiřadit platbu/ })).toBeNull()
    next.resolve(Response.json({ ...invoice, id: 'j', invoiceNumber: 'B' }))
    await settle()
    old.resolve(Response.json({ ...invoice, invoiceNumber: 'Old late' }))
    await settle()
    expect(screen.getByRole('heading', { name: /Invoice B|Faktura B/ })).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: /Old late/ })).toBeNull()
  })

  it('disables funding until the current headroom refresh finishes', async () => {
    const delayed = delayedResponse()
    const free = { facilityHeadroom: '100.00', debtorHeadroom: '100.00', eligibleAdvance: '80.00', availableAdvance: '80.00' }
    let calls = 0
    let pending = true
    vi.stubGlobal('fetch', vi.fn(async (input: string) => {
      const url = String(input)
      if (url.includes('/availability')) return calls++ === 0 ? Response.json(free) : delayed.promise
      if (url.includes('/events')) return Response.json([])
      if (url.includes('/accounting-operations')) return pending ? new Response('', { status: 503 }) : Response.json([])
      return Response.json({ ...invoice, status: 'APPROVED' })
    }))
    await show()
    pending = false
    await act(async () => { await vi.advanceTimersByTimeAsync(5_000) })
    expect(calls).toBe(2)
    expect(screen.queryByRole('button', { name: /Book the advance|Zaúčtovat zálohu/ })).toBeNull()
    delayed.resolve(Response.json({ ...free, availableAdvance: '10.00' }))
    await settle()
    expect(screen.queryByRole('button', { name: /Book the advance|Zaúčtovat zálohu/ })).toBeNull()
    expect(screen.getByText(/does not cover the whole advance|na celou zálohu nestačí/)).toBeInTheDocument()
  })

  it('keeps refreshing after the bookings could not be read, and tells when one stops', async () => {
    operations = [booking('a', 'FUNDING', 'PENDING')]
    await show()
    operations = null
    await act(async () => { await vi.advanceTimersByTimeAsync(5_000) })
    expect(screen.getByText(/last refresh failed|Poslední obnovení se nepovedlo/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /Load again|Načíst znovu/ })).toBeInTheDocument()

    operations = [{ ...booking('a', 'FUNDING', 'FAILED'), failure: 'LEDGER_REFUSED:409:ACCOUNTING_DAY_CLOSED' }]
    await act(async () => { await vi.advanceTimersByTimeAsync(5_000) })
    expect(screen.queryByText(/last refresh failed|Poslední obnovení se nepovedlo/)).toBeNull()
    expect(screen.getByRole('heading', { name: /requires accounting intervention|vyžaduje zásah účtárny/ })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Retry the booking|Zopakovat účtování/ })).not.toBeInTheDocument()
    expect(posts).toHaveLength(0)
  })

  it('reads again by itself when the first read of the bookings failed', async () => {
    operations = null
    await show()
    operations = [{ ...booking('a', 'FUNDING', 'FAILED'), failure: 'LEDGER_REFUSED:409' }]
    await act(async () => { await vi.advanceTimersByTimeAsync(5_000) })
    expect(screen.getByRole('button', { name: /Retry the booking|Zopakovat účtování/ })).toBeInTheDocument()
  })

  it('requires an accounting evidence check in the retry confirmation', async () => {
    operations = [{ ...booking('a', 'FUNDING', 'FAILED'), failure: 'LEDGER_REFUSED:422' }]
    await show()
    expect(screen.getByText(/entry may already exist in the ledger|Zápis už může být v hlavní knize/)).toBeInTheDocument()
    await click(/Retry the booking|Zopakovat účtování/)
    expect(screen.getByText(/Have you checked the ledger and customer transaction records|Ověřili jste s účtárnou hlavní knihu i transakční evidenci/)).toBeInTheDocument()
    expect(posts).toHaveLength(0)
  })

  it('does not send a retry when the bookings cannot be verified after opening confirmation', async () => {
    operations = [{ ...booking('a', 'FUNDING', 'FAILED'), failure: 'LEDGER_REFUSED:409' }]
    await show()
    await click(/Retry the booking|Zopakovat účtování/)
    operations = null
    await click(/Yes, confirm|Ano, potvrdit/)
    expect(posts).toHaveLength(0)
    expect(screen.queryByRole('button', { name: /Retry the booking|Zopakovat účtování/ })).toBeNull()
    expect(screen.queryByRole('button', { name: /Match a payment|Přiřadit platbu/ })).toBeNull()
  })

  it('does not allow money actions when the first booking lookup fails', async () => {
    operations = null
    await show()
    expect(screen.queryByRole('button', { name: /Match a payment|Přiřadit platbu/ })).toBeNull()
    expect(screen.queryByText(/issued a credit note|Dodavatel vystavil dobropis/)).toBeNull()
  })

  it('reports the current failed state on replay of a retry with a lost response', async () => {
    const failed = { ...booking('a', 'FUNDING', 'FAILED'), failure: 'LEDGER_REFUSED:409' }
    operations = [failed]
    await show()
    const retry = async () => { await click(/Retry the booking|Zopakovat účtování/); await click(/Yes, confirm|Ano, potvrdit/) }
    await retry()
    postResponse = failed
    await retry()
    expect(posts[1].key).toBe(posts[0].key)
    expect(screen.getByText(/Booking is still stopped by an error|Účtování je stále zastavené chybou/)).toBeInTheDocument()
    expect(screen.queryByText(/running again|běží znovu/)).toBeNull()
  })

  it('retries with a new key once the history shows the lost retry ran', async () => {
    operations = [{ ...booking('a', 'FUNDING', 'FAILED'), failure: 'LEDGER_REFUSED:409' }]
    await show()
    const retry = async () => { await click(/Retry the booking|Zopakovat účtování/); await click(/Yes, confirm|Ano, potvrdit/) }
    await retry()
    await retry()
    expect(posts[1].key).toBe(posts[0].key)
    events = [...events, event('ACCOUNTING_RETRY_REQUESTED', 2)]
    await retry()
    await retry()
    expect(posts.at(-1)!.key).not.toBe(posts[0].key)
  })

  it('refuses a credit note one cent above a large outstanding amount before confirmation', async () => {
    operations = [booking('a', 'FUNDING', 'RECORDED')]
    const large = { ...invoice, originalValue: '60000000000000000.00', outstandingValue: '60000000000000000.00' }
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = String(input)
      if (init?.method === 'POST') {
        posts.push({ path: url, key: (init.headers as Record<string, string>)['idempotency-key'] })
        return new Response('', { status: 503 })
      }
      if (url.includes('/accounting-operations')) return Response.json(operations)
      return Response.json(url.includes('/events') ? events : large)
    }))
    await show()
    const summary = screen.getByText(/issued a credit note|Dodavatel vystavil dobropis/)
    fireEvent.click(summary)
    await settle()
    const textbox = screen.getByRole('textbox')
    fireEvent.change(textbox, { target: { value: '60000000000000000.01' } })
    fireEvent.submit(textbox.closest('form')!)
    await settle()
    expect(screen.queryByRole('button', { name: /^(Yes|Ano)/ })).toBeNull()
    expect(posts).toHaveLength(0)
    fireEvent.change(textbox, { target: { value: '60000000000000000.00' } })
    fireEvent.submit(textbox.closest('form')!)
    await settle()
    expect(screen.getByRole('button', { name: /^(Yes|Ano)/ })).toBeInTheDocument()
    expect(posts).toHaveLength(0)
  })

  it('sends a second credit note with a new key once the first is booked', async () => {
    operations = [booking('a', 'FUNDING', 'RECORDED')]
    await show()
    const credit = async () => {
      const summary = screen.getByText(/issued a credit note|Dodavatel vystavil dobropis/)
      if (!screen.queryByRole('textbox')) { fireEvent.click(summary); await settle() }
      fireEvent.change(screen.getByRole('textbox'), { target: { value: '10' } })
      fireEvent.submit(screen.getByRole('textbox').closest('form')!)
      await settle()
      await click(/^(Yes|Ano)/)
    }
    await credit()
    operations = [...operations, booking('b', 'CREDIT_NOTE', 'RECORDED')]
    await credit()
    await credit()
    expect(posts).toHaveLength(3)
    expect(posts[1].key).toBe(posts[0].key)
    expect(posts[2].key).not.toBe(posts[0].key)
  })
})
