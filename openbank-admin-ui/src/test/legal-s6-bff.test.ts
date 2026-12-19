// SPDX-License-Identifier: Apache-2.0
// ADR-0397 S6 BFFs: legal-process (cases/replies/triage), account-service protected accounts,
// balance-service legal funds release. Each fails closed on role and origin before any upstream call.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'

const session = vi.hoisted(() => ({ value: null as null | { user: { accessToken?: string; roles: string[] } } }))
vi.mock('@/auth', () => ({ auth: vi.fn(async () => session.value) }))

const ID = '3f6f8d9a-2b7c-4e1a-9c5d-8a1f2b3c4d5e'
const KEY = '9a1f2b3c-4d5e-4e1a-9c5d-3f6f8d9a2b7c'
const ctx = (segments?: string[]) => ({ params: Promise.resolve({ segments }) })
const as = (roles: string[]) => { session.value = { user: { accessToken: 'operator-token', roles } } }
function post(url: string, body?: unknown, extra: Record<string, string> = { origin: 'http://localhost' }) {
  const text = body === undefined ? undefined : JSON.stringify(body)
  return new NextRequest('http://localhost' + url, {
    method: 'POST', body: text,
    headers: { ...(text ? { 'content-type': 'application/json', 'content-length': String(text.length) } : {}), ...extra },
  })
}
const ok = (json = '{}') => vi.fn(async () => new Response(json, { status: 200 }))

beforeEach(() => {
  vi.stubEnv('NEXTAUTH_URL', 'http://localhost')
  vi.stubEnv('LEGAL_PROCESS_SERVICE_URL', 'http://legal.test')
  vi.stubEnv('ACCOUNT_SERVICE_URL', 'http://account.test')
  vi.stubEnv('BALANCE_SERVICE_URL', 'http://balance.test')
})
afterEach(() => { vi.unstubAllGlobals(); vi.unstubAllEnvs(); session.value = null })

describe('legal-process BFF', () => {
  it('denies ADMIN and every non-legal role before any upstream call', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    const { GET } = await import('@/app/api/legal-process/[[...segments]]/route')
    for (const role of ['ROLE_ADMIN', 'ROLE_OPERATOR', 'ROLE_COMPLIANCE', 'ROLE_AUDITOR']) {
      as([role])
      expect((await GET(new NextRequest('http://localhost/api/legal-process/cases'), ctx(['cases']))).status, role).toBe(403)
    }
    // ADMIN alone costs one elevation lookup (no live elevation here) and never reaches a legal API.
    expect(fetchMock.mock.calls.map(c => String(c[0]))).toEqual(['http://legal.test/api/v1/admin-elevations/current'])
  })
  it('admits ADMIN only while legal-process-service reports a live elevation', async () => {
    const live = { id: ID, subject: 'admin', roles: ['ROLE_LEGAL_OFFICER'], access: 'READ', reason: 'r'.repeat(20), ticketRef: '#1',
      status: 'ACTIVE', grantedAt: null, expiresAt: new Date(Date.now() + 60_000).toISOString() }
    const fetchMock = vi.fn(async (url: string) => url.endsWith('/admin-elevations/current')
      ? new Response(JSON.stringify(live), { status: 200 })
      : new Response('{"items":[],"hasMore":false}', { status: 200 }))
    vi.stubGlobal('fetch', fetchMock)
    const { GET } = await import('@/app/api/legal-process/[[...segments]]/route')
    as(['ROLE_ADMIN'])
    expect((await GET(new NextRequest('http://localhost/api/legal-process/cases'), ctx(['cases']))).status).toBe(200)
    live.expiresAt = new Date(Date.now() - 1_000).toISOString()
    expect((await GET(new NextRequest('http://localhost/api/legal-process/cases'), ctx(['cases']))).status).toBe(403)
  })
  it('lets intake and approver no further than their API admits', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    const { GET, POST } = await import('@/app/api/legal-process/[[...segments]]/route')
    as(['ROLE_LEGAL_INTAKE'])
    expect((await GET(new NextRequest('http://localhost/api/legal-process/cases'), ctx(['cases']))).status).toBe(403)
    as(['ROLE_LEGAL_OFFICER'])
    expect((await POST(post(`/api/legal-process/replies/${ID}/approval`, { expectedVersion: 1, contentSha256: 'a'.repeat(64) }), ctx(['replies', ID, 'approval']))).status).toBe(403)
    as(['ROLE_LEGAL_APPROVER'])
    expect((await POST(post(`/api/legal-process/receipts/${ID}/replies`, { legalBasis: 'COURT_EXECUTOR' }), ctx(['receipts', ID, 'replies']))).status).toBe(403)
    expect((await POST(post(`/api/legal-process/receipts/${ID}/classification`, { restricted: true }), ctx(['receipts', ID, 'classification']))).status).toBe(403)
    expect(fetchMock).not.toHaveBeenCalled()
  })
  it('relays an approval with the bearer, the reviewed digest and version', async () => {
    const fetchMock = ok(); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_LEGAL_APPROVER'])
    const { POST } = await import('@/app/api/legal-process/[[...segments]]/route')
    const body = { expectedVersion: 2, contentSha256: 'b'.repeat(64) }
    expect((await POST(post(`/api/legal-process/replies/${ID}/approval`, body), ctx(['replies', ID, 'approval']))).status).toBe(200)
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe(`http://legal.test/api/v1/legal-replies/${ID}/approval`)
    expect((init.headers as Record<string, string>).Authorization).toBe('Bearer operator-token')
    expect(JSON.parse(String(init.body))).toEqual(body)
    expect(init.cache).toBe('no-store')
  })
  it('relays a failed-send requeue with its reviewed version and reason only for a supervisor', async () => {
    const fetchMock = ok()
    vi.stubGlobal('fetch', fetchMock)
    const { POST } = await import('@/app/api/legal-process/[[...segments]]/route')
    const body = { expectedVersion: 4, reason: 'Delivery failure reviewed' }
    const route = `/api/legal-process/replies/${ID}/requeue`
    const context = ctx(['replies', ID, 'requeue'])
    for (const role of ['ROLE_LEGAL_INTAKE', 'ROLE_LEGAL_OFFICER', 'ROLE_LEGAL_APPROVER', 'ROLE_LEGAL_COUNSEL']) {
      as([role])
      expect((await POST(post(route, body), context)).status, role).toBe(403)
    }
    expect(fetchMock).not.toHaveBeenCalled()

    as(['ROLE_LEGAL_SUPERVISOR'])
    expect((await POST(post(route, body), context)).status).toBe(200)
    expect(fetchMock).toHaveBeenCalledWith(
      `http://legal.test/api/v1/legal-replies/${ID}/requeue`,
      expect.objectContaining({ method: 'POST', body: JSON.stringify(body) }),
    )
  })
  it('maps the case list and timeline onto the service paths', async () => {
    const fetchMock = ok('{"items":[],"hasMore":false}'); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_LEGAL_COUNSEL'])
    const { GET } = await import('@/app/api/legal-process/[[...segments]]/route')
    await GET(new NextRequest('http://localhost/api/legal-process/cases?offset=50'), ctx(['cases']))
    await GET(new NextRequest(`http://localhost/api/legal-process/cases/${ID}/timeline`), ctx(['cases', ID, 'timeline']))
    expect(fetchMock.mock.calls.map(c => (c as unknown as [string])[0])).toEqual([
      'http://legal.test/api/v1/legal-cases?offset=50', `http://legal.test/api/v1/legal-cases/${ID}/timeline`])
  })
  it('relays case creation and versioned instrument revisions only for case writers', async () => {
    const fetchMock = ok()
    vi.stubGlobal('fetch', fetchMock)
    const { POST } = await import('@/app/api/legal-process/[[...segments]]/route')
    const instrument = {
      kind: 'INSOLVENCY', jurisdiction: 'CZ', subjectPartyId: ID,
      issuedAt: '2026-12-10T00:00:00Z', publishedAt: '2026-12-11T00:00:00Z',
      triggerAt: '2026-12-11T00:00:00Z', knownAt: '2026-12-12T00:00:00Z',
      authorityReference: 'CASE-REFERENCE', evidenceReference: 'evidence-reference',
      evidenceDigest: 'a'.repeat(64), packRevision: 'example-1', reviewData: { result: 'review' },
    }
    const operations = [
      { segments: ['cases'], suffix: '', body: { reference: 'CASE-REFERENCE', restricted: false, instrument } },
      {
        segments: ['cases', ID, 'instruments', KEY, 'revisions'],
        suffix: `/${ID}/instruments/${KEY}/revisions`,
        body: { expectedRevision: 7, instrument },
      },
    ]
    as(['ROLE_LEGAL_COUNSEL'])
    for (const { segments, body } of operations) {
      expect((await POST(post(`/api/legal-process/${segments.join('/')}`, body), ctx(segments))).status).toBe(403)
    }
    expect(fetchMock).not.toHaveBeenCalled()

    as(['ROLE_LEGAL_OFFICER'])
    for (const { segments, suffix, body } of operations) {
      expect((await POST(post(`/api/legal-process/${segments.join('/')}`, body), ctx(segments))).status).toBe(200)
      expect(fetchMock).toHaveBeenLastCalledWith(
        `http://legal.test/api/v1/legal-cases${suffix}`,
        expect.objectContaining({ method: 'POST', body: JSON.stringify(body) }),
      )
    }
    expect((await POST(post('/api/legal-process/cases', {}), ctx(['cases', ID, 'instruments', 'invalid', 'revisions']))).status).toBe(404)
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })
  it('refuses a cross-site write and unknown paths', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_LEGAL_OFFICER'])
    const { GET, POST } = await import('@/app/api/legal-process/[[...segments]]/route')
    expect((await POST(post(`/api/legal-process/cases/${ID}/assignment`, { expectedRevision: 1, assignee: 'x' }, { origin: 'https://evil.example' }), ctx(['cases', ID, 'assignment']))).status).toBe(400)
    expect((await GET(new NextRequest('http://localhost/api/legal-process/cases/not-a-uuid'), ctx(['cases', 'not-a-uuid']))).status).toBe(404)
    expect((await GET(new NextRequest('http://localhost/api/legal-process/admin'), ctx(['admin']))).status).toBe(404)
    expect(fetchMock).not.toHaveBeenCalled()
  })
  it('keeps only safe server filenames for reply downloads', async () => {
    as(['ROLE_LEGAL_OFFICER'])
    const { GET } = await import('@/app/api/legal-process/[[...segments]]/route')
    const req = new NextRequest(`http://localhost/api/legal-process/replies/${ID}/attachments/0`)
    const cases = [
      ['attachment; filename="reply-0.pdf"', 'attachment; filename="reply-0.pdf"'],
      ['attachment; filename="reply-0.zfo"', 'attachment; filename="reply-0.zfo"'],
      ['attachment; filename="reply-0.txt"', 'attachment; filename="reply-attachment-0"'],
    ]
    for (const [disposition, expected] of cases) {
      vi.stubGlobal('fetch', vi.fn(async () => new Response(Uint8Array.from([1, 2, 3]), {
        headers: { 'Content-Disposition': disposition },
      })))
      const res = await GET(req, ctx(['replies', ID, 'attachments', '0']))
      expect(res.headers.get('Content-Disposition')).toBe(expected)
      expect(res.headers.get('Content-Type')).toBe('application/octet-stream')
      expect(new Uint8Array(await res.arrayBuffer())).toEqual(Uint8Array.from([1, 2, 3]))
    }
  })
  it('relays a closed-enum refusal but no other upstream body', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('{"refusal":"MAKER_IS_CHECKER","detail":"secret"}', { status: 403 })))
    as(['ROLE_LEGAL_APPROVER'])
    const { POST } = await import('@/app/api/legal-process/[[...segments]]/route')
    const res = await POST(post(`/api/legal-process/replies/${ID}/approval`, { expectedVersion: 0, contentSha256: 'c'.repeat(64) }), ctx(['replies', ID, 'approval']))
    expect(await res.json()).toEqual({ error: 'legal_upstream_error', refusal: 'MAKER_IS_CHECKER' })
  })
})

describe('protected-account BFF', () => {
  it('uses the route-specific area permission for a live legal elevation', async () => {
    const live = { id: ID, subject: 'admin', roles: ['ROLE_LEGAL_INTAKE'], access: 'READ', reason: 'r'.repeat(20), ticketRef: '#1',
      status: 'ACTIVE', grantedAt: null, expiresAt: new Date(Date.now() + 60_000).toISOString() }
    const fetchMock = vi.fn(async (url: string) => url.endsWith('/admin-elevations/current')
      ? new Response(JSON.stringify(live), { status: 200 })
      : new Response('{"id":"' + ID + '"}', { status: 200 }))
    vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_ADMIN'])
    const { GET } = await import('@/app/api/legal-protected-accounts/[[...segments]]/route')

    expect((await GET(new NextRequest(`http://localhost/api/legal-protected-accounts/${ID}`), ctx([ID]))).status).toBe(200)
    expect(fetchMock.mock.calls.map(([url]) => url)).toEqual([
      'http://legal.test/api/v1/admin-elevations/current',
      `http://account.test/api/v1/protected-account-requests/${ID}`,
    ])
  })
  it('lets a front-line operator read through legalForward without legal:view', async () => {
    const fetchMock = ok('{"id":"' + ID + '"}'); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_OPERATOR'])
    const { GET } = await import('@/app/api/legal-protected-accounts/[[...segments]]/route')

    expect((await GET(new NextRequest(`http://localhost/api/legal-protected-accounts/${ID}`), ctx([ID]))).status).toBe(200)
    expect(fetchMock).toHaveBeenCalledWith(`http://account.test/api/v1/protected-account-requests/${ID}`, expect.objectContaining({
      headers: expect.objectContaining({ Authorization: 'Bearer operator-token' }),
    }))
  })
  it('lists and erases client documents for compliance and counsel only', async () => {
    const DOC = '22222222-2222-4222-8222-222222222222'
    const { GET, POST } = await import('@/app/api/legal-protected-accounts/[[...segments]]/route')
    const h = { origin: 'http://localhost', 'idempotency-key': KEY }
    const path = `/api/legal-protected-accounts/${ID}/client-documents`
    const list = () => GET(new NextRequest(`http://localhost${path}`), ctx([ID, 'client-documents']))
    const erase = () => POST(post(`${path}/${DOC}/erasure`, { reason: 'LEGAL_ORDER' }, h), ctx([ID, 'client-documents', DOC, 'erasure']))
    for (const role of ['ROLE_COMPLIANCE', 'ROLE_LEGAL_COUNSEL']) {
      const fetchMock = ok('[]'); vi.stubGlobal('fetch', fetchMock)
      as([role])
      const res = await list()
      expect(res.status, role).toBe(200)
      expect(res.headers.get('Cache-Control')).toBe('no-store')
      expect(fetchMock).toHaveBeenLastCalledWith(`http://account.test/api/v1/protected-account-requests/${ID}/client-documents`, expect.anything())
      expect((await erase()).status, role).toBe(200)
      expect(fetchMock).toHaveBeenLastCalledWith(`http://account.test/api/v1/protected-account-requests/${ID}/client-documents/${DOC}/erasure`,
        expect.objectContaining({ method: 'POST', body: '{"reason":"LEGAL_ORDER"}', headers: expect.objectContaining({ 'Idempotency-Key': KEY }) }))
    }
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    for (const role of ['ROLE_ADMIN', 'ROLE_OPERATOR', 'ROLE_SUPERVISOR', 'ROLE_LEGAL_OFFICER']) {
      as([role])
      expect((await list()).status, role).toBe(403)
      expect((await erase()).status, role).toBe(403)
    }
    // ADMIN costs one elevation lookup per request (none is live here); nobody refused reaches account-service.
    const lookup = 'http://legal.test/api/v1/admin-elevations/current'
    expect(fetchMock.mock.calls.map(c => String(c[0]))).toEqual([lookup, lookup])
  })
  it.each<[string, 'GET' | 'POST', string[]]>([
    ['an erasure of a malformed document id', 'POST', ['client-documents', 'not-a-uuid', 'erasure']],
    ['a POST to the document list', 'POST', ['client-documents']],
    ['an extra segment after the list', 'GET', ['client-documents', '22222222-2222-4222-8222-222222222222']],
    ['an extra segment after the erasure', 'POST', ['client-documents', '22222222-2222-4222-8222-222222222222', 'erasure', 'extra']],
    ['another action on a document', 'POST', ['client-documents', '22222222-2222-4222-8222-222222222222', 'content']],
  ])('answers 404 without calling the service for %s', async (_name, method, rest) => {
    const fetchMock = ok('[]'); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_COMPLIANCE'])
    const route = await import('@/app/api/legal-protected-accounts/[[...segments]]/route')
    const path = `/api/legal-protected-accounts/${[ID, ...rest].join('/')}`
    const req = method === 'GET' ? new NextRequest(`http://localhost${path}`)
      : post(path, { reason: 'LEGAL_ORDER' }, { origin: 'http://localhost', 'idempotency-key': KEY })
    expect((await route[method](req, ctx([ID, ...rest]))).status).toBe(404)
    expect(fetchMock).not.toHaveBeenCalled()
  })
  it('still requires the exact action permission after admitting front-line read', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_SUPERVISOR'])
    const { POST } = await import('@/app/api/legal-protected-accounts/[[...segments]]/route')
    const h = { origin: 'http://localhost', 'idempotency-key': KEY }

    expect((await POST(post(`/api/legal-protected-accounts/${ID}/proposal`, undefined, h), ctx([ID, 'proposal']))).status).toBe(403)
    expect(fetchMock).not.toHaveBeenCalled()
  })
  it('forwards the client idempotency key and refuses a write without one', async () => {
    const fetchMock = ok(); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_LEGAL_APPROVER'])
    const { POST } = await import('@/app/api/legal-protected-accounts/[[...segments]]/route')
    expect((await POST(post(`/api/legal-protected-accounts/${ID}/proposal/approve`), ctx([ID, 'proposal', 'approve']))).status).toBe(400)
    const res = await POST(post(`/api/legal-protected-accounts/${ID}/proposal/approve`, undefined, { origin: 'http://localhost', 'idempotency-key': KEY }), ctx([ID, 'proposal', 'approve']))
    expect(res.status).toBe(200)
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe(`http://account.test/api/v1/protected-account-requests/${ID}/proposal/approve`)
    expect((init.headers as Record<string, string>)['Idempotency-Key']).toBe(KEY)
  })
  it('admits each action only to its role', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    const { POST } = await import('@/app/api/legal-protected-accounts/[[...segments]]/route')
    const h = { origin: 'http://localhost', 'idempotency-key': KEY }
    as(['ROLE_LEGAL_OFFICER'])
    expect((await POST(post(`/api/legal-protected-accounts/${ID}/proposal/approve`, undefined, h), ctx([ID, 'proposal', 'approve']))).status).toBe(403)
    expect((await POST(post(`/api/legal-protected-accounts/${ID}/withdrawal/confirm`, undefined, h), ctx([ID, 'withdrawal', 'confirm']))).status).toBe(403)
    as(['ROLE_LEGAL_APPROVER'])
    expect((await POST(post(`/api/legal-protected-accounts/${ID}/proposal`, undefined, h), ctx([ID, 'proposal']))).status).toBe(403)
    as(['ROLE_LEGAL_SUPERVISOR'])
    expect((await POST(post('/api/legal-protected-accounts', { partyId: ID }, h), ctx([]))).status).toBe(403)
    expect(fetchMock).not.toHaveBeenCalled()
  })
})

describe('legal funds BFF', () => {
  it('uses the canonical UUID for the balance-service idempotency key on both steps', async () => {
    const fetchMock = ok()
    vi.stubGlobal('fetch', fetchMock)
    const { POST } = await import('@/app/api/legal-funds/[[...segments]]/route')
    const uppercaseId = ID.toUpperCase()
    for (const [role, op] of [['ROLE_LEGAL_SUPERVISOR', 'void-requests'], ['ROLE_LEGAL_APPROVER', 'void-approvals']]) {
      as([role])
      expect((await POST(post(`/api/legal-funds/disbursements/${uppercaseId}/${op}`), ctx(['disbursements', uppercaseId, op]))).status).toBe(200)
      expect(fetchMock).toHaveBeenLastCalledWith(
        `http://balance.test/api/v1/balances/legal/disbursements/${ID}/${op}`,
        expect.objectContaining({ headers: expect.objectContaining({ 'Idempotency-Key': ID }) }),
      )
    }
  })
  it('splits request (supervisor) from approval (approver) and pins the key to the transaction', async () => {
    const fetchMock = ok('{"outcome":"REQUESTED"}'); vi.stubGlobal('fetch', fetchMock)
    const { POST } = await import('@/app/api/legal-funds/[[...segments]]/route')
    as(['ROLE_LEGAL_APPROVER'])
    expect((await POST(post(`/api/legal-funds/disbursements/${ID}/void-requests`), ctx(['disbursements', ID, 'void-requests']))).status).toBe(403)
    as(['ROLE_LEGAL_SUPERVISOR'])
    expect((await POST(post(`/api/legal-funds/disbursements/${ID}/void-approvals`), ctx(['disbursements', ID, 'void-approvals']))).status).toBe(403)
    expect((await POST(post(`/api/legal-funds/disbursements/${ID}/void-requests`), ctx(['disbursements', ID, 'void-requests']))).status).toBe(200)
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe(`http://balance.test/api/v1/balances/legal/disbursements/${ID}/void-requests`)
    expect((init.headers as Record<string, string>)['Idempotency-Key']).toBe(ID)
  })
})
