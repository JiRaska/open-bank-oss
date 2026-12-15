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
    expect(fetchMock).not.toHaveBeenCalled()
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
  it('maps the case list and timeline onto the service paths', async () => {
    const fetchMock = ok('{"items":[],"hasMore":false}'); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_LEGAL_COUNSEL'])
    const { GET } = await import('@/app/api/legal-process/[[...segments]]/route')
    await GET(new NextRequest('http://localhost/api/legal-process/cases?offset=50'), ctx(['cases']))
    await GET(new NextRequest(`http://localhost/api/legal-process/cases/${ID}/timeline`), ctx(['cases', ID, 'timeline']))
    expect(fetchMock.mock.calls.map(c => (c as unknown as [string])[0])).toEqual([
      'http://legal.test/api/v1/legal-cases?offset=50', `http://legal.test/api/v1/legal-cases/${ID}/timeline`])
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
  it('relays a closed-enum refusal but no other upstream body', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('{"refusal":"MAKER_IS_CHECKER","detail":"secret"}', { status: 403 })))
    as(['ROLE_LEGAL_APPROVER'])
    const { POST } = await import('@/app/api/legal-process/[[...segments]]/route')
    const res = await POST(post(`/api/legal-process/replies/${ID}/approval`, { expectedVersion: 0, contentSha256: 'c'.repeat(64) }), ctx(['replies', ID, 'approval']))
    expect(await res.json()).toEqual({ error: 'legal_upstream_error', refusal: 'MAKER_IS_CHECKER' })
  })
})

describe('protected-account BFF', () => {
  it('lets a front-line operator read through legalForward without legal:view', async () => {
    const fetchMock = ok('{"id":"' + ID + '"}'); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_OPERATOR'])
    const { GET } = await import('@/app/api/legal-protected-accounts/[[...segments]]/route')

    expect((await GET(new NextRequest(`http://localhost/api/legal-protected-accounts/${ID}`), ctx([ID]))).status).toBe(200)
    expect(fetchMock).toHaveBeenCalledWith(`http://account.test/api/v1/protected-account-requests/${ID}`, expect.objectContaining({
      headers: expect.objectContaining({ Authorization: 'Bearer operator-token' }),
    }))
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
