// SPDX-License-Identifier: Apache-2.0
// Protected-account status badge / summary and the front-line client-document hand-over:
// rendered (and fetched) only for the exact permission; failure reads "unknown", never "not protected".

import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import React from 'react'
import { render, screen, cleanup, waitFor, fireEvent } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { hasPermission } from '@/lib/auth/roles'

const session = vi.hoisted(() => ({ roles: [] as string[] }))
vi.mock('next-auth/react', () => ({ useSession: () => ({ data: { user: { roles: session.roles } }, status: 'authenticated' }) }))

import { ProtectedAccountBadge, ProtectionSummary } from '@/components/legal/ProtectionStatus'
import { ClientDocumentHandOver, clientDocumentProblem, CLIENT_DOCUMENT_MAX_BYTES } from '@/components/legal/ClientDocumentHandOver'
import { LegalPanel } from '@/components/party/LegalPanel'

const ACCOUNT = '77777777-7777-4777-8777-777777777777'
const PARTY = '44444444-4444-4444-4444-444444444444'
const REQUEST = '99999999-9999-4999-8999-999999999999'
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
const wrap = (node: React.ReactNode) => render(<LanguageProvider>{node}</LanguageProvider>)
const established = { protected: true, requestId: REQUEST, status: 'ESTABLISHED', designatedAccountId: ACCOUNT, designatedAt: '2026-12-01' }

beforeEach(() => { session.roles = [] })
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals() })

describe('account:protected-status permission', () => {
  it('mirrors the endpoint role set: front-line, four legal roles, compliance, audit; never admin or viewer', () => {
    for (const r of ['ROLE_OPERATOR', 'ROLE_SUPERVISOR', 'ROLE_LEGAL_INTAKE', 'ROLE_LEGAL_OFFICER', 'ROLE_LEGAL_APPROVER', 'ROLE_LEGAL_COUNSEL', 'ROLE_COMPLIANCE', 'ROLE_AUDITOR']) {
      expect(hasPermission([r], 'account:protected-status'), r).toBe(true)
    }
    for (const r of ['ROLE_ADMIN', 'ROLE_VIEWER', 'ROLE_LEGAL_SUPERVISOR', 'ROLE_API']) {
      expect(hasPermission([r], 'account:protected-status'), r).toBe(false)
    }
    expect(hasPermission(['ROLE_ADMIN', 'ROLE_OPERATOR', 'ROLE_COMPLIANCE', 'ROLE_AUDITOR', 'ROLE_DEMO'], 'account:protected-status')).toBe(false)
    expect(hasPermission(['ROLE_OPERATOR', 'ROLE_DEMO'], 'account:protected-client-document')).toBe(false)
  })

  it('client-document hand-over is front-line plus intake/officer only', () => {
    for (const r of ['ROLE_OPERATOR', 'ROLE_SUPERVISOR', 'ROLE_LEGAL_INTAKE', 'ROLE_LEGAL_OFFICER']) {
      expect(hasPermission([r], 'account:protected-client-document'), r).toBe(true)
    }
    for (const r of ['ROLE_ADMIN', 'ROLE_VIEWER', 'ROLE_LEGAL_APPROVER', 'ROLE_LEGAL_COUNSEL', 'ROLE_COMPLIANCE', 'ROLE_AUDITOR']) {
      expect(hasPermission([r], 'account:protected-client-document'), r).toBe(false)
    }
  })
})

describe('ProtectedAccountBadge', () => {
  it('renders nothing and fetches nothing without the permission', () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    session.roles = ['ROLE_ADMIN', 'ROLE_VIEWER']
    const { container } = wrap(<ProtectedAccountBadge accountId={ACCOUNT} />)
    expect(container.innerHTML).toBe('')
    expect(fetchMock).not.toHaveBeenCalled()
    cleanup()
    session.roles = ['ROLE_ADMIN', 'ROLE_OPERATOR', 'ROLE_COMPLIANCE', 'ROLE_AUDITOR', 'ROLE_DEMO']
    const demo = wrap(<ProtectedAccountBadge accountId={ACCOUNT} />)
    expect(demo.container.innerHTML).toBe('')
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('shows the badge for a protected account', async () => {
    session.roles = ['ROLE_OPERATOR']
    const fetchMock = vi.fn(async (url: string) => {
      expect(url).toBe(`/api/svc/account-service/api/v1/accounts/${ACCOUNT}/protection`)
      return json(established)
    })
    vi.stubGlobal('fetch', fetchMock)
    wrap(<ProtectedAccountBadge accountId={ACCOUNT} />)
    expect(await screen.findByTestId('protected-account-badge')).toBeTruthy()
  })

  it('shows no badge when not protected', async () => {
    session.roles = ['ROLE_OPERATOR']
    const fetchMock = vi.fn(async () => json({ protected: false }))
    vi.stubGlobal('fetch', fetchMock)
    wrap(<ProtectedAccountBadge accountId={ACCOUNT} />)
    await waitFor(() => expect(fetchMock).toHaveBeenCalled())
    await waitFor(() => expect(screen.queryByTestId('protection-loading')).toBeNull())
    expect(screen.queryByTestId('protected-account-badge')).toBeNull()
    expect(screen.queryByTestId('protection-unknown')).toBeNull()
  })

  it('says it is checking while the answer is outstanding', () => {
    session.roles = ['ROLE_OPERATOR']
    vi.stubGlobal('fetch', vi.fn(() => new Promise<Response>(() => {})))
    wrap(<ProtectedAccountBadge accountId={ACCOUNT} />)
    expect(screen.getByTestId('protection-loading').textContent).toMatch(/Ověřuji|Checking/)
  })

  it.each<[string, () => Promise<Response>]>([
    ['403', async () => json({ error: 'x' }, 403)],
    ['503', async () => json({ error: 'x' }, 503)],
    ['a lost connection', async () => { throw new TypeError('network') }],
  ])('shows "unknown" after %s, never the silence of "not protected"', async (_name, answer) => {
    session.roles = ['ROLE_OPERATOR']
    vi.stubGlobal('fetch', vi.fn(answer))
    wrap(<ProtectedAccountBadge accountId={ACCOUNT} />)
    expect((await screen.findByTestId('protection-unknown')).textContent).toMatch(/neznámá|unknown/)
    expect(screen.queryByTestId('protected-account-badge')).toBeNull()
  })
})

describe('ProtectionSummary', () => {
  it('reports a pending request as not protected, and an outage as unknown', async () => {
    session.roles = ['ROLE_COMPLIANCE']
    vi.stubGlobal('fetch', vi.fn(async () => json({ protected: false, requestId: REQUEST, status: 'PENDING_APPROVAL' })))
    wrap(<ProtectionSummary partyId={PARTY} />)
    expect(await screen.findByText(/pending approval/)).toBeTruthy()
    expect(screen.queryByTestId('protected-account-badge')).toBeNull()
    cleanup()
    vi.stubGlobal('fetch', vi.fn(async () => json({ error: 'x' }, 503)))
    wrap(<ProtectionSummary partyId={PARTY} />)
    expect(await screen.findByText(/state unknown|stav neznámý/)).toBeTruthy()
    expect(screen.queryByText(/No protected account|Není chráněný/)).toBeNull()
  })

  it('Customer 360: a front-line holder without legal:view sees only the protection card', async () => {
    session.roles = ['ROLE_SUPERVISOR']
    const fetchMock = vi.fn(async (url: string) => {
      expect(url).toBe(`/api/svc/account-service/api/v1/parties/${PARTY}/protection`)
      return json(established)
    })
    vi.stubGlobal('fetch', fetchMock)
    wrap(<LegalPanel partyId={PARTY} />)
    expect(await screen.findByTestId('protected-account-badge')).toBeTruthy()
    expect(screen.getByTestId('customer-360-protection')).toBeTruthy()
    expect(screen.queryByTestId('customer-360-legal')).toBeNull()
    expect(fetchMock).toHaveBeenCalledTimes(1)
  })
})

describe('ClientDocumentHandOver', () => {
  it('is hidden without the permission', () => {
    session.roles = ['ROLE_LEGAL_APPROVER', 'ROLE_ADMIN']
    const { container } = wrap(<ClientDocumentHandOver requestId={REQUEST} />)
    expect(container.innerHTML).toBe('')
  })

  it('pre-checks type and size', () => {
    expect(clientDocumentProblem(null)).toBeNull()
    expect(clientDocumentProblem({ size: 10, type: 'application/pdf' })).toBeNull()
    expect(clientDocumentProblem({ size: 10, type: 'text/html' })).toBe('type')
    expect(clientDocumentProblem({ size: CLIENT_DOCUMENT_MAX_BYTES + 1, type: 'image/png' })).toBe('size')
    expect(clientDocumentProblem({ size: 0, type: 'image/png' })).toBe('size')
  })

  it('posts a reference-only hand-over with an idempotency key to the request', async () => {
    session.roles = ['ROLE_OPERATOR']
    const fetchMock = vi.fn(async (_url: string, _init?: RequestInit) => json({ id: 'x', verification: 'UNVERIFIED' }, 201))
    vi.stubGlobal('fetch', fetchMock)
    wrap(<ClientDocumentHandOver requestId={REQUEST} />)
    fireEvent.change(screen.getByLabelText(/Hand-over reference|Reference předání/), { target: { value: 'branch-1' } })
    fireEvent.submit(screen.getByTestId('client-document-hand-over'))
    expect(await screen.findByText(/UNVERIFIED|NEOVĚŘENÝ/)).toBeTruthy()
    const [url, init] = fetchMock.mock.calls[0]
    expect(url).toBe(`/api/svc/account-service/api/v1/protected-account-requests/${REQUEST}/client-documents`)
    expect(init?.method).toBe('POST')
    expect((init?.headers as Record<string, string>)['Idempotency-Key']).toMatch(/^[0-9a-f-]{36}$/)
    expect(JSON.parse(init?.body as string)).toEqual({ kind: 'COURT_LETTER_COPY', reference: 'branch-1' })
  })

  it('empties the file field after success, so it never names a file that is no longer attached', async () => {
    session.roles = ['ROLE_OPERATOR']
    vi.stubGlobal('fetch', vi.fn(async () => json({ id: 'x' }, 201)))
    wrap(<ClientDocumentHandOver requestId={REQUEST} />)
    const file = screen.getByLabelText(/^(Soubor|File)/) as HTMLInputElement
    fireEvent.change(file, { target: { files: [new File(['x'], 'letter.pdf', { type: 'application/pdf' })] } })
    // jsdom cannot give a file input a value, so record the component's own assignment to it.
    const assigned: string[] = []
    Object.defineProperty(file, 'value', { configurable: true, get: () => 'letter.pdf', set: (v: string) => { assigned.push(v) } })
    fireEvent.change(screen.getByLabelText(/Hand-over reference|Reference předání/), { target: { value: 'branch-1' } })
    expect(assigned).toEqual([])
    fireEvent.submit(screen.getByTestId('client-document-hand-over'))
    expect(await screen.findByText(/UNVERIFIED|NEOVĚŘENÝ/)).toBeTruthy()
    expect(assigned).toEqual([''])
  })

  it('sends no file with a second hand-over when none was chosen after the first one succeeded', async () => {
    session.roles = ['ROLE_OPERATOR']
    const bodies: Record<string, unknown>[] = []
    vi.stubGlobal('fetch', vi.fn(async (_url: string, init?: RequestInit) => {
      bodies.push(JSON.parse(init?.body as string))
      return json({ id: 'x' }, 201)
    }))
    wrap(<ClientDocumentHandOver requestId={REQUEST} />)
    const handOver = async (reference: string, count: number) => {
      fireEvent.change(screen.getByLabelText(/Hand-over reference|Reference předání/), { target: { value: reference } })
      fireEvent.submit(screen.getByTestId('client-document-hand-over'))
      await waitFor(() => expect(bodies).toHaveLength(count))
      await waitFor(() => expect((screen.getByRole('button') as HTMLButtonElement).disabled).toBe(false))
    }
    const letter = new File(['x'], 'letter.pdf', { type: 'application/pdf' })
    fireEvent.change(screen.getByLabelText(/^(Soubor|File)/), { target: { files: [letter] } })
    await handOver('branch-1', 1)
    // The first one must really have carried the file, or the second assertion proves nothing.
    expect(bodies[0]).toEqual({
      kind: 'COURT_LETTER_COPY', reference: 'branch-1',
      fileName: 'letter.pdf', contentType: 'application/pdf', contentBase64: btoa('x'),
    })
    await handOver('branch-2', 2)
    expect(bodies[1]).toEqual({ kind: 'COURT_LETTER_COPY', reference: 'branch-2' })
  })

  it('sends one hand-over for a double click', async () => {
    session.roles = ['ROLE_OPERATOR']
    let answer!: (r: Response) => void
    const fetchMock = vi.fn(() => new Promise<Response>(resolve => { answer = resolve }))
    vi.stubGlobal('fetch', fetchMock)
    wrap(<ClientDocumentHandOver requestId={REQUEST} />)
    fireEvent.change(screen.getByLabelText(/Hand-over reference|Reference předání/), { target: { value: 'branch-1' } })
    const form = screen.getByTestId('client-document-hand-over')
    fireEvent.submit(form)
    fireEvent.submit(form)
    await waitFor(() => expect(fetchMock).toHaveBeenCalled())
    expect(fetchMock).toHaveBeenCalledTimes(1)
    answer(json({ id: 'x' }, 201))
    expect(await screen.findByText(/UNVERIFIED|NEOVĚŘENÝ/)).toBeTruthy()
    expect(fetchMock).toHaveBeenCalledTimes(1)
  })

  describe('idempotency key', () => {
    const REFERENCE = /Hand-over reference|Reference předání/
    const pdf = (content: string) => new File([content], 'letter.pdf', { type: 'application/pdf' })
    /** Submits and waits for the answer, so the next submit is a separate attempt. */
    async function attempts(answers: Array<() => Promise<Response>>, between: Array<() => void>) {
      session.roles = ['ROLE_OPERATOR']
      const keys: string[] = []
      vi.stubGlobal('fetch', vi.fn(async (_url: string, init?: RequestInit) => {
        keys.push((init?.headers as Record<string, string>)['Idempotency-Key'])
        return answers[keys.length - 1]()
      }))
      wrap(<ClientDocumentHandOver requestId={REQUEST} />)
      fireEvent.change(screen.getByLabelText(REFERENCE), { target: { value: 'branch-1' } })
      for (let i = 0; i < answers.length; i++) {
        if (i > 0) between[i - 1]()
        fireEvent.submit(screen.getByTestId('client-document-hand-over'))
        await waitFor(() => expect(keys).toHaveLength(i + 1))
        await waitFor(() => expect((screen.getByRole('button') as HTMLButtonElement).disabled).toBe(false))
      }
      return keys
    }
    const lost = async () => { throw new DOMException('timeout', 'TimeoutError') }
    const outage = async () => json({ error: 'x' }, 504)
    const stored = async () => json({ id: 'x' }, 201)
    const untouched = () => {}

    it('is reused when a failed submit is retried unchanged', async () => {
      const keys = await attempts([lost, outage, stored], [untouched, untouched])
      expect(new Set(keys).size).toBe(1)
    })

    it('changes after any edited input: reference, kind, or a file of the same name', async () => {
      const keys = await attempts([lost, lost, lost, lost, lost], [
        () => fireEvent.change(screen.getByLabelText(REFERENCE), { target: { value: 'branch-2' } }),
        () => fireEvent.change(screen.getByLabelText(/^(Druh|Kind)$/), { target: { value: 'OTHER' } }),
        () => fireEvent.change(screen.getByLabelText(/^(Soubor|File)/), { target: { files: [pdf('one')] } }),
        () => fireEvent.change(screen.getByLabelText(/^(Soubor|File)/), { target: { files: [pdf('two')] } }),
      ])
      expect(new Set(keys).size).toBe(5)
    })

    it('is dropped after success, so an identical later hand-over is a new one', async () => {
      const keys = await attempts([stored, stored], [
        () => fireEvent.change(screen.getByLabelText(REFERENCE), { target: { value: 'branch-1' } }),
      ])
      expect(keys[1]).not.toBe(keys[0])
    })
  })
})
