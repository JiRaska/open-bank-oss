// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// #16327 U4: market passport grants — PROPOSE and REVOKE only.

import { readFileSync, readdirSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { NextRequest } from 'next/server'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/auth', () => ({ auth: vi.fn() }))

import { auth } from '@/auth'
import { hasPermission, pathAllowedByRoles, permissionForPath, ROLES } from '@/lib/auth/roles'
import { visibleNavigation } from '@/lib/navigation/catalog'
import { validateProposal, validateRevoke } from '@/lib/markets/grants'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { ProposeGrantForm, RevokeGrantForm } from '@/components/markets/GrantForms'

const GRANT = '3f2b6c1e-8a4d-4e2f-9b1a-7c6d5e4f3a2b'
const UUID_A = '11111111-2222-4333-8444-555555555555'
const DIGEST = 'a'.repeat(64)
const VALID = {
  bankId: UUID_A, establishmentId: UUID_A, offeringId: UUID_A, hostCountry: 'SK', mode: 'FOS',
  channel: 'online', customerSegment: 'retail', packSetDigest: DIGEST, evidenceRef: 'NOTIF-2026-001',
  effectiveFrom: '2027-01-01T00:00', effectiveUntil: '2028-01-01T00:00',
}
const session = (roles: string[]) => ({ user: { accessToken: 'operator-token', roles } })

function post(url: string, body: unknown) {
  return new NextRequest(url, { method: 'POST', body: typeof body === 'string' ? body : JSON.stringify(body) })
}
function lastCall() {
  const calls = vi.mocked(global.fetch).mock.calls
  return calls[calls.length - 1] as [string, RequestInit]
}

describe('proposal validation mirrors PassportGrantProposal.validate()', () => {
  it('accepts a valid proposal', () => { expect(validateProposal(VALID)).toEqual({}) })
  it.each([
    ['packSetDigest', 'A'.repeat(64), 'digest'],
    ['packSetDigest', 'a'.repeat(63), 'digest'],
    ['packSetDigest', 'g'.repeat(64), 'digest'],
    ['evidenceRef', '   ', 'required'],
    ['channel', 'x'.repeat(241), 'too_long'],
    ['hostCountry', 'CZ', 'host'],
    ['hostCountry', 'US', 'host'],
    ['mode', 'HOME', 'mode'],
    ['bankId', 'not-a-uuid', 'uuid'],
    ['effectiveUntil', '2027-01-01T00:00', 'interval'],
    ['effectiveUntil', '2026-06-01T00:00', 'interval'],
    ['effectiveFrom', 'tomorrow', 'datetime'],
  ])('rejects %s=%s as %s', (field, value, code) => {
    expect(validateProposal({ ...VALID, [field]: value })).toMatchObject({ [field]: code })
  })
  it('revoke needs a reason and an exact typed grant id', () => {
    expect(validateRevoke(GRANT, 'regulator withdrew notification', GRANT)).toEqual({})
    expect(validateRevoke(GRANT, '  ', GRANT).reason).toBe('required')
    expect(validateRevoke(GRANT, 'x'.repeat(241), GRANT).reason).toBe('too_long')
    expect(validateRevoke(GRANT, 'ok', GRANT.slice(0, -1)).confirmation).toBe('confirm')
    expect(validateRevoke(GRANT, 'ok', '').confirmation).toBe('confirm')
    expect(validateRevoke('nope', 'ok', 'nope').grantId).toBe('uuid')
  })
})

describe('role gating', () => {
  it('only catalogue authors may propose and only publishers may revoke', () => {
    expect(hasPermission([ROLES.CATALOG_AUTHOR], 'markets:grant:propose')).toBe(true)
    expect(hasPermission([ROLES.CATALOG_AUTHOR], 'markets:grant:revoke')).toBe(false)
    expect(hasPermission([ROLES.CATALOG_PUBLISH], 'markets:grant:revoke')).toBe(true)
    expect(hasPermission([ROLES.CATALOG_PUBLISH], 'markets:grant:propose')).toBe(false)
    for (const role of [ROLES.ADMIN, ROLES.OPERATOR, ROLES.CATALOG_READ, ROLES.VIEWER, ROLES.API]) {
      expect(hasPermission([role], 'markets:grant:propose'), role).toBe(false)
      expect(hasPermission([role], 'markets:grant:revoke'), role).toBe(false)
    }
  })
  it('routes resolve to the matching permission', () => {
    expect(permissionForPath('/markets/grants/new')).toBe('markets:grant:propose')
    expect(permissionForPath('/markets/grants')).toBe('markets:grant:revoke')
    expect(permissionForPath(`/markets/grants/${GRANT}`)).toBe('markets:grant:revoke')
  })
  it('each grant API route resolves to the permission its action needs', () => {
    expect(permissionForPath('/api/markets/grants/propose')).toBe('markets:grant:propose')
    expect(permissionForPath(`/api/markets/grants/revoke/${GRANT}`)).toBe('markets:grant:revoke')
    expect(permissionForPath('/api/markets/grants')).toBe('markets:grant:revoke')
  })
  it('a propose-only author can submit a proposal but cannot reach revoke', () => {
    const author = [ROLES.CATALOG_AUTHOR]
    expect(pathAllowedByRoles('/api/markets/grants/propose', author)).toBe(true)
    expect(pathAllowedByRoles(`/api/markets/grants/revoke/${GRANT}`, author)).toBe(false)
    expect(pathAllowedByRoles(`/api/markets/grants/revoke/${GRANT}`, [ROLES.CATALOG_PUBLISH])).toBe(true)
    expect(pathAllowedByRoles('/api/markets/grants/propose', [ROLES.CATALOG_PUBLISH])).toBe(false)
  })
  it('the forms post to the API paths the route map gates', () => {
    const src = readFileSync('src/components/markets/GrantForms.tsx', 'utf8')
    expect(src).toContain("'/api/markets/grants/propose'")
    expect(src).toContain('`/api/markets/grants/revoke/${encodeURIComponent(grantId)}`')
  })
  it('navigation shows each entry only to its role', () => {
    const hrefs = (roles: string[]) => visibleNavigation(roles).map(i => i.href)
    expect(hrefs([ROLES.CATALOG_AUTHOR])).toContain('/markets/grants/new')
    expect(hrefs([ROLES.CATALOG_AUTHOR])).not.toContain('/markets/grants')
    expect(hrefs([ROLES.CATALOG_PUBLISH])).toContain('/markets/grants')
    expect(hrefs([ROLES.CATALOG_PUBLISH])).not.toContain('/markets/grants/new')
    expect(hrefs([ROLES.ADMIN]).filter(h => h.startsWith('/markets'))).toEqual([])
  })
  it('no approve control exists in the market grant UI or BFF', () => {
    const files: string[] = []
    const walk = (d: string) => readdirSync(d).forEach(e => { const f = join(d, e); if (statSync(f).isDirectory()) walk(f); else files.push(f) })
    for (const d of ['src/app/markets', 'src/app/api/markets', 'src/components/markets']) walk(d)
    for (const f of files) expect(readFileSync(f, 'utf8'), f).not.toMatch(/\/approve\b|Approve grant|Schválit grant/)
  })
})

describe('BFF routes relay the bearer and map failures readably', () => {
  beforeEach(() => { vi.resetModules() })
  afterEach(() => { vi.restoreAllMocks() })

  async function propose(body: unknown = VALID) {
    const { POST } = await import('@/app/api/markets/grants/propose/route')
    return POST(post('http://localhost/api/markets/grants/propose', body))
  }
  async function revoke(id = GRANT, body: unknown = { reason: 'withdrawn' }) {
    const { POST } = await import('@/app/api/markets/grants/revoke/[grantId]/route')
    return POST(post(`http://localhost/api/markets/grants/revoke/${id}`, body), { params: Promise.resolve({ grantId: id }) })
  }

  it('propose forwards the operator bearer and returns the grant id', async () => {
    vi.mocked(auth).mockResolvedValue(session([ROLES.CATALOG_AUTHOR]) as never)
    global.fetch = vi.fn().mockResolvedValue(new Response(JSON.stringify({ grantId: GRANT }), { status: 201 }))
    const res = await propose()
    expect(res.status).toBe(201)
    expect(await res.json()).toEqual({ grantId: GRANT })
    const [url, init] = lastCall()
    expect(url).toMatch(/\/api\/v2\/passport-grants$/)
    expect(new Headers(init.headers).get('Authorization')).toBe('Bearer operator-token')
    const sent = JSON.parse(init.body as string)
    expect(sent.effectiveFrom).toMatch(/Z$/)
    expect(sent.packSetDigest).toBe(DIGEST)
  })

  it('refuses without a session and without the permission, before any fetch', async () => {
    global.fetch = vi.fn()
    vi.mocked(auth).mockResolvedValue(null as never)
    expect((await propose()).status).toBe(401)
    vi.mocked(auth).mockResolvedValue(session([ROLES.CATALOG_PUBLISH]) as never)
    const denied = await propose()
    expect(denied.status).toBe(403)
    expect(await denied.json()).toEqual({ error: 'forbidden' })
    vi.mocked(auth).mockResolvedValue(session([ROLES.CATALOG_AUTHOR]) as never)
    expect((await revoke()).status).toBe(403)
    expect(global.fetch).not.toHaveBeenCalled()
  })

  it('rejects an invalid proposal server-side without calling the backend', async () => {
    vi.mocked(auth).mockResolvedValue(session([ROLES.CATALOG_AUTHOR]) as never)
    global.fetch = vi.fn()
    const res = await propose({ ...VALID, packSetDigest: 'short' })
    expect(res.status).toBe(400)
    expect(await res.json()).toMatchObject({ error: 'invalid', fields: { packSetDigest: 'digest' } })
    expect((await propose('not json')).status).toBe(400)
    expect(global.fetch).not.toHaveBeenCalled()
  })

  it.each([
    [400, 400, 'invalid'], [403, 403, 'forbidden'], [401, 401, 'unauthorized'],
    [409, 409, 'conflict'], [500, 502, 'upstream_error'], [503, 502, 'upstream_error'],
  ])('backend %i maps to %i %s, never a 500 and never the upstream body', async (upstream, status, error) => {
    vi.mocked(auth).mockResolvedValue(session([ROLES.CATALOG_PUBLISH]) as never)
    global.fetch = vi.fn().mockResolvedValue(new Response('{"details":"internal stack"}', { status: upstream }))
    vi.spyOn(console, 'error').mockImplementation(() => {})
    const res = await revoke()
    expect(res.status).toBe(status)
    expect(await res.json()).toEqual({ error })
  })

  it('revoke relays the reason with the bearer and maps 204 to ok; network failure is 502', async () => {
    vi.mocked(auth).mockResolvedValue(session([ROLES.CATALOG_PUBLISH]) as never)
    global.fetch = vi.fn().mockResolvedValue(new Response(null, { status: 204 }))
    const res = await revoke(GRANT, { reason: '  regulator withdrew  ' })
    expect(res.status).toBe(200)
    const [url, init] = lastCall()
    expect(url).toMatch(new RegExp(`/api/v2/passport-grants/${GRANT}/revoke$`))
    expect(new Headers(init.headers).get('Authorization')).toBe('Bearer operator-token')
    expect(JSON.parse(init.body as string)).toEqual({ reason: 'regulator withdrew' })
    global.fetch = vi.fn().mockRejectedValue(new Error('ECONNREFUSED'))
    const down = await revoke()
    expect(down.status).toBe(502)
    expect(await down.json()).toEqual({ error: 'unreachable' })
  })

  it('revoke refuses a blank reason or non-UUID id before the backend', async () => {
    vi.mocked(auth).mockResolvedValue(session([ROLES.CATALOG_PUBLISH]) as never)
    global.fetch = vi.fn()
    expect((await revoke(GRANT, { reason: '  ' })).status).toBe(400)
    expect((await revoke('../approve', { reason: 'x' })).status).toBe(400)
    expect(global.fetch).not.toHaveBeenCalled()
  })
})

describe('forms', () => {
  afterEach(() => { vi.restoreAllMocks() })
  const wrap = (ui: React.ReactElement) => render(<LanguageProvider>{ui}</LanguageProvider>)

  it('propose form shows field errors and does not call the BFF when invalid', async () => {
    global.fetch = vi.fn()
    wrap(<ProposeGrantForm />)
    fireEvent.click(screen.getByRole('button', { name: /propose grant|navrhnout grant/i }))
    expect((await screen.findAllByRole('alert')).length).toBeGreaterThan(3)
    expect(global.fetch).not.toHaveBeenCalled()
  })

  it('revoke form requires the typed grant id and surfaces a 409 as readable text', async () => {
    global.fetch = vi.fn().mockResolvedValue(new Response(JSON.stringify({ error: 'conflict' }), { status: 409 }))
    wrap(<RevokeGrantForm grantId={GRANT} />)
    const button = screen.getByRole('button', { name: /revoke grant|odvolat grant/i })
    fireEvent.change(screen.getByLabelText(/revocation reason|důvod odvolání/i), { target: { value: 'withdrawn' } })
    fireEvent.change(screen.getByLabelText(/grant id confirmation|potvrzení id grantu/i), { target: { value: 'wrong' } })
    fireEvent.click(button)
    expect(global.fetch).not.toHaveBeenCalled()
    fireEvent.change(screen.getByLabelText(/grant id confirmation|potvrzení id grantu/i), { target: { value: GRANT } })
    fireEvent.click(button)
    await waitFor(() => expect(global.fetch).toHaveBeenCalledTimes(1))
    const status = await screen.findByRole('status')
    expect(status.textContent).not.toMatch(/409|HTTP/)
    expect(status.textContent).toMatch(/revoked|odvolaný/i)
  })
})
