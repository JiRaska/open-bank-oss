// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { expect, test } from './helpers/test'
import { signInWithRoles } from './helpers/auth'

// Legal cases area (#16324). The service is mocked at the BFF boundary the browser calls; what is
// pinned here is the console's own gate: a non-legal role never reaches the page or the API, and
// only intake sees the assignment control even when the service offers it.

const ID = '3f6f8d9a-2b7c-4e1a-9c5d-8a1f2b3c4d5e'
const row = { receiptId: ID, deliveryId: '910231', recordedAt: '2026-12-01T08:00:00Z', revision: 0, team: null, extractionStatus: 'DRAFT' }
const other = { ...row, receiptId: '3f6f8d9a-2b7c-4e1a-9c5d-8a1f2b3c4d5f', deliveryId: '910232', team: 'ENFORCEMENT_CZ' }

async function mockInbox(page: import('@playwright/test').Page) {
  await page.route('**/api/legal-inbox?offset=0', route => route.fulfill({ json: { items: [row, other], hasMore: false } }))
  await page.route(`**/api/legal-inbox/${ID}`, route => route.fulfill({ json: {
    receipt: row, draft: { status: 'DRAFT', subject: 'Synthetic subject', senderReference: null, attachmentCount: 1 },
    canReadEvidence: true, canAssign: true,
  } }))
}

test('a non-legal role is refused the page and the API', async ({ page, baseURL }) => {
  await signInWithRoles(page.context(), baseURL!, ['ROLE_OPERATOR', 'ROLE_COMPLIANCE'])
  await page.goto('/legal-process/inbox')
  await expect(page).toHaveURL(/\/auth\/forbidden/)
  const api = await page.request.get('/api/legal-inbox')
  expect(api.status()).toBe(403)
})

test('an officer reads the queue, filters it, and gets no assignment control', async ({ page, baseURL }) => {
  await signInWithRoles(page.context(), baseURL!, ['ROLE_LEGAL_OFFICER'])
  await mockInbox(page)
  await page.goto('/legal-process/inbox')
  await expect(page.getByRole('button', { name: '910232', exact: true })).toBeVisible()
  await page.getByRole('combobox', { name: /Tým|Team/ }).selectOption('ENFORCEMENT_CZ')
  await expect(page.getByRole('button', { name: '910231', exact: true })).toHaveCount(0)
  await page.getByRole('combobox', { name: /Tým|Team/ }).selectOption('')
  await page.getByRole('button', { name: '910231', exact: true }).click()
  await expect(page.getByText('Synthetic subject')).toBeVisible()
  await expect(page.getByRole('combobox', { name: /Přidělit týmu|Assign to team/ })).toHaveCount(0)
})

test('intake sees the assignment control', async ({ page, baseURL }) => {
  await signInWithRoles(page.context(), baseURL!, ['ROLE_LEGAL_INTAKE'])
  await mockInbox(page)
  await page.goto('/legal-process/inbox')
  await page.getByRole('button', { name: '910231', exact: true }).click()
  await expect(page.getByRole('combobox', { name: /Přidělit týmu|Assign to team/ })).toBeVisible()
})
