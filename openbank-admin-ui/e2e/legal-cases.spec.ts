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

// ADR-0397 S6 screens: the approve control is hidden from the reply's maker, and restricted
// cases never render for a reader without legal:restricted.
const REPLY = '3f6f8d9a-2b7c-4e1a-9c5d-8a1f2b3c4d60'
const reply = {
  replyId: REPLY, receiptId: ID, version: 1, status: 'DRAFT', legalBasis: 'COURT_EXECUTOR', disclosedFields: ['ACCOUNT_EXISTENCE'],
  restricted: false, recipientBox: 'abc1234', recipientSource: 'INBOUND_SENDER', annotation: 'Synthetic reply', toHands: null,
  recipientRefNumber: null, senderRefNumber: null, contentSha256: 'a'.repeat(64), dueDate: '2026-12-20', dueSource: 'REQUEST',
  makerSubject: 'someone-else', approverSubject: null, createdAt: '2026-12-01T08:00:00Z', approvedAt: null, isdsMessageId: null,
  sentAt: null, deliveryBasis: null, deliveryTime: null, acceptanceTime: null, attachments: [],
}

test('an approver sees the digest and version on the approve control', async ({ page, baseURL }) => {
  await signInWithRoles(page.context(), baseURL!, ['ROLE_LEGAL_APPROVER'])
  await page.route('**/api/legal-process/replies?offset=0', route => route.fulfill({ json: { items: [reply], hasMore: false } }))
  await page.route(`**/api/legal-process/replies/${REPLY}`, route => route.fulfill({ json: reply }))
  await page.goto('/legal-process/replies')
  await page.getByRole('button', { name: 'Synthetic reply' }).click()
  await expect(page.getByRole('button', { name: /(Schválit verzi|Approve version) 1 \(aaaaaaaaaaaa/ })).toBeVisible()
})

test('an officer never sees a restricted case', async ({ page, baseURL }) => {
  await signInWithRoles(page.context(), baseURL!, ['ROLE_LEGAL_OFFICER'])
  const c = { caseId: ID, reference: 'Open case', restricted: false, revision: 1, assignee: null, createdAt: '2026-12-01T08:00:00Z', instruments: [] }
  await page.route('**/api/legal-process/cases?offset=0', route => route.fulfill({ json: {
    items: [c, { ...c, caseId: other.receiptId, reference: 'Restricted case', restricted: true }], hasMore: false } }))
  await page.goto('/legal-process/cases')
  await expect(page.getByRole('button', { name: 'Open case' })).toBeVisible()
  await expect(page.getByText('Restricted case')).toHaveCount(0)
})

test('mailbox polling history recovers after an upstream failure', async ({ page, baseURL }) => {
  await signInWithRoles(page.context(), baseURL!, ['ROLE_LEGAL_INTAKE'])
  await page.route('**/api/legal-inbox/isds-runs', route => route.fulfill({ status: 503, json: {} }), { times: 1 })
  await page.goto('/legal-process/connectors')
  await expect(page.getByText(/Could not load polling history|Historii se nepodařilo načíst/i)).toBeVisible()

  await page.route('**/api/legal-inbox/isds-runs', route => route.fulfill({
    json: [{
      mailbox: 'synthetic-mailbox',
      runKind: 'POLL',
      windowFrom: '2026-12-01T08:00:00Z',
      windowThrough: '2026-12-01T08:05:00Z',
      startedAt: '2026-12-01T08:05:01Z',
      discoveredAt: '2026-12-01T08:05:02Z',
      status: 'COMPLETE',
      failureKind: null,
      discoveredCount: 2,
      importedCount: 2,
      pendingCount: 0,
    }],
  }))
  await page.getByRole('button', { name: /Refresh history|Obnovit historii/ }).click()
  await expect(page.getByRole('cell', { name: /^synthetic-mailbox(?: |$)/ })).toBeVisible()
  await expect(page.getByText(/Could not load polling history|Historii se nepodařilo načíst/i)).toHaveCount(0)
})

test('an officer assigns a case at its current revision and sees the saved assignee', async ({ page, baseURL }) => {
  await signInWithRoles(page.context(), baseURL!, ['ROLE_LEGAL_OFFICER'])
  let legalCase = {
    caseId: ID, reference: 'Synthetic case', restricted: false, revision: 1,
    assignee: null as string | null, createdAt: '2026-12-01T08:00:00Z', instruments: [],
  }
  await page.route('**/api/legal-process/cases?offset=0', route => route.fulfill({
    json: { items: [legalCase], hasMore: false },
  }))
  await page.route(`**/api/legal-process/cases/${ID}/timeline`, route => route.fulfill({
    json: { case: legalCase, caseRevisions: [], instrumentRevisions: [], audit: [] },
  }))
  await page.route(`**/api/legal-process/cases/${ID}/assignment`, route => {
    expect(route.request().method()).toBe('POST')
    expect(route.request().postDataJSON()).toEqual({ expectedRevision: 1, assignee: 'synthetic-officer' })
    legalCase = { ...legalCase, revision: 2, assignee: 'synthetic-officer' }
    return route.fulfill({ json: legalCase })
  })
  await page.goto('/legal-process/cases')
  await page.getByRole('button', { name: 'Synthetic case' }).click()
  const assignment = page.getByRole('form', { name: /Přidělení případu|Case assignment/ })
  await assignment.getByLabel(/Řešitel|Assignee/).fill('synthetic-officer')
  await assignment.getByRole('button', { name: /Přidělit|Assign/ }).click()
  await expect(page.getByText(/Přidělení uloženo|Assignment saved/)).toBeVisible()
  await page.getByRole('button', { name: /Zavřít detail|Close details/ }).click()
  await expect(page.getByRole('cell', { name: 'synthetic-officer', exact: true })).toBeVisible()
})

test('a supervisor requeues a failed reply with a reason and the current version', async ({ page, baseURL }) => {
  await signInWithRoles(page.context(), baseURL!, ['ROLE_LEGAL_SUPERVISOR'])
  let current = { ...reply, status: 'SEND_FAILED' }
  await page.route('**/api/legal-process/replies?offset=0', route => route.fulfill({
    json: { items: [current], hasMore: false },
  }))
  await page.route(`**/api/legal-process/replies/${REPLY}`, route => route.fulfill({ json: current }))
  await page.route(`**/api/legal-process/replies/${REPLY}/requeue`, route => {
    expect(route.request().method()).toBe('POST')
    expect(route.request().postDataJSON()).toEqual({ expectedVersion: 1, reason: 'Retry verified with the mailbox operator' })
    current = { ...current, status: 'APPROVED', version: 2 }
    return route.fulfill({ json: current })
  })
  await page.goto('/legal-process/replies')
  await page.getByRole('button', { name: 'Synthetic reply' }).click()
  const retry = page.getByRole('button', { name: /Queue another send attempt|Zařadit k opakovanému odeslání/ })
  await expect(retry).toBeDisabled()
  await page.getByLabel(/Reason for retrying the send|Důvod opakovaného odeslání/).fill('Retry verified with the mailbox operator')
  await retry.click()
  await expect(page.getByText(/Reply queued for another send attempt|Odpověď znovu zařazena k odeslání/)).toBeVisible()
  await expect(retry).toHaveCount(0)
})

test('an officer creates and revises a case with evidence from the legal inbox', async ({ page, baseURL }) => {
  await signInWithRoles(page.context(), baseURL!, ['ROLE_LEGAL_OFFICER'])
  const reference = 'ENF-2026-001'
  const issuedAt = '2026-12-01T08:00:00Z'
  const servedAt = '2026-12-01T08:30:00Z'
  const knownAt = '2026-12-01T09:00:00Z'
  const firstInstrument = {
    kind: 'ENFORCEMENT', jurisdiction: 'CZ', subjectPartyId: ID, issuedAt, servedAt,
    publishedAt: null, triggerAt: servedAt, knownAt, authorityReference: 'TEST-AUTHORITY-1',
    packRevision: 'test-pack-1', reviewData: { 'Synthetic note': 'Reviewed in the test fixture' },
  }
  const caseInstrumentId = 'c6303855-dcf6-4d46-b013-32a83725704b'
  const firstRevision = {
    caseId: ID, instrumentId: caseInstrumentId, revision: 1, digest: 'c'.repeat(64), actorSubject: 'test-operator',
    recordedAt: knownAt, verification: { status: 'REVIEW_REQUIRED' },
    snapshot: { ...firstInstrument, evidenceReference: 'synthetic-evidence', evidenceDigest: 'a'.repeat(64) },
  }
  const created = {
    caseId: ID, reference, restricted: false, revision: 1, assignee: null, createdAt: knownAt, instruments: [firstRevision],
  }
  let current = created
  let caseCreated = false
  await page.route('**/api/legal-inbox?offset=0', route => route.fulfill({
    json: { items: [row, other], hasMore: false },
  }))
  await page.route('**/api/legal-process/cases?offset=0', route => route.fulfill({
    json: { items: caseCreated ? [current] : [], hasMore: false },
  }))
  await page.route('**/api/legal-process/cases', route => {
    expect(route.request().method()).toBe('POST')
    expect(route.request().postDataJSON()).toEqual({
      reference, restricted: false, instrument: { ...firstInstrument, evidenceReceiptId: ID },
    })
    caseCreated = true
    return route.fulfill({ status: 201, json: created })
  })
  await page.route(`**/api/legal-process/cases/${ID}/instruments/${caseInstrumentId}/revisions`, route => {
    expect(route.request().method()).toBe('POST')
    expect(route.request().postDataJSON()).toEqual({
      expectedRevision: 1, instrument: { ...firstInstrument, evidenceReceiptId: other.receiptId },
    })
    const revised = {
      ...firstRevision, revision: 2,
      snapshot: { ...firstInstrument, evidenceReference: 'synthetic-second-evidence', evidenceDigest: 'b'.repeat(64) },
    }
    current = { ...created, instruments: [revised] }
    return route.fulfill({ json: revised })
  })
  await page.route(`**/api/legal-process/cases/${ID}/timeline`, route => route.fulfill({
    json: { case: current, caseRevisions: [], instrumentRevisions: current.instruments, audit: [] },
  }))
  await page.goto('/legal-process/cases')
  await page.getByRole('button', { name: /Nový případ|New case/ }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByLabel(/Spisová značka|Case reference/).fill(reference)
  await dialog.getByLabel(/Kód jurisdikce|Jurisdiction code/).fill('CZ')
  await dialog.getByLabel(/UUID dotčené osoby|Subject party UUID/).fill(ID)
  await dialog.getByLabel(/Vydáno|Issued at/).fill(issuedAt)
  await dialog.getByLabel(/Doručeno|Served at/).fill(servedAt)
  await dialog.getByLabel(/Rozhodný okamžik|Trigger time/).fill(servedAt)
  await dialog.getByLabel(/Zjištěno bankou|Known to the bank at/).fill(knownAt)
  await dialog.getByLabel(/Reference orgánu|Authority reference/).fill(firstInstrument.authorityReference)
  await dialog.getByLabel(/Doručená zpráva ISDS|Incoming ISDS message/).selectOption(ID)
  await expect(dialog.getByText(/Vybraná zpráva ISDS|Selected ISDS message/)).toContainText(row.deliveryId)
  await dialog.getByLabel(/Revize právního balíčku|Legal pack revision/).fill(firstInstrument.packRevision)
  await dialog.getByLabel(/Název údaje|Field name/).fill('Synthetic note')
  await dialog.getByLabel(/Hodnota údaje|Field value/).fill('Reviewed in the test fixture')
  await dialog.getByRole('button', { name: /Založit případ|Create case/ }).click()
  await expect(page.getByText(/Případ založen|Case created/)).toBeVisible()
  await dialog.getByRole('button', { name: /Přidat revizi instrumentu|Add instrument revision/ }).click()
  await expect(dialog.getByLabel(/^(Reference důkazu|Evidence reference)$/)).toHaveValue('synthetic-evidence')
  await dialog.getByRole('radio', { name: /Právní schránka|Legal inbox/ }).check()
  await dialog.getByLabel(/Doručená zpráva ISDS|Incoming ISDS message/).selectOption(other.receiptId)
  await dialog.getByRole('button', { name: /Uložit revizi|Save revision/ }).click()
  await expect(dialog.getByText(/Revize instrumentu uložena|Instrument revision saved/)).toBeVisible()
  await page.getByRole('button', { name: /Zavřít detail|Close details/ }).click()
  await expect(page.getByRole('button', { name: reference, exact: true })).toBeVisible()
})
