// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { fireEvent, render, screen, waitFor } from '@testing-library/react'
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

    fireEvent.click(await screen.findByRole('button', { name: 'Review' }))
    const overturn = screen.getByRole('button', { name: 'Overturn decline' })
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

  it('reports a concurrent decision and refreshes instead of recording a success', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(Response.json([REVIEW]))
      .mockResolvedValueOnce(Response.json({ error: 'REVIEW_ALREADY_DECIDED' }, { status: 409 }))
      .mockResolvedValueOnce(Response.json([]))
    vi.stubGlobal('fetch', fetchMock)
    render(<DeclineReviewsPage />)

    fireEvent.click(await screen.findByRole('button', { name: 'Review' }))
    fireEvent.change(screen.getByLabelText('Reason (at least 10 characters)'), { target: { value: 'Reviewed income evidence' } })
    fireEvent.click(screen.getByRole('button', { name: 'Confirm decline' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('This review was already decided.')
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(3))
    expect(screen.queryByText('Decline confirmed.')).not.toBeInTheDocument()
  })
})
