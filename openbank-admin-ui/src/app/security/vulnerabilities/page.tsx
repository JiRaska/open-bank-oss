// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// ADR-0408 D3: the findings behind the top-bar count. Read-only. Triage, SLA and VEX
// verdicts stay in the ADR-0030 lifecycle (vex-triage issues + openbank-libs/governance/vex);
// this page only shows what runs and what is still unexplained.

import { Suspense, useEffect, useMemo, useState } from 'react'
import { usePathname, useRouter, useSearchParams } from 'next/navigation'
import { ShieldAlert, Search } from 'lucide-react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { classifyBffFailure, type BffFailure } from '@/lib/services/bff'
import { PageHeader } from '@/components/ui/PageHeader'
import { StatCard } from '@/components/ui/StatCard'
import { StatusBadge } from '@/components/ui/StatusBadge'
import type { Tone } from '@/components/ui/tone'
import { bi, type Bilingual } from '@/lib/i18n/bilingual'
import { useLanguage, type Language } from '@/lib/i18n/LanguageContext'
import type { Finding, PostureSummary, Severity } from '@/lib/security/vulnPosture'
import { VulnZoneMap, zoneBarView } from '@/components/security/VulnZones'
import { VulnTriageNotes } from '@/components/security/VulnTriageNotes'
import { ZONE_IDS, type ZoneKey, type ZoneSummary, type ProtectionCoverage } from '@/lib/security/vulnZones'
import { CLOCKS, type Clock, type Window, type RemediationMetrics } from '@/lib/security/remediationMetrics'
import type { DigestCoverage, ExactScanCoverage } from '@/lib/security/vulnFindingsFile'
import type { Impact, Verdict } from '@/lib/security/vulnImpact'

type Row = Finding & { impact: Impact | null; zones: ZoneKey[] }
type ImpactCounts = { act: number; plan: number; verify: number; low: number; notApplicable: number }
type Payload = { summary: PostureSummary; findings: Row[]; truncated: boolean; impactAt: string | null; impactCounts: ImpactCounts | null; zones: ZoneSummary | null; actByZone: Record<ZoneKey, number> | null; protection?: (ProtectionCoverage & { observedAt: string }) | null; digestCoverage?: (DigestCoverage & { observedAt: string }) | null; remediation?: RemediationMetrics | null; exactScanCoverage?: (ExactScanCoverage & { observedAt: string }) | null }
const VERDICT: Record<Verdict, { cs: string; en: string; tone: Tone }> = {
  affects: { cs: 'Týká se nás', en: 'Affects us', tone: 'danger' },
  conditional: { cs: 'Jen při zapnuté funkci', en: 'Only if a feature is on', tone: 'warning' },
  unverified: { cs: 'Neověřeno', en: 'Not verified', tone: 'neutral' },
  dormant: { cs: 'Jen přibalené', en: 'Only bundled', tone: 'info' },
  not_applicable: { cs: 'Netýká se naší platformy', en: 'Not our platform', tone: 'success' },
}
const PLATFORM: Record<string, Bilingual> = {
  '32bit-only': bi('jen 32bitové systémy', '32-bit systems only'), 'windows-only': bi('jen Windows', 'Windows only'),
  'macos-only': bi('jen macOS', 'macOS only'), 'x86-only': bi('jen procesory x86', 'x86 processors only'),
}
/** The evidence behind a verdict, in words: the reader must be able to disagree with it. */
function reason(i: Impact, language: Language): string {
  const out: string[] = []
  if (i.verdict === 'not_applicable') out.push(`${language === 'cs' ? 'Platí' : 'Applies to'} ${PLATFORM[i.facts?.platform ?? '']?.[language] ?? i.facts?.platform}; ${language === 'cs' ? 'takový uzel nemáme' : 'we run no such node'}`)
  else {
    const n = i.usage
    out.push(language === 'cs' ? `Image: načteno ${n['in-use']}, nenačteno ${n['not-loaded']}, neměřeno ${n.unknown}`
      : `Images: loaded ${n['in-use']}, not loaded ${n['not-loaded']}, not measured ${n.unknown}`)
    if (i.verdict === 'conditional') out.push(`${language === 'cs' ? 'Podmínka' : 'Condition'}: ${i.facts?.feature}`)
    if (i.exposed) out.push(language === 'cs' ? 'Za veřejnou adresou' : 'Behind a public route')
  }
  if (i.kev) out.push(language === 'cs' ? 'KEV: opravit přednostně' : 'KEV: fix first')
  else if (i.epss !== null && i.epss >= 0.1) out.push(`EPSS ${Math.round(i.epss * 100)} %`)
  return out.join(' · ')
}
const SEVERITY_TONE: Record<Severity, Tone> = { critical: 'danger', high: 'warning', medium: 'info' }
const ALL = '__ALL__'
const CLOCK_LABELS: Record<Clock, Bilingual> = {
  detect: bi('Zjištění', 'Detection'), assess: bi('Vyhodnocení', 'Assessment'), mitigate: bi('Mitigace', 'Mitigation'),
  build: bi('Sestavení opravy', 'Fix build'), deploy: bi('Nasazení', 'Deployment'), verify: bi('Ověření', 'Verification'),
  repair: bi('Oprava až ověření', 'Fix available to verified'),
}
function duration(seconds: number | null, language: Language): string {
  if (seconds === null) return language === 'cs' ? 'Neměřeno' : 'Not measured'
  const format = new Intl.NumberFormat(language === 'cs' ? 'cs-CZ' : 'en-GB', { maximumFractionDigits: 1 })
  if (seconds < 60) return `${format.format(seconds)} s`
  if (seconds < 3600) return `${format.format(seconds / 60)} min`
  if (seconds < 86400) return `${format.format(seconds / 3600)} h`
  return `${format.format(seconds / 86400)} d`
}
function RemediationTimes({ metrics }: { metrics: RemediationMetrics | null | undefined }) {
  const { t, language } = useLanguage()
  const [window, setWindow] = useState<Window>('30d')
  return <section aria-label={t('Časy nápravy', 'Remediation times')} style={{ margin: '16px 0' }}>
    <h2>{t('Časy nápravy', 'Remediation times')}</h2>
    {!metrics ? <p>{t('Čerstvá agregovaná evidence zatím není k dispozici.', 'Fresh aggregate evidence is not yet available.')}</p> : <>
      <p>{t('Časy z doložených milníků. Chybějící údaje nejsou započtené do percentilů.', 'Elapsed times from evidenced milestones. Missing samples are excluded from percentiles.')} · {t('Ověřeno', 'Observed')}: {metrics.observedAt}</p>
      <label>{t('Období', 'Period')}{' '}
        <select value={window} onChange={e => setWindow(e.target.value === '90d' ? '90d' : '30d')}>
          <option value="30d">{t('30 dní', '30 days')}</option><option value="90d">{t('90 dní', '90 days')}</option>
        </select>
      </label>
      <table style={{ width: '100%', fontSize: 13, borderCollapse: 'collapse', marginTop: 8 }}>
        <thead><tr style={{ textAlign: 'left' }}>
          <th>{t('Milník', 'Clock')}</th><th>{t('Medián', 'Median')}</th><th>P95</th><th>Max</th>
          <th>{t('Vzorky', 'Samples')}</th><th>{t('Chybí', 'Missing')}</th>
        </tr></thead>
        <tbody>{CLOCKS.map(clock => {
          const stats = metrics[window][clock]
          return <tr key={clock} style={{ borderTop: '1px solid var(--border)' }}>
            <td>{CLOCK_LABELS[clock][language]}</td><td>{duration(stats.medianSeconds, language)}</td>
            <td>{duration(stats.p95Seconds, language)}</td><td>{duration(stats.maxSeconds, language)}</td>
            <td>{stats.sampleCount}</td><td>{stats.missingCount}</td>
          </tr>
        })}</tbody>
      </table>
    </>}
  </section>
}

export default function VulnerabilitiesPage() {
  return <Suspense fallback={null}><Vulnerabilities /></Suspense>
}

function Vulnerabilities() {
  const { t, language } = useLanguage()
  const [data, setData] = useState<Payload | null>(null)
  const [failure, setFailure] = useState<BffFailure | null>(null)
  const [query, setQuery] = useState('')
  const [severity, setSeverity] = useState<string>(ALL)
  const [kevOnly, setKevOnly] = useState(false)
  const [impact, setImpact] = useState<string>(ALL)
  // The zone lives in the URL: the top bar links to it, also while this page is open.
  const router = useRouter()
  const pathname = usePathname()
  const param = useSearchParams().get('zone')
  const zones = zoneBarView(data?.zones)
  // A link to a zone must not empty the list when there is no zone map, or nothing left to place.
  const zoneKeys: ZoneKey[] = zones ? [...ZONE_IDS, ...(zones.unplaced ? ['unplaced' as const] : [])] : []
  const zone = zoneKeys.find(z => z === param) ?? null
  const setZone = (z: ZoneKey | null) => router.replace(z ? `${pathname}?zone=${z}` : pathname, { scroll: false })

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
      (severity === ALL || (severity === 'unrated' ? !!f.unrated : !f.unrated && f.severity === severity))
      && (!kevOnly || f.kev)
      && (!zone || f.zones.includes(zone))
      && (impact === ALL || (f.impact && String(f.impact.priority ?? 'na') === impact))
      && (!q || f.vulnId.toLowerCase().includes(q) || (f.title ?? '').toLowerCase().includes(q)
        || f.images.some(i => i.toLowerCase().includes(q)) || f.workloads.some(w => w.toLowerCase().includes(q))))
  }, [data, query, severity, kevOnly, impact, zone])

  const s = data?.summary
  const counted = (s?.state === 'ok' || s?.state === 'partial') && s.counts
  const fullScanComplete = data?.digestCoverage?.complete === true && data?.exactScanCoverage?.complete === true
  const ge = s?.state === 'partial' || !fullScanComplete ? '≥' : ''
  const publicZone = zones?.zones.find(z => z.id === 'internet')
  const publicBound = publicZone && (zones?.unplaced || publicZone.scanned < publicZone.running || ge === '≥') ? '≥' : ''
  const publicCounts = publicZone && publicZone.scanned > 0 ? publicZone.counts : null
  const publicCritical = publicCounts?.critical
  const publicHigh = publicCounts?.high
  return <AuthGuard permission="vulns:detail"><div style={{ padding: '28px 32px', maxWidth: 1400 }}>
    <PageHeader
      icon={<ShieldAlert size={20} />}
      title={t('Bezpečnostní stav', 'Security posture')}
      subtitle={t(
        'Trivy Operator a úplné skeny image a Java sbírají nálezy z běžících image. Počítá se každé CVE jednou, bez verdiktů VEX not_affected. Triage a SLA běží ve vex-triage (ADR-0030).',
        'Trivy Operator and full image and Java scans collect findings from running images. Each CVE counts once, minus VEX not_affected verdicts. Triage and SLA run in vex-triage (ADR-0030).')}
    />
    {failure && <DataUnavailable kind={failure} feature={t('Zranitelnosti v clusteru', 'Cluster vulnerabilities')} lang={language} />}
    {s?.state === 'partial' && s.coverage && <p role="status" data-testid="posture-partial">
      {t('Neúplné pokrytí', 'Incomplete coverage')}: {s.coverage.scanned}/{s.coverage.running}{' '}
      {t('běžících kontejnerů má report. Počty níže jsou spodní mez.', 'running containers have a report. Counts below are a lower bound.')}
    </p>}
    {counted && !fullScanComplete && <p role="status" data-testid="posture-scan-scope-partial">
      {t('Úplný sken přesného digestu a platformy ještě není doložen pro všechny běžící kontejnery. Počty nálezů jsou spodní mez.', 'Full scans of the exact digest and platform are not yet evidenced for every running container. Finding counts are lower bounds.')}
    </p>}
    {s && s.state !== 'ok' && s.state !== 'partial' && <p role="alert" data-testid="posture-not-ok">
      {s.state === 'stale' ? t('Inventář není čerstvý', 'Inventory is not fresh') : t('Stav není znám', 'Posture unknown')}
      {' '}({s.reason}){s.observedAt ? ` — ${s.observedAt}` : ''}
    </p>}
    {counted && <section aria-label={t('Veřejná expozice', 'Internet exposure')} style={{ margin: '16px 0' }}>
      <h2>{t('Veřejná expozice', 'Internet exposure')}</h2>
      <p>{t('Nálezy v image veřejně dostupných workloadů. Zneužitelnost konkrétní zranitelné funkce vyžaduje samostatné důkazy.',
        'Findings in images of internet-facing workloads. Exploitability of a vulnerable function requires separate evidence.')}</p>
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(160px, 1fr))', gap: 12 }}>
        <StatCard label={t('Veřejné kritické', 'Public Critical')} tone="danger" value={publicCritical !== undefined ? `${publicBound}${publicCritical}` : t('Neznámé', 'Unknown')} />
        <StatCard label={t('Veřejné vysoké', 'Public High')} tone="warning" value={publicHigh !== undefined ? `${publicBound}${publicHigh}` : t('Neznámé', 'Unknown')} />
        <StatCard label={t('Pokrytí skenu', 'Scan coverage')} value={s.coverage ? `${s.coverage.scanned}/${s.coverage.running}` : t('Neznámé', 'Unknown')} />
        <StatCard label={t('Pokrytí reporty přesného digestu', 'Exact digest report coverage')} value={data?.digestCoverage ? `${data.digestCoverage.scanned}/${data.digestCoverage.running}` : t('Neznámé', 'Unknown')} tone={data?.digestCoverage?.complete ? 'success' : 'warning'} />
        <StatCard
          label={t('Pokrytí úplným skenem image a Java', 'Full image and Java scan coverage')}
          value={data?.exactScanCoverage?.cacheAvailable ? `${data.exactScanCoverage.scanned}/${data.exactScanCoverage.running}` : t('Neznámé', 'Unknown')}
          tone={data?.exactScanCoverage?.complete ? 'success' : 'warning'}
        />
        <StatCard label={t('Medián mitigace (30 dní)', 'Median time to mitigate (30d)')} value={duration(data?.remediation?.['30d'].mitigate.medianSeconds ?? null, language)} />
      </div>
      {data?.digestCoverage && <p>{t('Reporty operátoru a úplných skenů odpovídající přesnému digestu kontejneru', 'Operator and full-scan reports matching the exact running container digest')} · {t('Neznámý digest', 'Unknown digest')}: {data.digestCoverage.unknownDigest} · {t('Ověřeno', 'Observed')}: {data.digestCoverage.observedAt}</p>}
      {data?.exactScanCoverage?.cacheAvailable && <p>
        {t('Úplný Trivy sken image a Java odpovídající běžícímu digestu a platformě uzlu', 'Full Trivy image and Java scan matching the running digest and node platform')}
        {' · '}{t('Neznámá identita', 'Unknown identity')}: {data.exactScanCoverage.unknownIdentity}
        {' · '}{t('Ověřeno', 'Observed')}: {data.exactScanCoverage.observedAt}
        {data.exactScanCoverage.complete && <> · {t('Nejstarší report', 'Oldest report')}: {data.exactScanCoverage.oldestReportAt}
          {' · '}{t('Nejstarší databáze CVE', 'Oldest CVE database')}: {data.exactScanCoverage.oldestDatabaseUpdatedAt}</>}
      </p>}
      <details style={{ marginTop: 16 }}>
        <summary>{t('Ochranné vrstvy a jejich ověření', 'Protection layers and evidence')}</summary>
        <p>{t('Veřejné požadavky mohou procházet vstupní proxy a WAF. Chráněná API vyžadují autentizaci a autorizaci podle daného endpointu. Interní služby podléhají síťové segmentaci.',
          'Public requests can traverse the edge proxy and WAF. Protected APIs require endpoint-specific authentication and authorization. Internal services are subject to network segmentation.')}</p>
        {data?.protection ? <div>
          <p>{t('Ověřeno podle stavu Kubernetes HTTPRoute a přijatých Envoy policies', 'Observed Kubernetes HTTPRoute and accepted Envoy policy status')} · {data.protection.observedAt}</p>
          <ul>
            <li>{t('Přijaté HTTPRoute', 'Accepted HTTPRoutes')}: {data.protection.acceptedHttpRoutes}</li>
            <li>{t('Přímé cíle blokujícího Coraza policy', 'Direct targets of blocking Coraza policy')}: {data.protection.blockingCorazaTargets}</li>
            <li>{t('Přímé cíle fail-closed extAuth', 'Direct targets of fail-closed extAuth')}: {data.protection.failClosedExtAuthTargets}</li>
          </ul>
          <p>{t('Počty nezahrnují ingress, zděděné policy ani autentizaci aplikací. Přijetí policy nedokládá účinnost proti konkrétní CVE.', 'Counts exclude ingress, inherited policies, and application authentication. Accepted policy status does not establish effectiveness against a specific CVE.')}</p>
        </div> : <p>{t('Aktuální stav ochranných politik není k dispozici.', 'Current protection policy evidence unavailable.')}</p>}
        <p>{t('Úplné blokující pokrytí všech veřejných tras a účinnost WAF proti konkrétním CVE zde zatím nejsou měřeny.',
          'Complete blocking coverage across public routes and WAF effectiveness against individual CVEs are not yet measured here.')}</p>
      </details>
      <RemediationTimes metrics={data?.remediation} />
      <h2>{t('Celá infrastruktura', 'Entire infrastructure')}</h2>
    </section>}
    {counted && <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(145px,1fr))', gap: 12, margin: '16px 0' }}>
      <StatCard label={t('Kritické', 'Critical')} value={`${ge}${s.counts!.critical}`} tone="danger" />
      <StatCard label={t('Vysoké', 'High')} value={`${ge}${s.counts!.high}`} tone="warning" />
      <StatCard label={t('Střední', 'Medium')} value={`${ge}${s.counts!.medium}`} tone="info" />
      <StatCard label="KEV" value={s.kev.state === 'ok' ? `${ge}${s.kev.count}` : t('neznámé', 'unknown')} />
      <StatCard label={t('Bez závažnosti', 'Unrated')} value={`${ge}${s.unrated ?? '?'}`} />
      <StatCard label={t('Potlačeno VEX', 'Suppressed by VEX')} value={s.suppressedByVex === null ? '—' : `${ge}${s.suppressedByVex}`} />
    </div>}
    {counted && zones && <VulnZoneMap summary={zones} act={data?.actByZone ?? null} selected={zone} onSelect={setZone} />}
    {counted && data?.impactCounts && <section aria-label={t('Dopad na nás', 'Impact on us')} data-testid="impact-summary" style={{ margin: '4px 0 16px' }}>
      <h2 style={{ fontSize: 15, fontWeight: 700, margin: '0 0 4px' }}>{t('Dopad na nás', 'Impact on us')}</h2>
      <p style={{ fontSize: 13, color: 'var(--text-secondary)', margin: '0 0 10px' }}>
        {t('Agent vytáhl podmínky zneužití z advisory, pravidla je porovnala s tím, co v kontejnerech běží. Počty nahoře to nemění, nález odebere jen schválený verdikt VEX.',
          'The agent extracted exploit preconditions from advisories; rules compared them with what runs in the containers. The counts above do not change: only an approved VEX verdict removes a finding.')}
        {data.impactAt && ` ${t('Vyhodnoceno', 'Assessed')}: ${new Date(data.impactAt).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')}`}
      </p>
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(5, minmax(0,1fr))', gap: 12 }}>
        <StatCard label={t('Řešit hned', 'Act now')} value={`${ge}${data.impactCounts.act}`} tone="danger" />
        <StatCard label={t('Naplánovat', 'Plan')} value={`${ge}${data.impactCounts.plan}`} tone="warning" />
        <StatCard label={t('Ověřit', 'Verify')} value={`${ge}${data.impactCounts.verify}`} />
        <StatCard label={t('Nízký dopad', 'Low impact')} value={`${ge}${data.impactCounts.low}`} tone="info" />
        <StatCard label={t('Netýká se nás', 'Does not apply')} value={`${ge}${data.impactCounts.notApplicable}`} tone="success" />
      </div>
    </section>}
    <VulnTriageNotes />
    {counted && !data?.impactCounts && <p role="status">{t('Dopad zatím není vyhodnocený.', 'Impact has not been assessed yet.')}</p>}
    {counted && <>
      <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginBottom: 12 }}>
        <Search size={14} aria-hidden="true" />
        <input aria-label={t('Hledat', 'Search')} value={query} onChange={e => setQuery(e.target.value)}
          placeholder={t('CVE, image, workload…', 'CVE, image, workload…')} style={{ flex: 1, padding: 6 }} />
        <select aria-label={t('Závažnost', 'Severity')} value={severity} onChange={e => setSeverity(e.target.value)}>
          <option value={ALL}>{t('Vše', 'All')}</option>
          <option value="critical">Critical</option><option value="high">High</option><option value="medium">Medium</option>
          <option value="unrated">{t('Bez závažnosti', 'Unrated')}</option>
        </select>
        {zones && <select aria-label={t('Zóna', 'Zone')} value={zone ?? ALL} onChange={e => setZone(zoneKeys.find(z => z === e.target.value) ?? null)}>
          <option value={ALL}>{t('Zóna: vše', 'Zone: all')}</option>
          <option value="internet">{t('Veřejné', 'Public')}</option><option value="staff">{t('Za přihlášením', 'Behind sign-in')}</option>
          <option value="inside">{t('Uvnitř', 'Inside')}</option><option value="vault">{t('Trezor', 'Vault')}</option>
          {zones.unplaced && <option value="unplaced">{t('Nezařazeno', 'Not placed')}</option>}
        </select>}
        {data?.impactCounts && <select aria-label={t('Dopad', 'Impact')} value={impact} onChange={e => setImpact(e.target.value)}>
          <option value={ALL}>{t('Dopad: vše', 'Impact: all')}</option>
          <option value="1">{t('Řešit hned', 'Act now')}</option><option value="2">{t('Naplánovat', 'Plan')}</option>
          <option value="3">{t('Ověřit', 'Verify')}</option><option value="4">{t('Nízký dopad', 'Low impact')}</option>
          <option value="na">{t('Netýká se nás', 'Does not apply')}</option>
        </select>}
        <label><input type="checkbox" checked={kevOnly} onChange={e => setKevOnly(e.target.checked)} /> {t('Jen KEV', 'KEV only')}</label>
      </div>
      <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: 13 }}>
        <thead><tr style={{ textAlign: 'left' }}>
          <th>CVE</th><th>{t('Závažnost', 'Severity')}</th><th>{t('Dopad na nás', 'Impact on us')}</th><th>{t('Popis', 'Title')}</th>
          <th>{t('Opraveno v', 'Fixed in')}</th><th>{t('Image', 'Images')}</th><th>{t('Workloady', 'Workloads')}</th>
        </tr></thead>
        <tbody>{rows.map(f => <tr key={f.vulnId} style={{ borderTop: '1px solid var(--border)' }}>
          <td style={{ fontFamily: 'monospace', whiteSpace: 'nowrap' }}>
            <a href={`https://osv.dev/vulnerability/${encodeURIComponent(f.vulnId)}`} target="_blank" rel="noopener noreferrer">{f.vulnId}</a>
            {f.kev && <> <StatusBadge status="KEV" tone="neutral" /></>}
          </td>
          <td>{f.unrated
            ? <StatusBadge status="unrated" label={t('Bez závažnosti', 'Unrated')} tone="neutral" />
            : <StatusBadge status={f.severity} tone={SEVERITY_TONE[f.severity]} />}</td>
          <td style={{ minWidth: 220, padding: '6px 10px 6px 0' }}>{f.impact ? <>
            <StatusBadge status={f.impact.verdict} label={VERDICT[f.impact.verdict][language === 'cs' ? 'cs' : 'en']} tone={VERDICT[f.impact.verdict].tone} />
            {f.impact.raised && <> <StatusBadge status="raised" label={t('Povýšeno', 'Raised')} tone="danger" /></>}
            <div style={{ fontSize: 11, color: 'var(--text-secondary)', marginTop: 2 }}>{reason(f.impact, language)}</div>
          </> : '—'}</td>
          <td>{f.title ?? '—'}{language === 'cs' && f.impact?.facts?.whyCs && <div style={{ fontSize: 11, color: 'var(--text-secondary)' }}>{f.impact.facts.whyCs}</div>}</td>
          <td style={{ fontFamily: 'monospace' }}>{f.fixedVersions.join(', ') || '—'}</td>
          <td title={f.images.join('\n')}>{f.images.length}</td>
          <td title={f.workloads.join('\n')}>{f.workloads.length}</td>
        </tr>)}</tbody>
      </table>
      {data?.truncated && <p>{t('Zobrazeno prvních 2000 nálezů.', 'Showing the first 2000 findings.')}</p>}
    </>}
  </div></AuthGuard>
}
