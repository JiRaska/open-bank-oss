// SPDX-License-Identifier: Apache-2.0

'use client'

// Admin just-in-time legal elevation (ADR-0397 D5 exception). Shown only to legal:elevate holders
// and only when legal-process-service reports the feature enabled for this environment.

import { useEffect, useState } from 'react'
import { ShieldAlert } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useAuth } from '@/lib/auth/useAuth'
import { EmptyState, LoadingState, PageHeader } from '@/components/ui'
import { AdminElevationRequest } from '@/components/legal/AdminElevationRequest'
import { AdminElevationApprovals } from '@/components/legal/AdminElevationApprovals'
import { useElevation } from '@/lib/legal/ElevationContext'
import { elevationConfigSchema, type ElevationConfig, type ElevationRequest } from '@/lib/legal/elevation'
import { postJson } from '@/lib/legal/ui'

export default function LegalElevationPage() {
  const { t } = useLanguage()
  const auth = useAuth()
  const allowed = auth.hasPermission('legal:elevate')
  const { elevation, refresh } = useElevation()
  const [config, setConfig] = useState<ElevationConfig | null | 'unavailable'>(null)

  useEffect(() => {
    if (!allowed) return
    fetch('/api/admin-elevation/config', { cache: 'no-store' })
      .then(r => (r.ok ? r.json() : Promise.reject(new Error('unavailable'))))
      .then(data => { const p = elevationConfigSchema.safeParse(data); setConfig(p.success ? p.data : 'unavailable') })
      .catch(() => setConfig('unavailable'))
  }, [allowed])

  const submit = async (request: ElevationRequest): Promise<string | null> => {
    const response = await postJson('/api/admin-elevation', request)
    if (response.status === 201) { await refresh(); return t('Žádost přijata.', 'Request accepted.') }
    if (response.status === 400) return t('Žádost byla odmítnuta: neplatné údaje.', 'Request refused: invalid input.')
    if (response.status === 403) return t('Převzetí není v tomto prostředí povoleno.', 'Take-over is not permitted here.')
    if (response.status === 409) return t('Již máte aktivní převzetí.', 'You already hold an elevation.')
    return t('Služba je nedostupná.', 'Service unavailable.')
  }

  return (
    <div>
      <PageHeader
        title={t('Převzetí právních oprávnění', 'Legal take-over')}
        subtitle={t('Dočasné, auditované převzetí právních rolí administrátorem pro ladění a opravy.', 'Time-boxed, audited take-over of legal roles by an admin for debugging and repair.')}
        icon={<ShieldAlert size={18} />}
      />
      {!allowed && <EmptyState title={t('Nedostupné', 'Not available')} />}
      {allowed && config === null && <LoadingState label={t('Načítání…', 'Loading…')} />}
      {allowed && config === 'unavailable' && <EmptyState title={t('Služba je nedostupná', 'Service unavailable')} />}
      {allowed && config && config !== 'unavailable' && !config.enabled && (
        <EmptyState title={t('V tomto prostředí vypnuto', 'Disabled in this environment')} />
      )}
      {allowed && config && config !== 'unavailable' && config.enabled && elevation && (
        <p className="card p-4">{t('Převzetí je aktivní nebo čeká na schválení — viz lišta nahoře.', 'An elevation is active or pending — see the banner above.')}</p>
      )}
      {allowed && config && config !== 'unavailable' && config.enabled && !elevation && <AdminElevationRequest config={config} onSubmit={submit} />}
      {allowed && config && config !== 'unavailable' && config.enabled && config.requireApproval && (
        <section className="mt-6 grid gap-3" aria-labelledby="elev-approvals-heading">
          <h2 id="elev-approvals-heading">{t('Ke schválení', 'Awaiting your approval')}</h2>
          <AdminElevationApprovals />
        </section>
      )}
    </div>
  )
}
