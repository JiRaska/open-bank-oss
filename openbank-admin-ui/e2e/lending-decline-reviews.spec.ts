// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { signInWithRoles } from './helpers/auth'
import { expect, test } from './helpers/test'

const queue = '/lending/decline-reviews'
const upstream = '**/api/svc/lending-service/api/v1/lending/decline-reviews'
const review = {
  id: '497d6fcf-9891-4e15-8dff-83f553e5909a',
  applicationId: '4be824a6-171b-4e99-bf18-457bc1b4efee',
  partyId: '5dfdb0bb-80e3-45af-bdc1-25d5ac834f4e',
  requestedAt: '2026-12-01T10:00:00Z',
  engineDecidedAt: '2026-12-01T09:00:00Z',
  status: 'REQUESTED',
  engineOutcome: 'DECLINE',
  engineReasons: 'AFFORDABILITY',
  policyVersions: 'synthetic-policy',
}

test('credit risk can review from the queue and sees that overturn requires separate approval', async ({ context, page, baseURL }) => {
  await signInWithRoles(context, baseURL!, ['ROLE_CREDIT_RISK'])
  let requests = 0

  await page.route(`${upstream}?*`, route => route.fulfill({ json: requests > 0 ? [] : [review] }))
  await page.route(`${upstream}/${review.id}/decision`, async route => {
    const request = route.request()
    expect(request.method()).toBe('POST')
    expect(request.headers()['idempotency-key']).toMatch(/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/)
    expect(request.postDataJSON()).toEqual({
      outcome: 'OVERTURNED',
      reason: 'Reviewed the synthetic income evidence.',
    })
    requests += 1
    await route.fulfill({ json: { ...review, status: 'OVERTURNED' } })
  })

  await page.goto(queue)
  await expect(page.getByRole('heading', { name: /Declined credit reviews|Přezkumy zamítnutých úvěrů/ })).toBeVisible()
  await expect(page.getByRole('link', { name: /Credit application details|Detail úvěrové žádosti/ }))
    .toHaveAttribute('href', `/lending/applications/${review.applicationId}`)
  await expect(page.getByText('AFFORDABILITY')).toBeVisible()
  await page.getByRole('button', { name: /^(Review request|Přezkoumat žádost) 1, / }).click()

  const overturn = page.getByRole('button', { name: /Overturn decline|Zrušit zamítnutí/ })
  await expect(overturn).toBeDisabled()
  await page.getByLabel(/Reason \(at least 10 characters\)|Odůvodnění \(nejméně 10 znaků\)/)
    .fill('Reviewed the synthetic income evidence.')
  await overturn.click()

  await expect(page.getByText(/successor application awaits separate approval|Navazující žádost čeká na další schválení/)).toBeVisible()
  await expect(page.getByText(/No reviews await a decision|Žádný přezkum nečeká na rozhodnutí/)).toBeVisible()
  expect(requests).toBe(1)
})

test('payments operator is redirected before the credit review queue loads', async ({ context, page, baseURL }) => {
  await signInWithRoles(context, baseURL!, ['ROLE_OPERATOR', 'ROLE_PAYMENTS'])
  let queueReads = 0
  await page.route(`${upstream}?*`, async route => {
    queueReads += 1
    await route.fulfill({ json: [review] })
  })

  await page.goto(queue)
  await expect(page).toHaveURL(/\/auth\/forbidden\?path=/)
  await expect(page.getByRole('heading', { name: /Declined credit reviews|Přezkumy zamítnutých úvěrů/ })).toHaveCount(0)
  expect(queueReads).toBe(0)
})
