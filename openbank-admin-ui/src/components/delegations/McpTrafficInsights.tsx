// SPDX-License-Identifier: Apache-2.0
'use client'

import { useState } from 'react'
import { ContextualInsights, type InsightPanel } from '@/components/insights/ContextualInsights'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { bi } from '@/lib/i18n/bilingual'

const heading = {
  title: bi('Provoz klientského MCP', 'Customer MCP traffic'),
  description: bi('Volání nástrojů, odezva, odmítnuté požadavky a návrhy plateb.', 'Tool calls, response times, rejected requests and payment drafts.'),
}

const panels: InsightPanel[] = [
  { id: 1, titleCs: 'Volání nástrojů', titleEn: 'Tool calls', descriptionCs: 'Počet podle nástroje a výsledku za hodinu.', descriptionEn: 'Hourly counts by tool and outcome.', height: 'trend' },
  { id: 2, titleCs: 'Doba odezvy při čtení', titleEn: 'Read latency', descriptionCs: '95. percentil podle nástroje za hodinu.', descriptionEn: 'Hourly 95th percentile by read tool.', height: 'trend' },
  { id: 3, titleCs: 'Odmítnuté požadavky', titleEn: 'Rejected requests', descriptionCs: 'Počet podle vrstvy, která požadavek odmítla.', descriptionEn: 'Hourly counts by the layer that refused the request.', height: 'trend' },
  {
    id: 4, titleCs: 'Návrhy plateb a rozhodnutí zákazníků', titleEn: 'Payment drafts and customer decisions',
    descriptionCs: 'Hodinové počty zahrnují návrhy s původem ověřeným při výběru účtů. Expirace se započítá při zpracování dalšího návrhu téhož zákazníka. Schválení potvrzuje souhlas zákazníka. Provedení vykazuje platební služba.',
    descriptionEn: 'Hourly counts for drafts with a verified origin at account selection. An expiry is counted when the bank processes the same customer’s next proposal request. Approval records the customer’s decision. The payment service reports execution separately.',
    height: 'trend',
  },
]

export function McpTrafficInsights() {
  const { t } = useLanguage()
  const [synthetic, setSynthetic] = useState(false)
  return (
    <ContextualInsights dashboardUid="openbank-customer-mcp" panels={panels} {...heading}
      variables={{ synthetic: String(synthetic) }}>
      <label className="inline-flex items-center gap-2 text-sm">
        {t('Zdroj provozu', 'Traffic source')}
        <select value={String(synthetic)} onChange={event => setSynthetic(event.target.value === 'true')}>
          <option value="false">{t('Zákazníci', 'Customers')}</option>
          <option value="true">{t('Syntetické kontroly', 'Synthetic checks')}</option>
        </select>
      </label>
    </ContextualInsights>
  )
}
