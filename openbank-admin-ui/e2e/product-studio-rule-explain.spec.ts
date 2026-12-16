// SPDX-License-Identifier: Apache-2.0

import { expect, test } from './helpers/test'
import { signInAsOperator } from './helpers/auth'
import { waitForSettledShell } from './helpers/shell'
import { OFFERING, mockStudioCatalog } from './helpers/studio-fixture'

test('Studio explains the selected revision for one account and clears stale evidence', async ({ context, baseURL, page }) => {
  await signInAsOperator(context, baseURL!)
  await mockStudioCatalog(page)
  const revisionId = '30000000-0000-0000-0000-000000000001'
  const portfolio = { zone: 'Europe/Prague', accounts: [{ id: 'scenario-account' }] }
  const input = { accountId: 'scenario-account', from: '2026-10-01', to: '2026-10-31' }
  const pointer = '/hooks/scheduled/0'
  await page.route(`**/offerings/${OFFERING.id}/revisions/${revisionId}/explain`, route => {
    expect(route.request().method()).toBe('POST')
    expect(route.request().postDataJSON()).toEqual({ portfolio, ...input })
    return route.fulfill({ json: {
      schema: 'openbank.product-explain.v1', productCode: 'SAV', revisionHash: 'a'.repeat(64), ...input,
      trace: [{ on: input.from, instructions: [{ type: 'POST', ruleId: 'daily-accrual', irPath: pointer }] }],
      rules: { 'daily-accrual': pointer },
    } })
  })

  await page.goto('/product-studio')
  await waitForSettledShell(page)
  await page.locator('#studio-offering').selectOption(OFFERING.id)
  await page.locator('#studio-backtest-portfolio').fill(JSON.stringify(portfolio))
  await page.locator('#studio-backtest-from').fill(input.from)
  await page.locator('#studio-backtest-to').fill(input.to)
  const explain = page.getByRole('button', { name: /Vysvětlit pravidla kandidáta|Explain candidate rules/ })
  await expect(explain).toBeDisabled()
  await page.locator('#studio-explain-account').fill(input.accountId)
  await explain.click()
  const trace = page.getByRole('region', { name: /Průběh pravidel|Rule trace/ })
  await expect(trace).toContainText('a'.repeat(64))
  await trace.locator('summary').click()
  await expect(trace.getByText('daily-accrual', { exact: true })).toBeVisible()
  await expect(trace.getByText(pointer, { exact: true })).toBeVisible()
  await page.locator('#studio-explain-account').fill('another-account')
  await expect(trace).toHaveCount(0)
})
