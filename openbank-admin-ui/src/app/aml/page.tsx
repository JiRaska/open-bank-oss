// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'
import { Suspense, useState } from 'react'
import Link from 'next/link'
import { useRouter } from 'next/navigation'
import { ShieldAlert, Search, Clock, RefreshCw, AlertTriangle, UserRoundSearch, AlertOctagon } from 'lucide-react'
import { clearQueueView, useQueueView } from '@/lib/agent/useQueueView'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { ServiceStatusBadge } from '@/components/feedback/ServiceStatusBadge'
import { svcUrl } from '@/lib/services/bff'
import { useServiceResource } from '@/lib/services/useServiceResource'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { PageHeader, ShortId, StatusBadge } from '@/components/ui'
import { StatCard } from '@/components/ui/StatCard'
import { caseAgeHours, compareWorkQueue, formatCaseAge, parseAmlCases, type AmlCase } from '@/lib/aml/amlCaseContract'
import { usePartySummaries } from '@/lib/aml/usePartyNames'
import { AmlCaseInvestigation } from '@/components/context/AmlCaseInvestigation'

export default function AmlPage() {
  return <Suspense fallback={<div role="status" aria-busy="true" />}><AmlRegister /></Suspense>
}

function AmlRegister() {
  const { t, language } = useLanguage()
  const numberLocale = language === 'cs' ? 'cs-CZ' : 'en-GB'
  const view = useQueueView('aml')
  const [search, setSearch] = useState('')
  const [investigationCaseId, setInvestigationCaseId] = useState('')
  const [lastSuccessfulAt, setLastSuccessfulAt] = useState<Date | null>(null)
  const { data, loading, unavailable, waking, reload } = useServiceResource<AmlCase[]>(
    svcUrl('aml-service', '/api/v1/aml/cases'),
    { select: (raw) => {
      setLastSuccessfulAt(new Date())
      return parseAmlCases(raw)
    } },
  )
  // `parseAmlCases` is fail-fast: it THROWS on a malformed row rather than filtering it out, so
  // there is no "excluded" count to report — either the whole register validated or none of it
  // did. The old snapshot shape carried `excludedCount` because its parser silently dropped bad
  // rows, which is the behaviour that hid a total contract mismatch as partial corruption.
  const cases = data ?? []
  const router = useRouter()
  const parties = usePartySummaries(cases.map(c => c.partyId))
  const nameOf = (c: AmlCase) => parties[c.partyId]?.name ?? null
  const hasSnapshot = data !== null
  const showingRetainedSnapshot = unavailable !== null && hasSnapshot
  const scoped = cases.filter(c =>
    (!view.status || c.status === view.status) &&
    (!view.riskLevel || c.riskLevel === view.riskLevel) &&
    (!view.unassigned || !c.assignedAnalyst)
  )
  const filtered = scoped.filter(c =>
    (nameOf(c) ?? '').toLowerCase().includes(search.toLowerCase()) ||
    c.customerReference.toLowerCase().includes(search.toLowerCase()) ||
    c.partyId.toLowerCase().includes(search.toLowerCase()) ||
    c.alertCode.toLowerCase().includes(search.toLowerCase()) ||
    c.screeningType.toLowerCase().includes(search.toLowerCase()) ||
    c.riskLevel.toLowerCase().includes(search.toLowerCase()) ||
    c.status.toLowerCase().includes(search.toLowerCase())
  )

  const ordered = [...filtered].sort(view.oldestFirst ? (a, b) => Date.parse(a.createdAt) - Date.parse(b.createdAt) : compareWorkQueue)

  const highRisk = cases.filter(c => c.riskLevel === 'HIGH' || c.riskLevel === 'CRITICAL')
  const pending = cases.filter(c => c.status === 'OPEN' || c.status === 'UNDER_REVIEW')
  const escalated = cases.filter(c => c.status === 'ESCALATED')

  return (
    <AuthGuard permission="compliance:view">
      <div style={{ padding: '28px 32px', maxWidth: '1400px', animation: 'fadeIn 0.2s ease-out' }}>
        <PageHeader
          title={t('AML Monitoring', 'AML Monitoring')}
          subtitle={t('Prevence praní špinavých peněz — monitoring transakcí a správa případů', 'Anti-Money Laundering — transaction monitoring & case management')}
          icon={<ShieldAlert size={20} aria-hidden="true" />}
          actions={<div style={{ display: 'flex', gap: '12px', alignItems: 'center' }}>
            <ServiceStatusBadge
              label="aml-service :8117"
              loading={loading}
              waking={waking}
              unavailable={unavailable}
              copy={{
                up: t('aml-service běží', 'aml-service is up'),
                idle: t('aml-service spí (scale-to-zero), probouzí se…', 'aml-service idle (scaled to zero), waking…'),
                down: t('aml-service neodpovídá', 'aml-service is not responding'),
                checking: t('Zjišťuji stav služby…', 'Checking service…'),
                unknown: t('Stav nasazení nelze ověřit', 'Deployment status is unknown'),
              }}
            />
            <button type="button" onClick={reload} disabled={loading} aria-busy={loading} aria-label={t('Obnovit AML případy', 'Refresh AML cases')} className="btn btn-secondary btn-sm">
              <RefreshCw size={14} aria-hidden="true" className={loading ? 'animate-spin' : ''} /> {t('Obnovit', 'Refresh')}
            </button>
          </div>}
        />

        {view.active && <div role="status">
          {t('Filtr tabulky', 'Table filter')} {view.status} {view.riskLevel} {view.unassigned && t('Bez řešitele', 'Unassigned')} {view.oldestFirst && t('Od nejstaršího', 'Oldest first')}
          {' '}<Link href="/aml" prefetch={false} onNavigate={clearQueueView}>{t('Zrušit filtr', 'Clear filter')}</Link>
        </div>}

        {showingRetainedSnapshot && <div role="status" aria-live="polite" style={{ marginBottom: 20 }}>
          <DataUnavailable kind={unavailable.kind} service={t('AML-service', 'AML-service')} feature={t('Aktualizace AML případů', 'AML case refresh')} lang={language} dense />
          <p style={{ margin: '6px 0 0', color: 'var(--text-tertiary)', fontSize: 11 }}>
            {t('Zobrazen je poslední úspěšný snapshot', 'Showing the last successful snapshot')}
            {lastSuccessfulAt ? ` (${lastSuccessfulAt.toLocaleString(numberLocale)})` : ''}.
            {' '}{t('Riziko, skóre i stav případu se od té doby mohly změnit.', 'Risk, score, and case status may have changed since then.')}
          </p>
        </div>}

        {loading && hasSnapshot && <p role="status" aria-live="polite" style={{ margin: '0 0 12px', color: 'var(--text-tertiary)', fontSize: 11 }}>
          {t('Aktualizuji AML případy; poslední snapshot zůstává dostupný.', 'Refreshing AML cases; the last snapshot remains available.')}
        </p>}

        {hasSnapshot && escalated.length > 0 && (
          <div style={{ marginBottom: '20px', padding: '12px 16px', borderRadius: '8px',
            background: 'var(--danger-bg)', border: '1px solid var(--danger-border)',
            display: 'flex', alignItems: 'center', gap: '10px' }}>
            <AlertOctagon size={16} style={{ color: 'var(--danger)', flexShrink: 0 }} />
            <span style={{ fontSize: '13px', fontWeight: 600, color: 'var(--danger-text)' }}>
              {escalated.length}{' '}
              {t(
                escalated.length > 1 && escalated.length < 5
                  ? 'AML případy byly eskalovány na compliance officera'
                  : escalated.length >= 5
                    ? 'AML případů bylo eskalováno na compliance officera'
                    : 'AML případ byl eskalován na compliance officera',
                escalated.length === 1 ? 'AML case escalated to a compliance officer' : 'AML cases escalated to a compliance officer',
              )}
            </span>
          </div>
        )}

        {hasSnapshot && <div className="grid-4" style={{ marginBottom: '24px' }}>
          {[
            { label: t('Případů celkem', 'Total Cases'), value: cases.length, icon: <ShieldAlert size={16} />, color: 'var(--accent)' },
            { label: t('Vysoké riziko', 'High Risk'), value: highRisk.length, icon: <AlertTriangle size={16} />, color: 'var(--danger)' },
            { label: t('Čeká na review', 'Pending Review'), value: pending.length, icon: <Clock size={16} />, color: 'var(--warning)' },
            { label: t('Eskalováno', 'Escalated'), value: escalated.length, icon: <AlertOctagon size={16} />, color: 'var(--danger)' },
          ].map(k => <StatCard key={k.label} label={k.label} value={k.value} icon={k.icon} tone={k.color === 'var(--danger)' ? 'danger' : k.color === 'var(--warning)' ? 'warning' : undefined} />)}
        </div>}

        <AmlCaseInvestigation key={investigationCaseId} initialCaseId={investigationCaseId} />

        <div className="card">
          <div style={{ padding: '16px 20px', borderBottom: '1px solid var(--border)', display: 'flex', gap: '10px', alignItems: 'center' }}>
            <div style={{ position: 'relative', flex: 1 }}>
              <Search size={13} aria-hidden="true" style={{ position: 'absolute', left: '10px', top: '50%', transform: 'translateY(-50%)', color: 'var(--text-tertiary)' }} />
              <input value={search} onChange={e => setSearch(e.target.value)} placeholder={t('Hledat jméno klienta, status, úroveň rizika…', 'Search customer name, status, risk level…')}
                aria-label={t('Hledat AML případy', 'Search AML cases')}
                style={{ width: '100%', paddingLeft: '30px', paddingRight: '12px', height: '32px', borderRadius: '6px',
                  border: '1px solid var(--border)', fontSize: '13px', background: 'var(--surface-2)', color: 'var(--text-primary)', outline: 'none' }} />
            </div>
          </div>
          {loading && !hasSnapshot ? (
            <div role="status" aria-live="polite" style={{ padding: '48px', textAlign: 'center', color: 'var(--text-tertiary)', fontSize: '13px' }}>
              <RefreshCw size={20} aria-hidden="true" className="animate-spin" style={{ marginBottom: '8px' }} /><div>{t('Načítám případy…', 'Loading cases…')}</div>
            </div>
          ) : unavailable && !hasSnapshot ? (
            // aml-service didn't answer through the BFF. Classify honestly — idle
            // (scale-to-zero, ADR-0057), not deployed, or a real outage — instead
            // of the old copy that falsely claimed the service was up.
            <DataUnavailable kind={unavailable.kind} service={t('AML-service', 'AML-service')} feature={t('AML monitoring', 'AML monitoring')} lang={language} />
          ) : filtered.length === 0 ? (
            <DataUnavailable
              kind="no_data"
              feature={t('AML případy', 'AML cases')}
              lang={language}
              detail={search || view.active
                ? t('Žádný případ neodpovídá zadanému filtru. Zkuste upravit hledaný výraz.', 'No case matches the filter. Try adjusting the search term.')
                : t('Služba běží, ale zadaný výběr zatím neobsahuje žádné AML případy.', 'The service is running, but the current result set contains no AML cases.')}
            />
          ) : (
            <table style={{ width: '100%', borderCollapse: 'collapse' }}>
              <thead><tr style={{ borderBottom: '1px solid var(--border)' }}>
                {[t('Případ / klient', 'Case / customer'), t('Screening', 'Screening'), t('Riziko', 'Risk'), t('Důvod alertu', 'Alert evidence'), t('Stav', 'Status'), t('Vlastník', 'Owner'), t('Aktualizováno', 'Updated')].map(h => (
                  <th key={h} style={{ padding: '10px 16px', textAlign: 'left', fontSize: '11px', fontWeight: 700, color: 'var(--text-tertiary)', textTransform: 'uppercase', letterSpacing: '0.05em' }}>{h}</th>
                ))}
              </tr></thead>
              <tbody>{ordered.map(c => {
                const name = nameOf(c)
                const open = ['OPEN', 'UNDER_REVIEW', 'ESCALATED'].includes(c.status)
                return (
                  <tr key={c.id} style={{ borderBottom: '1px solid var(--border)', cursor: 'pointer' }}
                    onClick={e => { if (!(e.target as HTMLElement).closest('a,button')) router.push(`/aml/${c.id}`) }}
                    onMouseEnter={e => e.currentTarget.style.background = 'var(--surface-2)'}
                    onMouseLeave={e => e.currentTarget.style.background = ''}>
                    <td style={{ padding: '12px 16px', fontSize: '12px', color: 'var(--text-primary)' }}>
                      <Link href={`/aml/${c.id}`} style={{ display: 'flex', alignItems: 'center', gap: 6, fontWeight: 600, color: 'var(--text-primary)', textDecoration: 'none' }} aria-label={`${t('Otevřít AML případ', 'Open AML case')} ${name ?? c.customerReference}`}><UserRoundSearch size={12} aria-hidden="true" />{name ?? (parties[c.partyId] === undefined ? t('Načítám jméno…', 'Loading name…') : t('Jméno nedostupné', 'Name unavailable'))}</Link>
                      <div style={{ marginTop: 2, color: 'var(--text-tertiary)', fontSize: 11, fontFamily: 'var(--font-mono)', overflowWrap: 'anywhere' }}>{c.customerReference}</div>
                      {open && <div style={{ marginTop: 2, fontSize: 11, color: caseAgeHours(c.createdAt) > 72 ? 'var(--danger-text)' : 'var(--text-tertiary)' }}>{t('otevřeno', 'open')} {formatCaseAge(caseAgeHours(c.createdAt), t)}</div>}
                      <div style={{ marginTop: 3, color: 'var(--text-tertiary)' }}><ShortId value={c.id} copyLabel={t('Kopírovat ID případu', 'Copy case ID')} /></div>
                      <div style={{ display: 'flex', gap: 6, marginTop: 8, flexWrap: 'wrap' }}>
                        <Link href={`/aml/${c.id}`} className="btn btn-primary btn-sm">{open ? t('Posoudit', 'Review') : t('Detail', 'Details')}</Link>
                        {open && <button type="button" className="btn btn-secondary btn-sm" onClick={() => setInvestigationCaseId(c.id)}>{t('Vazby v grafu', 'Explore graph')}</button>}
                      </div>
                    </td>
                    <td style={{ padding: '12px 16px', fontSize: '12px', color: 'var(--text-secondary)' }}>{c.screeningType.replaceAll('_', ' ')}</td>
                    <td style={{ padding: '12px 16px' }}>
                      <StatusBadge status={c.riskLevel} />
                    </td>
                    <td style={{ padding: '12px 16px', fontSize: '12px', maxWidth: 260 }}>
                      <div style={{ fontFamily: 'var(--font-mono)', fontWeight: 600, color: 'var(--text-primary)' }}>{c.alertCode}</div>
                      {c.alertDetail && <div style={{ marginTop: 3, color: 'var(--text-secondary)' }}>{c.alertDetail}</div>}
                    </td>
                    <td style={{ padding: '12px 16px' }}>
                      <StatusBadge status={c.status} label={c.status.replace('_', ' ')} />
                    </td>
                    <td style={{ padding: '12px 16px', fontSize: '12px', color: 'var(--text-secondary)' }}>
                      {c.assignedAnalyst ?? t('Nepřiřazeno', 'Unassigned')}
                      {c.decidedBy && <div style={{ marginTop: 3, color: 'var(--text-tertiary)' }}>{t('Rozhodl/a', 'Decided by')}: {c.decidedBy}</div>}
                    </td>
                    <td style={{ padding: '12px 16px', fontSize: '12px', color: 'var(--text-tertiary)' }}>{new Date(c.updatedAt).toLocaleString(numberLocale)}</td>
                  </tr>
                )
              })}</tbody>
            </table>
          )}
        </div>
      </div>
    </AuthGuard>
  )
}
