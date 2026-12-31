// SPDX-License-Identifier: Apache-2.0

'use client'

// Global banner while an ADMIN holds (or awaits) a legal elevation: who, which roles, why, and a
// live countdown to the fixed expiry, with "End now". Renders nothing otherwise, and disappears by
// itself the second the elevation expires (the service has already stopped honouring it).

import Link from 'next/link'
import { ShieldAlert } from 'lucide-react'
import { useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useElevation } from '@/lib/legal/ElevationContext'
import { formatCountdown, isLive, remainingMs, type Elevation } from '@/lib/legal/elevation'
import { postJson } from '@/lib/legal/ui'

export function AdminElevationBannerView({
  elevation, now, onEnd,
}: { elevation: Elevation | null; now: number; onEnd: () => Promise<void> | void }) {
  const { t } = useLanguage()
  const [busy, setBusy] = useState(false)
  if (!elevation) return null
  const pending = elevation.status === 'PENDING_APPROVAL'
  if (!pending && !isLive(elevation, now)) return null
  const roles = elevation.roles.map(r => r.replace(/^ROLE_LEGAL_/, '').toLowerCase()).join(', ')
  return (
    <div
      role="status"
      aria-live="polite"
      data-testid="admin-elevation-banner"
      style={{
        display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap',
        padding: '8px 16px', background: 'var(--warning-bg)', borderBottom: '1px solid var(--warning-border)', color: 'var(--warning-text)', fontSize: 13,
      }}
    >
      <ShieldAlert size={16} aria-hidden style={{ flexShrink: 0 }} />
      <strong>
        {pending
          ? t('Převzetí právních oprávnění čeká na schválení', 'Legal take-over awaiting approval')
          : t('Převzatá právní oprávnění', 'Legal rights taken over')}
      </strong>
      {elevation.restricted && (
        <strong
          data-testid="admin-elevation-restricted"
          style={{ padding: '1px 8px', border: '1px solid var(--danger-border)', background: 'var(--danger-bg)', color: 'var(--danger-text)', borderRadius: 4, textTransform: 'uppercase' }}
        >
          {t('Omezený přístup', 'Restricted')} · {elevation.caseId
            ? <>{t('Spis', 'Case')} <code>{elevation.caseId}</code></>
            : t('Chybí ID spisu', 'Case ID missing')}
        </strong>
      )}
      <span>{roles} · {elevation.restricted ? t('Jen čtení', 'Read only') : elevation.access} · {elevation.ticketRef}</span>
      {!pending && (
        <span data-testid="admin-elevation-countdown" style={{ fontFamily: 'monospace' }}>
          {t('vyprší za', 'expires in')} {formatCountdown(remainingMs(elevation, now))}
        </span>
      )}
      <span style={{ flex: 1 }} />
      {!pending && <Link href="/legal-process" style={{ color: 'inherit', textDecoration: 'underline' }}>{t('Právní oblast', 'Legal area')}</Link>}
      <button
        type="button"
        className="btn btn-secondary"
        disabled={busy}
        onClick={async () => { setBusy(true); try { await onEnd() } finally { setBusy(false) } }}
      >
        {pending ? t('Zrušit žádost', 'Cancel request') : t('Ukončit hned', 'End now')}
      </button>
    </div>
  )
}

export function AdminElevationBanner() {
  const { elevation, now, refresh } = useElevation()
  return (
    <AdminElevationBannerView
      elevation={elevation}
      now={now}
      onEnd={async () => { await postJson('/api/admin-elevation/current/end'); await refresh() }}
    />
  )
}
