// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import RegulatoryPage from '@/app/regulatory/page'
import { OverduePanel } from '@/components/regulatory/OverduePanel'
import { bankToday, loadOverdue } from '@/components/regulatory/overdueReturns'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

vi.mock('next-auth/react', () => ({ useSession: () => ({ data: null, status: 'authenticated' }), signIn: vi.fn() }))
afterEach(() => vi.unstubAllGlobals())

const json = (value: unknown, status = 200) => new Response(JSON.stringify(value), { status, headers: { 'content-type': 'application/json' } })
const row = (id: string, extra: Record<string, unknown> = {}) => ({
  id, catalogueId: 'cz-tax-information-exchange', returnCode: 'FATCA', entityId: 'company', period: '2025',
  revision: 1, status: 'ASSEMBLED', dueDate: '2026-06-30', ...extra,
})
const filing = (extra: Record<string, unknown> = {}) => ({
  id: 'w', period: '2026-08', status: 'OPEN', dueDate: '2026-09-30', totalTaxAmount: 10.5, currency: 'CZK', ...extra,
})
type Answers = { history?: unknown[]; filings?: unknown[]; breaches?: unknown[]; unchecked?: unknown[]; status?: Partial<Record<'history' | 'filings' | 'breaches', number>>; endless?: boolean }
const backend = ({ history = [], filings = [], breaches = [], unchecked = [], status = {}, endless = false }: Answers) => vi.fn(async (input: string) => {
  const path = new URL(input, 'http://x').pathname
  if (path.endsWith('/history')) return json({ data: history, pagination: { hasNextPage: endless, nextCursor: endless ? 'next' : null } }, status.history)
  if (path.endsWith('/deadline-status')) return json(status.breaches ? { message: 'not configured' } : { complete: unchecked.length === 0, breaches, unchecked }, status.breaches)
  if (path.endsWith('/tax/filings')) return json(filings, status.filings)
  return json({}, 404)
})
const TODAY = '2026-12-18'

describe('overdue filings', () => {
  it('finds a statutory return and a §38d period past their due date, oldest first', async () => {
    vi.stubGlobal('fetch', backend({ history: [row('a')], filings: [filing()] }))
    const report = await loadOverdue(TODAY)
    expect(report.items.map(i => [i.code, i.period, i.dueDate])).toEqual([['FATCA', '2025', '2026-06-30'], ['§38d', '2026-08', '2026-09-30']])
    expect(report).toMatchObject({ unread: [], denied: [], neverStartedKnown: true })
  })

  it('leaves out filed, accepted, not-yet-due and dry-run rows; the due day itself is not late', async () => {
    vi.stubGlobal('fetch', backend({
      history: [
        row('a', { status: 'SUBMITTED', period: '2021' }), row('b', { status: 'ACKNOWLEDGED', period: '2022' }),
        row('c', { dueDate: TODAY, period: '2023' }),
        row('d', { catalogueId: 'cz-gsft', returnCode: 'GSFT-DIW-TEST', period: '2026-11-14' }),
      ],
      filings: [filing({ status: 'FILED' })],
    }))
    expect((await loadOverdue(TODAY)).items).toEqual([])
  })

  it('lets the latest revision decide, whatever the order of the rows', async () => {
    vi.stubGlobal('fetch', backend({ history: [
      row('a1', { status: 'REJECTED' }), row('a2', { revision: 2, status: 'SUBMITTED' }),
      row('b2', { period: '2024', revision: 2, status: 'REJECTED' }), row('b1', { period: '2024', status: 'SUBMITTED' }),
    ] }))
    expect((await loadOverdue(TODAY)).items.map(i => [i.period, i.status])).toEqual([['2024', 'REJECTED']])
  })

  it('adds returns nobody started and does not repeat a started one', async () => {
    const breach = (period: string, kind: string) => ({ catalogueId: 'cz-tax-information-exchange', returnCode: 'FATCA', entityId: 'company', period, dueDate: '2025-06-30', kind })
    vi.stubGlobal('fetch', backend({ history: [row('a')], breaches: [breach('2024', 'NOT_ASSEMBLED'), breach('2025', 'NOT_SUBMITTED')] }))
    expect((await loadOverdue(TODAY)).items.map(i => [i.period, i.status])).toEqual([['2024', null], ['2025', 'ASSEMBLED']])
  })

  it('keeps a miss the service reports when the history could not be read', async () => {
    vi.stubGlobal('fetch', backend({ status: { history: 503 }, breaches: [{ catalogueId: 'cz-ceu', returnCode: 'CEUSIFE10', entityId: 'company', period: '2026-11', dueDate: '2026-12-01', kind: 'NOT_SUBMITTED' }] }))
    const report = await loadOverdue(TODAY)
    expect(report.items).toMatchObject([{ code: 'CEUSIFE10', status: null, started: true }])
    expect(report.unread).toEqual(['statutory'])
  })

  it('reports a capped read as incomplete instead of looping or looking clean', async () => {
    const fetchMock = backend({ endless: true })
    vi.stubGlobal('fetch', fetchMock)
    expect((await loadOverdue(TODAY)).unread).toEqual(['statutory'])
    expect(fetchMock.mock.calls.filter(([u]) => String(u).includes('/history'))).toHaveLength(10)
  })

  it('uses the Prague day', () => {
    expect(bankToday(new Date('2026-06-30T22:30:00Z'))).toBe('2026-07-01')
    expect(bankToday(new Date('2026-12-31T22:30:00Z'))).toBe('2026-12-31')
  })
})

describe('overdue panel', () => {
  const show = (node: React.ReactNode) => render(<LanguageProvider initialLanguage="cs">{node}</LanguageProvider>)

  it('is on the regulatory overview, so the next deadline cannot hide the missed one', async () => {
    vi.stubGlobal('fetch', backend({ history: [row('a')] }))
    show(<RegulatoryPage />)
    expect(await screen.findByRole('heading', { name: 'Po termínu (1)' })).toBeInTheDocument()
    expect(screen.getByText('FATCA · 2025').closest('li')).toHaveTextContent('termín byl 2026-06-30 · Sestaveno, čeká na schválení')
  })

  it('says all is in order only when everything could be checked', async () => {
    vi.stubGlobal('fetch', backend({}))
    show(<OverduePanel />)
    expect(await screen.findByText('Žádný sledovaný výkaz není po termínu.')).toBeInTheDocument()
  })

  it('lists a missed company deadline and names the returns it could not judge', async () => {
    vi.stubGlobal('fetch', backend({
      breaches: [{ catalogueId: 'cz-tax-information-exchange', returnCode: 'CRS', entityId: 'company', period: '2025', dueDate: '2026-06-30', kind: 'NOT_ASSEMBLED' }],
      unchecked: [{ catalogueId: 'cz-pension-cnb', returnCode: 'PSP30-12', reason: 'FUND_ROSTER_NOT_DECLARED' }],
    }))
    show(<OverduePanel />)
    expect((await screen.findByText('CRS · 2025')).closest('li')).toHaveTextContent('zatím nesestaveno')
    expect(screen.getByText(/není nastaven seznam fondů.*PSP30-12/)).toBeInTheDocument()
  })

  it('does not call an empty list clean while a return is unchecked', async () => {
    vi.stubGlobal('fetch', backend({ unchecked: [{ catalogueId: 'c', returnCode: 'PSP30-12', reason: 'SOMETHING_NEW' }] }))
    show(<OverduePanel />)
    expect(await screen.findByText(/SOMETHING_NEW.*PSP30-12/)).toBeInTheDocument()
    expect(screen.queryByText('Žádný sledovaný výkaz není po termínu.')).not.toBeInTheDocument()
  })

  it.each([
    ['history' as const, 503, /Nepodařilo se úplně načíst: Statutární výkazy/],
    ['filings' as const, 503, /Nepodařilo se úplně načíst: Vyúčtování srážkové daně/],
    ['history' as const, 401, /Nepodařilo se úplně načíst: Statutární výkazy/],
    ['breaches' as const, 401, /teď nelze zkontrolovat/],
    ['filings' as const, 403, /vaše role nemá přístup: Vyúčtování srážkové daně/],
    ['breaches' as const, 403, /nezačal sestavovat, vaše role nevidí/],
    ['breaches' as const, 503, /nikdo ani nezačal sestavovat, teď nelze zkontrolovat/],
  ])('never reads a refused %s request as "nothing overdue"', async (source, status, message) => {
    vi.stubGlobal('fetch', backend({ status: { [source]: status } }))
    show(<OverduePanel />)
    expect(await screen.findByText(message)).toBeInTheDocument()
    expect(screen.queryByText('Žádný sledovaný výkaz není po termínu.')).not.toBeInTheDocument()
  })
})
