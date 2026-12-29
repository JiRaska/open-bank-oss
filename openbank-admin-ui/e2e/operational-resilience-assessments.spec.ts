// SPDX-License-Identifier: Apache-2.0
import { expect, test } from './helpers/test'
import { signInAsOperator } from './helpers/auth'

const scope = { entityId: 'bank', establishmentId: 'branch', arrangementId: 'contract' }
const result = {
  items: [{ id: '00000000-0000-4000-8000-000000000001', scope, snapshotId: 'snapshot', asOf: '2026-01-01T00:00:00Z',
    outcomes: [{ regimeId: 'sample-regime', snapshotId: 'snapshot', asOf: '2026-01-01T00:00:00Z', status: 'REVIEW_REQUIRED',
      reason: 'UNCERTAIN_FACTS', missingFacts: ['license'], conflictingFacts: [], sourceRevisionIds: ['source-v1'],
      applicableRequirementIds: [], requirementConflicts: [] }] }], nextCursor: null,
}

test('shows unresolved regulatory facts and clears them when the selected entity changes', async ({ context, baseURL, page }) => {
  await signInAsOperator(context, baseURL!)
  await page.route('**/api/auth/session', route => route.fulfill({ json: {
    user: { name: 'Compliance reviewer', roles: ['ROLE_COMPLIANCE'], accessToken: 'test-token' },
    expires: '2099-01-01T00:00:00Z',
  } }))
  let evaluationRequests = 0
  await page.route('**/api/operational-resilience/evaluations?*', route => {
    if (route.request().method() === 'POST') evaluationRequests += 1
    return route.fulfill({ json: route.request().method() === 'POST' ? result.items[0] : result })
  })
  await page.goto('/operational-resilience')
  await page.getByLabel(/Právní entita|Legal entity/).fill('bank')
  await page.getByLabel(/Pobočka nebo provozovna|Establishment/).fill('branch')
  await page.getByLabel(/Smluvní vztah|Arrangement/).fill('contract')
  await page.getByRole('button', { name: /Zobrazit|Show/ }).click()
  await expect(page.getByText('sample-regime')).toBeVisible()
  await expect(page.getByText(/license/)).toBeVisible()
  await page.getByLabel(/Identifikátor podkladu|Snapshot identifier/).fill('snapshot')
  await page.getByRole('button', { name: /Vyhodnotit podklad|Evaluate snapshot/ }).click()
  await expect.poll(() => evaluationRequests).toBe(1)
  await expect(page.getByText('sample-regime')).toBeVisible()
  await page.getByLabel(/Právní entita|Legal entity/).fill('other')
  await expect(page.getByText('sample-regime')).toHaveCount(0)
})
