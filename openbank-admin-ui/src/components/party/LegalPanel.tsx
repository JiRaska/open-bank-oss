// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// Customer 360 legal panel (ADR-0397). Rendered ONLY for a holder of legal:view — the same
// permission that gates the /legal-process navigation. Anyone else gets `null`: no heading, no
// placeholder, no request, so the panel's existence leaks nothing about a party's legal state.
//
// Sources, each degrading on its own:
//  - Legal cases: legal-process-service has no by-party filter, so the visible pages of
//    GET /legal-cases are scanned (bounded) and matched on instruments[].snapshot.subjectPartyId.
//  - Account restrictions: account-service GET /accounts?partyId (AccountPage.data, first page) → standing.restrictionReason.
//    That endpoint is not granted to the legal roles, so a 401/403 says "not available", never
//    "no restriction".
//  - Protected-account designation and pending requests: account-service
//    GET /accounts/parties/{partyId}/protection (account:protected-status). A front-line holder of
//    that permission without legal:view sees only this summary, never the rest of the panel.

import { useEffect, useState } from 'react'
import Link from 'next/link'
import { useSession } from 'next-auth/react'
import { Scale } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { hasPermission } from '@/lib/auth/roles'
import { svcUrl } from '@/lib/services/bff'
import { legalCaseSchema, type LegalCase } from '@/lib/legal/types'
import { ProtectionSummary } from '@/components/legal/ProtectionStatus'

/** Upper bound on case pages scanned per party; the list has no party filter upstream. */
export const LEGAL_CASE_PAGE_CAP = 5
const TIMEOUT_MS = 10_000

type Load<T> = { kind: 'loading' } | { kind: 'ok'; value: T; truncated?: boolean } | { kind: 'denied' } | { kind: 'unavailable' }
type Restricted = { accountId: string; reason: string }

function caseConcernsParty(c: LegalCase, partyId: string): boolean {
  return c.instruments.some(i => (i.snapshot as { subjectPartyId?: unknown }).subjectPartyId === partyId)
}

async function loadCases(partyId: string): Promise<Load<LegalCase[]>> {
  const found: LegalCase[] = []
  for (let page = 0, offset = 0; page < LEGAL_CASE_PAGE_CAP; page++) {
    const res = await fetch(`/api/legal-process/cases?offset=${offset}`, { cache: 'no-store', signal: AbortSignal.timeout(TIMEOUT_MS) })
    if (res.status === 401 || res.status === 403) return { kind: 'denied' }
    if (!res.ok) return { kind: 'unavailable' }
    const body = (await res.json()) as { items?: unknown; hasMore?: unknown }
    const items = Array.isArray(body.items) ? body.items : []
    for (const raw of items) {
      const parsed = legalCaseSchema.safeParse(raw)
      if (parsed.success && caseConcernsParty(parsed.data, partyId)) found.push(parsed.data)
    }
    if (body.hasMore !== true) return { kind: 'ok', value: found }
    offset += items.length
  }
  return { kind: 'ok', value: found, truncated: true }
}

async function loadRestrictions(partyId: string): Promise<Load<Restricted[]>> {
  const res = await fetch(svcUrl('account-service', '/api/v1/accounts', { partyId }), { cache: 'no-store', signal: AbortSignal.timeout(TIMEOUT_MS) })
  if (res.status === 401 || res.status === 403) return { kind: 'denied' }
  if (!res.ok) return { kind: 'unavailable' }
  const body = (await res.json()) as { data?: unknown }
  const items = Array.isArray(body.data) ? body.data : null
  if (!items) return { kind: 'unavailable' }
  const value: Restricted[] = []
  for (const a of items as Array<{ id?: unknown; standing?: { restrictionReason?: unknown } }>) {
    const reason = a?.standing?.restrictionReason
    if (typeof a?.id === 'string' && typeof reason === 'string') value.push({ accountId: a.id, reason })
  }
  return { kind: 'ok', value }
}

export function LegalPanel({ partyId }: { partyId: string }) {
  const { data: session } = useSession()
  const roles = session?.user?.roles ?? []
  const visible = hasPermission(roles, 'legal:view')
  const canCases = hasPermission(roles, 'legal:cases')
  const canProtected = hasPermission(roles, 'legal:protected-read')
  if (!visible) {
    if (!hasPermission(roles, 'account:protected-status')) return null
    return <ProtectionOnlyCard partyId={partyId} />
  }
  return <LegalPanelBody partyId={partyId} canCases={canCases} canProtected={canProtected} />
}

function LegalPanelBody({ partyId, canCases, canProtected }: { partyId: string; canCases: boolean; canProtected: boolean }) {
  const { t } = useLanguage()
  const [cases, setCases] = useState<Load<LegalCase[]>>(canCases ? { kind: 'loading' } : { kind: 'denied' })
  const [restrictions, setRestrictions] = useState<Load<Restricted[]>>({ kind: 'loading' })

  useEffect(() => {
    let live = true
    if (canCases) loadCases(partyId).then(v => live && setCases(v), () => live && setCases({ kind: 'unavailable' }))
    loadRestrictions(partyId).then(v => live && setRestrictions(v), () => live && setRestrictions({ kind: 'unavailable' }))
    return () => { live = false }
  }, [partyId, canCases])

  const status = (l: Load<unknown>) =>
    l.kind === 'loading' ? t('Načítám…', 'Loading…')
      : l.kind === 'denied' ? t('Pro vaše role nedostupné.', 'Not available for your roles.')
        : t('Zdroj nedostupný — stav neznámý.', 'Source unavailable — state unknown.')

  return (
    <section className="card" data-testid="customer-360-legal" style={{ marginBottom: '20px', padding: '20px' }}>
      <h2 className="section-title" style={{ marginBottom: '12px', display: 'flex', gap: 8, alignItems: 'center' }}>
        <Scale size={18} /> {t('Právní', 'Legal')}
      </h2>

      <h3 style={{ fontSize: 13, margin: '0 0 6px' }}>{t('Otevřené právní případy', 'Open legal cases')}</h3>
      {cases.kind !== 'ok' ? <p role="status">{status(cases)}</p>
        : cases.value.length === 0
          ? <p>{t('Žádný viditelný případ k této party.', 'No visible case for this party.')}</p>
          : <ul>{cases.value.map(c => (
              <li key={c.caseId}><Link href="/legal-process/cases">{c.reference}</Link>{c.restricted ? ` · ${t('vyhrazený', 'restricted')}` : ''}</li>
            ))}</ul>}
      {cases.kind === 'ok' && cases.truncated && (
        <p role="note" style={{ fontSize: 12 }}>{t(`Prohledáno prvních ${LEGAL_CASE_PAGE_CAP} stránek případů; seznam může být neúplný.`, `Scanned the first ${LEGAL_CASE_PAGE_CAP} case pages; the list may be incomplete.`)}</p>
      )}

      <h3 style={{ fontSize: 13, margin: '12px 0 6px' }}>{t('Omezení účtů', 'Account restrictions')}</h3>
      {restrictions.kind !== 'ok' ? <p role="status">{status(restrictions)}</p>
        : restrictions.value.length === 0
          ? <p>{t('Žádný účet party není omezen.', 'No account of this party is restricted.')}</p>
          : <ul>{restrictions.value.map(r => <li key={r.accountId}><code>{r.accountId}</code> · {r.reason}</li>)}</ul>}

      <h3 style={{ fontSize: 13, margin: '12px 0 6px' }}>{t('Chráněný účet', 'Protected account')}</h3>
      <ProtectionSummary partyId={partyId} />
      {canProtected && <p style={{ fontSize: 12 }}><Link href="/legal-process/protected-accounts">{t('Otevřít žádost podle ID', 'Open a request by id')}</Link></p>}
    </section>
  )
}

function ProtectionOnlyCard({ partyId }: { partyId: string }) {
  const { t } = useLanguage()
  return (
    <section className="card" data-testid="customer-360-protection" style={{ marginBottom: '20px', padding: '20px' }}>
      <h2 className="section-title" style={{ marginBottom: '12px' }}>{t('Chráněný účet', 'Protected account')}</h2>
      <ProtectionSummary partyId={partyId} />
    </section>
  )
}
