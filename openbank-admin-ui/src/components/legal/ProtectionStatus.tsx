// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// Protected-account (o.s.ř. §304c) status: the "Chráněný účet" badge on account detail and the
// summary in Customer 360. account-service GET /api/v1/accounts/{id}/protection and
// /api/v1/parties/{id}/protection, action account.protected.status. Rendered only for
// account:protected-status; anyone else gets null — no placeholder, no request. A failed read
// says "unknown", never "not protected".

import { useEffect, useState } from 'react'
import { z } from 'zod'
import { useSession } from 'next-auth/react'
import { HelpCircle, LoaderCircle } from 'lucide-react'
import { StatusBadge } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { hasPermission } from '@/lib/auth/roles'
import { svcUrl } from '@/lib/services/bff'

export const protectionStatusSchema = z.object({
  protected: z.boolean(),
  requestId: z.string().nullable().optional(),
  status: z.enum(['AWAITING_COURT_NOTICE', 'READY', 'PENDING_APPROVAL', 'OPENING', 'ESTABLISHED', 'WITHDRAWN']).nullable().optional(),
  designatedAccountId: z.string().nullable().optional(),
  designatedAt: z.string().nullable().optional(),
  // Not modelled in account-service yet; always null today.
  protectedAmount: z.number().nullable().optional(),
  remaining: z.number().nullable().optional(),
})
export type ProtectionStatusValue = z.infer<typeof protectionStatusSchema>

type Subject = { accountId: string; partyId?: never } | { partyId: string; accountId?: never }
type Load = { kind: 'loading' } | { kind: 'ok'; value: ProtectionStatusValue } | { kind: 'denied' } | { kind: 'unavailable' }

export function protectionPath(subject: Subject): string {
  return subject.accountId
    ? `/api/v1/accounts/${encodeURIComponent(subject.accountId)}/protection`
    : `/api/v1/parties/${encodeURIComponent(subject.partyId as string)}/protection`
}

export async function loadProtection(subject: Subject): Promise<Load> {
  const res = await fetch(svcUrl('account-service', protectionPath(subject)), { cache: 'no-store', signal: AbortSignal.timeout(10_000) })
  if (res.status === 401 || res.status === 403) return { kind: 'denied' }
  if (!res.ok) return { kind: 'unavailable' }
  const parsed = protectionStatusSchema.safeParse(await res.json())
  return parsed.success ? { kind: 'ok', value: parsed.data } : { kind: 'unavailable' }
}

export function useCanSeeProtection(): boolean {
  const { data: session } = useSession()
  return hasPermission(session?.user?.roles ?? [], 'account:protected-status')
}

/** Compact badge for account detail: protected, checking or unknown; nothing only when read as not protected. */
export function ProtectedAccountBadge({ accountId }: { accountId: string }) {
  const can = useCanSeeProtection()
  return can ? <ProtectionView subject={{ accountId }} variant="badge" /> : null
}

/** Summary block: badge plus request status / designated account. */
export function ProtectionSummary(props: Subject) {
  const can = useCanSeeProtection()
  return can ? <ProtectionView subject={props} variant="summary" /> : null
}

function ProtectionView({ subject, variant }: { subject: Subject; variant: 'badge' | 'summary' }) {
  const { t } = useLanguage()
  const key = subject.accountId ?? subject.partyId
  const [load, setLoad] = useState<Load>({ kind: 'loading' })
  useEffect(() => {
    let live = true
    setLoad({ kind: 'loading' })
    loadProtection(subject).then(v => live && setLoad(v), () => live && setLoad({ kind: 'unavailable' }))
    return () => { live = false }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key])

  const badge = <span data-testid="protected-account-badge"><StatusBadge status="PROTECTED" tone="warning" className="whitespace-nowrap" label={t('Chráněný účet', 'Protected account')} /></span>
  if (variant === 'badge') {
    if (load.kind === 'ok') return load.value.protected ? badge : null
    return <span role="status" data-testid={load.kind === 'loading' ? 'protection-loading' : 'protection-unknown'}>
      {load.kind === 'loading'
        ? <StatusBadge status="LOADING" tone="neutral" className="whitespace-nowrap" leading={<LoaderCircle size={12} className="animate-spin" />}
          label={t('Ověřuji ochranu…', 'Checking protection…')} />
        : <StatusBadge status="UNKNOWN" tone="neutral" className="whitespace-nowrap" leading={<HelpCircle size={12} />}
          label={t('Ochrana účtu neznámá', 'Protection unknown')} />}
    </span>
  }

  const statusText = (s: ProtectionStatusValue['status']) => s ? ({
    AWAITING_COURT_NOTICE: t('žádost čeká na oznámení soudu', 'request awaiting court notice'),
    READY: t('žádost připravena k návrhu', 'request ready to propose'),
    PENDING_APPROVAL: t('žádost čeká na schválení', 'request pending approval'),
    OPENING: t('účet se zřizuje', 'account being opened'),
    ESTABLISHED: t('zřízeno', 'established'),
    WITHDRAWN: t('vzato zpět', 'withdrawn'),
  })[s] : ''

  return (
    <div data-testid="protection-summary">
      {load.kind === 'loading' && <p role="status">{t('Načítám…', 'Loading…')}</p>}
      {load.kind === 'denied' && <p role="status">{t('Pro vaše role nedostupné.', 'Not available for your roles.')}</p>}
      {load.kind === 'unavailable' && <p role="status">{t('Zdroj nedostupný — stav neznámý.', 'Source unavailable — state unknown.')}</p>}
      {load.kind === 'ok' && (load.value.protected
        ? <p>{badge} {t('Účet', 'Account')} <code>{load.value.designatedAccountId}</code>{load.value.designatedAt ? ` · ${t('od', 'since')} ${load.value.designatedAt}` : ''}</p>
        : load.value.status
          ? <p>{t('Není chráněný účet', 'No protected account')} · {statusText(load.value.status)}</p>
          : <p>{t('Není chráněný účet.', 'No protected account.')}</p>)}
    </div>
  )
}
