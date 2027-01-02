// SPDX-License-Identifier: Apache-2.0
// @vitest-environment node
import { NextRequest } from 'next/server'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { auth } from '@/auth'
import { ROLES } from '@/lib/auth/roles'
import { assignmentActions } from '@/lib/agent/actions/caseAccess'
import type { ActionContext } from '@/lib/agent/actions/contract'

vi.mock('@/auth', () => ({ auth: vi.fn() }))
const id = 'a4d93145-fecc-421e-87a2-0123456789ab'
const activeId = 'c1427f99-6ae5-4db4-b59c-0123456789ab'
const start = Date.parse('2030-01-02T00:00:00Z')
const scope = { caseId: id, purpose: 'AML_INVESTIGATION', principalId: 'target', rootRef: 'aml-case:' + id }
const row = { ...scope, id, validFrom: new Date(start).toISOString(), validTo: new Date(start + 7200000).toISOString() }
const pending = { ...row, makerId: 'maker', status: 'PENDING', checkerId: null }
const upstream = vi.fn<typeof fetch>()
const ctx: ActionContext = {
  userId: 'staff-id', requestId: crypto.randomUUID(), roles: [ROLES.ADMIN], preparedAt: start,
  request: new NextRequest('https://admin.test/api/agent/operator-review'), signal: new AbortController().signal,
}
function login(name: string, roles: string[] = [ROLES.ADMIN]) {
  const token = 'header.' + Buffer.from(JSON.stringify({ preferred_username: name })).toString('base64url') + '.fixture'
  vi.mocked(auth).mockResolvedValue({ user: { id: ctx.userId, roles, accessToken: token } } as never)
  return token
}
const [queue, propose, decide, revoke] = assignmentActions
beforeEach(() => {
  vi.useFakeTimers()
  vi.setSystemTime(start)
  vi.stubGlobal('fetch', upstream.mockReset())
  login('checker')
})
afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

it('pins the exact expiry at preparation, sending only a pending maker proposal', async () => {
  const input = { ...scope, hours: 2 }
  const reviewed = await (await propose.review!(input, ctx)).json()
  vi.advanceTimersByTime(60000)
  expect(await (await propose.review!(input, ctx)).json()).toEqual(reviewed)
  expect(upstream).not.toHaveBeenCalled()
  upstream.mockResolvedValueOnce(Response.json(pending, { status: 201 }))
  const receipt = await propose.execute(input, { ...ctx, reviewed })
  expect(await receipt.json()).toEqual({ id, status: 'PENDING', validTo: row.validTo, independentApproval: true })
  expect(JSON.parse(String(upstream.mock.calls[0][1]?.body))).toEqual({ ...scope, validTo: row.validTo })
  expect((await propose.execute({ ...input, hours: 3 }, { ...ctx, reviewed })).status).toBe(409)
  expect(upstream).toHaveBeenCalledTimes(1)
})

it('requires staff admin at discovery and again at the service boundary', async () => {
  for (const action of assignmentActions) {
    expect(action.allowed!([ROLES.OPERATOR])).toBe(false)
    expect(action.allowed!([ROLES.ADMIN])).toBe(true)
  }
  login('checker', [ROLES.AUDITOR])
  expect((await decide.review!({ id }, ctx)).status).toBe(403)
  login('checker')
  expect((await revoke.review!({ id }, { ...ctx, roles: [ROLES.OPERATOR] })).status).toBe(403)
  expect(upstream).not.toHaveBeenCalled()
})

it.each(['maker', 'MAKER', 'target'])('prevents a checker identified as %s from granting access', async actor => {
  login(actor)
  upstream.mockResolvedValueOnce(Response.json([pending]))
  expect((await decide.review!({ id }, ctx)).status).toBe(403)
  expect(upstream).toHaveBeenCalledTimes(1)
})

it.each([true, false])('closes the immutable proposal for the independent disposition %s', async approve => {
  const status = approve ? 'APPROVED' : 'REJECTED'
  const token = login('checker')
  upstream.mockResolvedValueOnce(Response.json([pending])).mockResolvedValueOnce(Response.json({
    ...pending, status, checkerId: 'checker', assignmentId: approve ? activeId : null,
  }))
  const result = await decide.execute({ id, approve }, { ...ctx, reviewed: pending })
  expect(await result.json()).toEqual({ id, status, assignmentId: approve ? activeId : null })
  const [url, options] = upstream.mock.calls[1]
  expect(new URL(String(url)).pathname).toBe('/api/v1/context/assignment-proposals/' + id)
  expect(options?.method).toBe('PATCH')
  expect(new Headers(options?.headers).get('authorization')).toBe('Bearer ' + token)
  expect(JSON.parse(String(options?.body))).toEqual({ approve })
})

it('rejects stale decision evidence, including missing and duplicate records and domain conflicts', async () => {
  for (const list of [[], [pending, pending], [{ ...pending, status: 'APPROVED' }],
    [{ ...pending, caseId: activeId }], [{ ...pending, validTo: row.validFrom }]]) {
    upstream.mockResolvedValueOnce(Response.json(list))
    expect((await decide.execute({ id, approve: true }, { ...ctx, reviewed: pending })).ok).toBe(false)
  }
  expect(upstream.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  upstream.mockResolvedValueOnce(Response.json([pending])).mockResolvedValueOnce(new Response(null, { status: 409 }))
  expect((await decide.execute({ id, approve: true }, { ...ctx, reviewed: pending })).status).toBe(409)
})

it('revokes only the reviewed active grant and requires the no-content acknowledgment', async () => {
  upstream.mockResolvedValueOnce(Response.json([row])).mockResolvedValueOnce(new Response(null, { status: 204 }))
  expect(await (await revoke.execute({ id }, { ...ctx, reviewed: row })).json()).toEqual({ id, status: 'REVOKED' })
  expect(upstream.mock.calls[1][1]?.method).toBe('DELETE')
  expect(new URL(String(upstream.mock.calls[1][0])).pathname).toBe('/api/v1/context/assignment-proposals/assignments/' + id)
})

it('projects approved queue fields only and refuses an ambiguous proposal list', async () => {
  upstream.mockResolvedValueOnce(Response.json([pending])).mockResolvedValueOnce(Response.json([row]))
  for (const key of ['PENDING', 'ACTIVE']) {
    const response = await queue.execute({ queue: key }, ctx)
    expect(await response.json()).toEqual({ queue: key, atLimit: false, items: [
      { id, purpose: row.purpose, validFrom: row.validFrom, validTo: row.validTo },
    ] })
  }
  upstream.mockResolvedValueOnce(Response.json([pending, pending]))
  expect((await queue.execute({ queue: 'PENDING' }, ctx)).status).toBe(502)
})

it('refuses noncanonical authority references before creating a proposal', () => {
  for (const [purpose, rootRef] of [
    ['AML_INVESTIGATION', 'AML-CASE:' + id], ['INCIDENT_IMPACT', 'incident:' + id.toUpperCase()],
    ['AUTHORIZATION_REVIEW', 'delegation:' + id.toUpperCase()],
  ]) {
    expect(propose.validate!({ ...scope, purpose, rootRef, hours: 2 })).toBe(false)
  }
  expect(upstream).not.toHaveBeenCalled()
})
