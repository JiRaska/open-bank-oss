// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4: unknown must never render as a healthy-looking "none" / 0.

import { describe, expect, it, vi } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { McpChannelHealth } from '@/components/delegations/McpChannelHealth'
import McpChannelPage from '@/app/delegations/mcp-channel/page'

vi.mock('@/lib/auth/useAuth', () => ({
  useAuth: () => ({ hasPermission: (permission: string) => permission === 'docs:view' }),
}))

const BASE = {
  state: 'ok' as const,
  window: '1h',
  customerCalls: null,
  syntheticCalls: null,
  agentCalls: 3,
  successfulBalanceReads: null,
  successfulDraftRequests: null,
  unavailableMetrics: [],
  rejectsByLayer: null,
  activeGrants: null,
  connectedClients: null,
}

function renderCs(firingAlerts: string[] | null) {
  return render(
    <LanguageProvider>
      <McpChannelHealth data={{ ...BASE, firingAlerts }} />
    </LanguageProvider>,
  )
}

describe('McpChannelHealth', () => {
  it('a failed alerts query renders as unavailable, not as "none"', () => {
    renderCs(null)
    expect(screen.getByTestId('mcp-alerts-unmeasured')).toBeTruthy()
    expect(screen.queryByText(/^(Žádné|None)\.$/)).toBeNull()
  })

  it('an empty alert list renders as none', () => {
    renderCs([])
    expect(screen.getByText(/^(Žádné|None)\.$/)).toBeTruthy()
    expect(screen.queryByTestId('mcp-alerts-unmeasured')).toBeNull()
  })

  it('distinguishes failed measurements, absent samples and a measured zero', () => {
    render(
      <LanguageProvider>
        <McpChannelHealth data={{
          ...BASE,
          firingAlerts: [],
          successfulDraftRequests: 0,
          activeGrants: 0,
          unavailableMetrics: ['customerCalls', 'rejectsByLayer', 'connectedClients'],
        }} />
      </LanguageProvider>,
    )
    const getTile = (label: RegExp) => screen.getAllByTestId('mcp-tile').find(node => label.test(node.textContent ?? ''))!
    expect(within(getTile(/Zákaznická volání|Customer tool calls/)).getByText(/nedostupné|unavailable/)).toBeTruthy()
    expect(within(getTile(/Úspěšná načtení zůstatku|Successful balance reads/)).getByText(/neměřeno|not measured/)).toBeTruthy()
    expect(within(getTile(/Úspěšná volání pro návrh platby|Successful payment draft requests/)).getByText('0')).toBeTruthy()
    expect(within(getTile(/Aktivní přístupy|Active grants/)).getByText('0')).toBeTruthy()
    expect(within(getTile(/Připojené klientské aplikace|Connected client apps/)).getByText(/nedostupné|unavailable/)).toBeTruthy()
    expect(screen.getByText(/Měření odmítnutí je nedostupné|Refusal measurements are unavailable/)).toBeTruthy()
  })

  it('absent counters render as not measured, never 0', () => {
    renderCs([])
    expect(screen.getAllByText(/neměřeno|not measured/).length).toBeGreaterThanOrEqual(3)
    expect(screen.getByTestId('mcp-rejects-unmeasured')).toBeTruthy()
  })
})


describe('McpChannelPage', () => {
  it('keeps the connection and payment approval guidance visible when metrics are unavailable', async () => {
    const fetch = vi.spyOn(globalThis, 'fetch').mockResolvedValue(Response.json({ state: 'unavailable' }))
    try {
      render(<LanguageProvider><McpChannelPage /></LanguageProvider>)
      expect(await screen.findByText(/Prometheus/)).toBeTruthy()
      expect(screen.getByText(/Připojení asistenta|Connect an assistant/)).toBeTruthy()
      expect(screen.getByText(/Čtení zůstatku|Read balances/)).toBeTruthy()
      expect(screen.getByText(/Samotnou platbu klient schvaluje zvlášť|separately approves the payment/)).toBeTruthy()
      expect(screen.getByRole('link', { name: /Jak klientský MCP funguje|How customer MCP works/ }))
        .toHaveAttribute('href', '/docs/mcp-channel')
    } finally {
      fetch.mockRestore()
    }
  })
})
