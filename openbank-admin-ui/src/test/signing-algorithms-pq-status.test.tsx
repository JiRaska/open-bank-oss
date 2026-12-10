// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { SigningAlgorithms } from '@/components/security/SigningAlgorithms'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { summarize, type AlgorithmsReport, type InventoryEntry } from '@/lib/security/keys/algorithms'

const row = (o: Partial<InventoryEntry>): InventoryEntry => ({
  id: 'x', kind: 'verifier-pin', realm: null, subject: 's', algorithm: 'ES256', implicit: false, signer: 'unknown',
  exposure: 'internal', file: 'f', family: 'EC', exception: null, pqStatus: 'pending-issuer', pq: null, ...o,
})

const entries: InventoryEntry[] = [
  row({ id: 'tok', subject: 'token-row' }),
  row({
    id: 'code', kind: 'code-signer', subject: 'svc: Signer.kt', algorithm: 'ECDSA', pqStatus: 'classical-exception',
    pq: { counterparty: 'Apple (APNs)', reviewDate: '2027-06-30', reason: 'APNs tokens must be ES256.', owner: 'o', issue: '#1' },
  }),
  row({ id: 'pending', kind: 'code-signer', subject: 'svc: ReceiptSigning.kt', algorithm: 'ECDSA', pqStatus: 'pending-dual' }),
  row({ id: 'bad', kind: 'code-signer', subject: 'svc: New.kt', algorithm: 'RSA', family: 'RSA', pqStatus: null }),
]

const report: AlgorithmsReport = {
  measuredAt: '2026-12-10T00:00:00Z', summary: summarize(entries), entries, jwks: [], inventoryAvailable: true,
}

afterEach(() => { cleanup(); vi.unstubAllGlobals() })

describe('SigningAlgorithms post-quantum status (ADR-0403)', () => {
  it('shows pending-dual and classical statuses with their details, and flags an unclassified signer', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify(report))))
    render(<LanguageProvider initialLanguage="en"><SigningAlgorithms /></LanguageProvider>)
    const code = await screen.findByTestId('code-signers')
    await waitFor(() => expect(screen.getAllByTestId('pq-status').length).toBe(4))
    expect(within(code).getByText('Apple (APNs)', { exact: false })).toBeTruthy()
    expect(within(code).getByText('2027-06-30')).toBeTruthy()
    expect(within(code).getByText('pending dual')).toBeTruthy()
    expect(within(code).getByText('UNCLASSIFIED')).toBeTruthy()
    expect(screen.getByTestId('pq-summary').textContent).toContain('1 pending dual')
    expect(screen.getByTestId('pq-summary').textContent).toContain('1 classical exceptions')
    expect(screen.getByText(/1 rows without a status/)).toBeTruthy()
  })
})
