// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4: aggregate bank-side observations, preserving absence and query failure.

'use client'

import { useLanguage } from '@/lib/i18n/LanguageContext'

export type McpChannelPayload =
  | { state: 'unavailable' }
  | {
      state: 'ok'
      window: string
      customerCalls: number | null
      syntheticCalls: number | null
      agentCalls: number | null
      successfulBalanceReads: number | null
      successfulDraftRequests: number | null
      unavailableMetrics: string[]
      rejectsByLayer: Record<string, number> | null
      firingAlerts: string[] | null
      activeGrants: number | null
      connectedClients: number | null
    }

export function isMcpChannelPayload(v: unknown): v is McpChannelPayload {
  if (!v || typeof v !== 'object') return false
  const s = (v as { state?: unknown }).state
  return s === 'ok' || s === 'unavailable'
}

function Tile({ label, value, unavailable, hint }: {
  label: string
  value: number | null | undefined
  unavailable?: boolean
  hint?: string
}) {
  const { t } = useLanguage()
  return (
    <div className="card p-4" data-testid="mcp-tile">
      <div className="text-xs text-muted-foreground">{label}</div>
      <div className="text-2xl font-semibold">
        {value == null ? (
          <span className="text-base text-muted-foreground">
            {unavailable ? t('nedostupné', 'unavailable') : t('neměřeno', 'not measured')}
          </span>
        ) : value}
      </div>
      {hint && <div className="text-xs text-muted-foreground mt-1">{hint}</div>}
    </div>
  )
}

export function McpChannelHealth({ data }: { data: Extract<McpChannelPayload, { state: 'ok' }> }) {
  const { t } = useLanguage()
  const layers = data.rejectsByLayer ? Object.entries(data.rejectsByLayer).sort(([a], [b]) => a.localeCompare(b)) : null
  const unavailable = (metric: string) => data.unavailableMetrics?.includes(metric)
  const counters = [
    { key: 'customerCalls', label: t('Zákaznická volání nástrojů', 'Customer tool calls') },
    { key: 'successfulBalanceReads', label: t('Úspěšná načtení zůstatku', 'Successful balance reads') },
    { key: 'successfulDraftRequests', label: t('Úspěšná volání pro návrh platby', 'Successful payment draft requests') },
    { key: 'syntheticCalls', label: t('Syntetická volání nástrojů', 'Synthetic tool calls') },
    { key: 'agentCalls', label: t('Volání agentů a operátorů', 'Agent and operator calls') },
  ] as const

  return (
    <section className="space-y-4" aria-labelledby="mcp-measurements-title">
      <div>
        <h2 className="text-sm font-semibold" id="mcp-measurements-title">
          {t('Provozní měření za poslední hodinu', 'Operational measurements for the last hour')}
        </h2>
        <p className="mt-1 text-sm text-muted-foreground">{t(
          'Měření zahrnují volání zpracovaná bankovní službou. Párování OAuth a odmítnutí před předáním do banky nemají samostatné metriky podle asistenta.',
          'Measurements cover calls handled by the bank service. OAuth pairing and refusals before forwarding to the bank have no separate per-assistant metrics.',
        )}</p>
      </div>
      <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-3">
        {counters.map(({ key, label }) => (
          <Tile key={key} label={label} value={data[key]} unavailable={unavailable(key)} />
        ))}
      </div>
      <h2 className="text-sm font-semibold">{t('Aktuální přístupy asistentů', 'Current assistant access')}</h2>
      <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
        <Tile
          label={t('Aktivní přístupy', 'Active grants')}
          value={data.activeGrants}
          unavailable={unavailable('activeGrants')}
          hint={t('Každý přístup ke sdílenému účtu se počítá zvlášť.', 'Each active grant to a shared account is counted separately.')}
        />
        <Tile
          label={t('Připojené klientské aplikace', 'Connected client apps')}
          value={data.connectedClients}
          unavailable={unavailable('connectedClients')}
          hint={t('Počet různých klientských aplikací s aktivním přístupem.', 'Distinct client apps with at least one active grant.')}
        />
      </div>
      <div className="card p-4">
        <h2 className="text-sm font-semibold mb-2">{t('Odmítnutí podle vrstvy (1 h)', 'Refusals by layer (1h)')}</h2>
        {layers === null ? (
          <p className="text-sm text-muted-foreground" data-testid="mcp-rejects-unmeasured">
            {unavailable('rejectsByLayer')
              ? t('Měření odmítnutí je nedostupné.', 'Refusal measurements are unavailable.')
              : t('Pro tuto hodinu nejsou vzorky odmítnutí.', 'No refusal samples are available for this hour.')}
          </p>
        ) : (
          <ul className="text-sm" data-testid="mcp-rejects">
            {layers.map(([layer, n]) => (
              <li key={layer}>
                <code>{layer}</code>: {n}
              </li>
            ))}
          </ul>
        )}
      </div>
      <div className="card p-4">
        <h2 className="text-sm font-semibold mb-2">{t('Aktivní upozornění', 'Firing alerts')}</h2>
        {data.firingAlerts === null ? (
          <p className="text-sm text-muted-foreground" data-testid="mcp-alerts-unmeasured">{t('Stav upozornění je nedostupný.', 'Alert status is unavailable.')}</p>
        ) : data.firingAlerts.length === 0 ? (
          <p className="text-sm text-muted-foreground">{t('Žádné.', 'None.')}</p>
        ) : (
          <ul className="text-sm" data-testid="mcp-alerts">
            {data.firingAlerts.map(a => <li key={a}><code>{a}</code></li>)}
          </ul>
        )}
      </div>
    </section>
  )
}
