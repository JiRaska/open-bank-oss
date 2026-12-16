// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0.

import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { SignedPublishPanel } from '@/components/product-studio/SignedPublishPanel'
import type { ProductRevision } from '@/lib/product-catalog-v2'

vi.mock('@/lib/i18n/LanguageContext', () => ({
  useLanguage: () => ({ t: (_cs: string, en: string) => en }),
}))

const revision: ProductRevision = {
  id: 'revision-id',
  offeringId: 'offering-id',
  revision: 3,
  number: 2,
  state: 'DRAFT',
  schemaRef: { id: 'test-schema', version: 1 },
  content: {
    name: { en: 'Savings' }, attributes: {}, prices: [], eligibility: [], relationships: [], documentCodes: [],
    behaviour: { irVersion: 2 },
  },
  makerId: 'maker',
  createdAt: '2026-04-04T00:00:00Z',
  updatedAt: '2026-04-04T00:00:00Z',
}

const verdict = {
  kind: 'NEW_CONTRACTS',
  candidateHash: 'a'.repeat(64),
  baselineRevisionId: 'baseline',
  baselineHash: 'b'.repeat(64),
  valid: true,
  identical: false,
  changedAccounts: 8,
  thresholdCrossed: 4,
  materialityThreshold: '0.01',
  portfolioSeed: '123',
  portfolioSize: 250,
  rangeFrom: '2026-04-04',
  rangeTo: '2027-04-03',
  diffSha256: 'c'.repeat(64),
  reviewSha256: 'd'.repeat(64),
  acknowledgementRequired: true,
}

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

describe('signed Product Studio publication', () => {
  it('previews the saved IR and sends only publish-ir, with the exact revision and explicit acknowledgement', async () => {
    const fetcher = vi.fn()
      .mockImplementationOnce(() => json(verdict))
      .mockImplementationOnce(() => json({ ...revision, state: 'PUBLISHED' }))
    vi.stubGlobal('fetch', fetcher)
    const onPublished = vi.fn().mockResolvedValue(undefined)
    render(<SignedPublishPanel revision={revision} canPreview approvalsComplete onPublished={onPublished} />)

    const publish = screen.getByRole<HTMLButtonElement>('button', { name: 'Sign and publish' })
    fireEvent.change(screen.getByLabelText('Publication reason'), { target: { value: 'Checker approval' } })
    expect(publish.disabled).toBe(true)
    fireEvent.click(screen.getByRole('button', { name: 'Simulate saved revision' }))
    const acknowledgement = await screen.findByLabelText('Reason for accepting the simulation result')
    expect(publish.disabled).toBe(true)
    fireEvent.change(acknowledgement, { target: { value: 'Reviewed projected balances' } })
    expect(publish.disabled).toBe(false)
    fireEvent.click(publish)

    await waitFor(() => expect(onPublished).toHaveBeenCalledOnce())
    expect(fetcher.mock.calls.map(([url]) => url)).toEqual([
      '/api/svc/product-catalog/api/v2/offerings/offering-id/revisions/revision-id/publish-simulation',
      '/api/svc/product-catalog/api/v2/offerings/offering-id/revisions/revision-id/publish-ir',
    ])
    const options = fetcher.mock.calls[1][1]
    expect(options.method).toBe('POST')
    expect(new Headers(options.headers).get('if-match')).toBe('"3"')
    expect(JSON.parse(options.body)).toEqual({
      reason: 'Checker approval',
      simulationReviewSha256: verdict.reviewSha256,
      simulationAcknowledgement: { reason: 'Reviewed projected balances' },
    })
  })

  it('blocks signed publication when the running catalog cannot bind the reviewed verdict', async () => {
    const fetcher = vi.fn().mockImplementationOnce(() => json({ ...verdict, reviewSha256: undefined }))
    vi.stubGlobal('fetch', fetcher)
    render(<SignedPublishPanel revision={revision} canPreview approvalsComplete onPublished={vi.fn()} />)
    const publish = screen.getByRole<HTMLButtonElement>('button', { name: 'Sign and publish' })
    fireEvent.change(screen.getByLabelText('Publication reason'), { target: { value: 'Checker approval' } })
    fireEvent.click(screen.getByRole('button', { name: 'Simulate saved revision' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('valid simulation review digest')
    expect(publish.disabled).toBe(true)
    expect(fetcher).toHaveBeenCalledOnce()
  })

  it('requires a new acknowledgement if the latest simulation differs from the reviewed one', async () => {
    const fetcher = vi.fn()
      .mockImplementationOnce(() => json(verdict))
      .mockImplementationOnce(() => json({ code: 'PRODUCT_SIMULATION_STALE', message: 'The simulation changed' }, 409))
    vi.stubGlobal('fetch', fetcher)
    render(<SignedPublishPanel revision={revision} canPreview approvalsComplete onPublished={vi.fn()} />)
    const publish = screen.getByRole<HTMLButtonElement>('button', { name: 'Sign and publish' })
    fireEvent.change(screen.getByLabelText('Publication reason'), { target: { value: 'Checker approval' } })
    fireEvent.click(screen.getByRole('button', { name: 'Simulate saved revision' }))
    fireEvent.change(await screen.findByLabelText('Reason for accepting the simulation result'), {
      target: { value: 'Reviewed projected balances' },
    })
    fireEvent.click(publish)

    expect(await screen.findByRole('alert')).toHaveTextContent('The simulation changed')
    expect(screen.queryByLabelText('Reason for accepting the simulation result')).toBeNull()
    expect(publish.disabled).toBe(true)
    expect(fetcher).toHaveBeenCalledTimes(2)
  })
})
