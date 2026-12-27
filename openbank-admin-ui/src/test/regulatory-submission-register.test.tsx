// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { webcrypto } from 'node:crypto'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import SubmissionRegisterPage from '@/app/regulatory/submissions/page'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { stepLabel } from '@/components/regulatory/registerLabels'
import { isApproved,
  loadRegisterPage, sha256Hex, statusesFor, toCsv, EMPTY_FILTER, type RegisterEntry,
} from '@/components/regulatory/submissionRegister'
import { hasPermission } from '@/lib/auth/roles'

const session = vi.hoisted(() => ({ roles: ['ROLE_OPERATOR'] as string[], id: 'checker', name: 'checker', accessToken: undefined as string | undefined }))
vi.mock('next-auth/react', () => ({
  useSession: () => ({ data: { user: { id: session.id, name: session.name, roles: session.roles, accessToken: session.accessToken } }, status: 'authenticated' }),
  signIn: vi.fn(),
}))

const json = (value: unknown, status = 200) => new Response(JSON.stringify(value), {
  status, headers: { 'content-type': 'application/json' },
})

beforeEach(() => { vi.stubGlobal('crypto', webcrypto) })
afterEach(() => { vi.unstubAllGlobals(); session.roles = ['ROLE_OPERATOR']; session.id = 'checker'; session.name = 'checker'; session.accessToken = undefined })

const statutoryRow = (id: string, revision: number, status: string, extra: Record<string, unknown> = {}) => ({
  id, catalogueId: 'cz-pension-cnb', returnCode: 'PSP10-12-FUND', entityId: 'fund-a', period: '2026-08',
  revision, status, dueDate: '2026-09-20', contentHash: 'h'.repeat(64), assembledBy: 'maker',
  assembledAt: '2026-09-01T08:00:00Z', approvedBy: null, submissionReference: null, acknowledgement: null, ...extra,
})

const finrepRow = (state: string, extra: Record<string, unknown> = {}) => ({
  id: '7d1d6a4e-0a7c-4f1a-9d6e-6b6f0b0c0a01', templateId: 'F01.01', referencePeriod: '2026-06-30', revision: 1,
  state, createdBy: 'maker', createdAt: '2026-07-01T08:00:00Z', packageHash: null, packagedBy: null,
  approvedBy: null, transportReference: null, acknowledgementReference: null, ...extra,
})

describe('stage filter', () => {
  it('maps one stage to each source’s own statuses, and a stage a source lacks to none', () => {
    expect(statusesFor('finrep', ['UNCERTAIN']).sort()).toEqual(['OUTCOME_UNKNOWN', 'SUBMITTING'])
    expect(statusesFor('statutory', ['AWAITING_APPROVAL'])).toEqual(['ASSEMBLED'])
    expect(statusesFor('withholding', ['ACCEPTED'])).toEqual([])
    expect(statusesFor('withholding', ['AWAITING_APPROVAL'])).toEqual(['ASSEMBLED'])
    expect(statusesFor('withholding', ['APPROVED'])).toEqual(['APPROVED'])
    expect(statusesFor('finrep', ['PREPARING']).sort()).toEqual(['DRAFT', 'VALIDATION_FAILED'])
  })

  it('never asks a source for everything when the chosen stage does not exist there', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    const page = await loadRegisterPage('withholding', { ...EMPTY_FILTER, stages: ['ACCEPTED'] }, null)
    expect(page).toEqual({ ok: true, entries: [], nextCursor: null, complete: true })
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('passes filters and the cursor to the keyset history endpoint', async () => {
    const fetchMock = vi.fn(async () => json({ data: [], pagination: { limit: 50, hasNextPage: false, nextCursor: null } }))
    vi.stubGlobal('fetch', fetchMock)
    await loadRegisterPage('finrep', { stages: ['APPROVED'], periodFrom: '2026-01-01', periodTo: '', code: 'F01.01' }, 'abc')
    const url = new URL(String(fetchMock.mock.calls[0][0]), 'http://x')
    expect(url.pathname).toBe('/api/svc/finrep-service/api/v1/finrep/submissions/history')
    expect(Object.fromEntries(url.searchParams)).toEqual({
      templateId: 'F01.01', state: 'APPROVED', periodFrom: '2026-01-01', limit: '50', cursor: 'abc',
    })
  })
})

describe('CSV export', () => {
  it('quotes delimiters and neutralises spreadsheet formulas', () => {
    const entry = { source: 'aml', id: '1', code: 'STR', subject: '=HYPERLINK("x")', period: '2026-01-01', revision: null,
      status: 'FILED', stage: 'FILED', dueDate: null, preparedBy: 'a,b', preparedAt: null, approvedBy: null,
      reference: null, answer: null, hash: null } satisfies RegisterEntry
    const [header, row] = toCsv([entry]).split('\r\n')
    expect(header.split(',')[0]).toBe('source')
    expect(row).toContain(`"'=HYPERLINK(""x"")"`)
    expect(row).toContain('"a,b"')
  })
})

describe('submission register page', () => {
  it('pages through history and reports a hash mismatch on the downloaded artefact', async () => {
    const content = 'PSP10|fund-a|2026-08\n'
    const goodHash = await sha256Hex(content)
    const fetchMock = vi.fn(async (input: string) => {
      const url = new URL(input, 'http://x')
      if (url.pathname.endsWith('/history')) {
        return url.searchParams.get('cursor')
          ? json({ data: [statutoryRow('b', 1, 'SUBMITTED', { submissionReference: 'CNB-1' })], pagination: { limit: 50, hasNextPage: false } })
          : json({ data: [statutoryRow('a', 2, 'APPROVED', { approvedBy: 'checker', contentHash: goodHash })], pagination: { limit: 50, hasNextPage: true, nextCursor: 'next' } })
      }
      if (url.pathname.endsWith('/timeline')) return json([{ kind: 'ASSEMBLED', actor: 'maker', at: '2026-09-01T08:00:00Z', detail: null }])
      if (url.pathname.endsWith('/revisions')) return json([statutoryRow('a', 2, 'APPROVED'), statutoryRow('b', 1, 'SUBMITTED')])
      if (url.pathname.endsWith('/artefact')) return new Response('tampered', { status: 200, headers: { 'X-Content-SHA256': goodHash } })
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: () => 'blob:x', revokeObjectURL: () => undefined }))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)

    expect((await screen.findByTestId('register-row-a')).textContent).toContain('maker / Vy')
    fireEvent.click(screen.getByRole('button', { name: 'Načíst další' }))
    expect(await screen.findByText('CNB-1')).toBeInTheDocument()

    fireEvent.click(screen.getAllByRole('button', { name: /PSP10-12-FUND/ })[0])
    expect(await screen.findByText(/^revize 1 ·/)).toBeInTheDocument()
    expect(await screen.findByText('Sestaveno')).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Stáhnout přesně to, co bylo schváleno' }))
    expect(await screen.findByText(/POZOR: otisk staženého souboru/)).toBeInTheDocument()
  })

  it('says a source refused instead of showing an empty history', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => json({ message: 'forbidden' }, 403)))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    expect(await screen.findByText(/Vaše role nemá k tomuto zdroji přístup/)).toBeInTheDocument()
    expect(screen.queryByText('Filtru neodpovídá žádné podání.')).not.toBeInTheDocument()
  })

  it('offers FINREP approval to a second person only, and shows the four-eyes refusal verbatim', async () => {
    const fetchMock = vi.fn(async (input: string, init?: RequestInit) => {
      const url = new URL(input, 'http://x')
      if (init?.method === 'POST') return json({ code: 'SELF_APPROVAL_NOT_ALLOWED', message: 'segregation of duties' }, 403)
      if (url.pathname.endsWith('/history')) return json({ data: [finrepRow('PACKAGED', { packagedBy: 'maker', packageHash: 'f'.repeat(64) })], pagination: { limit: 50, hasNextPage: false } })
      if (url.pathname.endsWith('/timeline')) return json([])
      return json({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    fireEvent.click(screen.getByRole('tab', { name: 'FINREP / COREP' }))
    fireEvent.click(await screen.findByRole('button', { name: 'F01.01' }))

    fireEvent.click(await screen.findByRole('button', { name: 'Schválit (druhá osoba)' }))
    await waitFor(() => expect(screen.getByText(/čtyři oči\)\. segregation of duties/)).toBeInTheDocument())
    expect(fetchMock.mock.calls.some(([u, i]) => String(u).endsWith('/approve') && i?.method === 'POST')).toBe(true)
  })

  it('shows a blocked package at once and lets the operator package again', async () => {
    let state = 'DRAFT'
    const posts: string[] = []
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = new URL(input, 'http://x')
      if (init?.method === 'POST') {
        posts.push(url.pathname)
        if (posts.length === 1) {
          state = 'VALIDATION_FAILED'
          return json({ code: 'PREFLIGHT_BLOCKED', message: 'preflight BLOCKED: UNCLASSIFIED_GL_ACCOUNT' }, 409)
        }
        state = 'PACKAGED'
        return json(finrepRow(state, { packagedBy: 'maker' }))
      }
      if (url.pathname.endsWith('/history')) return json({ data: [finrepRow(state)], pagination: { limit: 50, hasNextPage: false } })
      if (url.pathname.endsWith('/timeline')) {
        return json(state === 'DRAFT' ? [] : [{ kind: 'VALIDATION_FAILED', actor: 'checker', at: '2026-07-02T08:00:00Z', detail: 'UNCLASSIFIED_GL_ACCOUNT' }])
      }
      return json(finrepRow(state, state === 'PACKAGED' ? { packagedBy: 'maker' } : {}))
    }))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    fireEvent.click(screen.getByRole('tab', { name: 'FINREP / COREP' }))
    fireEvent.click(await screen.findByRole('button', { name: 'F01.01' }))

    fireEvent.click(await screen.findByRole('button', { name: 'Zmrazit čísla a zabalit' }))
    expect(await screen.findByText(/preflight BLOCKED: UNCLASSIFIED_GL_ACCOUNT/)).toBeInTheDocument()
    expect(await screen.findByText('Neprošlo kontrolou', { selector: 'li strong span' })).toBeInTheDocument()
    expect(screen.getByText('Neprošlo kontrolou', { selector: 'p strong span' })).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Zmrazit čísla a zabalit' }))
    expect(await screen.findByRole('button', { name: 'Schválit (druhá osoba)' })).toBeInTheDocument()
    expect(posts).toHaveLength(2)
  })

  it.each(['opens another row', 'closes the detail'])('a finished action keeps the selection when the user %s meanwhile', async what => {
    const a = finrepRow('PACKAGED', { packagedBy: 'maker' })
    const b = finrepRow('DRAFT', { id: '7d1d6a4e-0a7c-4f1a-9d6e-6b6f0b0c0a02', templateId: 'F02.00' })
    let finish: (r: Response) => void = () => undefined
    let reads = 0
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = new URL(input, 'http://x')
      if (init?.method === 'POST') return new Promise<Response>(resolve => { finish = resolve })
      if (url.pathname.endsWith('/history')) { reads += 1; return json({ data: [a, b], pagination: { limit: 50, hasNextPage: false } }) }
      if (url.pathname.endsWith('/timeline')) return json([])
      return json({ ...a, state: 'APPROVED', approvedBy: 'checker' })
    }))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    fireEvent.click(screen.getByRole('tab', { name: 'FINREP / COREP' }))
    fireEvent.click(await screen.findByRole('button', { name: 'F01.01' }))
    fireEvent.click(await screen.findByRole('button', { name: 'Schválit (druhá osoba)' }))
    const readsBefore = reads

    if (what === 'opens another row') fireEvent.click(screen.getByRole('button', { name: 'F02.00' }))
    else fireEvent.click(screen.getByRole('button', { name: 'Zavřít' }))
    finish(json({}))

    await waitFor(() => expect(reads).toBeGreaterThan(readsBefore))
    expect(await screen.findByRole('button', { name: 'F01.01' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Odeslat regulátorovi' })).not.toBeInTheDocument()
    if (what === 'opens another row') expect(screen.getByRole('heading', { name: /F02\.00/ })).toBeInTheDocument()
    else expect(screen.queryByRole('button', { name: 'Zavřít' })).not.toBeInTheDocument()
  })

  it('hides Approve from the person who packaged it', async () => {
    session.id = 'maker'; session.name = 'maker'
    vi.stubGlobal('fetch', vi.fn(async (input: string) => {
      const url = new URL(input, 'http://x')
      if (url.pathname.endsWith('/history')) return json({ data: [finrepRow('PACKAGED', { packagedBy: 'maker', packageHash: 'f'.repeat(64) })], pagination: { limit: 50, hasNextPage: false } })
      return json([])
    }))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    fireEvent.click(screen.getByRole('tab', { name: 'FINREP / COREP' }))
    fireEvent.click(await screen.findByRole('button', { name: 'F01.01' }))
    expect(await screen.findByText(/schválit ho musí jiná osoba/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Schválit (druhá osoba)' })).not.toBeInTheDocument()
  })
})

describe('permissions', () => {
  it('lets the reporting officer and auditor read the register but not operate FINREP', () => {
    expect(hasPermission(['ROLE_COMPLIANCE'], 'submission-register:view')).toBe(true)
    expect(hasPermission(['ROLE_AUDITOR'], 'submission-register:view')).toBe(true)
    expect(hasPermission(['ROLE_AUDITOR'], 'finrep-submissions:operate')).toBe(false)
    expect(hasPermission(['ROLE_OPERATOR'], 'finrep-submissions:operate')).toBe(true)
  })

  const UUID = '3a046823-5d47-4de1-9f3f-b1b2a953d2cc'
  const registerOf = (rows: unknown[]) => vi.fn(async (input: string) => {
    const url = new URL(input, 'http://x')
    if (url.pathname.endsWith('/history')) return json({ data: url.searchParams.get('status') ? [] : rows, pagination: { limit: 50, hasNextPage: false } })
    if (url.pathname.endsWith('/timeline')) return json([{ kind: 'ASSEMBLED', actor: UUID, at: '2026-09-01T08:00:00Z', detail: null }])
    if (url.pathname.endsWith('/artefact')) return new Response('draft', { status: 200, headers: { 'X-Content-SHA256': await sha256Hex('draft') } })
    return json([])
  })

  it('shows words and a shortened person id, with the raw code and full id in the tooltip', async () => {
    vi.stubGlobal('fetch', registerOf([statutoryRow('a', 1, 'ASSEMBLED', { assembledBy: UUID, entityId: 'company' })]))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    const row = await screen.findByTestId('register-row-a')
    expect(row).toHaveTextContent('Výkazy penzijní společnosti (ČNB)')
    expect(row).toHaveTextContent('Společnost')
    expect(row.textContent).not.toContain('cz-pension-cnb')
    expect(row.textContent).not.toContain(UUID)
    expect(row.querySelector(`[title="${UUID}"]`)).toHaveTextContent('3a046823…')
    expect(row.querySelector('[title="ASSEMBLED"]')).toHaveTextContent('Sestaveno, čeká na schválení')
  })

  it('keeps a state it has no name for visible as it is', async () => {
    vi.stubGlobal('fetch', registerOf([statutoryRow('a', 1, 'SOMETHING_NEW')]))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    expect(await screen.findByTestId('register-row-a')).toHaveTextContent('SOMETHING_NEW')
  })

  it('never calls unapproved content approved, on the button or after a matching download', async () => {
    const hash = await sha256Hex('draft')
    vi.stubGlobal('fetch', registerOf([statutoryRow('a', 1, 'ASSEMBLED', { contentHash: hash })]))
    vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: () => 'blob:x', revokeObjectURL: () => undefined }))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    fireEvent.click(await screen.findByRole('button', { name: 'PSP10-12-FUND' }))
    expect(screen.queryByRole('button', { name: /co bylo schváleno/ })).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Stáhnout návrh (zatím neschváleno)' }))
    expect(await screen.findByText(/Obsah zatím nikdo neschválil/)).toBeInTheDocument()
  })

  it('tells an empty source from a filter that matches nothing, and closes the detail when filtering', async () => {
    vi.stubGlobal('fetch', registerOf([statutoryRow('a', 1, 'ASSEMBLED')]))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    fireEvent.click(await screen.findByRole('button', { name: 'PSP10-12-FUND' }))
    expect(screen.getByRole('button', { name: 'Zavřít' })).toBeInTheDocument()
    fireEvent.click(screen.getByRole('checkbox', { name: 'Podáno' }))
    fireEvent.click(screen.getByRole('button', { name: 'Filtrovat' }))
    expect(await screen.findByText('Filtru neodpovídá žádné podání.')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Zavřít' })).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Zrušit filtr' }))
    fireEvent.click(screen.getByRole('tab', { name: 'Vyúčtování srážkové daně §38d' }))
    expect(await screen.findByText('Zatím tu není žádné podání.')).toBeInTheDocument()
  })

  it('recognises the reader by subject or login name, never by display name', async () => {
    session.id = UUID; session.name = 'Same Name'
    session.accessToken = `x.${btoa(JSON.stringify({ preferred_username: 'login' }))}.x`
    vi.stubGlobal('fetch', registerOf([
      statutoryRow('a', 1, 'ASSEMBLED', { assembledBy: UUID }), statutoryRow('b', 1, 'ASSEMBLED', { assembledBy: 'login' }),
      statutoryRow('c', 1, 'ASSEMBLED', { assembledBy: 'Same Name' }),
    ]))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    expect((await screen.findByTestId('register-row-a')).textContent).toContain('Vy / ')
    expect(screen.getByTestId('register-row-b').textContent).toContain('Vy / ')
    expect(screen.getByTestId('register-row-c').textContent).toContain('Same Name / ')
  })

  it('treats content as approved by its approver or its state, and a refused package as not', () => {
    const entry = (stage: string, approvedBy: string | null) => ({ stage, approvedBy }) as unknown as Parameters<typeof isApproved>[0]
    expect(isApproved(entry('REJECTED', 'x'))).toBe(true)
    expect(isApproved(entry('FILED', null))).toBe(true)
    expect(isApproved(entry('REJECTED', null))).toBe(false)
    expect(isApproved(entry('UNCERTAIN', null))).toBe(false)
  })

  it('shows a §38d filing whose amount is a JSON number, as the service sends it', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => json([{ id: 'w', period: '2026-08', status: 'OPEN', dueDate: '2026-09-30', totalTaxAmount: 10.5, currency: 'CZK' }])))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    fireEvent.click(screen.getByRole('tab', { name: 'Vyúčtování srážkové daně §38d' }))
    expect(await screen.findByTestId('register-row-w')).toHaveTextContent('10.5 CZK')
  })

  it('does not let a late page replace the list of another source', async () => {
    let release: (r: Response) => void = () => undefined
    vi.stubGlobal('fetch', vi.fn(async (input: string) => {
      const url = new URL(input, 'http://x')
      if (url.searchParams.get('cursor')) return new Promise<Response>(r => { release = r })
      if (url.pathname.endsWith('/history')) return json({ data: [statutoryRow('a', 1, 'ASSEMBLED')], pagination: { limit: 50, hasNextPage: true, nextCursor: 'n' } })
      return json([])
    }))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    fireEvent.click(await screen.findByRole('button', { name: /Načíst další/ }))
    fireEvent.click(screen.getByRole('tab', { name: 'Vyúčtování srážkové daně §38d' }))
    expect(await screen.findByText('Zatím tu není žádné podání.')).toBeInTheDocument()
    await act(async () => { release(json({ data: [], pagination: { limit: 50, hasNextPage: false } })) })
    expect(screen.getByText('Zatím tu není žádné podání.')).toBeInTheDocument()
  })

  it('closes the detail and ignores a left-over return code after switching tab', async () => {
    vi.stubGlobal('fetch', registerOf([statutoryRow('a', 1, 'ASSEMBLED')]))
    render(<LanguageProvider initialLanguage="cs"><SubmissionRegisterPage /></LanguageProvider>)
    await screen.findByTestId('register-row-a')
    fireEvent.change(screen.getByLabelText(/Kód výkazu/), { target: { value: 'PSP10-12-FUND' } })
    fireEvent.click(screen.getByRole('button', { name: 'Filtrovat' }))
    fireEvent.click(await screen.findByRole('button', { name: 'PSP10-12-FUND' }))
    expect(screen.getByRole('button', { name: 'Zavřít' })).toBeInTheDocument()
    fireEvent.click(screen.getByRole('tab', { name: 'Vyúčtování srážkové daně §38d' }))
    expect(await screen.findByText('Zatím tu není žádné podání.')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('tab', { name: /Statutární výkazy/ }))
    await screen.findByTestId('register-row-a')
    expect(screen.queryByRole('button', { name: 'Zavřít' })).not.toBeInTheDocument()
  })
})

describe('a submission settled by hand', () => {
  it('is not read as another transport attempt', () => {
    expect(stepLabel('ATTEMPT_SUBMITTED', 'operator-reconcile · SDAT-7 · checked with CNB').en).toBe('Confirmed by hand: sent')
    expect(stepLabel('ATTEMPT_FAILED', 'operator-reconcile').en).toBe('Confirmed by hand: not sent')
    expect(stepLabel('ATTEMPT_SUBMITTED', 'sdat · note about operator-reconcile').en).toBe('Submission attempt: sent')
  })
})
