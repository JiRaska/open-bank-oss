// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { Limits } from '@/components/factoring/Limits'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

const permissions = new Set<string>()
vi.mock('@/lib/auth/useAuth', () => ({
  useAuth: () => ({ user: { id: officer, error: sessionError }, isAuthenticated: true, hasPermission: (name: string) => permissions.has(name) }),
}))

const buyer = { debtorIco: '00123456', creditLimit: '900.00', used: '500.00' }
const proposal = {
  id: '00000000-0000-4000-8000-000000000001', debtorIco: buyer.debtorIco,
  used: buyer.used, proposedLimit: '1200.50', baselineLimit: buyer.creditLimit, baselineVersion: 1,
  proposedAt: '2026-12-01T10:00:00Z', expiresAt: '2099-12-02T10:00:00Z', status: 'PENDING', canDecide: true,
}
const queueRoute = '/debtor-limit-reviews'
let officer: string
let sessionError: string | undefined
let buyerPage: Promise<Response> | null
let pending: unknown[]
let answers: Response[]
let posts: Array<{ path: string; key: string; body: unknown }>
let reads: string[]

beforeEach(() => {
  officer = 'maker'
  sessionError = undefined
  buyerPage = null
  permissions.clear()
  pending = [proposal]
  answers = []
  posts = []
  reads = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const path = new URL(url, 'https://example.test').pathname.split('/factoring/')[1]
    if (init?.method === 'POST') {
      posts.push({ path, key: new Headers(init.headers).get('idempotency-key')!, body: JSON.parse(String(init.body)) })
      return answers.shift() ?? new Response('', { status: 503 })
    }
    reads.push(path)
    if (path === queueRoute.slice(1)) return Response.json(pending)
    if (path === 'debtor-limits' && buyerPage) return buyerPage
    return Response.json({ items: path === 'debtor-limits' ? [buyer] : [], hasMore: false })
  }))
})
afterEach(() => vi.unstubAllGlobals())

function show(language: 'en' | 'cs' = 'en') {
  render(<LanguageProvider initialLanguage={language}><Limits /></LanguageProvider>)
}

function input(name: RegExp, value: string) {
  fireEvent.change(screen.getByRole('textbox', { name }), { target: { value } })
}

const click = (name: RegExp) => fireEvent.click(screen.getByRole('button', { name }))
const confirm = () => fireEvent.click(screen.getByRole('checkbox'))

describe('buyer limit reviews', () => {
  it('keeps the existing limits readable without querying the queue for a viewer', async () => {
    show()
    await screen.findByText(buyer.debtorIco)
    expect(reads).not.toContain('debtor-limit-reviews')
    expect(screen.queryByRole('button', { name: /propose|review/i })).toBeNull()
  })

  it('binds a Czech proposal to its buyer and reuses the exact intention after a lost response', async () => {
    permissions.add('factoring:operate')
    pending = []
    answers = [new Response('', { status: 503 }), Response.json({ ...proposal, canDecide: false }, { status: 202 })]
    show('cs')
    fireEvent.click(await screen.findByRole('button', { name: /Navrhnout změnu.*00123456/ }))
    input(/Navržený limit/, '499,99')
    expect(screen.getByRole('button', { name: 'Odeslat návrh' })).toBeDisabled()
    input(/Navržený limit/, '1 200,50')
    confirm()
    click(/^Odeslat návrh$/)
    await screen.findByRole('alert')
    expect(screen.getByRole('textbox', { name: /Navržený limit/ })).toBeDisabled()
    pending = [{ ...proposal, canDecide: true }]
    click(/Zopakovat stejný požadavek/)
    await screen.findByText(/Návrh čeká na schválení/)
    expect(posts).toHaveLength(2)
    expect(posts[0].key).toBeTruthy()
    expect(posts[0]).toEqual({ path: 'debtor-limits', key: posts[1].key, body: { debtorIco: '00123456', creditLimit: '1200.50' } })
    await screen.findByText(/Čeká na další osobu/)
    expect(screen.queryByRole('button', { name: /Posoudit/ })).toBeNull()
  })

  it('validates a new ICO and resets confirmation whenever the intent changes', async () => {
    permissions.add('factoring:operate')
    pending = []
    show()
    click(/^Propose limit$/)
    input(/Buyer ICO/, '1234567x')
    input(/Proposed limit/, '1000.001')
    const submit = screen.getByRole('button', { name: 'Submit proposal' })
    expect(submit).toBeDisabled()
    input(/Buyer ICO/, '00123456')
    expect(submit).toBeDisabled()
    input(/Proposed limit/, '1200.50')
    confirm()
    expect(submit).toBeEnabled()
    input(/Proposed limit/, '1200.51')
    expect(submit).toBeDisabled()
    expect(posts).toHaveLength(0)
  })

  it('recognises a 202 proposal without a prior limit or exposure', async () => {
    permissions.add('factoring:operate')
    pending = []
    const first = { ...proposal, debtorIco: '00123457', used: '0.00', baselineLimit: null, baselineVersion: 0, canDecide: false }
    answers = [Response.json(first, { status: 202 })]
    show()
    click(/^Propose limit$/)
    input(/Buyer ICO/, first.debtorIco)
    input(/Proposed limit/, first.proposedLimit)
    confirm()
    pending = [first]
    click(/^Submit proposal$/)
    await screen.findByText(/The proposal awaits a second/)
    await screen.findByText('Awaiting another reviewer')
    expect(posts).toHaveLength(1)
    expect(screen.queryByRole('dialog')).toBeNull()
  })

  it('keeps both reviews visible and accepts a decision with no exposure', async () => {
    permissions.add('factoring:approve')
    const unused = { ...proposal, id: '00000000-0000-4000-8000-000000000002', debtorIco: '00123457', used: '0.00' }
    pending = [proposal, unused]
    answers = [Response.json({ ...unused, status: 'APPROVED', canDecide: false })]
    show()
    const review = await screen.findByRole('button', { name: /Review proposal for ICO 00123457/ })
    expect(screen.getAllByRole('button', { name: /Review proposal for ICO/ })).toHaveLength(2)
    fireEvent.click(review)
    fireEvent.click(screen.getByRole('radio', { name: /Approve and/ }))
    input(/Decision reason/, 'No current exposure')
    confirm()
    pending = [proposal]
    click(/^Approve limit$/)
    await screen.findByText('The proposal was approved.')
    expect(posts.map(post => post.path)).toEqual([`debtor-limit-reviews/${unused.id}/decision`])
  })

  it.each(['-0.01', '00.00', '0.0', '0.000', null])('refuses malformed exposure %s even alongside a valid proposal', async used => {
    permissions.add('factoring:approve')
    pending = [proposal, { ...proposal, id: '00000000-0000-4000-8000-000000000002', used }]
    show()
    await screen.findByRole('button', { name: 'Try again' })
    expect(screen.queryByRole('button', { name: /Review proposal/ })).toBeNull()
    expect(posts).toHaveLength(0)
  })

  it.each(['proposedLimit', 'baselineLimit'])('still rejects a zero %s', async field => {
    permissions.add('factoring:approve')
    pending = [{ ...proposal, [field]: '0.00' }]
    show()
    await screen.findByRole('button', { name: 'Try again' })
    expect(screen.queryByRole('button', { name: /Review proposal/ })).toBeNull()
  })

  it('keeps the confirmed request retryable when the buyer list arrives after submission', async () => {
    permissions.add('factoring:operate')
    pending = []
    let finish!: (response: Response) => void
    buyerPage = new Promise(resolve => { finish = resolve })
    answers = [new Response('', { status: 503 }), Response.json({ ...proposal, canDecide: false }, { status: 202 })]
    show()
    click(/^Propose limit$/)
    input(/Buyer ICO/, buyer.debtorIco)
    input(/Proposed limit/, '1200.50')
    confirm()
    click(/^Submit proposal$/)
    await screen.findByRole('alert')
    finish(Response.json({ items: [buyer], hasMore: false }))
    await screen.findByText(buyer.debtorIco)
    expect(screen.getByRole('checkbox')).toBeChecked()
    click(/Retry the same request/)
    await screen.findByText(/The proposal awaits/)
    expect(posts).toHaveLength(2)
    expect(posts[0].key).toBeTruthy()
    expect(posts[1]).toEqual(posts[0])
  })

  it.each([
    { id: '', error: undefined },
    { id: 'checker', error: 'RefreshAccessTokenError' },
  ])('does not load the queue for an invalid session %o', ({ id, error }) => {
    permissions.add('factoring:approve')
    officer = id
    sessionError = error
    show()
    expect(screen.queryByRole('button', { name: /Review proposal/ })).toBeNull()
    expect(reads).toHaveLength(0)
    expect(posts).toHaveLength(0)
  })

  it('clears the approval and the queue when another checker opens the same session view', async () => {
    permissions.add('factoring:approve')
    const view = () => <LanguageProvider initialLanguage="en"><Limits /></LanguageProvider>
    const { rerender } = render(view())
    fireEvent.click(await screen.findByRole('button', { name: /Review proposal for ICO/ }))
    fireEvent.click(screen.getByRole('radio', { name: /Approve and/ }))
    input(/Decision reason/, 'Coverage checked')
    confirm()
    expect(screen.getByRole('button', { name: 'Approve limit' })).toBeEnabled()
    officer = 'second-officer'
    pending = []
    rerender(view())
    expect(screen.queryByRole('dialog')).toBeNull()
    await screen.findByText('No proposals awaiting a decision')
    expect(posts).toHaveLength(0)
    expect(reads.filter(path => path === 'debtor-limit-reviews')).toHaveLength(2)
  })

  it('recognises a typed buyer on the loaded page and keeps unknown exposure explicit', async () => {
    permissions.add('factoring:operate')
    pending = []
    show()
    await screen.findByText(buyer.debtorIco)
    click(/^Propose limit$/)
    input(/Buyer ICO/, buyer.debtorIco)
    const sheet = within(screen.getByRole('dialog'))
    expect(sheet.getByText('Original limit')).toBeInTheDocument()
    expect(sheet.getByText('Used')).toBeInTheDocument()
    const submit = sheet.getByRole('button', { name: 'Submit proposal' })
    for (const blocked of ['499.99', '900.00']) {
      input(/Proposed limit/, blocked)
      expect(sheet.queryByRole('checkbox')).toBeNull()
      expect(submit).toBeDisabled()
    }
    input(/Proposed limit/, '1200.00')
    confirm()
    expect(submit).toBeEnabled()
    input(/Buyer ICO/, '00987654')
    expect(sheet.queryByText('Original limit')).toBeNull()
    expect(sheet.getByText(/outside the loaded list/)).toBeInTheDocument()
    expect(sheet.queryByText(/Not yet set/)).toBeNull()
    expect(sheet.getByRole('checkbox')).not.toBeChecked()
    expect(submit).toBeDisabled()
    expect(posts).toHaveLength(0)
  })

  it('requires both approval permission and server eligibility even for a dual-role user', async () => {
    permissions.add('factoring:operate')
    permissions.add('factoring:approve')
    pending = [{ ...proposal, canDecide: false }]
    show()
    await screen.findByText('Awaiting another reviewer')
    expect(screen.queryByRole('button', { name: /Review proposal/ })).toBeNull()
  })

  it('shows current exposure to the checker and blocks approval below it while allowing rejection', async () => {
    permissions.add('factoring:approve')
    pending = [{ ...proposal, used: '1500.00' }]
    show()
    fireEvent.click(await screen.findByRole('button', { name: /Review proposal for ICO/ }))
    const dialog = within(screen.getByRole('dialog'))
    expect(dialog.getByText(/below current usage/)).toBeVisible()
    expect(dialog.getByRole('radio', { name: /Approve and/ })).toBeDisabled()
    expect(dialog.getByRole('radio', { name: /Reject and/ })).toBeEnabled()
    expect(posts).toHaveLength(0)
  })

  it.each(['APPROVE', 'REJECT'])('requires reason and explicit confirmation for %s and refreshes both lists', async decision => {
    permissions.add('factoring:approve')
    answers = [Response.json({ ...proposal, canDecide: false, status: decision === 'APPROVE' ? 'APPROVED' : 'REJECTED' })]
    show()
    fireEvent.click(await screen.findByRole('button', { name: /Review proposal for ICO/ }))
    expect(screen.queryByRole('button', { name: /Propose/ })).toBeNull()
    const dialog = within(screen.getByRole('dialog'))
    fireEvent.click(dialog.getByRole('radio', { name: decision === 'APPROVE' ? /Approve and/ : /Reject and/ }))
    input(/Decision reason/, '   ')
    const submit = dialog.getByRole('button', { name: decision === 'APPROVE' ? 'Approve limit' : 'Reject proposal' })
    expect(submit).toBeDisabled()
    input(/Decision reason/, '  Exposure checked  ')
    expect(submit).toBeDisabled()
    confirm()
    pending = []
    fireEvent.click(submit)
    await screen.findByText(/The proposal was (approved|rejected)/)
    await screen.findByText('No proposals awaiting a decision')
    expect(posts).toHaveLength(1)
    expect(posts[0].path).toBe(`debtor-limit-reviews/${proposal.id}/decision`)
    expect(posts[0].body).toEqual({ decision, reason: 'Exposure checked' })
    await waitFor(() => expect(reads.filter(path => path === 'debtor-limits')).toHaveLength(2))
  })

  it('blocks an expired decision locally and refreshes the pending list', async () => {
    permissions.add('factoring:approve')
    pending = [{ ...proposal, proposedAt: '2021-01-01T10:00:00Z', expiresAt: '2021-01-02T10:00:00Z' }]
    show()
    fireEvent.click(await screen.findByRole('button', { name: /Review proposal for ICO/ }))
    fireEvent.click(screen.getByRole('radio', { name: /Reject and/ }))
    input(/Decision reason/, 'Terms have changed')
    confirm()
    pending = []
    click(/^Reject proposal$/)
    await screen.findByText(/decision window expired/)
    await screen.findByText('No proposals awaiting a decision')
    expect(posts).toHaveLength(0)
  })

  it('explains missing strong authentication without disclosing service details', async () => {
    permissions.add('factoring:approve')
    answers = [Response.json({ message: 'raw forbidden detail' }, { status: 403 })]
    show()
    fireEvent.click(await screen.findByRole('button', { name: /Review proposal for ICO/ }))
    fireEvent.click(screen.getByRole('radio', { name: /Approve and/ }))
    input(/Decision reason/, 'Coverage checked')
    confirm()
    click(/^Approve limit$/)
    await screen.findByText(/multi-factor authentication/)
    expect(document.body).not.toHaveTextContent('raw forbidden detail')
    expect(posts).toHaveLength(1)
  })

  it('drops stale decisions, reloads the queue, and never prints untrusted errors', async () => {
    permissions.add('factoring:approve')
    answers = [Response.json({ message: 'raw conflict detail' }, { status: 409 })]
    show()
    fireEvent.click(await screen.findByRole('button', { name: /Review proposal for ICO/ }))
    fireEvent.click(screen.getByRole('radio', { name: /Approve and/ }))
    input(/Decision reason/, 'Coverage checked')
    confirm()
    pending = []
    click(/^Approve limit$/)
    await screen.findByRole('alert')
    await screen.findByText('No proposals awaiting a decision')
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(document.body).not.toHaveTextContent('raw conflict detail')
    expect(posts).toHaveLength(1)
  })
})
