// SPDX-License-Identifier: Apache-2.0

import { expect, test } from './helpers/test'
import { waitForSettledShell } from './helpers/shell'
import { signInAsOperator } from './helpers/auth'
import { IR, OFFERING, mockStudioCatalog } from './helpers/studio-fixture'

// ADR-0352 phase 5b: the Studio IR editor lints through the catalog and saves the DRAFT only.
test.beforeEach(async ({ context, baseURL }) => {
  await signInAsOperator(context, baseURL!)
})

test('Studio IR editor: server lint gates the DRAFT save, and nothing publishes or signs', async ({ page }) => {
  const writes = await mockStudioCatalog(page)

  await page.goto('/product-studio')
  await waitForSettledShell(page)
  await page.locator('#studio-offering').selectOption(OFFERING.id)
  const editor = page.getByTestId('product-ir-editor')
  await expect(editor).toBeVisible()
  const save = editor.getByRole('button', { name: /Uložit IR do draftu|Save IR to draft/ })
  const lint = editor.getByRole('button', { name: /Zkontrolovat IR|Lint IR/ })
  const doc = editor.getByRole('textbox', { name: /IR dokument|IR document/ })

  await expect(doc).toHaveValue(/"productCode"\s*:\s*"SAV"/)

  // Negative first: an IR the server refuses shows its problems and cannot be saved.
  await doc.fill(JSON.stringify({ ...IR, bogus: true }))
  await lint.click()
  await expect(editor.getByTestId('ir-lint-problems')).toContainText('/bogus')
  await expect(save).toBeDisabled()

  await doc.fill(JSON.stringify({ ...IR, currency: 'CZK' }))
  await expect(save).toBeDisabled()
  await lint.click()
  await expect(editor.getByTestId('ir-lint-valid')).toContainText('c'.repeat(64))
  await save.click()
  await expect.poll(() => writes.filter(w => w.method === 'PUT').length).toBe(1)

  const put = writes.find(w => w.method === 'PUT')!
  expect(put.ifMatch).toBe('"3"')
  expect((put.body as { behaviour: unknown }).behaviour).toEqual({ ...IR, currency: 'CZK' })
  expect(writes.some(w => /publish|approv|sign/.test(w.path))).toBe(false)
})

test('an IR save does not silently discard unsaved Expert edits', async ({ page }) => {
  await mockStudioCatalog(page)

  await page.goto('/product-studio')
  await waitForSettledShell(page)
  await page.locator('#studio-offering').selectOption(OFFERING.id)
  await page.getByText(/Expert režim|Expert mode/).click()
  const expert = page.locator('details textarea').first()
  await expect(expert).toHaveValue(/"Savings"/)
  const dirty = (await expert.inputValue()).replace('"Savings"', '"Savings edited"')
  await expert.fill(dirty)

  const editor = page.getByTestId('product-ir-editor')
  await editor.getByRole('textbox', { name: /IR dokument|IR document/ }).fill(JSON.stringify({ ...IR, currency: 'CZK' }))
  await editor.getByRole('button', { name: /Zkontrolovat IR|Lint IR/ }).click()
  await expect(editor.getByTestId('ir-lint-valid')).toBeVisible()
  await editor.getByRole('button', { name: /Uložit IR do draftu|Save IR to draft/ }).click()

  await expect(page.getByTestId('expert-draft-stale')).toBeVisible()
  await expect(expert).toHaveValue(dirty)
  await expect(page.getByRole('button', { name: /^(Uložit draft|Save draft)$/ })).toBeDisabled()
  await page.getByRole('button', { name: /Načíst ze serveru|Reload from server/ }).click()
  await expect(expert).toHaveValue(/"CZK"/)
  await expect(page.getByTestId('expert-draft-stale')).toHaveCount(0)
})
