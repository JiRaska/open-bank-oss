// SPDX-License-Identifier: Apache-2.0
// Factoring workbench. The service is a small stateful mock, so each step really changes the invoice
// the way FactoringService does, and the screen has to follow it.
import AxeBuilder from '@axe-core/playwright'
import type { BrowserContext, Page } from '@playwright/test'
import { expect, test } from './helpers/test'
import { signInWithRoles } from './helpers/auth'

const ID = 'invoice-1'
const base = {
  id: ID, facilityId: 'facility-1', sellerId: 'Pekárna U Mlýna', debtorIco: '12345678', invoiceNumber: 'FV-2026-0042',
  originalValue: '100000.00', outstandingValue: '100000.00', fundedAmount: '0.00', collectedAmount: '0.00', creditedAmount: '0.00',
  recourseAmount: '0.00', dueDate: '2027-01-31', status: 'SUBMITTED', verifiedBy: null as string | null, approvedBy: null as string | null,
}
type Operation = { id: string; kind: string; receivableId: string; amount: string; entryDate: string; status: string; journalId: string | null; failure: string | null }
const operation = (kind: string, amount: string, status = 'PENDING', failure: string | null = null): Operation =>
  ({ id: `op-${kind}`, kind, receivableId: ID, amount, entryDate: '2026-12-18', status, journalId: status === 'RECORDED' ? '11111111-2222-3333-4444-555555555555' : null, failure })

async function mockService(page: Page, start: Partial<typeof base> = {}, operations: Operation[] = []) {
  const state = { invoice: { ...base, ...start }, operations, limitsKnown: true, posts: [] as { path: string; key: string | undefined; body: unknown }[], queries: [] as string[] }
  await page.route('**/api/svc/factoring-service/api/v1/factoring/**', async route => {
    const url = new URL(route.request().url())
    const path = url.pathname.split('/api/v1/factoring')[1]
    const json = (body: unknown, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) })
    if (route.request().method() === 'POST') {
      state.posts.push({ path, key: route.request().headers()['idempotency-key'], body: route.request().postDataJSON() })
      if (path.endsWith('/verification')) state.invoice = { ...state.invoice, status: 'VERIFIED', verifiedBy: 'eva.operator' }
      else if (path.endsWith('/approval')) state.invoice = { ...state.invoice, status: 'APPROVED', approvedBy: 'petr.riziko' }
      else if (path.endsWith('/funding')) {
        state.invoice = { ...state.invoice, status: 'FUNDING_PENDING', fundedAmount: '80000.00' }
        state.operations = [operation('FUNDING', '80000.00')]
      } else if (path.endsWith('/retry')) {
        state.operations = state.operations.map(item => ({ ...item, status: 'PENDING', failure: null }))
        return json(state.operations[0])
      } else if (path.endsWith('/allocations')) {
        state.operations = [...state.operations, operation('COLLECTION', '30000.00')]
        return json({ id: 'allocation-1', amount: '30000.00' })
      } else if (path.endsWith('/credit-notes')) state.operations = [...state.operations, operation('CREDIT_NOTE', '1000.00')]
      else if (path === '/receipts') return json({ id: 'receipt-2' })
      return json(state.invoice)
    }
    if (path === '/receivables' || path === '/receipts') state.queries.push(url.search)
    if (path === '/overview') {
      return json({
        businessDate: '2026-12-18', accountingFailed: 1, accountingInProgress: 0, overdue: { count: 3, amount: '245000.00' }, unallocatedCash: { count: 2, amount: '41500.00' },
        stages: [
          { status: 'SUBMITTED', count: 4, originalValue: '310000.00', outstandingValue: '310000.00', fundedAmount: '0.00' },
          { status: 'VERIFIED', count: 2, originalValue: '180000.00', outstandingValue: '180000.00', fundedAmount: '0.00' },
          { status: 'APPROVED', count: 1, originalValue: '95000.00', outstandingValue: '95000.00', fundedAmount: '0.00' },
          { status: 'FUNDING_PENDING', count: 1, originalValue: '60000.00', outstandingValue: '60000.00', fundedAmount: '48000.00' },
          { status: 'FUNDED', count: 12, originalValue: '1840000.00', outstandingValue: '1410000.00', fundedAmount: '1472000.00' },
          { status: 'SETTLED', count: 37, originalValue: '5230000.00', outstandingValue: '0.00', fundedAmount: '4184000.00' },
        ],
      })
    }
    if (path === '/reports/aging') {
      return json([{ bucket: 'CURRENT', count: 10, outstanding: '1225000.00' }, { bucket: 'DAYS_1_30', count: 2, outstanding: '165000.00' }, { bucket: 'OVER_90', count: 1, outstanding: '80000.00' }])
    }
    if (path === '/receivables') {
      return json({
        hasMore: false,
        items: [
          { receivable: state.invoice, accounting: state.operations.find(item => item.status !== 'RECORDED') ?? null },
          { receivable: { ...base, id: 'invoice-2', invoiceNumber: 'FV-2026-0017', sellerId: 'Truhlářství Novák', debtorIco: '87654321', status: 'FUNDED', fundedAmount: '80000.00', dueDate: '2026-11-30' }, accounting: null },
          { receivable: { ...base, id: 'invoice-3', invoiceNumber: 'FV-2026-0031', status: 'FUNDING_PENDING', fundedAmount: '80000.00' }, accounting: operation('FUNDING', '80000.00', 'FAILED', 'LEDGER_REFUSED:409:ACCOUNTING_DAY_CLOSED') },
        ],
      })
    }
    if (path === '/receipts') {
      return json({ hasMore: false, items: [{ id: 'receipt-1', externalId: 'VS 20260042', amount: '30000.00', allocatedAmount: '0.00', reservedAmount: '0.00', availableAmount: '30000.00', receivedAt: '2026-12-17T09:30:00Z' }] })
    }
    if (path === '/facilities') return json({ hasMore: false, items: [{ id: 'facility-1', sellerId: 'Pekárna U Mlýna', creditLimit: '500000.00', used: '430000.00', advanceRate: 0.8, feeRate: 0.01 }] })
    if (path === '/debtor-limit-reviews') return json([])
    if (path === '/debtor-limits') return json({ hasMore: false, items: [{ debtorIco: '12345678', creditLimit: '400000.00', used: '80000.00' }] })
    if (path.endsWith('/availability') && !state.limitsKnown) return json({ message: 'Debtor exposure exceeds its limit' }, 400)
    if (path.endsWith('/availability')) return json({ facilityHeadroom: '420000.00', debtorHeadroom: '320000.00', eligibleAdvance: '80000.00', availableAdvance: '80000.00' })
    if (path.endsWith('/accounting-operations')) return json(state.operations)
    if (path.endsWith('/events')) return json([{ id: 'e-1', aggregateId: ID, type: 'RECEIVABLE_SUBMITTED', actor: 'eva.operator', details: 'seller=Pekárna U Mlýna,value=100000.00 CZK', occurredAt: '2026-12-18T08:00:00Z' }])
    if (path === `/receivables/${ID}`) return json(state.invoice)
    return json({ message: 'not mocked' }, 404)
  })
  return state
}

async function signIn(context: BrowserContext, baseURL: string, roles: string[]) {
  await signInWithRoles(context, baseURL, roles)
  await context.addCookies([{ name: 'openbank-admin-lang', value: 'cs', url: baseURL }])
}

async function shot(page: Page, name: string) {
  if (!process.env.FACTORING_SHOTS) return
  // The shell scrolls inside itself, so a whole-screen picture needs a tall window.
  const size = page.viewportSize()!
  await page.setViewportSize({ width: size.width, height: 1500 })
  await page.screenshot({ path: `${process.env.FACTORING_SHOTS}/${name}.png` })
  await page.setViewportSize(size)
}

async function expectAccessible(page: Page) {
  const result = await new AxeBuilder({ page }).include('main').withTags(['wcag2a', 'wcag2aa']).analyze()
  expect(result.violations.map(item => `${item.id}: ${item.nodes.map(node => node.target).join(' ')}`)).toEqual([])
}

test('the overview says what needs a person and each step filters the list', async ({ page, context, baseURL }) => {
  await signIn(context, baseURL!, ['ROLE_OPERATOR'])
  const service = await mockService(page)
  await page.goto('/factoring')
  const main = page.locator('main')
  await expect(main.getByRole('heading', { name: /Vyžaduje pozornost|Needs attention/ })).toBeVisible({ timeout: 20_000 })
  await expect(main.getByRole('link', { name: 'FV-2026-0042' })).toBeVisible()
  await shot(page, 'overview')
  await expectAccessible(page)

  await main.getByRole('button', { name: /Faktury po splatnosti|Overdue invoices/ }).click()
  await expect(page).toHaveURL(/view=overdue/)
  await expect.poll(() => service.queries.at(-1)).toContain('overdue=true')
  await main.getByRole('button', { name: /^(Čeká na schválení|Waiting for approval)/ }).click()
  await expect.poll(() => service.queries.at(-1)).toContain('status=VERIFIED')

  await main.getByRole('tab', { name: /Platby|Payments/ }).click()
  await expect(main.getByText('VS 20260042')).toBeVisible()
  await shot(page, 'payments')
  await main.getByRole('tab', { name: /Limity|Limits/ }).click()
  await expect(main.getByRole('img', { name: /86/ })).toBeVisible()
  await expect(main.getByText(/Žádné návrhy nečekají na rozhodnutí|No proposals awaiting a decision/)).toBeVisible()
  await shot(page, 'limits')
  await expectAccessible(page)
})

test('an operator verifies but cannot approve', async ({ page, context, baseURL }) => {
  await signIn(context, baseURL!, ['ROLE_OPERATOR'])
  const service = await mockService(page)
  await page.goto(`/factoring/invoices/${ID}`)
  const main = page.locator('main')
  await main.getByRole('button', { name: /Potvrdit ověření|Confirm the verification/ }).click({ timeout: 20_000 })
  expect(service.posts, 'nothing is sent before the confirmation').toEqual([])
  await shot(page, 'invoice-confirm')
  await main.getByRole('button', { name: /Ano, potvrdit|Yes, confirm/ }).click()
  await expect(main.getByRole('heading', { name: /Rozhodněte o financování|Decide on the financing/ })).toBeVisible()
  await expect(main.getByRole('button', { name: /Schválit financování|Approve the financing/ })).toHaveCount(0)
  await expect(main.getByText(/Tento krok dělá: kreditní riziko|Done by: credit risk/)).toBeVisible()
  expect(service.posts[0].key).toBeTruthy()
})

test('credit risk approves but cannot book', async ({ page, context, baseURL }) => {
  await signIn(context, baseURL!, ['ROLE_CREDIT_RISK'])
  await mockService(page, { status: 'VERIFIED', verifiedBy: 'eva.operator' })
  await page.goto(`/factoring/invoices/${ID}`)
  const main = page.locator('main')
  await main.getByRole('button', { name: /Schválit financování|Approve the financing/ }).click({ timeout: 20_000 })
  await main.getByRole('button', { name: /Ano, potvrdit|Yes, confirm/ }).click()
  await expect(main.getByRole('heading', { name: /Zaúčtujte zálohu|Book the advance/ })).toBeVisible()
  await expect(main.getByRole('button', { name: /Zaúčtovat zálohu|Book the advance/ })).toHaveCount(0)
})

test('a closed accounting day requires accounting intervention without retry', async ({ page, context, baseURL }) => {
  await signIn(context, baseURL!, ['ROLE_OPERATOR'])
  const service = await mockService(page, { status: 'FUNDING_PENDING', fundedAmount: '80000.00' },
    [operation('FUNDING', '80000.00', 'FAILED', 'LEDGER_REFUSED:409:ACCOUNTING_DAY_CLOSED')])
  await page.goto(`/factoring/invoices/${ID}`)
  const main = page.locator('main')
  await expect(main.getByRole('heading', { name: /Účtování vyžaduje zásah účtárny|The booking requires accounting intervention/ })).toBeVisible({ timeout: 20_000 })
  await expect(main.getByText(/Účetní den tohoto zápisu je uzavřený|accounting day of this entry is closed/)).toBeVisible()
  await expect(main.getByRole('button', { name: /Zopakovat účtování|Retry the booking/ })).toHaveCount(0)
  expect(service.posts).toHaveLength(0)
  await shot(page, 'invoice-failed')
  await expectAccessible(page)
})

test('a failed booking shows its cause, is retried, and the screen follows the booking by itself', async ({ page, context, baseURL }) => {
  await signIn(context, baseURL!, ['ROLE_OPERATOR'])
  const service = await mockService(page, { status: 'FUNDING_PENDING', fundedAmount: '80000.00', verifiedBy: 'eva.operator', approvedBy: 'petr.riziko' },
    [operation('FUNDING', '80000.00', 'FAILED', 'LEDGER_REFUSED:422')])
  await page.goto(`/factoring/invoices/${ID}`)
  const main = page.locator('main')
  await expect(main.getByText(/Předejte to podpoře|Pass it on to support/)).toBeVisible({ timeout: 20_000 })
  await main.getByRole('button', { name: /Zopakovat účtování|Retry the booking/ }).click()
  await main.getByRole('button', { name: /Ano, potvrdit|Yes, confirm/ }).click()
  await expect(main.getByRole('heading', { name: /Účtuje se, nic nedělejte|Booking in progress/ })).toBeVisible()

  service.invoice = { ...service.invoice, status: 'FUNDED' }
  service.operations = [operation('FUNDING', '80000.00', 'RECORDED')]
  await expect(main.getByRole('heading', { name: /Čeká se na platbu odběratele|Waiting for the buyer/ })).toBeVisible({ timeout: 15_000 })
  await main.getByRole('button', { name: /Přiřadit platbu|Match a payment/ }).click()
  const drawer = page.getByRole('dialog')
  await expect(drawer.getByText('VS 20260042')).toBeVisible()
  await shot(page, 'match-payment')
  await drawer.getByRole('button', { name: /^(Přiřadit|Match) / }).click()
  expect(service.posts, 'the first click only asks').toHaveLength(1)
  await expect(drawer.getByText(/Pekárna U Mlýna.*12345678.*70.000,00|Pekárna U Mlýna.*12345678.*70,000\.00/)).toBeVisible()
  await expect(drawer.getByRole('button', { name: /^(Ne|No)$/ })).toBeFocused()
  await drawer.getByRole('button', { name: /Ano, přiřadit|Yes, match/ }).click()
  await expect(drawer).toHaveCount(0)
  await expect(main.getByRole('heading', { name: /Účtuje se, nic nedělejte|Booking in progress/ })).toBeVisible()
  expect(service.posts.map(item => item.path)).toEqual(['/accounting-operations/op-FUNDING/retry', '/receipts/receipt-1/allocations'])
  expect(service.posts[1].body).toEqual({ receivableId: ID, expectedAmount: '30000.00' })
})

test('a viewer sees everything and can change nothing', async ({ page, context, baseURL }) => {
  await signIn(context, baseURL!, ['ROLE_VIEWER'])
  await mockService(page)
  await page.goto('/factoring')
  const main = page.locator('main')
  await expect(main.getByRole('link', { name: 'FV-2026-0042' })).toBeVisible({ timeout: 20_000 })
  await expect(main.getByRole('button', { name: /Nová faktura|New invoice/ })).toHaveCount(0)
  await main.getByRole('tab', { name: /Platby|Payments/ }).click()
  await expect(main.getByText('VS 20260042')).toBeVisible()
  await expect(main.getByRole('button', { name: /Zaznamenat platbu|Record a payment|Přiřadit|Match/ })).toHaveCount(0)
  await page.goto(`/factoring/invoices/${ID}`)
  await expect(main.getByText(/Tento krok dělá: operátor|Done by: an operator/)).toBeVisible({ timeout: 20_000 })
  await expect(main.getByText(/Dodavatel vystavil dobropis|issued a credit note/)).toHaveCount(0)
})

test('unknown limits are said, never shown as zero, and hold the advance back', async ({ page, context, baseURL }) => {
  await signIn(context, baseURL!, ['ROLE_OPERATOR'])
  const service = await mockService(page, { status: 'APPROVED', verifiedBy: 'eva.operator', approvedBy: 'petr.riziko' })
  service.limitsKnown = false
  await page.goto(`/factoring/invoices/${ID}`)
  const main = page.locator('main')
  await expect(main.getByText(/Volné limity se nepodařilo zjistit|free limits could not be found out/)).toBeVisible({ timeout: 20_000 })
  await expect(main.getByRole('button', { name: /Zaúčtovat zálohu|Book the advance/ })).toHaveCount(0)
  await expect(main.getByText(/nepodařilo se zjistit$|^could not be found out/)).toBeVisible()
  await shot(page, 'limits-unknown')
  service.limitsKnown = true
  await main.getByRole('button', { name: /Načíst znovu|Load again/ }).click()
  await expect(main.getByRole('button', { name: /Zaúčtovat zálohu|Book the advance/ })).toBeVisible()
})

test('recording a payment asks first, and clearing the filter clears all of it', async ({ page, context, baseURL }) => {
  await signIn(context, baseURL!, ['ROLE_OPERATOR'])
  const service = await mockService(page)
  await page.goto('/factoring?view=overdue&search=novak')
  const main = page.locator('main')
  await main.getByRole('button', { name: /Zrušit filtr|Clear filter/ }).click({ timeout: 20_000 })
  await expect(page).toHaveURL(/\/factoring$/)
  await expect.poll(() => service.queries.at(-1)).not.toContain('search')

  await main.getByRole('tab', { name: /Platby|Payments/ }).click()
  await main.getByRole('textbox', { name: /Hledat platbu|Find a payment/ }).fill('VS 2026')
  await expect.poll(() => service.queries.at(-1)).toContain('search=VS+2026')
  await main.getByRole('button', { name: /Zaznamenat platbu|Record a payment/ }).click()
  const drawer = page.getByRole('dialog')
  await drawer.getByRole('textbox').first().fill('VS 99')
  await drawer.getByRole('textbox').nth(1).fill('1 500,50')
  await drawer.getByRole('button', { name: /Zaznamenat platbu|Record the payment/ }).click()
  expect(service.posts, 'nothing is sent before the confirmation').toEqual([])
  await drawer.getByRole('button', { name: /Ano, zaznamenat|Yes, record it/ }).click()
  await expect(drawer).toHaveCount(0)
  expect(service.posts[0]).toMatchObject({ path: '/receipts', body: { externalId: 'VS 99', amount: '1500.50' } })
})

test('a credit note is asked about and then booked', async ({ page, context, baseURL }) => {
  await signIn(context, baseURL!, ['ROLE_OPERATOR'])
  const service = await mockService(page, { status: 'FUNDED', fundedAmount: '80000.00' }, [operation('FUNDING', '80000.00', 'RECORDED')])
  await page.goto(`/factoring/invoices/${ID}`)
  const main = page.locator('main')
  await main.getByText(/Dodavatel vystavil dobropis|issued a credit note/).click({ timeout: 20_000 })
  await main.getByRole('textbox').fill('1000')
  await main.getByRole('button', { name: /Pokračovat|Continue/ }).click()
  expect(service.posts).toEqual([])
  await main.getByRole('button', { name: /Ano, zaúčtovat|Yes, book it/ }).click()
  await expect(main.getByRole('heading', { name: /Účtuje se, nic nedělejte|Booking in progress/ })).toBeVisible()
  expect(service.posts[0]).toMatchObject({ path: `/receivables/${ID}/credit-notes`, body: { amount: '1000.00' } })
})

test('the workbench fits a narrow screen', async ({ page, context, baseURL }) => {
  await signIn(context, baseURL!, ['ROLE_OPERATOR'])
  await mockService(page)
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/factoring')
  await expect(page.locator('main').getByRole('link', { name: 'FV-2026-0042' })).toBeVisible({ timeout: 20_000 })
  await shot(page, 'mobile')
  // The shell clips what overflows, so the document width alone would always look fine.
  const tooWide = await page.locator('main section, main [role="tabpanel"], main [role="note"]').evaluateAll(nodes =>
    nodes.filter(node => node.getBoundingClientRect().right > window.innerWidth + 1).map(node => node.className))
  expect(tooWide).toEqual([])
})
