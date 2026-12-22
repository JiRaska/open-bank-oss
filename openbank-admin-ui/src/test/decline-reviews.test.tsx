// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import DeclineReviewsPage from '@/app/lending/decline-reviews/page'
import { pathAllowedByRoles, ROLES } from '@/lib/auth/roles'

vi.mock('@/lib/i18n/LanguageContext', () => ({
  useLanguage: () => ({ language: 'en', t: (_cs: string, en: string) => en }),
}))

vi.mock('@/components/auth/AuthGuard', () => ({
  AuthGuard: ({ children }: { children: React.ReactNode }) => children,
}))

const REVIEW = {
  id: '497d6fcf-9891-4e15-8dff-83f553e5909a',
  applicationId: '4be824a6-171b-4e99-bf18-457bc1b4efee',
  partyId: '5dfdb0bb-80e3-45af-bdc1-25d5ac834f4e',
  requestedAt: '2026-12-01T10:00:00Z',
  engineOutcome: 'DECLINE',
  engineReasons: 'AFFORDABILITY',
  policyVersions: 'test-policy',
}

afterEach(() => vi.unstubAllGlobals())

describe('declined credit review queue', () => {
  it('lets Credit Risk and Admin open the route but keeps the payments roles out', () => {
    const route = '/lending/decline-reviews'
    expect(pathAllowedByRoles('/lending/applications/' + REVIEW.applicationId, [ROLES.CREDIT_RISK])).toBe(true)
    for (const role of [ROLES.CREDIT_RISK, ROLES.ADMIN]) expect(pathAllowedByRoles(route, [role])).toBe(true)
    for (const role of [ROLES.OPERATOR, ROLES.PAYMENTS, ROLES.VIEWER, ROLES.LENDING_OFFICER]) {
      expect(pathAllowedByRoles(route, [role])).toBe(false)
    }
  })

  it('requires a reason and submits an overturn with an idempotency key before refreshing the queue', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(Response.json([REVIEW]))
      .mockResolvedValueOnce(Response.json({ ...REVIEW, status: 'OVERTURNED' }))
      .mockResolvedValueOnce(Response.json([]))
    vi.stubGlobal('fetch', fetchMock)
    render(<DeclineReviewsPage />)

    fireEvent.click(await screen.findByRole('button', { name: /^Review request 1, / }))
    const overturn = screen.getByRole('button', { name: /^Overturn decline, request 1, / })
    expect(overturn).toBeDisabled()
    fireEvent.change(screen.getByLabelText('Reason (at least 10 characters)'), { target: { value: 'Reviewed income evidence' } })
    fireEvent.click(overturn)

    expect(await screen.findByText('No reviews await a decision.')).toBeInTheDocument()
    expect(fetchMock).toHaveBeenNthCalledWith(
      2,
      expect.stringContaining(`/lending-service/api/v1/lending/decline-reviews/${REVIEW.id}/decision`),
      expect.objectContaining({
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'Idempotency-Key': expect.any(String) },
        body: JSON.stringify({ outcome: 'OVERTURNED', reason: 'Reviewed income evidence' }),
      }),
    )
  })

  it('says only that the review is decided when a resend finds it decided, as Credit Risk cannot read how', async () => {
    let sent = 0
    const reads: string[] = []
    let resolveRefresh!: (response: Response) => void
    const refresh = new Promise<Response>(resolve => { resolveRefresh = resolve })
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method === 'POST') {
        sent += 1
        if (sent === 1) throw new TypeError('response lost')
        return Response.json({ error: 'REVIEW_ALREADY_DECIDED' }, { status: 409 })
      }
      reads.push(url)
      // Lending's policy denies Credit Risk the evidence trail.
      if (url.includes('/evidence')) return Response.json({ error: 'forbidden' }, { status: 403 })
      if (sent === 1) return refresh
      return Response.json(sent > 1 ? [] : [REVIEW])
    }))
    render(<DeclineReviewsPage />)

    fireEvent.click(await screen.findByRole('button', { name: /^Review request 1, / }))
    fireEvent.change(screen.getByLabelText('Reason (at least 10 characters)'), { target: { value: 'Reviewed income evidence' } })
    const confirm = () => screen.getByRole('button', { name: /^Confirm decline, request 1, / })
    fireEvent.click(confirm())
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not verify the decision.')
    // The failed response triggers a fresh queue read. Complete that read before resending.
    expect(await screen.findByText('Loading reviews…')).toBeInTheDocument()
    expect(confirm()).toBeDisabled()
    await act(async () => { resolveRefresh(Response.json([REVIEW])) })
    await waitFor(() => expect(confirm()).toBeEnabled())
    fireEvent.click(confirm())

    expect(await screen.findByText('No reviews await a decision.')).toBeInTheDocument()
    expect(screen.getByRole('alert')).toHaveTextContent(
      'This review was already decided, possibly by your own earlier attempt. The outcome cannot be shown here.',
    )
    // It must not claim an outcome, nor ask for a trail the main reviewer role is denied.
    expect(screen.queryByText(/Decline confirmed|Decline overturned/)).not.toBeInTheDocument()
    expect(reads.filter(url => !url.includes('/decline-reviews?'))).toEqual([])
  })

  it('names the request in every button and link of a row', async () => {
    const second = { ...REVIEW, id: 'b1f5b0c4-4f0e-4d51-9a5b-5c8f0a6f1f10', applicationId: 'c2d6c1d5-5a1f-4e62-8b6c-6d9a1b7a2a21' }
    vi.stubGlobal('fetch', vi.fn(async () => Response.json([REVIEW, second])))
    render(<DeclineReviewsPage />)

    fireEvent.click(await screen.findByRole('button', { name: /^Review request 1, / }))
    const names = within(screen.getByRole('list', { name: 'Pending reviews' }))
      .getAllByRole('button').concat(screen.getAllByRole('link')).map(el => el.getAttribute('aria-label'))
    expect(names).toHaveLength(10)
    expect(new Set(names).size).toBe(10)
    for (const name of names) expect(name).toMatch(/request [12], \d+ Dec 2026/)
  })

  it('sends one key per review and outcome and never shares it with another decision', async () => {
    const second = { ...REVIEW, id: 'b1f5b0c4-4f0e-4d51-9a5b-5c8f0a6f1f10', applicationId: 'c2d6c1d5-5a1f-4e62-8b6c-6d9a1b7a2a21' }
    const keys: { target: string; outcome: string; key: string }[] = []
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method !== 'POST') return Response.json([REVIEW, second])
      keys.push({
        target: url.includes(second.id) ? 'second' : 'first',
        outcome: JSON.parse(String(init.body)).outcome,
        key: new Headers(init.headers).get('Idempotency-Key') ?? '',
      })
      throw new TypeError('response lost')
    }))
    render(<DeclineReviewsPage />)

    const reviewButton = async (row: number) => (await screen.findAllByRole('button', { name: /^Review request / }))[row]
    const submit = async (action: string) => {
      const name = new RegExp(`^${action}, request `)
      const sent = keys.length
      await waitFor(() => expect(screen.getByRole('button', { name })).toBeEnabled())
      fireEvent.click(screen.getByRole('button', { name }))
      await waitFor(() => expect(keys).toHaveLength(sent + 1))
    }
    const explain = (value: string) =>
      fireEvent.change(screen.getByLabelText('Reason (at least 10 characters)'), { target: { value } })

    fireEvent.click(await reviewButton(0))
    explain('Reviewed income evidence')
    await submit('Confirm decline')
    await submit('Overturn decline')
    // Back to the first outcome, with the reason reworded: still one key.
    explain('Reviewed the income evidence again')
    await submit('Confirm decline')

    await waitFor(() => expect(screen.getByRole('button', { name: /^Cancel/ })).toBeEnabled())
    fireEvent.click(screen.getByRole('button', { name: /^Cancel/ }))
    await waitFor(async () => expect(await reviewButton(1)).toBeEnabled())
    fireEvent.click(await reviewButton(1))
    explain('Reviewed income evidence')
    await submit('Confirm decline')

    expect(keys.map(({ target, outcome }) => `${target}:${outcome}`))
      .toEqual(['first:CONFIRMED', 'first:OVERTURNED', 'first:CONFIRMED', 'second:CONFIRMED'])
    const [confirm, overturn, retry, other] = keys.map(({ key }) => key)
    expect(confirm).not.toBe('')
    expect(retry).toBe(confirm)
    expect(new Set([confirm, overturn, other]).size).toBe(3)
  })
})
