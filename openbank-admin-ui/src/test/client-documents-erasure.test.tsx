// SPDX-License-Identifier: Apache-2.0
// Client documents of a protected-account request: list and GDPR erasure. Compliance and legal
// counsel only; a failed read is never shown as "no documents"; nothing is erased without a reason
// and an explicit confirmation.

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { hasPermission, ROLES } from '@/lib/auth/roles'

const session = vi.hoisted(() => ({ roles: [] as string[] }))
vi.mock('next-auth/react', () => ({ useSession: () => ({ data: { user: { roles: session.roles } }, status: 'authenticated' }) }))

import { ClientDocuments } from '@/components/legal/ClientDocuments'
import ProtectedAccountsPage from '@/app/legal-process/protected-accounts/page'

const REQUEST = '99999999-9999-4999-8999-999999999999'
const LIVE = '11111111-1111-4111-8111-111111111111'
const GONE = '22222222-2222-4222-8222-222222222222'
const LIST = `/api/legal-protected-accounts/${REQUEST}/client-documents`
const live = { id: LIVE, kind: 'IDENTITY_DOCUMENT', suppliedAt: '2026-12-01T09:00:00Z', erasedAt: null }
const gone = { id: GONE, kind: 'OTHER', suppliedAt: '2026-11-01T09:00:00Z', erasedAt: '2026-11-20T10:00:00Z' }
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
const show = (refreshKey = 0) => <LanguageProvider><ClientDocuments requestId={REQUEST} refreshKey={refreshKey} /></LanguageProvider>

const EMPTY = /Žádné dokumenty klienta|No client documents/
const ERASE = /^(Vymazat|Erase): /
const SUBMIT = /^(Nevratně vymazat|Erase permanently)$/

/** GET answers with the list, POST with `erasure()`; returns the POST calls. */
function serve(erasure: () => Promise<Response>, list: unknown[] = [gone, live]) {
  const posts: Array<[string, RequestInit]> = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    if (init?.method !== 'POST') return json(list)
    posts.push([url, init])
    return erasure()
  }))
  return posts
}
const key = ([, init]: [string, RequestInit]) => (init.headers as Record<string, string>)['Idempotency-Key']

async function openAndFill(reason = 'DATA_SUBJECT_REQUEST') {
  fireEvent.click(await screen.findByRole('button', { name: ERASE }))
  fireEvent.change(await screen.findByLabelText(/Důvod vymazání|Reason for erasure/), { target: { value: reason } })
  fireEvent.click(screen.getByRole('checkbox'))
}

beforeEach(() => { session.roles = ['ROLE_COMPLIANCE'] })
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals() })

describe('who sees client documents', () => {
  it('is exactly compliance and legal counsel', () => {
    expect(Object.values(ROLES).filter(r => hasPermission([r], 'account:protected-client-document-erase')).sort())
      .toEqual(['ROLE_COMPLIANCE', 'ROLE_LEGAL_COUNSEL'])
  })

  it('renders and fetches nothing for anyone else', () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    session.roles = Object.values(ROLES).filter(r => r !== 'ROLE_COMPLIANCE' && r !== 'ROLE_LEGAL_COUNSEL')
    expect(render(show()).container.innerHTML).toBe('')
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it.each(['ROLE_COMPLIANCE', 'ROLE_LEGAL_COUNSEL'])('lists for %s', async role => {
    session.roles = [role]
    serve(async () => json({}))
    render(show())
    expect(await screen.findByRole('table')).toBeTruthy()
    expect(fetch).toHaveBeenCalledWith(LIST, expect.objectContaining({ cache: 'no-store' }))
  })
})

describe('list states', () => {
  it('shows loading, then documents; an erased one is marked and has no button', async () => {
    let answer!: (r: Response) => void
    vi.stubGlobal('fetch', vi.fn(() => new Promise<Response>(resolve => { answer = resolve })))
    render(show())
    expect(screen.getByText(/Načítám dokumenty|Loading client documents/)).toBeTruthy()
    expect(screen.queryByText(EMPTY)).toBeNull()
    await act(async () => answer(json([{ ...gone, reference: 'SECRET-REF', fileName: 'secret.pdf' }, live])))
    const [, erasedRow, liveRow] = screen.getAllByRole('row')
    expect(within(erasedRow).getByText(/Vymazáno|Erased/)).toBeTruthy()
    expect(within(erasedRow).queryByRole('button', { name: /Vymazat|Erase/ })).toBeNull()
    expect(within(liveRow).getByRole('button', { name: ERASE })).toBeTruthy()
    expect(screen.queryByText(/Načítám dokumenty|Loading client documents/)).toBeNull()
    expect(document.body.innerHTML).not.toMatch(/SECRET-REF|secret\.pdf/)
  })

  it('says there are no documents only for a successful empty list', async () => {
    serve(async () => json({}), [])
    render(show())
    expect(await screen.findByText(EMPTY)).toBeTruthy()
  })

  it.each<[string, () => Promise<Response>, RegExp]>([
    ['403', async () => json({ error: 'legal_upstream_error' }, 403), /nemůžete zobrazit|may not view/],
    ['401', async () => json({ error: 'unauthorized' }, 401), /Vypršela relace|Session expired/],
    ['404', async () => json({ error: 'legal_upstream_error' }, 404), /Žádost nebyla nalezena|request was not found/],
    ['503', async () => json({ error: 'legal_upstream_error' }, 503), /nepodařilo načíst|could not be loaded/],
    ['a lost connection', async () => { throw new TypeError('network') }, /nepodařilo načíst|could not be loaded/],
    ['an unreadable body', async () => json({ items: [] }), /nepodařilo načíst|could not be loaded/],
  ])('never reads %s as "no documents"', async (_name, answer, copy) => {
    vi.stubGlobal('fetch', vi.fn(answer))
    render(show())
    expect(await screen.findByText(copy)).toBeTruthy()
    expect(screen.queryByText(EMPTY)).toBeNull()
    expect(screen.queryByRole('table')).toBeNull()
  })

  it('reads again on request after a failure, and when a new document was handed over', async () => {
    const fetchMock = vi.fn().mockResolvedValueOnce(json({}, 503)).mockResolvedValueOnce(json([])).mockResolvedValueOnce(json([live]))
    vi.stubGlobal('fetch', fetchMock)
    const view = render(show())
    fireEvent.click(await screen.findByRole('button', { name: /Zkusit znovu|Try again/ }))
    expect(await screen.findByText(EMPTY)).toBeTruthy()
    view.rerender(show(1))
    expect(await screen.findByRole('table')).toBeTruthy()
  })
})

describe('erasure', () => {
  it('needs both a reason and the confirmation, and offers no scheduler-only reason', async () => {
    const posts = serve(async () => json({ ...live, erasedAt: '2026-12-18T10:00:00Z' }))
    render(show())
    fireEvent.click(await screen.findByRole('button', { name: ERASE }))
    const reason = await screen.findByLabelText(/Důvod vymazání|Reason for erasure/)
    const submit = screen.getByRole('button', { name: SUBMIT }) as HTMLButtonElement
    expect(within(reason).getAllByRole('option').map(o => (o as HTMLOptionElement).value)).toEqual(['', 'DATA_SUBJECT_REQUEST', 'LEGAL_ORDER'])
    expect(submit.disabled).toBe(true)
    fireEvent.change(reason, { target: { value: 'LEGAL_ORDER' } })
    expect(submit.disabled).toBe(true)
    fireEvent.submit(screen.getByTestId('client-document-erasure'))
    expect(posts).toHaveLength(0)
    fireEvent.click(screen.getByRole('checkbox'))
    expect(submit.disabled).toBe(false)
  })

  it('posts the reason with an idempotency key and then shows the document as erased', async () => {
    const posts = serve(async () => json({ ...live, erasedAt: '2026-12-18T10:00:00Z' }))
    render(show())
    await openAndFill('LEGAL_ORDER')
    fireEvent.click(screen.getByRole('button', { name: SUBMIT }))
    expect(await screen.findByText(/nevratně vymazán|permanently erased/)).toBeTruthy()
    expect(posts).toHaveLength(1)
    expect(posts[0][0]).toBe(`${LIST}/${LIVE}/erasure`)
    expect(JSON.parse(posts[0][1].body as string)).toEqual({ reason: 'LEGAL_ORDER' })
    expect(key(posts[0])).toMatch(/^[0-9a-f-]{36}$/)
    expect(screen.queryByRole('button', { name: ERASE })).toBeNull()
    await waitFor(() => expect(document.activeElement?.id).toBe('client-documents-title'))
  })

  it.each<[string, () => Promise<Response>, RegExp]>([
    ['a refusal', async () => json({}, 403), /nemáte oprávnění|not permitted/],
    ['an outage', async () => json({}, 503), /nepodařilo potvrdit|could not be confirmed/],
    ['a lost answer', async () => { throw new TypeError('network') }, /nepodařilo potvrdit|could not be confirmed/],
    ['a 200 without a tombstone', async () => json(live), /nepodařilo potvrdit|could not be confirmed/],
    ['a tombstone of another document', async () => json(gone), /nepodařilo potvrdit|could not be confirmed/],
  ])('does not claim success after %s', async (_name, answer, copy) => {
    serve(answer)
    render(show())
    await openAndFill()
    fireEvent.click(screen.getByRole('button', { name: SUBMIT }))
    expect((await screen.findByRole('alert')).textContent).toMatch(copy)
    expect(screen.queryByText(/nevratně vymazán\.|permanently erased\./)).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: /Ponechat dokument|Keep the document/ }))
    expect(await screen.findByRole('button', { name: ERASE })).toBeTruthy()
  })

  it('sends one erasure for a double click', async () => {
    let answer!: (r: Response) => void
    const posts = serve(() => new Promise<Response>(resolve => { answer = resolve }))
    render(show())
    await openAndFill()
    // Submitting the form directly also covers the second click that lands before the button is disabled.
    const form = screen.getByTestId('client-document-erasure')
    fireEvent.submit(form)
    fireEvent.submit(form)
    await waitFor(() => expect(posts.length).toBeGreaterThan(0))
    expect(posts).toHaveLength(1)
    await act(async () => answer(json({ ...live, erasedAt: '2026-12-18T10:00:00Z' })))
    expect(await screen.findByText(/nevratně vymazán|permanently erased/)).toBeTruthy()
    expect(posts).toHaveLength(1)
  })

  it('retries with the same key, and uses a new one when the reason changes', async () => {
    const posts = serve(async () => json({}, 503))
    render(show())
    await openAndFill()
    const submit = async (n: number) => {
      fireEvent.click(screen.getByRole('button', { name: SUBMIT }))
      await waitFor(() => expect(posts).toHaveLength(n))
      await screen.findByRole('alert')
      await waitFor(() => expect((screen.getByRole('button', { name: SUBMIT }) as HTMLButtonElement).disabled).toBe(false))
    }
    await submit(1)
    await submit(2)
    fireEvent.change(screen.getByLabelText(/Důvod vymazání|Reason for erasure/), { target: { value: 'LEGAL_ORDER' } })
    await submit(3)
    expect(key(posts[1])).toBe(key(posts[0]))
    expect(key(posts[2])).not.toBe(key(posts[0]))
  })
})

describe('protected-account request detail', () => {
  it('shows the documents of the opened request and reads them again after a hand-over', async () => {
    session.roles = ['ROLE_LEGAL_COUNSEL', 'ROLE_LEGAL_OFFICER']
    let lists = 0
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method === 'POST') return json({ id: LIVE }, 201)
      if (url === LIST) return json(lists++ === 0 ? [] : [live])
      return json({ id: REQUEST, partyId: REQUEST, status: 'READY', requestedOn: '2026-12-01', dueBy: '2026-12-20',
        operationalDueBy: '2026-12-18', courtNoticeLate: false, withdrawalPending: false, establishedLate: false })
    }))
    render(<LanguageProvider><ProtectedAccountsPage /></LanguageProvider>)
    fireEvent.change(screen.getByLabelText(/UUID žádosti|Request UUID/), { target: { value: REQUEST } })
    fireEvent.submit(screen.getByRole('form', { name: /Otevřít žádost|Open request/ }))
    expect(await screen.findByText(EMPTY)).toBeTruthy()
    fireEvent.change(screen.getByLabelText(/Reference předání|Hand-over reference/), { target: { value: 'branch-1' } })
    fireEvent.submit(screen.getByTestId('client-document-hand-over'))
    expect(await screen.findByRole('button', { name: ERASE })).toBeTruthy()
  })

  it("never carries a picked file or reference over to another debtor's newly recorded request", async () => {
    session.roles = ['ROLE_OPERATOR']
    const request = (id: string) => ({ id, partyId: id, status: 'READY', requestedOn: '2026-12-01', dueBy: '2026-12-20',
      operationalDueBy: '2026-12-18', courtNoticeLate: false, withdrawalPending: false, establishedLate: false })
    const handOvers: Array<{ url: string; body: unknown }> = []
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method !== 'POST') return json(request(REQUEST))
      if (!url.endsWith('/client-documents')) return json(request(LIVE), 201)
      handOvers.push({ url, body: JSON.parse(init.body as string) })
      return json({ id: GONE }, 201)
    }))
    render(<LanguageProvider><ProtectedAccountsPage /></LanguageProvider>)
    fireEvent.change(screen.getByLabelText(/UUID žádosti|Request UUID/), { target: { value: REQUEST } })
    fireEvent.submit(screen.getByRole('form', { name: /Otevřít žádost|Open request/ }))
    const reference = () => screen.getByLabelText(/Reference předání|Hand-over reference/) as HTMLInputElement
    fireEvent.change(await screen.findByLabelText(/^(Soubor|File)/), { target: { files: [new File(['debtor A'], 'a.pdf', { type: 'application/pdf' })] } })
    fireEvent.change(reference(), { target: { value: 'debtor-a' } })

    // Recording a new request replaces the open one without closing it first.
    fireEvent.change(screen.getByLabelText(/UUID dlužníka|Debtor UUID/), { target: { value: LIVE } })
    fireEvent.change(screen.getByLabelText(/Jméno dlužníka|Debtor legal name/), { target: { value: 'Debtor B' } })
    fireEvent.change(screen.getByLabelText(/Datum žádosti|Requested on/), { target: { value: '2026-12-01' } })
    fireEvent.click(screen.getByRole('checkbox'))
    fireEvent.submit(screen.getByRole('form', { name: /Nová žádost|New request/ }))
    await screen.findByText(/Žádost zaznamenána|Request recorded/)
    expect(reference().value).toBe('')

    fireEvent.change(reference(), { target: { value: 'debtor-b' } })
    fireEvent.submit(screen.getByTestId('client-document-hand-over'))
    await waitFor(() => expect(handOvers).toHaveLength(1))
    expect(handOvers[0].url).toContain(`/${LIVE}/client-documents`)
    expect(handOvers[0].body).toEqual({ kind: 'COURT_LETTER_COPY', reference: 'debtor-b' })
  })
})
