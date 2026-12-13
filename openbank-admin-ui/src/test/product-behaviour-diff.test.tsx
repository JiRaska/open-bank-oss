// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { readFileSync } from 'node:fs'
import path from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { BACKTEST_TIMEOUT_MS, BehaviouralDiffPanel } from '@/components/product-studio/BehaviouralDiffPanel'
import { isBehaviourDiffDocument, viewOfBacktestError, viewOfBacktestResponse } from '@/lib/product-behaviour-diff'
import { CatalogV2Error, type ProductRevision } from '@/lib/product-catalog-v2'

const t = (_cs: string, en: string) => en
const OFFERING = '20000000-0000-0000-0000-000000000001'
const PUBLISHED = '30000000-0000-0000-0000-000000000001'
const DRAFT = '30000000-0000-0000-0000-000000000002'
const z = (v: string) => `${v}.000000000000`

function rev(id: string, number: number, state: ProductRevision['state']): ProductRevision {
  return { id, offeringId: OFFERING, number, state } as unknown as ProductRevision
}
const revisions = [rev(PUBLISHED, 1, 'PUBLISHED'), rev(DRAFT, 2, 'DRAFT')]

function diff(overrides: Record<string, unknown> = {}) {
  return {
    schema: 'openbank.product-behaviour-diff.v1',
    revisionA: { productCode: 'SAV', revisionHash: 'a'.repeat(64), irVersion: 1 },
    revisionB: { productCode: 'SAV', revisionHash: 'b'.repeat(64), irVersion: 1 },
    range: { from: '2026-01-01', to: '2026-12-31', zone: 'Europe/Prague', days: 365 },
    portfolio: { accounts: 3, seed: null },
    materialityThreshold: z('1'),
    valid: true,
    identical: false,
    changedAccounts: 1,
    aggregate: {
      outcome: { a: z('10'), b: z('12'), delta: z('2') },
      posted: [{ ruleId: 'interest.monthly', accountingClass: 'INTEREST_EXPENSE',
        a: { debit: z('10'), credit: z('0'), net: z('10') }, b: { debit: z('12'), credit: z('0'), net: z('12') }, deltaNet: z('2') }],
      instructionCounts: [{ ruleId: 'interest.monthly', kind: 'POST', a: 12, b: 12, delta: 0 }],
    },
    signChanged: [],
    thresholdCrossed: ['acc-7'],
    accounts: [{ account: 'acc-7', outcome: { a: z('10'), b: z('12'), delta: z('2') }, finalBalance: { a: z('110'), b: z('112'), delta: z('2') },
      rejectedPostings: { a: 0, b: 0 }, signChanged: false, thresholdCrossed: true,
      posted: [], instructionCounts: [] }],
    conservation: { a: { conserved: true, currencies: [] }, b: { conserved: true, currencies: [] } },
    ...overrides,
  }
}
const identical = () => diff({ identical: true, changedAccounts: 0, signChanged: [], thresholdCrossed: [], accounts: [],
  aggregate: { outcome: { a: z('10'), b: z('10'), delta: z('0') }, posted: [], instructionCounts: [] } })

afterEach(() => { cleanup(); vi.unstubAllGlobals() })

type Call = { url: string; method: string; body: Record<string, unknown> }
function stub(status: number, payload: unknown, calls: Call[] = []) {
  vi.stubGlobal('fetch', vi.fn(async (url: string, init: RequestInit) => {
    calls.push({ url, method: String(init.method), body: JSON.parse(String(init.body)) })
    return new Response(JSON.stringify(payload), { status, headers: { 'Content-Type': 'application/json' } })
  }))
  return calls
}

async function runBacktest() {
  render(<BehaviouralDiffPanel offeringId={OFFERING} revisions={revisions} selectedRevisionId={DRAFT} t={t} />)
  fireEvent.change(screen.getByLabelText('From'), { target: { value: '2026-01-01' } })
  fireEvent.change(screen.getByLabelText('To'), { target: { value: '2026-12-31' } })
  fireEvent.change(screen.getByLabelText('Recorded portfolio (JSON)'), { target: { value: '{"zone":"Europe/Prague","accounts":[]}' } })
  fireEvent.click(screen.getByRole('button', { name: /Run backtest/ }))
}

describe('backtest view classification', () => {
  it('only a valid, identical diff is "no differences"', () => {
    expect(viewOfBacktestResponse(identical()).state).toBe('identical')
    expect(viewOfBacktestResponse(diff()).state).toBe('changed')
  })

  it('treats valid=false as an error even when it claims to be identical', () => {
    expect(viewOfBacktestResponse(diff({ valid: false, identical: true }))).toMatchObject({ state: 'error', failure: 'invalid_diff' })
  })

  it('treats a body that is not a behaviour-diff.v1 document as an error, not as empty', () => {
    for (const body of [null, {}, { schema: 'other', valid: true, identical: true }, { ...identical(), accounts: undefined }]) {
      expect(viewOfBacktestResponse(body)).toMatchObject({ state: 'error', failure: 'malformed' })
    }
  })

  it('maps every HTTP failure to an error, never to a diff', () => {
    const cases: Array<[CatalogV2Error, string]> = [
      [new CatalogV2Error('unauthorized', 'no session', 401), 'unauthorized'],
      [new CatalogV2Error('unauthorized', 'forbidden', 403), 'unauthorized'],
      [new CatalogV2Error('error', 'bad portfolio', 400), 'bad_request'],
      [new CatalogV2Error('not_found', 'gone', 404), 'not_found'],
      [new CatalogV2Error('not_deployed', 'Unknown service', 404), 'unavailable'],
      [new CatalogV2Error('error', 'no behaviour', 409), 'conflict'],
      [new CatalogV2Error('error', 'busy', 429), 'busy'],
      [new CatalogV2Error('error', 'boom', 500), 'server_error'],
      [new CatalogV2Error('unreachable', 'upstream_unreachable', 502), 'unavailable'],
    ]
    for (const [error, failure] of cases) expect(viewOfBacktestError(error)).toMatchObject({ state: 'error', failure })
    expect(viewOfBacktestError(new TypeError('Failed to fetch'))).toMatchObject({ state: 'error', failure: 'unavailable' })
  })

  it('token check only: the module and panel source contain none of the listed IR tokens (hooks, evaluate(, .behaviour)', () => {
    const src = readFileSync(path.join(__dirname, '../lib/product-behaviour-diff.ts'), 'utf8')
    const panel = readFileSync(path.join(__dirname, '../components/product-studio/BehaviouralDiffPanel.tsx'), 'utf8')
    for (const text of [src, panel]) expect(text).not.toMatch(/hooks|evaluate\(|\.behaviour\b|product-ir-editor/)
  })
})

describe('BehaviouralDiffPanel', () => {
  it('calls only the catalog backtest endpoint and renders the differences', async () => {
    const calls = stub(200, diff())
    await runBacktest()
    await screen.findByTestId('backtest-changed')
    expect(calls).toHaveLength(1)
    expect(calls[0].method).toBe('POST')
    expect(calls[0].url).toContain(`/api/v2/offerings/${OFFERING}/revisions/${DRAFT}/backtest`)
    expect(calls[0].body).toEqual({ portfolio: { zone: 'Europe/Prague', accounts: [] }, from: '2026-01-01', to: '2026-12-31' })
    expect(screen.getByTestId('backtest-summary').textContent).toMatch(/Changed accounts: 1 \/ 3/)
    expect(screen.getByRole('table', { name: 'Postings by rule' }).textContent).toContain('interest.monthly')
    expect(screen.getByRole('table', { name: 'Changed accounts' }).textContent).toContain('acc-7')
    expect(screen.queryByTestId('backtest-identical')).toBeNull()
  })

  it('sends an explicit baseline revision and threshold when chosen', async () => {
    const calls = stub(200, identical())
    render(<BehaviouralDiffPanel offeringId={OFFERING} revisions={revisions} selectedRevisionId={DRAFT} t={t} />)
    fireEvent.change(screen.getByLabelText('Revision A (baseline)'), { target: { value: PUBLISHED } })
    fireEvent.change(screen.getByLabelText('Materiality threshold'), { target: { value: '5.00' } })
    fireEvent.change(screen.getByLabelText('From'), { target: { value: '2026-01-01' } })
    fireEvent.change(screen.getByLabelText('To'), { target: { value: '2026-01-31' } })
    fireEvent.change(screen.getByLabelText('Recorded portfolio (JSON)'), { target: { value: '{"accounts":[]}' } })
    fireEvent.click(screen.getByRole('button', { name: /Run backtest/ }))
    await screen.findByTestId('backtest-identical')
    expect(calls[0].body).toMatchObject({ baselineRevisionId: PUBLISHED, materialityThreshold: '5.00' })
  })

  it('renders an identical diff as "no differences"', async () => {
    stub(200, identical())
    await runBacktest()
    expect((await screen.findByTestId('backtest-identical')).textContent).toMatch(/No differences/)
    expect(screen.queryByTestId('backtest-error')).toBeNull()
  })

  it.each([
    [500, { error: 'boom' }, 'server_error'],
    [400, { message: 'step amount must be positive' }, 'bad_request'],
    [401, { error: 'unauthorized' }, 'unauthorized'],
    [403, { error: 'forbidden' }, 'unauthorized'],
    [409, { message: 'revision has no behaviour' }, 'conflict'],
    [429, { message: 'busy' }, 'busy'],
  ])('shows HTTP %i as an error, never as "no differences"', async (status, payload, failure) => {
    stub(status, payload)
    await runBacktest()
    const error = await screen.findByTestId('backtest-error')
    expect(error.getAttribute('data-failure')).toBe(failure)
    expect(error.textContent).toContain(`HTTP ${status}`)
    expect(screen.queryByTestId('backtest-identical')).toBeNull()
    expect(screen.queryByText(/No differences/)).toBeNull()
  })

  it('shows a valid=false diff as an interpreter defect, never as "no differences"', async () => {
    stub(200, diff({ valid: false, identical: false, changedAccounts: 0, accounts: [] }))
    await runBacktest()
    expect((await screen.findByTestId('backtest-error')).getAttribute('data-failure')).toBe('invalid_diff')
    expect(screen.queryByTestId('backtest-identical')).toBeNull()
  })

  it('refuses portfolio text that is not JSON without calling the server', async () => {
    const calls = stub(200, identical())
    render(<BehaviouralDiffPanel offeringId={OFFERING} revisions={revisions} selectedRevisionId={DRAFT} t={t} />)
    fireEvent.change(screen.getByLabelText('From'), { target: { value: '2026-01-01' } })
    fireEvent.change(screen.getByLabelText('To'), { target: { value: '2026-01-31' } })
    fireEvent.change(screen.getByLabelText('Recorded portfolio (JSON)'), { target: { value: '{' } })
    fireEvent.click(screen.getByRole('button', { name: /Run backtest/ }))
    expect((await screen.findByRole('alert')).textContent).toMatch(/not valid JSON/)
    expect(calls).toHaveLength(0)
  })

  it('renders a client timeout with timeout wording, not as "unavailable"', async () => {
    // What fetch rejects with when the AbortSignal.timeout in the request fires.
    const signals: AbortSignal[] = []
    vi.stubGlobal('fetch', vi.fn(async (_url: string, init: RequestInit) => {
      if (init.signal) signals.push(init.signal)
      throw new DOMException('The operation timed out.', 'TimeoutError')
    }))
    expect(BACKTEST_TIMEOUT_MS).toBeLessThan(10_000) // the BFF proxy aborts upstream at 10 s
    await runBacktest()
    const error = await screen.findByTestId('backtest-error')
    expect(error.getAttribute('data-failure')).toBe('timeout')
    expect(error.textContent).toMatch(/timed out/)
    expect(screen.queryByText(/unavailable/)).toBeNull()
    expect(signals).toHaveLength(1)
  })

  it('clears the result on any input change and drops a superseded response', async () => {
    const resolvers: Array<(r: Response) => void> = []
    vi.stubGlobal('fetch', vi.fn(() => new Promise<Response>(resolve => { resolvers.push(resolve) })))
    const ok = (body: unknown) => new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } })
    await runBacktest()
    // Inputs change while run 1 is in flight; run 1 answers late and must not be shown.
    fireEvent.change(screen.getByLabelText('To'), { target: { value: '2026-06-30' } })
    await act(async () => { resolvers[0](ok(diff())) })
    expect(screen.queryByTestId('backtest-changed')).toBeNull()
    // A fresh run shows its own result; editing any input then clears it.
    fireEvent.click(screen.getByRole('button', { name: /Run backtest/ }))
    await act(async () => { resolvers[1](ok(identical())) })
    await screen.findByTestId('backtest-identical')
    fireEvent.change(screen.getByLabelText('Materiality threshold'), { target: { value: '2.00' } })
    expect(screen.queryByTestId('backtest-identical')).toBeNull()
  })

  it.each([
    ['no aggregate', { aggregate: undefined }],
    ['aggregate without posted', { aggregate: { outcome: { a: z('1'), b: z('1'), delta: z('0') }, instructionCounts: [] } }],
    ['signChanged missing', { signChanged: undefined }],
    ['revisionA missing', { revisionA: undefined }],
    ['revisionB hash not a string', { revisionB: { productCode: 'SAV', revisionHash: 7, irVersion: 1 } }],
    ['posted row without movement', { aggregate: { outcome: { a: z('1'), b: z('2'), delta: z('1') }, posted: [{ ruleId: 'r', accountingClass: 'FEE_INCOME', deltaNet: z('1') }], instructionCounts: [] } }],
    ['account without outcome', { accounts: [{ account: 'x', finalBalance: { a: z('1'), b: z('1'), delta: z('0') }, rejectedPostings: { a: 0, b: 0 }, signChanged: false, thresholdCrossed: false, posted: [], instructionCounts: [] }] }],
    ['range missing', { range: undefined }],
  ])('a partial 200 body (%s) renders as malformed, never crashes or says "no differences"', async (_name, patch) => {
    const body = diff(patch as Record<string, unknown>)
    expect(isBehaviourDiffDocument(body)).toBe(false)
    stub(200, body)
    await runBacktest()
    expect((await screen.findByTestId('backtest-error')).getAttribute('data-failure')).toBe('malformed')
    expect(screen.queryByText(/No differences/)).toBeNull()
  })

  it('accepts the complete fixture documents', () => {
    expect(isBehaviourDiffDocument(diff())).toBe(true)
    expect(isBehaviourDiffDocument(identical())).toBe(true)
  })

  it('backstops a render failure with an error boundary, never a blank panel or "no differences"', () => {
    const broken = { id: DRAFT, get number(): number { throw new Error('render failure') }, state: 'DRAFT' } as unknown as ProductRevision
    const quiet = vi.spyOn(console, 'error').mockImplementation(() => {})
    try {
      render(<BehaviouralDiffPanel offeringId={OFFERING} revisions={[broken]} selectedRevisionId={DRAFT} t={t} />)
    } finally { quiet.mockRestore() }
    expect(screen.getByTestId('backtest-render-error').textContent).toMatch(/could not be displayed/)
    expect(screen.queryByText(/^No differences/)).toBeNull()
  })
})
