// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useEffect, useState } from 'react'
import { useSession } from 'next-auth/react'
import { Clock, RefreshCw } from 'lucide-react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { PageHeader } from '@/components/ui/PageHeader'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { JobOutcome, ScheduledJobsSnapshot } from '@/lib/observability/scheduledJobs'
import { classifyBffFailure } from '@/lib/services/bff'

import { attention, category, durationMs, jobFlags, retainSnapshots } from '@/lib/observability/jobTimeline'
import { Comparison } from './JobInspector'
import { BankCalendar } from './BankCalendar'
import { duration, JobTimeline } from './JobTimeline'

export default function ScheduledJobsPage() {
  const { data, status } = useSession()
  const user = data?.user
  // A session update can arrive while the tab remains visible. Unmount the prior
  // projection synchronously, including any outstanding request for audit data.
  const scope = JSON.stringify([user?.id, user?.authTime, [...(user?.roles ?? [])].sort()])
  return (
    <AuthGuard permission="jobs:view">
      {status === 'authenticated' && user?.id && !user.error && <JobsView key={scope} />}
    </AuthGuard>
  )
}

function JobsView() {
  const { t, language } = useLanguage()
  const [snapshot, setSnapshot] = useState<ScheduledJobsSnapshot>()
  const [error, setError] = useState<UnavailableKind>()
  const [filter, setFilter] = useState<'all' | keyof ReturnType<typeof jobFlags>>('all')
  const [domain, setDomain] = useState('all')
  const [impact, setImpact] = useState('all')
  const [evidence, setEvidence] = useState(false)
  const [loading, setLoading] = useState(true)

  useEffect(() => {
    if (!loading || document.hidden) return
    const controller = new AbortController()
    async function load() {
      try {
        const response = await fetch('/api/observability/scheduled-jobs' + (evidence ? '?evidence=analytics' : ''), {
          cache: 'no-store', signal: controller.signal, headers: { 'X-Job-Calendar': 'include' },
        })
        if (!response.ok) {
          const kind = await classifyBffFailure(response)
          if (!controller.signal.aborted) {
            setSnapshot(undefined)
            setError(kind)
          }
          return
        }
        const data: ScheduledJobsSnapshot = await response.json()
        if (!controller.signal.aborted) {
          setSnapshot(previous => retainSnapshots(data, previous))
          setError(undefined)
        }
      } catch {
        if (!controller.signal.aborted) {
          setSnapshot(undefined)
          setError('unreachable')
        }
      } finally {
        if (!controller.signal.aborted) setLoading(false)
      }
    }
    void load()
    return () => controller.abort()
  }, [loading, evidence])

  // Drop the previous operator's projection when the tab is hidden. Re-authorize
  // on return. No polling, scheduler calls or network activity on filter changes.
  useEffect(() => {
    function refresh() {
      if (document.hidden) {
        setLoading(false)
        setEvidence(false)
        setSnapshot(undefined)
      }
      else setLoading(true)
    }
    document.addEventListener('visibilitychange', refresh)
    return () => document.removeEventListener('visibilitychange', refresh)
  }, [])

  const format = new Intl.DateTimeFormat(language === 'cs' ? 'cs-CZ' : 'en-GB', {
    dateStyle: 'medium', timeStyle: 'medium', timeZone: 'UTC',
  })
  const time = (value: string | null) => value ? <time dateTime={value}>{format.format(new Date(value))}</time> : '—'
  const outcomes: Record<JobOutcome, string> = {
    SUCCEEDED: t('Úspěch', 'Succeeded'), FAILED: t('Selhání', 'Failed'), RUNNING: t('Probíhá', 'Running'),
    SKIPPED: t('Přeskočeno', 'Skipped'), PARTIAL: t('Částečný úspěch', 'Partial success'), UNKNOWN: t('Neznámý', 'Unknown'),
  }
  const states = {
    empty: t('Žádné úlohy v pilotu', 'No pilot jobs found'),
    unavailable: t('Zdroj je nedostupný', 'Source unavailable'),
    unconfigured: t('Zdroj není nastaven', 'Source not configured'),
    available: t('Dostupný', 'Available'),
  }
  const now = Date.parse(snapshot?.observedAt ?? '')
  const filters = {
    all: t('Vše', 'All'), drift: t('Nesoulad', 'Drift'), overdue: t('Po termínu', 'Overdue'), failed: t('Selhalo', 'Failed'),
    running: t('Právě běží', 'Running'), paused: t('Pozastaveno', 'Paused'),
  }
  const unknown = t('Neurčeno', 'Unclassified')
  const domains = {
    interest: t('Úroky', 'Interest'), analytics: t('Analytika', 'Analytics'),
    controls: t('Interní kontroly', 'Internal controls'), channels: t('Digitální kanály', 'Digital channels'), unknown,
  }
  const impacts = {
    direct: t('Přímý', 'Direct'), indirect: t('Nepřímý', 'Indirect'),
    internal: t('Bez přímého dopadu', 'Internal only'), unknown,
  }
  const rows = (snapshot?.sources ?? []).flatMap(source => source.jobs.map(row => ({
    row, stale: !!source.lastObservedAt,
  })))
  const visible = rows
    .filter(({ row, stale }) => filter === 'all' || (!stale && jobFlags(row, now)[filter]))
    .filter(({ row }) => domain === 'all' || domain === category(row.key).domain)
    .filter(({ row }) => impact === 'all' || impact === category(row.key).impact)
    .sort((a, b) => (a.stale ? 4 : attention(a.row, now)) - (b.stale ? 4 : attention(b.row, now)))
  const current = visible.filter(item => !item.stale).map(item => item.row)
  const title = t('Plánované úlohy', 'Scheduled jobs')
  return (
    <>
      <PageHeader title={title} icon={<Clock size={20} aria-hidden="true" />}
        subtitle={t('Časy běhů v UTC', 'Run times in UTC')}
        actions={<button type="button" className="btn btn-secondary btn-sm" disabled={loading}
          aria-busy={loading} onClick={() => { setEvidence(false); setLoading(true) }}>
          <RefreshCw size={14} aria-hidden="true" /> {loading ? t('Načítám…', 'Loading…') : t('Obnovit', 'Refresh')}
        </button>} />
      {error ? <DataUnavailable kind={error} feature={title} lang={language} /> : snapshot && (
        <div style={{ display: 'grid', gap: 16, minWidth: 0 }} aria-live="polite">
          <small>{t('Aktualizováno', 'Updated')} {time(snapshot.observedAt)}</small>
          {snapshot.calendar && <BankCalendar entries={snapshot.calendar} now={now} editable={snapshot.canReconcile === true} />}
          {snapshot.view === 'platform' && snapshot.canReconcile && <section className="card" style={{ padding: 20 }}>
            <h2>{t('Porovnání analytických dat', 'Analytics reconciliation')}</h2>
            <Comparison />
          </section>}
          {snapshot.summaries ? (
            <section className="card" style={{ padding: 20 }}>
              <h2>{t('Stav podle domény', 'Status by domain')}</h2>
              {!snapshot.calendar && <p>{t('Vaše role má přístup k souhrnu. Časovou osu běhů mají k dispozici operátoři a administrátoři.',
                'Your role has summary access. Run timelines are available to operators and administrators.')}</p>}
              {snapshot.summaries.map(item => (
                <p key={item.domain}><strong>{domains[item.domain]}</strong> · {item.state === 'review'
                  ? t('Vyžaduje kontrolu', 'Needs review')
                  : item.state === 'ok' ? t('Bez varování', 'No alert') : t('Chybí potvrzení', 'Unconfirmed')}</p>
              ))}
              {snapshot.view === 'audit' && !evidence && (
                <button type="button" className="btn btn-secondary btn-sm" disabled={loading}
                  onClick={() => { setEvidence(true); setLoading(true) }}>
                  {t('Načíst počty z párování', 'Load reconciliation counts')}
                </button>
              )}
              {snapshot.view === 'audit' && evidence && !snapshot.audit && (
                <p>{t('Vlastník neposkytl ověřený souhrn.', 'The owner did not supply a verified summary.')}</p>
              )}
              {snapshot.audit && <p>
                {t('Párování · Zkontrolováno', 'Reconciliation · Checked')} {snapshot.audit.checked}
                {' · '}{t('Rozdíly', 'Discrepancies')} {snapshot.audit.discrepancies}
              </p>}
            </section>
          ) : <>
          <h2>{t('Detailní monitoring vybraných úloh', 'Detailed monitoring for selected jobs')}</h2>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
            <label>{t('Doména', 'Domain')}{' '}
              <select value={domain} onChange={event => setDomain(event.target.value)} className="form-select">
                {Object.entries({ all: filters.all, ...domains }).map(([key, label]) =>
                  <option key={key} value={key}>{label}</option>)}
              </select>
            </label>
            <label>{t('Dopad na klienta', 'Customer impact')}{' '}
              <select value={impact} onChange={event => setImpact(event.target.value)} className="form-select">
                {Object.entries({ all: filters.all, ...impacts }).map(([key, label]) =>
                  <option key={key} value={key}>{label}</option>)}
              </select>
            </label>
            {Object.entries(filters).map(([key, label]) => (
              <button type="button" key={key} aria-pressed={filter === key} onClick={() => setFilter(key as keyof typeof filters)}
                className={filter === key ? 'btn btn-primary btn-sm' : 'btn btn-secondary btn-sm'}>{label}</button>
            ))}
          </div>
          {snapshot.sources.map(({ source, state, lastObservedAt }) => state !== 'available' && (
            <div key={source} role="status"><strong>{source}</strong> · <span>{states[state]}</span>
              {lastObservedAt && <span> · {t('Poslední data', 'Last data')} {time(lastObservedAt)}</span>}
            </div>
          ))}
          {current.length > 0 && <JobTimeline jobs={current} now={now} canReconcile={snapshot.canReconcile} />}
          {current.length === 0 && visible.length > 0 && <p>{t('Časová osa čeká na aktuální data. Níže jsou poslední známé údaje.',
            'The timeline needs current data. Last known values appear below.')}</p>}
          {visible.length === 0 && <p>{t('Výběru neodpovídá žádná úloha.', 'No matching jobs.')}</p>}
          {visible.map(({ row, stale }) => (
            <article key={JSON.stringify(row.key)} className="card" style={{ padding: 20, minWidth: 0 }}
              id={[row.key.source, row.key.owner, row.key.name].join('-')}>
              <small>{domains[category(row.key).domain]} · {t('Dopad na klienta', 'Customer impact')}: {impacts[category(row.key).impact]}</small>
              <br />
              <small>{row.key.source} · {stale ? <strong>{t('Starší data', 'Stale data')}</strong> : (
                <>P{attention(row, now)}{jobFlags(row, now).overdue && <> · {filters.overdue}</>}</>
              )}</small>
              <h3 style={{ overflowWrap: 'anywhere' }}>{row.key.name}</h3>
              <span style={{ color: 'var(--text-muted)' }}>{row.key.owner}</span>
              <dl style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(190px, 1fr))', gap: 16 }}>
                <div><dt>{t('Délka posledního běhu', 'Last duration')}</dt><dd>{duration(durationMs(row.attempts[0]))}</dd></div>
                <div><dt>{t('Plán', 'Schedule')}</dt><dd>{row.schedule ?? (row.expectedIntervalSeconds ? t('Interval', 'Interval') + ' ' + duration(row.expectedIntervalSeconds * 1000) : '—')} {row.timeZone}</dd></div>
                <div><dt>{row.key.source !== 'KUBERNETES' ? t('Poslední signál úspěchu', 'Last success signal') : t('Poslední úspěch', 'Last success')}</dt><dd>{time(row.lastSuccessAt)}</dd></div>
                <div><dt>{t('Další běh', 'Next run')}</dt><dd>{row.paused ? t('Pozastaveno', 'Paused') : time(row.nextRunAt)}</dd></div>
              </dl>
              {row.key.source === 'TEMPORAL' && <p>
                {t('Vlastník potvrzuje poslední dokončenou kontrolu. Podrobnou historii vede tým služby.',
                  'The owner reports the last conclusive check. The service team holds the detailed history.')}
              </p>}
              {row.attempts.length === 0
                ? <small>{t('Historie jednotlivých běhů není k dispozici.', 'Individual run history is unavailable.')}</small>
                : <details>
                  <summary style={{ cursor: 'pointer' }}>
                    {t('Poslední běh', 'Latest run')} · {outcomes[row.attempts[0].outcome]} · {time(row.attempts[0].startedAt)}
                  </summary>
                  <div style={{ overflowX: 'auto' }}>
                    <table className="data-table">
                      <caption>{t('Nedávné běhy', 'Recent runs')}</caption>
                      <thead><tr>
                        <th>{t('Výsledek', 'Outcome')}</th><th>{t('Plánovaný čas', 'Scheduled')}</th>
                        <th>{t('Začátek', 'Start')}</th><th>{t('Konec', 'End')}</th>
                        <th>{t('Délka', 'Duration')}</th><th>{t('Odchylka startu', 'Start delay')}</th>
                        <th>{t('Účetní datum', 'Business date')}</th><th>ID</th>
                      </tr></thead>
                      <tbody>{row.attempts.map(run => (
                        <tr key={run.id}>
                          <td>{outcomes[run.outcome]}</td><td>{time(run.scheduledAt)}</td>
                          <td>{time(run.startedAt)}</td><td>{time(run.finishedAt)}</td>
                          <td>{duration(durationMs(run))}</td>
                          <td>{run.startedAt && run.scheduledAt
                            ? (Date.parse(run.startedAt) - Date.parse(run.scheduledAt)) / 1000 + ' s' : '—'}</td>
                          <td>{run.businessDate ?? '—'}</td><td><code>{run.id}</code></td>
                        </tr>
                      ))}</tbody>
                    </table>
                  </div>
                </details>}
            </article>
          ))}
          </>}
        </div>
      )}
    </>
  )
}
