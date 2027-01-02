// SPDX-License-Identifier: Apache-2.0

import Ajv2020 from 'ajv/dist/2020.js'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import type { Page } from '@playwright/test'
import { expect, test } from './helpers/test'
import { waitForSettledShell } from './helpers/shell'
import { signInAsOperator } from './helpers/auth'
import { EXACT_AMOUNT, IR, OFFERING, mockStudioCatalog } from './helpers/studio-fixture'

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

test('Studio preserves stored IR numbers through guided and Expert saves', async ({ page }) => {
  const writes = await mockStudioCatalog(page, 'DRAFT')
  await page.goto('/product-studio')
  await waitForSettledShell(page)
  await page.locator('#studio-offering').selectOption(OFFERING.id)
  const editor = page.getByTestId('product-ir-editor')
  const ir = editor.getByRole('textbox', { name: /IR dokument|IR document/ })
  await expect(ir).toHaveValue(new RegExp(EXACT_AMOUNT.replace('.', '\\.')))

  await page.locator('#catalog-field-note').fill('Metadata edit')
  const save = page.getByRole('button', { name: /^(Uložit draft|Save draft)$/ })
  await save.click()
  await expect.poll(() => writes.find(w => w.method === 'PUT')?.raw).toContain(EXACT_AMOUNT)
  expect(writes.find(w => w.method === 'PUT')?.body).toMatchObject({ attributes: { note: 'Metadata edit' } })

  await page.getByText(/Expert režim|Expert mode/).click()
  const reload = page.getByRole('button', { name: /Načíst ze serveru|Reload from server/ })
  if (await reload.isVisible()) await reload.click()
  const expert = page.locator('details textarea').first()
  await expect(expert).toHaveValue(/Metadata edit/)
  await expert.fill((await expert.inputValue()).replace('Metadata edit', 'Expert edit'))
  await save.click()
  await expect.poll(() => writes.filter(w => w.method === 'PUT')[1]?.raw).toContain(EXACT_AMOUNT)
  expect(writes.filter(w => w.method === 'PUT')[1]?.body).toMatchObject({ attributes: { note: 'Expert edit' } })
})

test('Studio sets whole UTC days and shows why a publication was refused', async ({ page }) => {
  const writes = await mockStudioCatalog(page, 'DRAFT')
  const reason = 'effectiveFrom must be set to midnight UTC'
  const reply = (status: number, body: unknown) => ({ status, contentType: 'application/json', body: JSON.stringify(body) })
  await page.route('**/publish-simulation', route => route.fulfill(reply(200, {
    kind: 'FIRST_PUBLISH', candidateHash: 'a'.repeat(64), baselineRevisionId: null, baselineHash: null,
    valid: true, identical: true, changedAccounts: 0, thresholdCrossed: 0, materialityThreshold: '0.01',
    portfolioSeed: '123', portfolioSize: 250, rangeFrom: '2027-02-01', rangeTo: '2028-01-31',
    diffSha256: 'c'.repeat(64), reviewSha256: 'd'.repeat(64), acknowledgementRequired: false,
  })))
  await page.route('**/publish-ir', route => route.fulfill(reply(422, {
    type: 'https://openbank.dev/problems/catalog-validation', title: 'Catalog content is invalid', status: 422,
    violations: [{ instancePath: '/effectiveFrom', schemaPath: '#', keyword: 'publication', message: reason }],
  })))
  await page.goto('/product-studio')
  await waitForSettledShell(page)
  await page.locator('#studio-offering').selectOption(OFFERING.id)

  await page.getByLabel(/^(Účinnost od|Effective from)/).fill('2027-02-01')
  const save = page.getByRole('button', { name: /^(Uložit draft|Save draft)$/ })
  await save.click()
  await expect.poll(() => writes.find(w => w.method === 'PUT')?.raw).toContain(EXACT_AMOUNT)
  expect(writes.find(w => w.method === 'PUT')?.body).toMatchObject({ effectiveFrom: '2027-02-01T00:00:00Z' })

  // A saved draft stays editable: its own save is not a change made by somebody else.
  // Wait for the reload after it, or the next edit would be one made while saving.
  await expect(save).toHaveAttribute('aria-busy', 'false')
  const from = page.getByLabel(/^(Účinnost od|Effective from)/)
  await from.fill('2027-03-01')
  await save.click()
  await expect.poll(() => writes.filter(w => w.method === 'PUT').length).toBe(2)
  expect(writes.filter(w => w.method === 'PUT')[1]?.body).toMatchObject({ effectiveFrom: '2027-03-01T00:00:00Z' })

  await expect(save).toHaveAttribute('aria-busy', 'false')
  await page.getByRole('button', { name: /Simulovat uloženou revizi|Simulate saved revision/ }).click()
  await page.getByLabel(/^(Důvod publikace|Publication reason)$/).fill('Checker approval')
  await page.getByRole('button', { name: /^(Podepsat a publikovat|Sign and publish)$/ }).click()
  await expect(page.getByText(reason)).toBeVisible()
})

test('Studio copies exact Product IR from the prior revision', async ({ page }) => {
  const writes = await mockStudioCatalog(page, 'PUBLISHED')
  await page.goto('/product-studio')
  await waitForSettledShell(page)
  await page.locator('#studio-offering').selectOption(OFFERING.id)
  await expect(page.getByTestId('product-ir-editor').getByRole('textbox')).toHaveValue(new RegExp(EXACT_AMOUNT.replace('.', '\\.')))
  await page.getByRole('button', { name: /Založit novou revizi|Create a new revision/ }).click()
  await expect.poll(() => writes.find(w => w.method === 'POST' && w.path.endsWith('/revisions'))?.raw).toContain(EXACT_AMOUNT)
})


const offeringId = '20000000-0000-0000-0000-000000000091'
const specificationId = '10000000-0000-0000-0000-000000000091'
const schemaId = 'org.openbank.banking.deposit'
const time = '2026-12-17T00:00:00Z'

async function mockNewDeposit(page: Page, version: number) {
  const schemaDocument = JSON.parse(readFileSync(
    path.resolve(process.cwd(), `../openbank-product-catalog/src/main/resources/catalog-packs/banking/deposit-v${version}.schema.json`),
    'utf8',
  )) as Record<string, unknown>
  const schema = { id: schemaId, version, document: schemaDocument, sha256: 'a'.repeat(64), registeredAt: time }
  const specification = { id: specificationId, code: 'DEPOSIT', schemaRef: { id: schemaId, version }, createdAt: time, revision: 0 }
  const offering = { id: offeringId, specificationId, code: 'DEPOSIT_CZ', market: {}, revision: 0 }
  const writes: Array<{ method: string; path: string; body: Record<string, unknown> }> = []
  let revisions: Array<Record<string, unknown>> = []
  const validate = new Ajv2020({ allErrors: true, strict: false }).compile(schemaDocument)

  await page.route('**/api/**', async route => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.pathname.startsWith('/api/auth/')) return route.continue()
    const method = request.method()
    let body: Record<string, unknown> | undefined
    try { body = request.postData() ? request.postDataJSON() as Record<string, unknown> : undefined }
    catch { return route.fulfill({ status: 204, body: '' }) }
    const json = (value: unknown, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(value) })
    if (method !== 'GET') writes.push({ method, path: url.pathname, body: body ?? {} })
    if (url.pathname.endsWith('/api/v2/product-types')) return json([schema])
    if (url.pathname.endsWith('/api/v2/specifications')) return json([specification])
    if (url.pathname.endsWith('/api/v2/offerings')) return json([offering])
    if (url.pathname.endsWith(`/api/v2/offerings/${offeringId}/legal-terms`)) {
      return json({ offeringId, bound: false, requiredRequirement: null, priceRules: [], jurisdictions: [] })
    }
    if (url.pathname.endsWith(`/api/v2/offerings/${offeringId}/revisions`) && method === 'POST') {
      const created = {
        id: '30000000-0000-0000-0000-000000000091', offeringId, number: 1,
        schemaRef: { id: schemaId, version }, state: 'DRAFT',
        content: {
          name: body?.name ?? { en: offering.code }, description: null,
          attributes: body?.attributes ?? {}, prices: [], eligibility: [], relationships: [], documentCodes: [],
        },
        makerId: 'fixture-maker', contentHash: 'b'.repeat(64), createdAt: time, updatedAt: time,
        effectiveFrom: null, effectiveTo: null, revision: 1,
      }
      revisions = [created]
      return json(created, 201)
    }
    if (url.pathname.endsWith(`/api/v2/offerings/${offeringId}/revisions`)) return json(revisions)
    if (url.pathname.endsWith(`/api/v2/product-types/${schemaId}/versions/${version}/validate`)) {
      const valid = validate((body?.attributes ?? {}) as Record<string, unknown>)
      return json({
        valid,
        violations: (validate.errors ?? []).map(error => ({
          instancePath: error.instancePath, schemaPath: error.schemaPath,
          keyword: error.keyword, message: error.message ?? '',
        })),
      })
    }
    return route.fulfill({ status: 503, contentType: 'application/json', body: JSON.stringify({ error: 'unmocked' }) })
  })
  return writes
}

for (const version of [2, 3]) {
  test(`new deposit v${version} draft seeds the selected FIXED branch and supports switching to TIERED`, async ({ page }) => {
    const writes = await mockNewDeposit(page, version)
    await page.goto('/product-studio')
    await waitForSettledShell(page)
    await page.locator('#studio-offering').selectOption(offeringId)
    await page.getByRole('button', { name: /Create a new revision|Založit novou revizi/ }).click()

    await expect.poll(() => writes.find(write => write.method === 'POST' && write.path.endsWith(`/offerings/${offeringId}/revisions`))).toBeTruthy()
    const create = writes.find(write => write.method === 'POST' && write.path.endsWith(`/offerings/${offeringId}/revisions`))!
    const attributes = create.body.attributes as { interest: Record<string, unknown> }
    const documentPath = path.resolve(process.cwd(), `../openbank-product-catalog/src/main/resources/catalog-packs/banking/deposit-v${version}.schema.json`)
    const schema = JSON.parse(readFileSync(documentPath, 'utf8')) as Record<string, unknown>
    const valid = new Ajv2020({ allErrors: true, strict: false }).compile(schema)
    expect(attributes.interest).toMatchObject({ rateType: 'FIXED', annualRate: '1' })
    expect(attributes.interest).not.toHaveProperty('tiers')
    expect(valid(create.body.attributes)).toBe(true)
    await page.getByRole('button', { name: /Validate schema|Ověřit schéma/ }).click()
    await expect(page.getByText(/Schema validation passed|Schéma je validní/)).toBeVisible()

    await page.getByLabel(/interest · rateType/).selectOption('TIERED')
    await page.getByText(/Expert režim|Expert mode/).click()
    const editor = page.locator('details textarea').first()
    const tieredDraft = JSON.parse(await editor.inputValue()) as { attributes: { interest: Record<string, unknown> } }
    expect(tieredDraft.attributes.interest.rateType).toBe('TIERED')
    expect(tieredDraft.attributes.interest).not.toHaveProperty('tiers')
    expect(valid(tieredDraft.attributes)).toBe(false)
    expect(valid.errors?.some(error => error.keyword === 'required' && error.message?.includes('tiers'))).toBe(true)
    await page.getByRole('button', { name: /Validate schema|Ověřit schéma/ }).click()
    await expect(page.getByText(/tiers/)).toBeVisible()

    tieredDraft.attributes.interest.tiers = [{ fromBalance: '0', annualRate: '1' }]
    await editor.fill(JSON.stringify(tieredDraft, null, 2))
    expect(valid(tieredDraft.attributes)).toBe(true)
    await page.getByRole('button', { name: /Validate schema|Ověřit schéma/ }).click()
    await expect(page.getByText(/Schema validation passed|Schéma je validní/)).toBeVisible()
  })
}
