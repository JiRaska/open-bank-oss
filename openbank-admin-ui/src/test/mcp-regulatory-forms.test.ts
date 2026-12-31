// SPDX-License-Identifier: Apache-2.0
// @vitest-environment node
import { createHash } from 'node:crypto'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { regulatoryForms } from '@/lib/agent/actions/regulatoryForms'
import { checkedArguments } from '@/lib/agent/actions/schema'
import type { ActionContext } from '@/lib/agent/actions/contract'

const session = vi.hoisted(() => ({ user: { id: 'human-id', roles: ['ROLE_OPERATOR'], accessToken: 'staff-token' } }))
vi.mock('@/auth', () => ({ auth: async () => session }))
vi.mock('@/lib/auth/principal', () => ({ principalNameFromToken: () => 'checker' }))

const upstream = vi.fn<typeof fetch>()
const id = 'a4d93145-fecc-421e-87a2-0123456789ab'
const ctx: ActionContext = {
  userId: session.user.id, roles: session.user.roles, requestId: '5c58b421-e534-4620-8011-0123456789ab',
  signal: new AbortController().signal, request: new NextRequest('https://admin.test/api/agent/operator-review'),
}
const [open, prepare, approve] = regulatoryForms
const key = { templateId: 'F01.01', referencePeriod: '2025-03-31', revision: 1 }
const draft = { id, ...key, state: 'DRAFT', createdBy: 'creator', createdAt: '2025-04-01T10:00:00Z' }
const submission = { submissionId: id }
const frozen = 'manifest=F01.01|2025-03-31|1|4.2|dpm4|tax4\n0010|0020|CZK=153.27\n'
const digest = (text: string) => createHash('sha256').update(text).digest('hex')
const packageHash = digest(frozen)
const disposition = { ...submission, packageHash }
const packaged = {
  ...draft, state: 'PACKAGED', packagedBy: 'maker', packagedAt: '2025-04-02T10:00:00Z', packageHash,
  taxonomyVersion: 'tax4', reportingFrameworkVersion: '4.2',
}
const approved = { ...packaged, state: 'APPROVED', approvedBy: 'checker', approvedAt: '2025-04-03T10:00:00Z' }
const path = '/api/v1/finrep/submissions'
function documentReply(body = frozen, revision = packageHash) {
  upstream.mockResolvedValueOnce(new Response(body, { headers: { 'X-Content-SHA256': revision } }))
}

beforeEach(() => {
  upstream.mockReset()
  vi.stubGlobal('fetch', upstream)
})
afterEach(() => vi.unstubAllGlobals())

describe('FINREP maker and independent checker', () => {
  it('exposes only the bounded stages with no caller-supplied actor or transport fields', () => {
    expect(regulatoryForms.map(action => action.name)).toEqual([
      'admin.form.finrep.open', 'admin.form.finrep.package', 'admin.approvals.finrepApprove',
    ])
    expect(checkedArguments(open, key)).toBe(true)
    for (const change of [{ templateId: '../other' }, { revision: 0 }, { revision: 1.5 }, { referencePeriod: '2025-02-29' }]) {
      expect(checkedArguments(open, { ...key, ...change })).toBe(false)
    }
    expect(checkedArguments(prepare, { ...submission, createdBy: 'checker' })).toBe(false)
    expect(checkedArguments(approve, { ...disposition, submit: true })).toBe(false)
    expect(approve.validate!({ ...disposition, packageHash: 'A'.repeat(64) })).toBe(false)
    expect(approve.retype).toBe('packageHash')
  })

  it('checks both domain roles and the session subject before any call', async () => {
    expect((await prepare.review!(submission, { ...ctx, roles: ['ROLE_VIEWER'] })).status).toBe(403)
    expect((await approve.review!(disposition, { ...ctx, userId: 'someone-else' })).status).toBe(403)
    expect((await prepare.review!({ submissionId: '../submit' }, ctx)).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
  })

  it('opens one exact key and reports an existing revision without replacing it', async () => {
    const reviewed = await (await open.review!(key, ctx)).json()
    expect(upstream).not.toHaveBeenCalled()
    expect((await open.execute({ ...key, revision: 2 }, { ...ctx, reviewed })).status).toBe(409)
    upstream.mockResolvedValueOnce(Response.json({ ...draft, createdBy: 'checker' }, { status: 201 }))
    upstream.mockResolvedValueOnce(Response.json(packaged))
    const result = await open.execute(key, { ...ctx, reviewed })
    expect(await result.json()).toEqual({ id, state: 'DRAFT', created: true })
    expect(upstream).toHaveBeenCalledWith(expect.stringMatching(path + '$'), expect.objectContaining({
      method: 'POST', body: JSON.stringify(key), signal: ctx.signal,
      headers: expect.objectContaining({ authorization: 'Bearer staff-token', 'idempotency-key': ctx.requestId }),
    }))
    expect(await (await open.execute(key, { ...ctx, reviewed })).json()).toEqual({ id, state: 'PACKAGED', created: false })
  })

  it.each([draft, { ...draft, state: 'VALIDATION_FAILED', validationFailedAt: draft.createdAt, validationFailedBy: 'maker' }])(
    'asks native preflight to package exactly one $state revision', async current => {
      upstream.mockResolvedValueOnce(Response.json(current)).mockResolvedValueOnce(Response.json({ ...packaged, packagedBy: 'checker' }))
      const reviewed = await (await prepare.review!(submission, ctx)).json()
      expect(reviewed.row.id).toBe(id)
      const result = await prepare.execute(submission, { ...ctx, reviewed })
      expect(await result.json()).toEqual({ id, state: 'PACKAGED', packageHash })
      expect(upstream).toHaveBeenLastCalledWith(expect.stringMatching(path + '/' + id + '/package$'),
        expect.objectContaining({ method: 'POST', body: undefined }))
    })

  it('requires an exact verified package and exposes frozen figures only to the reviewer', async () => {
    upstream.mockResolvedValueOnce(Response.json(packaged))
    documentReply()
    upstream.mockResolvedValueOnce(Response.json(approved))
    const reviewed = await (await approve.review!(disposition, ctx)).json()
    expect(reviewed.report.cells).toEqual([{ row: '0010', col: '0020', currency: 'CZK', value: '153.27' }])
    const result = await approve.execute(disposition, { ...ctx, reviewed })
    expect(await result.json()).toEqual({ id, state: 'APPROVED', packageHash })
    expect(upstream).toHaveBeenCalledTimes(3)
    expect(upstream).toHaveBeenNthCalledWith(2, expect.stringMatching(path + '/' + id + '/package$'),
      expect.objectContaining({ method: 'GET' }))
    expect(upstream).toHaveBeenLastCalledWith(expect.stringMatching(path + '/' + id + '/approve$'),
      expect.objectContaining({ method: 'POST', body: undefined }))
  })

  it.each([{ packagedBy: 'ChEcKeR' }, { createdBy: 'human-id' }, { packagedBy: 'unknown' },
    { packagedBy: null }, { packageHash: '0'.repeat(64) }, { approvedBy: 'another' }, { state: 'OUTCOME_UNKNOWN' },
    { state: 'DRAFT' }, { id: ctx.requestId }, { submittedAt: draft.createdAt }])('refuses ineligible attestation %j', async patch => {
    upstream.mockResolvedValueOnce(Response.json({ ...packaged, ...patch }))
    expect((await approve.review!(disposition, ctx)).ok).toBe(false)
    expect(upstream).toHaveBeenCalledOnce()
  })

  it.each(['changed bytes', 'wrong header', 'other period', 'no cells'])('excludes %s before attestation', async error => {
    const text = error === 'other period' ? frozen.replace(key.referencePeriod, '2025-03-30')
      : error === 'no cells' ? frozen.split('\n')[0] : frozen
    const sha = digest(text)
    upstream.mockResolvedValueOnce(Response.json({ ...packaged, packageHash: sha }))
    documentReply(error === 'changed bytes' ? text + 'changed' : text, error === 'wrong header' ? '0'.repeat(64) : sha)
    expect((await approve.review!({ ...submission, packageHash: sha }, ctx)).status).toBe(502)
    expect(upstream).toHaveBeenCalledTimes(2)
  })

  it('blocks changed arguments, preserves a service conflict and never retries an ambiguous acceptance', async () => {
    upstream.mockResolvedValueOnce(Response.json(packaged))
    documentReply()
    const reviewed = await (await approve.review!(disposition, ctx)).json()
    expect((await approve.execute({ ...disposition, packageHash: '0'.repeat(64) }, { ...ctx, reviewed })).status).toBe(409)
    expect((await approve.execute(disposition, ctx)).status).toBe(409)
    upstream.mockResolvedValueOnce(Response.json({ reason: 'sensitive' }, { status: 409 }))
    const conflict = await approve.execute(disposition, { ...ctx, reviewed })
    expect(conflict.status).toBe(409)
    expect(await conflict.text()).not.toContain('sensitive')
    upstream.mockResolvedValueOnce(Response.json({ state: 'SUBMITTING' }, { status: 202 }))
    expect((await approve.execute(disposition, { ...ctx, reviewed })).status).toBe(502)
    expect(upstream).toHaveBeenCalledTimes(4)
  })

  it.each([{ packageHash: '1'.repeat(64) }, { approvedBy: 'other' }, { revision: 2 }, { packagedBy: 'checker' },
    { state: 'SUBMITTED' }])('refuses an inconsistent receipt %j', async patch => {
    upstream.mockResolvedValueOnce(Response.json(packaged))
    documentReply()
    const reviewed = await (await approve.review!(disposition, ctx)).json()
    upstream.mockResolvedValueOnce(Response.json({ ...approved, ...patch }))
    expect((await approve.execute(disposition, { ...ctx, reviewed })).status).toBe(502)
    expect(upstream).toHaveBeenCalledTimes(3)
  })
})
