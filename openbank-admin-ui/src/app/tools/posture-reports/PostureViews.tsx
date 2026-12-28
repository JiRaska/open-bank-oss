// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// The server pages decide access and load the data; these views only render it, in the language
// the reader picked. Finding and fix texts come from the report as written and are not translated.

import Link from 'next/link'
import Markdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import { EmptyState, PageHeader, StatCard, StatusBadge } from '@/components/ui'
import { bi } from '@/lib/i18n/bilingual'
import { useLanguage, type Language } from '@/lib/i18n/LanguageContext'
import type { PostureSnapshot } from './posture-access'
import styles from './page.module.css'

const BASE = '/tools/posture-reports'
type Finding = PostureSnapshot['findings'][number]
type Fix = PostureSnapshot['fixes'][number]

function When({ at, language }: { at: string; language: Language }) {
  return <time dateTime={at}>{new Intl.DateTimeFormat(language === 'cs' ? 'cs-CZ' : 'en-GB', {
    dateStyle: 'medium', timeStyle: 'short', timeZone: 'Europe/Prague',
  }).format(new Date(at))}</time>
}

/** The report grades a fix in Czech; this is its top grade. */
const HIGH_RISK = bi('Vysoké', 'High')

function StaleNotice({ snapshot }: { snapshot: PostureSnapshot | null }) {
  const { t, language } = useLanguage()
  if (!snapshot?.stale) return null
  return <p role="status" className={`card ${styles.panel}`}>
    <StatusBadge status="STALE" tone="warning" label={t('Zastaralé', 'Out of date')} /> {t('Report je starší než dva dny, dnešní stav může být jiný. Poslední běh:', 'This report is more than two days old and may not match the current state. Latest run:')} <When at={snapshot.finished} language={language} />
  </p>
}

/** Says which part of the page the daily scan did not measure, and how old that part is. */
function ReviewNotice({ snapshot }: { snapshot: PostureSnapshot | null }) {
  const { t, language } = useLanguage()
  if (!snapshot?.review) return null
  const { finished, carried, measuredChecks } = snapshot.review
  return <p role="status" className={`card ${styles.panel}`}>
    {snapshot.reviewStale && <><StatusBadge status="STALE" tone="warning" label={t('Zastaralá revize', 'Review out of date')} />{' '}</>}
    {t(`Denní běh měří jen vybrané kontroly (${measuredChecks}). Ostatní údaje, včetně převzatých nálezů (${carried}), jsou z poslední úplné revize:`,
      `The daily run measures only selected checks (${measuredChecks}). Everything else, including carried-over findings (${carried}), comes from the last full review:`)} <When at={finished} language={language} />
  </p>
}

function ReviewDate({ snapshot }: { snapshot: PostureSnapshot }) {
  const { t, language } = useLanguage()
  if (!snapshot.review) return null
  return <p className={styles.note}>{t('Stav z úplné revize:', 'As of the full review:')} <When at={snapshot.review.finished} language={language} /></p>
}

function CarriedBadge({ item }: { item: Finding }) {
  const { t } = useLanguage()
  if (!item.carried) return null
  return <StatusBadge status="CARRIED" tone="neutral" label={t('Převzato z revize', 'From the review')} />
}

function SeverityBadge({ severity }: { severity: string }) {
  const { t } = useLanguage()
  const label = severity === 'high' ? t('Vysoká', 'High') : severity === 'medium' ? t('Střední', 'Medium') : severity
  return <StatusBadge status={severity} tone={severity === 'high' ? 'danger' : 'warning'} label={label} />
}

function EvidenceStatus({ status }: { status: 'pass' | 'fail' | 'partial' | 'unknown' }) {
  const { t } = useLanguage()
  const labels = {
    pass: t('Vyhovělo', 'Passed'),
    fail: t('Nevyhovělo', 'Failed'),
    partial: t('Částečný důkaz', 'Partial evidence'),
    unknown: t('Bez důkazu', 'No evidence'),
  }
  return <StatusBadge status={status} tone={status === 'pass' ? 'success' : 'warning'} label={labels[status]} />
}

function PlatformEvidence({ evidence }: { evidence: PostureSnapshot['platformEvidence'] }) {
  const { t, language } = useLanguage()
  if (!evidence) return null
  const sources = {
    configuration: t('Konfigurace', 'Configuration'),
    'operator-status': t('Stav operátoru', 'Operator status'),
    reconciliation: t('Porovnání živého stavu', 'Live reconciliation'),
    'runtime-audit': t('Auditní API', 'Audit API'),
    'restore-drill': t('Test obnovy', 'Restore drill'),
  }
  return <section className={`card ${styles.panel}`}>
    <h2>{t('Kontroly platformních technologií', 'Platform checks')}</h2>
    <p>{t('Čtení z Kubernetes API', 'Read from the Kubernetes API')} · <When at={evidence.observedAt} language={language} /></p>
    <table className="data-table">
      <thead><tr><th scope="col">{t('Kontrola', 'Check')}</th><th scope="col">{t('Zdroj', 'Source')}</th><th scope="col">{t('Stav', 'Status')}</th></tr></thead>
      <tbody>{evidence.checks.map(row => <tr key={row.check}>
        <th scope="row">{row.check}</th>
        <td>{sources[row.evidence]}</td>
        <td><EvidenceStatus status={row.status} /> {row.counts && t(
          `${row.counts.passed} vyhovělo · ${row.counts.failed} nevyhovělo · ${row.counts.unknown} bez důkazu`,
          `${row.counts.passed} passed · ${row.counts.failed} failed · ${row.counts.unknown} without evidence`,
        )}</td>
      </tr>)}</tbody>
    </table>
  </section>
}

export function PostureOverview({ snapshot }: { snapshot: PostureSnapshot | null }) {
  const { t, language } = useLanguage()
  return <div className={styles.page}>
    <PageHeader title={t('Privátní reporty', 'Private reports')} className={styles.header}
      subtitle={t('Bezpečnostní a compliance kontroly sandboxu', 'Sandbox security and compliance checks')}
      actions={<nav className={styles.actions} aria-label={t('Detail reportů', 'Report details')}>
        <Link className="btn btn-secondary btn-sm" href={`${BASE}/findings`}>{t('Všechny aktivní nálezy', 'All active findings')}</Link>
        <Link className="btn btn-secondary btn-sm" href={`${BASE}/matrix`}>{t('Úplná compliance matice', 'Full compliance matrix')}</Link>
        <Link className="btn btn-secondary btn-sm" href="/security/vulnerabilities">{t('Zranitelnosti běžících workloadů', 'Runtime workload vulnerabilities')}</Link>
        <Link className="btn btn-secondary btn-sm" href="/docs/control-tower">{t('Regulatorní kontroly a důkazy', 'Regulatory controls and evidence')}</Link>
      </nav>} />
    {!snapshot ? <EmptyState title={t('Přehled posledního běhu se nepodařilo načíst.', 'The latest run overview could not be loaded.')}
      description={t('Úplná matice je dostupná samostatně.', 'The full matrix is available separately.')} /> : <>
      <StaleNotice snapshot={snapshot} />
      <ReviewNotice snapshot={snapshot} />
      <section className={styles.stats} aria-label={t('Poslední běh', 'Latest run')}>
        <StatCard label={t('Poslední běh', 'Latest run')} hint={snapshot.run} className={styles.timestamp} value={<When at={snapshot.finished} language={language} />} />
        <StatCard label={t('Nové a znovu otevřené', 'New and reopened')} value={snapshot.findings.length} />
        <StatCard label={t('Aktivní zjištění', 'Active findings')} value={snapshot.active} tone={snapshot.active ? 'warning' : 'success'}
          hint={snapshot.review && t(`Převzato z revize: ${snapshot.review.carried}`, `From the review: ${snapshot.review.carried}`)} />
        <StatCard label={t('Neověřené kontroly', 'Unverified checks')} value={snapshot.unverified}
          hint={snapshot.review && t('Z poslední úplné revize', 'From the last full review')} />
      </section>

      <PlatformEvidence evidence={snapshot.platformEvidence} />
      {snapshot.coverage && <section className={`card ${styles.panel}`}>
        <h2>{t('Pokrytí denního skenu', 'Daily scan coverage')}</h2>
        <p>{t('Počty vycházejí z výsledků posledního běhu. U každé kontroly je uveden její rozsah.',
          'Counts come from the latest run. Each row lists the scope of its check.')}</p>
        <div className={styles.scroll}>
          <table className="data-table">
            <thead><tr>
              <th scope="col">{t('Kontrola Prowleru', 'Prowler check')}</th>
              <th scope="col">{t('Rozsah', 'Scope')}</th>
              <th scope="col">{t('Vyhovělo', 'Passed')}</th>
              <th scope="col">{t('Nevyhovělo', 'Failed')}</th>
            </tr></thead>
            <tbody>{snapshot.coverage.map(row => <tr key={`${row.scope}/${row.check}`}>
              <th scope="row">{row.check}</th>
              <td>{row.scope === 'eks-cluster' ? t('Sandboxový EKS cluster', 'Sandbox EKS cluster')
                : row.scope === 'backup-bucket' ? t('S3 bucket pro zálohy', 'S3 backup bucket')
                : row.scope === 'evidence-bucket' ? t('S3 bucket pro důkazy', 'S3 evidence bucket')
                : t(`Pody v namespace ${row.scope === 'ledger-pods' ? 'ledger' : row.scope.slice(10)}`,
                  `Pods in the ${row.scope === 'ledger-pods' ? 'ledger' : row.scope.slice(10)} namespace`)}</td>
              <td>{row.passed}</td><td>{row.failed}</td>
            </tr>)}</tbody>
          </table>
        </div>
      </section>}

      <section className={`card ${styles.panel}`}>
        <h2>{t('Nové nálezy', 'New findings')}</h2>
        {snapshot.findings.length === 0
          ? <p>{t('V tomto běhu nepřibyly žádné nové ani znovu otevřené nálezy.', 'This run added no new or reopened findings.')}</p>
          : <ul className={styles.entries}>{snapshot.findings.map(item => <li key={item.id}>
            <strong><Link href={`${BASE}/findings/${encodeURIComponent(item.id)}`}>{item.title}</Link></strong> <SeverityBadge severity={item.severity} />
            <p>{item.fact}</p>
            <p className={styles.note}>{item.triage
              ? <>{t('Triáž agenta', 'Agent triage')} · {item.triage}</> : t('Zatím bez triáže', 'Not triaged yet')}</p>
          </li>)}</ul>}
      </section>

      <section className={`card ${styles.panel}`}>
        <h2>{t('Mezery v CIS', 'CIS gaps')}</h2>
        <ReviewDate snapshot={snapshot} />
        <p className={styles.note}>{t('Důkaz znamená alespoň jednu naměřenou kontrolu. U částečného výsledku zbývá další kontrola nebo cíl.', 'Evidence means at least one measured check. A partial result still has a check or target left.')}</p>
        <div className={styles.scroll}>
          <table className="data-table"><thead><tr>
            <th>{t('Pohled', 'View')}</th><th>{t('S důkazem / celkem', 'With evidence / total')}</th><th>{t('Selhání', 'Failed')}</th>
            <th>{t('Částečný důkaz', 'Partial evidence')}</th><th>{t('Bez důkazu', 'No evidence')}</th><th>{t('Ruční / bez mapování', 'Manual / unmapped')}</th>
          </tr></thead>
          <tbody>{snapshot.cis.map(view => <tr key={view.title}>
            <th scope="row">{view.title}</th><td>{view.verified} / {view.total}</td>
            <td>{view.failed}</td><td>{view.partial}</td><td>{view.missing}</td><td>{view.manual}</td>
          </tr>)}</tbody></table>
        </div>
        {snapshot.cis.map(view => <details key={view.title} className={styles.gaps}>
          <summary>{view.title} · {t('důkazy k doplnění', 'evidence to add')}</summary>
          {view.gaps.length === 0 ? <p>{t('Žádné chybějící mapované důkazy.', 'No mapped evidence is missing.')}</p>
            : <ul className={styles.entries}>{view.gaps.map(gap => <li key={gap.id}>
              <strong>{gap.id}</strong> · {gap.reason}{/* raw-id-ok: a CIS control number such as 1.2.3, which is how the benchmark names it */}
            </li>)}</ul>}
        </details>)}
      </section>

      <section className={`card ${styles.panel}`}>
        <h2>{t('Nejlevnější opravy podle rizika', 'Cheapest fixes by risk')}</h2>
        <ReviewDate snapshot={snapshot} />
        <p className={styles.note}>{t('Doporučené kroky nad zjištěními z běhu. Náklad je odhad práce nebo provozního dopadu.', 'Recommended steps for the findings of this run. Cost is an estimate of work or operational impact.')}</p>
        {snapshot.fixes.length === 0 && <p>{t('Pro tento běh nejsou v přehledu otevřené položky s oceněným postupem.', 'This run has no open items with an estimated fix.')}</p>}
        <ol className={styles.entries}>{snapshot.fixes.map(fix => <li key={fix.id}>
          <strong>{fix.title}</strong> <StatusBadge status={fix.risk} tone={fix.risk === HIGH_RISK.cs ? 'danger' : 'warning'} label={fix.risk === HIGH_RISK.cs ? HIGH_RISK[language] : fix.risk} />
          <p>{fix.action}</p><p className={styles.note}>{fix.status} · {fix.cost}</p>
        </li>)}</ol>
      </section>
    </>}
  </div>
}

export function PostureFindings({ snapshot }: { snapshot: PostureSnapshot | null }) {
  const { t } = useLanguage()
  return <div className={styles.page}>
    <PageHeader title={t('Aktivní nálezy', 'Active findings')} className={styles.header}
      breadcrumb={<Link className="breadcrumb" href={BASE}>{t('Zpět na přehled', 'Back to overview')}</Link>} subtitle={snapshot && <code>{snapshot.run}</code>} />
    <StaleNotice snapshot={snapshot} />
    <ReviewNotice snapshot={snapshot} />
    <section className={`card ${styles.panel}`}>
      {!snapshot?.activeFindings ? <p role="status">{t('Detail aktivních nálezů se nepodařilo načíst.', 'The active findings could not be loaded.')}</p>
        : snapshot.activeFindings.length === 0 ? <p>{t('V aktuálním běhu nejsou žádné aktivní nálezy.', 'The current run has no active findings.')}</p>
          : <ul className={styles.entries}>{snapshot.activeFindings.map(item => <li key={item.id}>
            <Link href={`${BASE}/findings/${encodeURIComponent(item.id)}`}>{item.title}</Link> <CarriedBadge item={item} />
            <p>{item.fact}</p>
          </li>)}</ul>}
    </section>
  </div>
}

export function PostureFinding({ detail }: { detail: { item: Finding; run: string; fix: Fix | null } | null }) {
  const { t, language } = useLanguage()
  const back = <Link className="breadcrumb" href={`${BASE}/findings`}>{t('Zpět na aktivní nálezy', 'Back to active findings')}</Link>
  if (!detail) return <div className={styles.page}>
    <PageHeader title={t('Detail nálezu', 'Finding detail')} className={styles.header} breadcrumb={back} />
    <p role="status" className={`card ${styles.panel}`}>{t('Detail nálezu se nepodařilo načíst.', 'The finding could not be loaded.')}</p>
  </div>
  const { item, run, fix } = detail
  return <div className={styles.page}>
    <PageHeader title={item.title} className={styles.header} breadcrumb={back} subtitle={<code>{item.id}</code>} actions={<SeverityBadge severity={item.severity} />} />
    <section className={`card ${styles.panel}`}>
      <h2>{item.carried ? t('Důkaz z poslední úplné revize', 'Evidence from the last full review') : t('Důkaz z posledního běhu', 'Evidence from the latest run')}</h2><p>{item.fact}</p><code>{run}</code>
      {item.firstSeen && <p>{t('Otevřeno', 'Opened')} <When at={item.firstSeen} language={language} /></p>}
    </section>
    <section className={`card ${styles.panel}`}>
      <h2>{t('Triáž agenta', 'Agent triage')}</h2>
      <p>{item.triage || t('Pro toto otevření ještě není uložená triáž.', 'No triage is stored for this finding yet.')}</p>
      {item.triagedIn && <code>{item.triagedIn}</code>}
    </section>
    {fix && <section className={`card ${styles.panel}`}><h2>{t('Navržený postup', 'Proposed fix')}</h2><p>{fix.action}</p><p className={styles.note}>{fix.cost}</p></section>}
  </div>
}

export function PostureMatrix({ matrix, reportSite, snapshot }: { matrix: string | null; reportSite: string | null; snapshot?: PostureSnapshot | null }) {
  const { t, language } = useLanguage()
  const reportOrigin = reportSite && URL.canParse(reportSite) ? new URL(reportSite).origin : null
  return <div className={styles.page}>
    <PageHeader title={t('Úplná compliance matice', 'Full compliance matrix')} className={styles.header}
      breadcrumb={<Link className="breadcrumb" href={BASE}>{t('Zpět na přehled', 'Back to overview')}</Link>}
      actions={matrix && <a className="btn btn-secondary btn-sm" href={`${BASE}/matrix/download`}>{t('Stáhnout úplné CIS důkazy (JSON.gz)', 'Download full CIS evidence (JSON.gz)')}</a>} />
    <section className={`card ${styles.panel}`}>
      <h2>{t('CIS důkazy z denního běhu', 'CIS evidence from the daily run')}</h2>
      {snapshot?.missingCisCatalogs?.length ? <p role="status">{t('Edice nedostupné v obrazu scanneru', 'Editions unavailable in the scanner image')} · {snapshot.missingCisCatalogs.join(', ')}</p> : null}
      {snapshot?.cisEvidence?.length ? <>
        <StaleNotice snapshot={snapshot} />
        <p><When at={snapshot.finished} language={language} /></p>
        <table className="data-table">
          <thead><tr><th scope="col">CIS</th><th scope="col">{t('Požadavek', 'Control')}</th><th scope="col">{t('Rozsah důkazů', 'Evidence coverage')}</th><th scope="col">{t('Stav', 'Status')}</th></tr></thead>
          <tbody>{snapshot.cisEvidence.map(row => <tr key={JSON.stringify([row.benchmark, row.control])}>
            <td>{row.benchmark}</td><th scope="row">{row.control}</th><td>{row.expected ? `${row.measured} / ${row.expected} ${row.unit === 'checks' ? t('kontrol', 'checks') : t('cílů', 'targets')}` : t('Bez automatického mapování', 'No automated mapping')}</td>
            <td><EvidenceStatus status={row.status} /></td>
          </tr>)}</tbody>
        </table>
      </> : <p>{t('Pro tento běh nejsou dostupná schválená mapování na CIS.', 'No approved CIS mappings are available for this run.')}</p>}
      <p>{t('Úplná revize a soubor ke stažení jsou samostatný snapshot.', 'The full review and download are a separate snapshot.')}</p>
    </section>
    {matrix ? <article className={`card ${styles.panel} ${styles.matrix}`}>
      <Markdown skipHtml remarkPlugins={[remarkGfm]} components={{
        h1: ({ children }) => <h2>{children}</h2>,
        img: () => null,
        table: ({ children }) => <div className={styles.scroll}><table className="data-table">{children}</table></div>,
        a: ({ href, children }) => {
          const url = href && URL.canParse(href) ? new URL(href) : null
          if (!url || url.protocol !== 'https:' || url.username || url.password) return <>{children}</>
          return url.origin === reportOrigin ? <Link href={BASE}>{children}</Link> : <a href={url.href} rel="noreferrer">{children}</a>
        },
      }}>{matrix}</Markdown>
    </article> : <p role="status" className={`card ${styles.panel}`}>{t('Úplnou matici se nepodařilo načíst.', 'The full matrix could not be loaded.')}</p>}
  </div>
}
