// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384: channel health plus the sandbox-only administrator policy under ADR-0385.

'use client'

import { useEffect, useState } from 'react'
import Link from 'next/link'
import { Bot } from 'lucide-react'
import { useAuth } from '@/lib/auth/useAuth'
import { McpPasskeyAgeException } from '@/components/parties/McpPasskeyAgeException'
import { McpTrafficInsights } from '@/components/delegations/McpTrafficInsights'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { PageHeader } from '@/components/ui/PageHeader'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { McpChannelHealth, isMcpChannelPayload, type McpChannelPayload } from '@/components/delegations/McpChannelHealth'
import { McpReadVerification } from '@/components/delegations/McpReadVerification'
import { McpOperatorConsole } from '@/components/delegations/McpOperatorConsole'

export default function McpChannelPage() {
  const { t, language } = useLanguage()
  const { hasPermission } = useAuth()
  const [data, setData] = useState<McpChannelPayload | null>(null)
  const [failed, setFailed] = useState(false)

  useEffect(() => {
    const controller = new AbortController()
    fetch('/api/delegations/mcp-channel', { signal: controller.signal, cache: 'no-store' })
      .then(r => (r.ok ? r.json() : null))
      .then(body => {
        if (isMcpChannelPayload(body)) setData(body)
        else setFailed(true)
      })
      .catch(() => {
        if (!controller.signal.aborted) setFailed(true)
      })
    return () => controller.abort()
  }, [])

  return (
    <div className="space-y-6">
      <PageHeader
        title={t('Klientský MCP kanál', 'Customer MCP channel')}
        subtitle={t(
          'Připojení AI asistentů a souhrnná měření bankovních nástrojů.',
          'AI assistant connections and aggregate monitoring of bank tools.',
        )}
        icon={<Bot className="h-6 w-6" aria-hidden="true" />}
        actions={hasPermission('docs:view') ? (
          <Link href="/docs/mcp-channel" className="btn btn-secondary">
            {t('Jak klientský MCP funguje', 'How customer MCP works')}
          </Link>
        ) : undefined}
      />
      <section aria-labelledby="mcp-connection-title" className="card p-4">
        <h2 id="mcp-connection-title" className="text-sm font-semibold">{t('Připojení a oprávnění', 'Connection and permissions')}</h2>
        <dl className="mt-3 grid gap-4 text-sm md:grid-cols-3">
          <div>
            <dt className="font-medium">{t('Připojení asistenta', 'Connect an assistant')}</dt>
            <dd className="mt-1 text-muted-foreground">{t(
              'Klient zahájí připojení v ChatGPT nebo Claude. V OpenBank vybere účty a schválí přístup.',
              'The customer starts the connection in ChatGPT or Claude, selects accounts and approves access in OpenBank.',
            )}</dd>
          </div>
          <div>
            <dt className="font-medium">{t('Čtení zůstatku', 'Read balances')}</dt>
            <dd className="mt-1 text-muted-foreground">{t(
              'Asistent může číst zůstatek u účtů, které mu klient zpřístupnil.',
              'The assistant can read balances for accounts shared by the customer.',
            )}</dd>
          </div>
          <div>
            <dt className="font-medium">{t('Návrh platby', 'Draft a payment')}</dt>
            <dd className="mt-1 text-muted-foreground">{t(
              'S oprávněním k návrhům může asistent uložit návrh. Samotnou platbu klient schvaluje zvlášť v mobilní aplikaci OpenBank se silným ověřením (SCA).',
              'With draft permission, an assistant can save a draft. The customer separately approves the payment in the OpenBank mobile app using strong customer authentication (SCA).',
            )}</dd>
          </div>
        </dl>
        {hasPermission('delegations:view') && (
          <Link href="/delegations" className="btn btn-secondary mt-3">
            {t('Vyhledat připojení klienta podle zákazníka', 'Find assistant grants by customer')}
          </Link>
        )}
      </section>
      {hasPermission('delegations:view') && <McpReadVerification />}
      {hasPermission('mcp-native-passkey-age-exception:manage') && <McpPasskeyAgeException />}
      {failed || data?.state === 'unavailable' ? (
        <DataUnavailable kind="unreachable" service="Prometheus" lang={language} />
      ) : data?.state === 'ok' ? (
        <McpChannelHealth data={data} />
      ) : (
        <p className="text-sm text-muted-foreground">{t('Načítám…', 'Loading…')}</p>
      )}
      <McpTrafficInsights />
      {hasPermission('delegations:view') && <McpOperatorConsole />}
    </div>
  )
}
