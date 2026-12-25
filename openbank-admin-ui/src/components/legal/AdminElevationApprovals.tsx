// SPDX-License-Identifier: Apache-2.0

'use client'

// Approver inbox for admin just-in-time legal elevation (ADR-0406 slice 2). A second ADMIN approves
// or rejects pending requests. The requester's own rows render without controls (bound to `sub` by
// the service via requestedByCaller); legal-process refuses a self-decision regardless.
// A restricted (tipping-off) request is marked as such, states that it opens every restricted matter,
// and needs an explicit acknowledgement, which the service checks again (ADR-0406 D7). Design
// system only: .card / .table / .btn and StatusBadge tones, no colour literals.

import { useEffect, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { EmptyState, LoadingState, StatusBadge } from '@/components/ui'
import { canDecideElevation, pendingElevationSchema, type PendingElevation } from '@/lib/legal/elevation'
import { postJson } from '@/lib/legal/ui'
import { ageSeconds, formatRelativeAge } from '@/lib/test-intelligence-last-run'
import { formatDate } from '@/lib/utils'
import { z } from 'zod'

type Decision = 'approve' | 'reject'
type Load = { rows: PendingElevation[]; readAt: number } | null | 'unavailable'

export async function fetchPendingElevations(): Promise<PendingElevation[] | 'unavailable'> {
  try {
    const response = await fetch('/api/admin-elevation/pending', { cache: 'no-store' })
    if (!response.ok) return 'unavailable'
    const parsed = z.array(pendingElevationSchema).safeParse(await response.json())
    return parsed.success ? parsed.data : 'unavailable'
  } catch {
    return 'unavailable'
  }
}

export function AdminElevationApprovalsView({
  pending, now, busy, message, onDecide,
}: {
  pending: PendingElevation[]
  /** When the list was read: ages are as of that moment. */
  now: number
  busy: string | null
  message: string
  onDecide: (id: string, decision: Decision) => void
}) {
  const { t, language } = useLanguage()
  const [acknowledged, setAcknowledged] = useState<string[]>([])
  if (pending.length === 0) {
    return <EmptyState title={t('Žádné žádosti nečekají na schválení', 'No requests awaiting approval')} />
  }
  return (
    <div className="card p-4 grid gap-3" data-testid="admin-elevation-approvals">
      {message && <p role="status">{message}</p>}
      <table className="table" aria-label={t('Žádosti o převzetí čekající na schválení', 'Take-over requests awaiting approval')}>
        <thead>
          <tr>
            <th scope="col">{t('Žadatel', 'Requester')}</th>
            <th scope="col">{t('Požádáno', 'Requested')}</th>
            <th scope="col">{t('Role', 'Roles')}</th>
            <th scope="col">{t('Rozsah', 'Access')}</th>
            <th scope="col">{t('Důvod', 'Reason')}</th>
            <th scope="col">{t('Tiket', 'Ticket')}</th>
            <th scope="col">{t('Rozhodnutí', 'Decision')}</th>
          </tr>
        </thead>
        <tbody>
          {pending.map(p => (
            <tr key={p.id} data-testid={`pending-elevation-${p.id}`}>
              <td>
                <div>{p.username ?? t('Jméno neznámé', 'Name unknown')}{p.requestedByCaller && ` (${t('vy', 'you')})`}</div>
                <code>{p.subject}</code>
              </td>
              <td>
                <time dateTime={p.requestedAt}>{formatDate(p.requestedAt)}</time>
                <div>{t('Stáří', 'Age')}: {formatRelativeAge(ageSeconds(p.requestedAt, now), language)}</div>
              </td>
              <td>{p.roles.join(', ')}</td>
              <td><StatusBadge status={p.access} tone={p.access === 'WRITE' ? 'warning' : 'info'} label={p.access === 'WRITE' ? t('Zápis', 'Write') : t('Čtení', 'Read')} />
                {p.restricted && (
                  <div role="note" data-testid={`pending-restricted-${p.id}`}>
                    <StatusBadge status="RESTRICTED" tone="danger" label={t('OMEZENÝ PŘÍSTUP (tipping-off)', 'RESTRICTED (tipping-off)')} />
                    <p>{t('Otevře VŠECHNY omezené případy, zprávy a oznámení, ne jeden případ. Nejvýše 30 minut.', 'Opens ALL restricted cases, messages and notifications, not one case. At most 30 minutes.')}</p>
                  </div>
                )}
              </td>
              <td>{p.reason}</td>
              <td>{p.ticketRef}</td>
              <td>
                {canDecideElevation(p) ? (
                  <span className="flex gap-2">
                    {p.restricted && (
                      <label className="flex gap-2 items-center">
                        <input
                          type="checkbox"
                          checked={acknowledged.includes(p.id)}
                          onChange={e => setAcknowledged(e.target.checked ? [...acknowledged, p.id] : acknowledged.filter(x => x !== p.id))}
                        />
                        {t('Beru na vědomí, že schvaluji přístup ke všem omezeným případům', 'I understand that I approve access to all restricted matters')}
                      </label>
                    )}
                    <button type="button" className="btn btn-primary" disabled={busy !== null || (p.restricted && !acknowledged.includes(p.id))} aria-busy={busy === p.id} onClick={() => onDecide(p.id, 'approve')}>
                      {t('Schválit', 'Approve')}
                    </button>
                    <button type="button" className="btn btn-secondary" disabled={busy !== null} aria-busy={busy === p.id} onClick={() => onDecide(p.id, 'reject')}>
                      {t('Zamítnout', 'Reject')}
                    </button>
                  </span>
                ) : (
                  <span>{t('Vlastní žádost nemůžete rozhodnout.', 'You cannot decide your own request.')}</span>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

export function AdminElevationApprovals() {
  const { t } = useLanguage()
  const [pending, setPending] = useState<Load>(null)
  const [busy, setBusy] = useState<string | null>(null)
  const [message, setMessage] = useState('')

  const [version, setVersion] = useState(0)

  useEffect(() => {
    let live = true
    void fetchPendingElevations().then(rows => { if (live) setPending(rows === 'unavailable' ? rows : { rows, readAt: Date.now() }) })
    return () => { live = false }
  }, [version])

  const decide = async (id: string, decision: Decision) => {
    const row = pending !== null && pending !== 'unavailable' ? pending.rows.find(p => p.id === id) : undefined
    if (!row) return
    setBusy(id)
    try {
      const response = decision === 'approve'
        ? await postJson(`/api/admin-elevation/${id}/approve`, { restricted: row.restricted })
        : await postJson(`/api/admin-elevation/${id}/reject`)
      if (response.ok) setMessage(decision === 'approve' ? t('Žádost schválena.', 'Request approved.') : t('Žádost zamítnuta.', 'Request rejected.'))
      else if (response.status === 409) setMessage(t('Žádost již nečeká, vypršela, změnila se, nebo jde o vaši vlastní.', 'The request is no longer pending, has expired, differs from what was shown, or is your own.'))
      else if (response.status === 403) setMessage(t('Rozhodnutí není povoleno.', 'Decision not permitted.'))
      else setMessage(t('Služba je nedostupná.', 'Service unavailable.'))
      setVersion(v => v + 1)
    } finally {
      setBusy(null)
    }
  }

  if (pending === null) return <LoadingState label={t('Načítání…', 'Loading…')} />
  if (pending === 'unavailable') return <EmptyState title={t('Služba je nedostupná', 'Service unavailable')} />
  return <AdminElevationApprovalsView pending={pending.rows} now={pending.readAt} busy={busy} message={message} onDecide={(id, d) => void decide(id, d)} />
}
