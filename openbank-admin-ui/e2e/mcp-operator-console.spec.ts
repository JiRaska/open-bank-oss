// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4 — the customer MCP channel operator console in a real browser. The browser's calls to
// the operator BFF are intercepted and recorded, so the test watches the wire: the kill switch is
// one call carrying only a reason code, a bulk revoke is only a PROPOSAL with an idempotency key,
// and the History tab states that warehouse data is not available yet. The BFF handler itself is
// covered by src/test/delegations-mcp-operator-route.test.ts.

import { test, expect } from './helpers/test'
import { signInAsOperator } from './helpers/auth'

const CLIENT = {
  clientId: 'mcp-client-a',
  activeConnections: 2,
  activeGrants: 4,
  connectedParties: 2,
  revokedLast30Days: 0,
  lastConnectedAt: '2026-12-01T10:00:00Z',
  suspensionState: 'ACTIVE',
  suspensionRevision: null,
  suspensionReasonCode: null,
  suspendedAt: null,
}

test.describe('customer MCP operator console', () => {
  test.beforeEach(async ({ context, baseURL }) => {
    await signInAsOperator(context, baseURL!)
  })

  test('kill switch, bulk-revoke proposal and the honest history state', async ({ page }) => {
    const writes: { url: string; body: unknown; requestId: string | null }[] = []
    await page.route('**/api/delegations/mcp-channel', route => route.fulfill({ json: { state: 'unavailable' } }))
    // The warehouse reports must not depend on live state: answer them as unregistered.
    await page.route('**/api/reporting/**', route => route.fulfill({ status: 404, json: { available: false, rows: [] } }))
    await page.route('**/api/delegations/mcp-channel/operator/**', async route => {
      const req = route.request()
      if (req.method() === 'POST') {
        writes.push({ url: req.url(), body: req.postDataJSON(), requestId: req.headers()['x-request-id'] ?? null })
        return route.fulfill({ status: req.url().includes('requests') ? 202 : 200, json: { state: 'ok' } })
      }
      if (req.url().includes('/clients')) return route.fulfill({ json: { clients: [CLIENT] } })
      return route.fulfill({ json: [] })
    })

    await page.goto('/delegations/mcp-channel')
    await expect(page.getByTestId('mcp-clients')).toContainText('mcp-client-a')

    await page.getByRole('button', { name: /Kill switch|Nouzově pozastavit/ }).click()
    await page.getByRole('combobox').selectOption('SUSPECTED_ABUSE')
    await page.getByRole('button', { name: /^(Confirm|Potvrdit)$/ }).click()
    await expect.poll(() => writes.length).toBe(1)
    expect(writes[0].url).toMatch(/operator\/clients\/mcp-client-a\/suspend$/)
    expect(writes[0].body).toEqual({ reasonCode: 'SUSPECTED_ABUSE' })

    await page.getByRole('button', { name: /Propose bulk revoke|Navrhnout hromadné odvolání/ }).click()
    await page.getByRole('combobox').selectOption('CLIENT_COMPROMISED')
    await page.getByRole('button', { name: /^(Confirm|Potvrdit)$/ }).click()
    await expect.poll(() => writes.length).toBe(2)
    expect(writes[1].url).toMatch(/bulk-revoke-requests$/)
    expect(writes[1].requestId).toBeTruthy()
    await expect(page.getByTestId('mcp-clients-message')).toContainText(/another operator|jiného operátora/)

    await page.getByRole('tab', { name: /History|Historie/ }).click()
    await expect(page.getByTestId('mcp-history-unavailable')).toBeVisible()
  })
})
