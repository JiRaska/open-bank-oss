// SPDX-License-Identifier: Apache-2.0
import { afterEach, expect, it, vi } from 'vitest'
import { accountApi } from '@/lib/api'

const approvalId = 'c0d3a812-ffcc-4efa-b2cc-ff2aa4cc3384'
const waiting = { status: 'PENDING_APPROVAL', approvalId }

afterEach(() => vi.unstubAllGlobals())

it('resubmits only the exact frozen command and server-issued reference on a manual maker retry', async () => {
  const request = vi.fn()
    .mockResolvedValueOnce(Response.json(waiting, { status: 202 }))
    .mockResolvedValueOnce(Response.json({ id: 'target', status: 'FROZEN' }))
  vi.stubGlobal('fetch', request)
  const proposal = await accountApi.freeze('target', 'exact reason')
  expect(request).toHaveBeenCalledOnce()
  expect(proposal.status).toBe('PENDING_APPROVAL')
  if (!('approvalId' in proposal)) throw new Error('Pending reference missing')
  expect(proposal.approvalId).toBe(approvalId)
  expect(await proposal.resume()).toEqual({ id: 'target', status: 'FROZEN' })
  const [[url, first], [repeat, next]] = request.mock.calls
  expect(url).toBe('/api/svc/account-service/api/v1/accounts/target/freeze')
  expect(repeat).toBe(url)
  expect(first.body).toBe(JSON.stringify({ reason: 'exact reason' }))
  expect(next.body).toBe(first.body)
  expect(first.headers).not.toHaveProperty('X-Approval-Id')
  expect(next.headers['X-Approval-Id']).toBe(approvalId)
})

it.each([
  [202, { status: 'PENDING_APPROVAL', approvalId: 'foreign' }],
  [202, { ...waiting, status: 'FROZEN' }],
  [200, waiting],
  [200, { id: 'other', status: 'FROZEN' }],
  [200, { id: 'target', status: 'ACTIVE' }],
  [403, {}],
] as const)('does not present an unbound or uncertain receipt as a completed freeze %j %j', async (status, record) => {
  const request = vi.fn().mockResolvedValueOnce(Response.json(record, { status }))
  vi.stubGlobal('fetch', request)
  await expect(accountApi.freeze('target', 'exact reason')).rejects.toThrow('Unconfirmed freeze')
  expect(request).toHaveBeenCalledOnce()
})
