// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useEffect, useState } from 'react'
import { Clock, RefreshCw } from 'lucide-react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { PageHeader } from '@/components/ui/PageHeader'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { JobOutcome, ScheduledJobsSnapshot } from '@/lib/observability/scheduledJobs'
import { classifyBffFailure } from '@/lib/services/bff'

import { attention, category, durationMs, jobFlags, retainSnapshots } from '@/lib/observability/jobTimeline'
import { duration, JobTimeline } from './JobTimeline'

export default function ScheduledJobsPage() {
  const { t, language } = useLanguage()
  const [snapshot, setSnapshot] = useState<ScheduledJobsSnapshot>()
  const [error, setError] = useState<UnavailableKind>()
  const [filter, setFilter] = useState<'all' | keyof ReturnType<typeof jobFlags>>('all')
  const [domain, setDomain] = useState('all')
  const [impact, setImpact] = useState('all')
  const [loading, setLoading] = useState(true)

  useEffect(() => {
    if (!loading) return
    const controller = new AbortController()
    async function load() {
      try {
        const response = await fetch('/api/observability/scheduled-jobs', {
          cache: 'no-store', signal: controller.signal,
        })
        if (!response.ok) {
          const kind = await classifyBffFailure(response)
          if (!controller.signal.aborted) setError(kind)
          return
        }
        const data: ScheduledJobsSnapshot = await response.json()
        if (!controller.signal.aborted) {
          setSnapshot(previous => retainSnapshots(data, previous))
          setError(undefined)
        }
      } catch {
        if (!controller.signal.aborted) setError('unreachable')
      } finally {
        if (!controller.signal.aborted) setLoading(false)
      }
    }
    void load()
    return () => controller.abort()
  }, [loading])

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
    all: t('Vše', 'All'), overdue: t('Po termínu', 'Overdue'), failed: t('Selhalo', 'Failed'),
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
  const visible = (snapshot?.sources ?? []).flatMap(source =>
    source.lastObservedAt && filter !== 'all' ? [] : source.jobs)
    .filter(row => filter === 'all' || jobFlags(row, now)[filter])
    .filter(row => domain === 'all' || domain === category(row.key).domain)
    .filter(row => impact === 'all' || impact === category(row.key).impact)
    .sort((a, b) => attention(a, now) - attention(b, now))
  const title = t('Plánované úlohy', 'Scheduled jobs')
  return (
    <AuthGuard permission="system:view">
      <PageHeader title={title} icon={<Clock size={20} aria-hidden="true" />}
        subtitle={t('Pilot · Časy běhů v UTC', 'Pilot · Run times in UTC')}
        actions={<button type="button" className="btn btn-secondary btn-sm" disabled={loading}
          aria-busy={loading} onClick={() => setLoading(true)}>
          <RefreshCw size={14} aria-hidden="true" /> {loading ? t('Načítám…', 'Loading…') : t('Obnovit', 'Refresh')}
        </button>} />
      {error ? <DataUnavailable kind={error} feature={title} lang={language} /> : snapshot && (
        <div style={{ display: 'grid', gap: 16, minWidth: 0 }} aria-live="polite">
          <small>{t('Aktualizováno', 'Updated')} {time(snapshot.observedAt)}</small>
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
          {visible.length > 0 ? <JobTimeline jobs={visible.filter(row => !snapshot.sources.find(src => src.source === row.key.source)?.lastObservedAt)} now={now} />
            : <p>{t('Výběru neodpovídá žádná úloha.', 'No matching jobs.')}</p>}
          {visible.map(row => (
                <article key={JSON.stringify(row.key)} className="card" style={{ padding: 20, minWidth: 0 }}
                  id={[row.key.source, row.key.owner, row.key.name].join('-')}>
                  {snapshot.sources.find(item => item.source === row.key.source)?.lastObservedAt &&
                    <strong>{t('Starší data', 'Stale data')} · </strong>}
                  <small>{domains[category(row.key).domain]} · {t('Dopad na klienta', 'Customer impact')}: {impacts[category(row.key).impact]}</small>
                  <br />
                  <small>{row.key.source} · P{attention(row, now)}
                    {jobFlags(row, now).overdue && <> · {filters.overdue}</>}
                  </small>
                  <h3 style={{ overflowWrap: 'anywhere' }}>{row.key.name}</h3>
                  <span style={{ color: 'var(--text-muted)' }}>{row.key.owner}</span>
                  <dl style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(190px, 1fr))', gap: 16 }}>
                    <div><dt>{t('Délka posledního běhu', 'Last duration')}</dt><dd>{duration(durationMs(row.attempts[0]))}</dd></div>
                    <div><dt>{t('Plán', 'Schedule')}</dt><dd>{row.schedule ?? (row.expectedIntervalSeconds ? t('Interval', 'Interval') + ' ' + duration(row.expectedIntervalSeconds * 1000) : '—')} {row.timeZone}</dd></div>
                    <div><dt>{row.key.source === 'QUARKUS' ? t('Poslední signál úspěchu', 'Last success signal') : t('Poslední úspěch', 'Last success')}</dt><dd>{time(row.lastSuccessAt)}</dd></div>
                    <div><dt>{t('Další běh', 'Next run')}</dt><dd>{row.paused ? t('Pozastaveno', 'Paused') : time(row.nextRunAt)}</dd></div>
                  </dl>
                  {row.attempts[0]?.result && <p>
                    {row.attempts[0].result.status} · {t('Zkontrolováno', 'Checked')} {row.attempts[0].result.checked}
                    {' · '}{t('Rozdíly', 'Discrepancies')} {row.attempts[0].result.discrepancies}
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
        </div>
      )}
    </AuthGuard>
  )
}
