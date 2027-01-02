// SPDX-License-Identifier: Apache-2.0
// @vitest-environment node
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NextRequest } from 'next/server'
import { ROLES } from '@/lib/auth/roles'
import { ledgerReviews } from '@/lib/agent/actions/ledgerReviews'
import { checkedArguments } from '@/lib/agent/actions/schema'
import type { ActionContext } from '@/lib/agent/actions/contract'

vi.mock('server-only', () => ({}))
vi.mock('@/auth', () => ({ auth: async () => ({ user: {
  id: 'staff-42', roles: ['ROLE_OPERATOR', 'ROLE_FINANCE'], accessToken: 'staff-token',
} }) }))
vi.mock('@/lib/auth/principal', () => ({ principalNameFromToken: () => 'checker' }))
vi.mock('@/lib/discovery', () => ({ inCluster: () => false }))
vi.mock('@/lib/services/fleet', () => ({ getProxyAllowlist: () => ({ 'lending-service': { port: 8126 } }) }))

const upstream = vi.fn<typeof fetch>()
const id = 'a4d93145-fecc-421e-87a2-0123456789ab'
const loanId = 'c1427f99-6ae5-4db4-b59c-0123456789ab'
const key = '2aa6b818-e534-4620-8011-0123456789ab'
const marks = 'a'.repeat(64)
const context: ActionContext = {
  userId: 'staff-42', roles: [ROLES.OPERATOR, ROLES.FINANCE], requestId: key,
  signal: new AbortController().signal, request: new NextRequest('https://admin.test/api/agent/operator-review'),
}
const fields = { id, approve: true, reason: 'Reviewed the accounting tie-out' }
const pending = {
  id, proposedBy: 'maker', proposedAt: '2026-01-02T03:04:05Z', state: 'PROPOSED', loanCount: 1, legCount: 1,
  planHash: marks, decidedBy: null, decisionReason: null, executedBy: null, cutoverDate: '2026-01-01',
}
const currency = 'CZK'
const plan = {
  planHash: marks, cutoverDate: pending.cutoverDate, executable: true,
  tieOut: [{ currency, loansReceivableAfter: 120, lendingUnpaidPrincipal: 120, ties: true }],
  loans: [{ loanId, currency, status: 'ACTIVE', unpaidPrincipal: 120, legs: [{ currency, amount: 120 }] }],
}
const trial = { requestId: id, complete: false, executed: false, loans: [], plan }
const totals = [
  { code: '1200', currency, debit: 120, credit: 0, net: 120 },
  { code: '2300', currency, debit: 0, credit: 120, net: -120 },
]
function reply(...values: object[]) {
  for (const value of values) upstream.mockResolvedValueOnce(Response.json(value))
}

beforeEach(() => {
  upstream.mockReset()
  vi.stubGlobal('fetch', upstream)
})
afterEach(() => vi.unstubAllGlobals())

describe('Immutable lending GL proposal review', () => {
  const opening = ledgerReviews.find(row => row.name.endsWith('ledgerDecision'))!
  const reversal = ledgerReviews.find(row => row.name.endsWith('ledgerVoidDecision'))!
  const preview = { execution: trial, glTotals: totals }
  it.each([{ proposedBy: 'checker' }, { proposedBy: context.userId }, { state: 'APPROVED' }, { proposedBy: '' },
    { state: 'WITHDRAWN' }, { planHash: 'invalid' }, { proposedAt: 'invalid' }, { decidedBy: 'other' }, { executedBy: 'other' },
  ])('refuses maker and stale or malformed proposal %j before simulation', async change => {
    reply({ ...pending, ...change })
    expect((await opening.review!(fields, context)).ok).toBe(false)
    expect(upstream).toHaveBeenCalledOnce()
  })

  it('cannot request execution, supply the actor or use another person’s permissions', async () => {
    for (const patch of [{ execute: true }, { actor: 'checker' }, { branch: 'voids' }, { id: '../' }]) {
      expect(checkedArguments(opening, { ...fields, ...patch })).toBe(false)
    }
    expect((await opening.review!(fields, { ...context, roles: [ROLES.OPERATOR] })).status).toBe(403)
    expect(upstream).not.toHaveBeenCalled()
  })

  it.each([{ planHash: 'c'.repeat(64) }, { cutoverDate: '2026-01-03' }, { executable: false },
    { tieOut: [{ ...plan.tieOut[0], ties: false }] }, { tieOut: [{ ...plan.tieOut[0], loansReceivableAfter: 50 }] },
    { loans: [{ ...plan.loans[0], unsupportedReason: 'blocked' }] }, { loans: [] },
  ])('refuses an altered or non-executable plan %j before deciding', async patch => {
    reply(pending, { execution: { ...trial, plan: { ...plan, ...patch } }, glTotals: totals })
    expect((await opening.review!(fields, context)).ok).toBe(false)
    expect(upstream).toHaveBeenCalledTimes(2)
  })

  it('refuses changed service totals after the final human inspection', async () => {
    reply(pending, preview, pending, { ...preview, glTotals: totals.map(row => ({ ...row, code: 'other' })) })
    const reviewed = await (await opening.review!(fields, context)).json()
    expect((await opening.execute(fields, { ...context, reviewed })).status).toBe(409)
    expect(upstream).toHaveBeenCalledTimes(4)
  })

  it.each([true, false])('records only a checker decision against the exact saved backfill (%s)', async approve => {
    const input = { ...fields, approve }
    const state = approve ? 'APPROVED' : 'REJECTED'
    const receipt = { ...pending, state, decidedBy: 'checker', decisionReason: fields.reason }
    reply(pending, preview, pending, preview, receipt)
    const reviewed = await (await opening.review!(input, context)).json()
    expect(reviewed).toMatchObject({ version: marks, maker: 'maker', totals, operation: 'BACKFILL' })
    expect(JSON.stringify(reviewed)).not.toContain(loanId)
    expect(await (await opening.execute(input, { ...context, reviewed })).json()).toEqual({ id, state, executed: false })
    expect(upstream.mock.calls.filter(([url]) => String(url).endsWith('/execute?execute=false'))).toHaveLength(2)
    const [url, options] = upstream.mock.calls[4]
    expect(String(url)).toContain('/api/v1/lending/ledger-backfill/requests/' + id + '/decide')
    expect(new Headers(options?.headers).get('idempotency-key')).toEqual(key)
    expect(JSON.parse(String(options?.body))).toEqual({ approve, reason: fields.reason })
  })

  it('binds a void to the original posted request and checks offset totals under a separate decision grant', async () => {
    const request = { ...pending, voidDate: pending.cutoverDate, sourceRequestId: key }
    const evidence = { execution: trial, offsetGlTotals: totals }
    reply(request, evidence, request, evidence, { ...request, state: 'APPROVED', decidedBy: 'checker', decisionReason: fields.reason })
    const reviewed = await (await reversal.review!(fields, context)).json()
    expect(reviewed).toMatchObject({ sourceRequestId: key, totals, operation: 'VOID' })
    expect((await reversal.execute(fields, { ...context, reviewed })).ok).toBe(true)
    expect(String(upstream.mock.calls[4][0])).toContain('/api/v1/lending/ledger-backfill/voids/' + id + '/decide')
    expect(upstream.mock.calls.every(([url]) => !String(url).includes('execute=true'))).toBe(true)
  })
})
