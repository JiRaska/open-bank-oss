// SPDX-License-Identifier: Apache-2.0

import { expect, test } from './helpers/test'
import { signInAsOperator } from './helpers/auth'
import { waitForSettledShell } from './helpers/shell'
import { OFFERING, mockStudioCatalog } from './helpers/studio-fixture'

test('explore Product Studio with a synthetic savings draft', async ({ context, page, baseURL }) => {
  page.setDefaultTimeout(30_000)
  await signInAsOperator(context, baseURL!)
  await mockStudioCatalog(page)
  await page.goto('/product-studio')
  await waitForSettledShell(page)
  await page.locator('#studio-offering').selectOption(OFFERING.id)
  await expect(page.getByTestId('product-ir-editor')).toBeVisible()

  const closed = page.waitForEvent('close', { timeout: 0 })
  console.log('Explore the synthetic draft in Chromium. Close the Studio tab to exit.')
  await closed
})
