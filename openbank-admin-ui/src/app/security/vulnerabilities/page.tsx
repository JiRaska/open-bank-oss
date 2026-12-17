// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// ADR-0408 D3: the findings behind the top-bar count. Read-only. Triage, SLA and VEX
// verdicts stay in the ADR-0030 lifecycle (vex-triage issues + openbank-libs/governance/vex);
// this page only shows what runs and what is still unexplained.

import { useEffect, useMemo, useState } from 'react'
import { ShieldAlert, Search } from 'lucide-react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { classifyBffFailure, type BffFailure } from '@/lib/services/bff'
import { PageHeader } from '@/components/ui/PageHeader'
import { StatCard } from '@/components/ui/StatCard'
import { StatusBadge } from '@/components/ui/StatusBadge'
import type { Tone } from '@/components/ui/tone'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { Finding, PostureSummary, Severity } from '@/lib/security/vulnPosture'

type Payload = { summary: PostureSummary; findings: Finding[]; truncated: boolean }
const SEVERITY_TONE: Record<Severity, Tone> = { critical: 'danger', high: 'warning', medium: 'info' }
const ALL = '__ALL__'

export default function VulnerabilitiesPage() {
  const { t, language } = useLanguage()
  const [data, setData] = useState<Payload | null>(null)
  const [failure, setFailure] = useState<BffFailure | null>(null)
  const [query, setQuery] = useState('')
  const [severity, setSeverity] = useState<string>(ALL)
  const [kevOnly, setKevOnly] = useState(false)

  useEffect(() => {
    fetch('/api/security/vulns/findings', { cache: 'no-store' })
      .then(async r => {
        if (!r.ok) { setFailure(await classifyBffFailure(r) as BffFailure); return }
        setData(await r.json() as Payload)
      })
      .catch(() => setFailure('unreachable'))
  }, [])

  const rows = useMemo(() => {
    const q = query.trim().toLowerCase()
    return (data?.findings ?? []).filter(f =>
      (severity === ALL || f.severity === severity)
      && (!kevOnly || f.kev)
      && (!q || f.vulnId.toLowerCase().includes(q) || (f.title ?? '').toLowerCase().includes(q)
        || f.images.some(i => i.toLowerCase().includes(q)) || f.workloads.some(w => w.toLowerCase().includes(q))))
  }, [data, query, severity, kevOnly])

  const s = data?.summary
  const counted = (s?.state === 'ok' || s?.state === 'partial') && s.counts
  const ge = s?.state === 'partial' ? '≥' : ''
  return <AuthGuard permission="system:view"><div style={{ padding: '28px 32px', maxWidth: 1400 }}>
    <PageHeader
      icon={<ShieldAlert size={20} />}
      title={t('Zranitelnosti v běžícím clusteru', 'Vulnerabilities in the running cluster')}
      subtitle={t(
        'Trivy Operator skenuje každý běžící image. Počítá se každé CVE jednou, bez verdiktů VEX not_affected/fixed. Triage a SLA běží ve vex-triage (ADR-0030).',
        'Trivy Operator scans every running image. Each CVE counts once, minus VEX not_affected/fixed verdicts. Triage and SLA run in vex-triage (ADR-0030).')}
    />
    {failure && <DataUnavailable kind={failure} feature={t('Zranitelnosti v clusteru', 'Cluster vulnerabilities')} lang={language} />}
    {s?.state === 'partial' && s.coverage && <p role="status" data-testid="posture-partial">
      {t('Neúplné pokrytí', 'Incomplete coverage')}: {s.coverage.scanned}/{s.coverage.running}{' '}
      {t('běžících kontejnerů má report. Počty níže jsou spodní mez.', 'running containers have a report. Counts below are a lower bound.')}
    </p>}
    {s && s.state !== 'ok' && s.state !== 'partial' && <p role="alert" data-testid="posture-not-ok">
      {s.state === 'stale' ? t('Inventář není čerstvý', 'Inventory is not fresh') : t('Stav není znám', 'Posture unknown')}
      {' '}({s.reason}){s.observedAt ? ` — ${s.observedAt}` : ''}
    </p>}
    {counted && <div style={{ display: 'grid', gridTemplateColumns: 'repeat(5, minmax(0,1fr))', gap: 12, margin: '16px 0' }}>
      <StatCard label={t('Kritické', 'Critical')} value={`${ge}${s.counts!.critical}`} tone="danger" />
      <StatCard label={t('Vysoké', 'High')} value={`${ge}${s.counts!.high}`} tone="warning" />
      <StatCard label={t('Střední', 'Medium')} value={`${ge}${s.counts!.medium}`} tone="info" />
      <StatCard label="KEV" value={s.kev.state === 'ok' ? `${ge}${s.kev.count}` : t('neznámé', 'unknown')} tone="danger" />
      <StatCard label={t('Potlačeno VEX', 'Suppressed by VEX')} value={s.suppressedByVex === null ? '—' : `${ge}${s.suppressedByVex}`} />
    </div>}
    {counted && <>
      <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginBottom: 12 }}>
        <Search size={14} aria-hidden="true" />
        <input aria-label={t('Hledat', 'Search')} value={query} onChange={e => setQuery(e.target.value)}
          placeholder={t('CVE, image, workload…', 'CVE, image, workload…')} style={{ flex: 1, padding: 6 }} />
        <select aria-label={t('Závažnost', 'Severity')} value={severity} onChange={e => setSeverity(e.target.value)}>
          <option value={ALL}>{t('Vše', 'All')}</option>
          <option value="critical">Critical</option><option value="high">High</option><option value="medium">Medium</option>
        </select>
        <label><input type="checkbox" checked={kevOnly} onChange={e => setKevOnly(e.target.checked)} /> {t('Jen KEV', 'KEV only')}</label>
      </div>
      <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: 13 }}>
        <thead><tr style={{ textAlign: 'left' }}>
          <th>CVE</th><th>{t('Závažnost', 'Severity')}</th><th>{t('Popis', 'Title')}</th>
          <th>{t('Opraveno v', 'Fixed in')}</th><th>{t('Image', 'Images')}</th><th>{t('Workloady', 'Workloads')}</th>
        </tr></thead>
        <tbody>{rows.map(f => <tr key={f.vulnId} style={{ borderTop: '1px solid var(--border)' }}>
          <td style={{ fontFamily: 'monospace', whiteSpace: 'nowrap' }}>
            <a href={`https://osv.dev/vulnerability/${encodeURIComponent(f.vulnId)}`} target="_blank" rel="noopener noreferrer">{f.vulnId}</a>
            {f.kev && <> <StatusBadge status="KEV" tone="danger" /></>}
          </td>
          <td><StatusBadge status={f.severity} tone={SEVERITY_TONE[f.severity]} /></td>
          <td>{f.title ?? '—'}</td>
          <td style={{ fontFamily: 'monospace' }}>{f.fixedVersions.join(', ') || '—'}</td>
          <td title={f.images.join('\n')}>{f.images.length}</td>
          <td title={f.workloads.join('\n')}>{f.workloads.length}</td>
        </tr>)}</tbody>
      </table>
      {data?.truncated && <p>{t('Zobrazeno prvních 500 nálezů.', 'Showing the first 500 findings.')}</p>}
    </>}
  </div></AuthGuard>
}
