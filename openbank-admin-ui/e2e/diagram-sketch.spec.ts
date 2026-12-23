// SPDX-License-Identifier: Apache-2.0
import { expect, test } from '@playwright/test'
import { signInAsOperator } from './helpers/auth'

test.beforeEach(async ({ context, baseURL }) => {
  await signInAsOperator(context, baseURL!)
})

test('opens a documented Mermaid diagram as an editable sketch without leaving our origin', async ({ page, baseURL }) => {
  // Excalidraw always lists esm.sh as a second font source. The CSP must block it, so what
  // counts is that nothing foreign ever answers and that our own copies do.
  const external: string[] = []
  const violations: string[] = []
  const fonts: number[] = []
  page.on('response', response => {
    const url = new URL(response.url())
    if (url.protocol.startsWith('http') && url.origin !== baseURL) external.push(response.url())
    if (response.url().includes('/excalidraw/fonts/')) fonts.push(response.status())
  })
  page.on('console', message => {
    if (/Content Security Policy/i.test(message.text()) && !message.text().includes("font 'https://esm.sh/")) violations.push(message.text())
  })

  // Crash telemetry has its own origin and is not what this test is about.
  await page.route(/glitchtip/, route => route.abort())
  await page.goto('/docs/adr/0162-document-management-templating-and-e-signature-architecture')
  const open = page.getByRole('button', { name: 'Open as sketch' }).first()
  await open.click()

  const dialog = page.getByRole('dialog', { name: 'Diagram sketch' })
  await expect(dialog.locator('canvas.interactive')).toBeVisible({ timeout: 20_000 })
  await expect(dialog).toHaveAttribute('aria-busy', 'false', { timeout: 20_000 })
  await expect.poll(() => fonts.length).toBeGreaterThan(0)
  expect(fonts.every(status => status === 200)).toBe(true)
  await page.screenshot({ path: test.info().outputPath('sketch.png') })

  // The shape library links to an external catalogue. Attached but hidden: if a new Excalidraw
  // version renames the class, this fails instead of quietly showing the button again.
  await expect(dialog.locator('.default-sidebar-trigger')).toBeAttached()
  await expect(dialog.locator('.default-sidebar-trigger')).toBeHidden()

  // Draw a rectangle, so closing has something to discard.
  const canvas = (await dialog.locator('canvas.interactive').boundingBox())!
  await dialog.locator('[data-testid="toolbar-rectangle"]').click({ force: true })
  await page.mouse.move(canvas.x + 300, canvas.y + 300)
  await page.mouse.down()
  await page.mouse.move(canvas.x + 420, canvas.y + 380, { steps: 5 })
  await page.mouse.up()

  // The editor's own modal must open above our overlay, and the agent dock must stay below it.
  await dialog.getByTestId('main-menu-trigger').click()
  await page.getByTestId('image-export-button').click()
  const exportModal = page.locator('.excalidraw-modal-container .Modal__content')
  await expect(exportModal).toBeVisible()
  await exportModal.click({ trial: true })
  await page.screenshot({ path: test.info().outputPath('export.png') })
  await page.keyboard.press('Escape')
  await dialog.locator('.help-icon').click({ trial: true })

  const prompts: string[] = []
  page.once('dialog', prompt => { prompts.push(prompt.message()); void prompt.accept() })
  await dialog.getByRole('button', { name: 'Close', exact: true }).click()
  await expect(dialog).toBeHidden()
  expect(prompts).toHaveLength(1)
  await expect(open).toBeFocused()

  expect(violations).toEqual([])
  expect(external).toEqual([])
})
