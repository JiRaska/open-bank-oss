// SPDX-License-Identifier: Apache-2.0
import { test, expect } from './helpers/test'
import { signInAsOperator } from './helpers/auth'

test('embedded tools prepare a queue with explicit handoff under the signed-in operator', async ({ context, page, baseURL }) => {
  if (!process.env.CI) test.setTimeout(480_000)
  await signInAsOperator(context, baseURL!)
  const enabled = process.env.OBO_MCP_ENABLED === 'true'
  const response = await context.request.post('/api/agent/admin-mcp', {
    headers: { Origin: new URL(baseURL!).origin, 'Sec-Fetch-Site': 'same-origin' },
    data: { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'admin.aml.queue', arguments: { status: 'OPEN' } } },
  })
  expect(response.status()).toBe(enabled ? 200 : 404)
  if (!enabled) return
  const prepared = await response.json()
  expect(prepared.result.structuredContent.href).toBe('/aml?status=OPEN')
  // The dev server compiles a destination when it is first visited. Warm the page
  // under the same operator so this delay stays outside the handoff assertion.
  if (!process.env.CI) {
    const queue = await context.request.get('/aml', { timeout: 120000 })
    expect(queue.status()).toBe(200)
  }
  await page.goto('/system/agent', { waitUntil: 'domcontentloaded' })
  const panel = page.locator('section:has(select option[value="admin.aml.queue"])').last()
  const operation = panel.getByRole('combobox').first()
  await operation.selectOption('admin.aml.queue')
  await panel.locator('[name="status"]').selectOption('OPEN')
  await panel.locator('[name="unassigned"]').check()
  const pending = page.waitForResponse(r => r.url().endsWith('/api/agent/admin-mcp') && r.request().method() === 'POST')
  await panel.locator('button[type="submit"]').click()
  const result = await pending
  expect(result.status()).toBe(200)
  expect((await result.json()).result.structuredContent.href).toBe('/aml?status=OPEN&unassigned=true')
  // Check the UI after the response body has reached the page. A response
  // event alone only guarantees the headers have arrived.
  await result.finished()
  const link = panel.getByRole('link')
  const target = '/aml?status=OPEN&unassigned=true'
  await expect(link).toHaveAttribute('href', target, { timeout: process.env.CI ? 15000 : 90000 })
  await expect(page).toHaveURL(/\/system\/agent$/)
  await link.click()
  await expect(page).toHaveURL(new URL(target, baseURL!).href, { timeout: process.env.CI ? 15000 : 90000 })
  const applied = page.getByRole('status').filter({ hasText: 'OPEN' })
  await expect(applied.locator('a[href="/aml"]')).toBeVisible({ timeout: process.env.CI ? 15000 : 90000 })
  await applied.locator('a[href="/aml"]').click()
  await expect(page).toHaveURL(new URL('/aml', baseURL!).href)
  await expect(applied).toHaveCount(0)
})
