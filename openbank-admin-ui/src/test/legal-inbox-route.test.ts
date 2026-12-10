// SPDX-License-Identifier: Apache-2.0
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'

const session = vi.hoisted(() => ({ value: null as null | { user: { accessToken?: string; roles: string[] } } }))
vi.mock('@/auth', () => ({ auth: vi.fn(async () => session.value) }))

const ID = '3f6f8d9a-2b7c-4e1a-9c5d-8a1f2b3c4d5e'
const ctx = (segments?: string[]) => ({ params: Promise.resolve({ segments }) })
function as(roles: string[], token = 'operator-token') { session.value = { user: { accessToken: token, roles } } }
function post(path: string, body: unknown, extra: Record<string, string> = { origin: 'http://localhost' }) {
  const text = JSON.stringify(body)
  return new NextRequest('http://localhost/api/legal-inbox' + path, {
    method: 'POST', body: text, headers: { 'content-type': 'application/json', 'content-length': String(text.length), ...extra },
  })
}

beforeEach(() => { vi.stubEnv('NEXTAUTH_URL', 'http://localhost') })
afterEach(() => { vi.unstubAllGlobals(); vi.unstubAllEnvs(); session.value = null })

describe('legal inbox BFF', () => {
  it('answers 401 without a session token and never calls upstream', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    const { GET } = await import('@/app/api/legal-inbox/[[...segments]]/route')
    expect((await GET(new NextRequest('http://localhost/api/legal-inbox'), ctx())).status).toBe(401)
    expect(fetchMock).not.toHaveBeenCalled()
  })
  it('denies a non-legal role before any upstream call', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_ADMIN', 'ROLE_OPERATOR', 'ROLE_COMPLIANCE', 'ROLE_LEGAL_INBOX_VIEW'])
    const { GET } = await import('@/app/api/legal-inbox/[[...segments]]/route')
    expect((await GET(new NextRequest('http://localhost/api/legal-inbox'), ctx())).status).toBe(403)
    expect(fetchMock).not.toHaveBeenCalled()
  })
  it('denies an assignment to a legal role without intake, before any upstream call', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    const { POST } = await import('@/app/api/legal-inbox/[[...segments]]/route')
    for (const role of ['ROLE_LEGAL_OFFICER', 'ROLE_LEGAL_APPROVER', 'ROLE_LEGAL_COUNSEL']) {
      as([role])
      const res = await POST(post(`/${ID}/assignment`, { team: 'LEGAL_REVIEW_CZ', expectedRevision: 0 }), ctx([ID, 'assignment']))
      expect(res.status, role).toBe(403)
    }
    expect(fetchMock).not.toHaveBeenCalled()
  })
  it('relays an intake assignment with the operator bearer', async () => {
    vi.stubEnv('LEGAL_PROCESS_SERVICE_URL', 'http://legal.test')
    const fetchMock = vi.fn(async () => new Response('{"status":"ok"}', { status: 200 })); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_LEGAL_INTAKE'])
    const { POST } = await import('@/app/api/legal-inbox/[[...segments]]/route')
    const res = await POST(post(`/${ID}/assignment`, { team: 'LEGAL_REVIEW_CZ', expectedRevision: 3, extra: 'dropped' }), ctx([ID, 'assignment']))
    expect(res.status).toBe(200)
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe(`http://legal.test/api/v1/legal-inbox/${ID}/assignment`)
    expect((init.headers as Record<string, string>).Authorization).toBe('Bearer operator-token')
    expect(JSON.parse(String(init.body))).toEqual({ team: 'LEGAL_REVIEW_CZ', expectedRevision: 3 })
  })
  it('relays only the debtor and expected revision for a court-notice attestation', async () => {
    vi.stubEnv('LEGAL_PROCESS_SERVICE_URL', 'http://legal.test')
    const fetchMock = vi.fn(async () => new Response('{"status":"ok"}', { status: 200 })); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_LEGAL_INTAKE'])
    const { POST } = await import('@/app/api/legal-inbox/[[...segments]]/route')
    const debtor = '7a1c85f0-74c2-4f9d-b4b2-9f44df53db01'
    const res = await POST(post(`/${ID}/court-notice-attestation`, {
      debtorPartyId: debtor, expectedRevision: 2, extra: 'dropped',
    }), ctx([ID, 'court-notice-attestation']))
    expect(res.status).toBe(200)
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe(`http://legal.test/api/v1/legal-inbox/${ID}/court-notice-attestation`)
    expect(JSON.parse(String(init.body))).toEqual({ debtorPartyId: debtor, expectedRevision: 2 })
  })
  it('rejects a malformed attestation and denies it without intake', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    const { POST } = await import('@/app/api/legal-inbox/[[...segments]]/route')
    as(['ROLE_LEGAL_OFFICER'])
    expect((await POST(post(`/${ID}/court-notice-attestation`, {
      debtorPartyId: ID, expectedRevision: 0,
    }), ctx([ID, 'court-notice-attestation']))).status).toBe(403)
    as(['ROLE_LEGAL_INTAKE'])
    for (const body of [{ debtorPartyId: 'not-a-uuid', expectedRevision: 0 }, { debtorPartyId: ID, expectedRevision: -1 }]) {
      expect((await POST(post(`/${ID}/court-notice-attestation`, body), ctx([ID, 'court-notice-attestation']))).status).toBe(400)
    }
    expect(fetchMock).not.toHaveBeenCalled()
  })
  it('refuses a cross-origin or origin-less write from intake', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_LEGAL_INTAKE'])
    const { POST } = await import('@/app/api/legal-inbox/[[...segments]]/route')
    const body = { team: 'LEGAL_REVIEW_CZ', expectedRevision: 0 }
    for (const extra of [{}, { origin: 'https://evil.test' }, { origin: 'http://internal-pod:3000' }, { 'sec-fetch-site': 'same-site' }, { 'sec-fetch-site': 'cross-site', origin: 'http://localhost' }]) {
      expect((await POST(post(`/${ID}/assignment`, body, extra), ctx([ID, 'assignment']))).status, JSON.stringify(extra)).toBe(400)
    }
    expect(fetchMock).not.toHaveBeenCalled()
  })
  it('denies an original download to the approver, who holds no evidence access', async () => {
    const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_LEGAL_APPROVER'])
    const { GET, POST } = await import('@/app/api/legal-inbox/[[...segments]]/route')
    expect((await GET(new NextRequest(`http://localhost/api/legal-inbox/${ID}/originals/message`), ctx([ID, 'originals', 'message']))).status).toBe(403)
    expect((await POST(post(`/${ID}/extract`, {}), ctx([ID, 'extract']))).status).toBe(403)
    expect(fetchMock).not.toHaveBeenCalled()
  })
  it('lets a legal officer read but 404s any path outside the allow-list', async () => {
    vi.stubEnv('LEGAL_PROCESS_SERVICE_URL', 'http://legal.test')
    const fetchMock = vi.fn(async () => new Response('{"items":[],"hasMore":false}', { status: 200 })); vi.stubGlobal('fetch', fetchMock)
    as(['ROLE_LEGAL_OFFICER'])
    const { GET } = await import('@/app/api/legal-inbox/[[...segments]]/route')
    expect((await GET(new NextRequest('http://localhost/api/legal-inbox?offset=50'), ctx())).status).toBe(200)
    expect(String(fetchMock.mock.calls[0][0])).toBe('http://legal.test/api/v1/legal-inbox?offset=50')
    expect((await GET(new NextRequest('http://localhost/api/legal-inbox/x'), ctx(['..', 'admin']))).status).toBe(404)
    expect(fetchMock).toHaveBeenCalledTimes(1)
  })
})
