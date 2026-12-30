// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { attention, clipAttempt, durationMs, overlaps } from '@/lib/observability/jobTimeline'
import type { ScheduledJob } from '@/lib/observability/scheduledJobs'

const clock = (ms: number) => new Date(ms).toISOString().slice(11, 19)
const percent = (fraction: number) => (fraction * 100) + '%'

export function duration(ms: number | null) {
  if (ms === null) return '—'
  if (ms < 1000) return ms + ' ms'
  const seconds = Math.floor(ms / 1000)
  return [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60, seconds % 60]
    .map(value => String(value).padStart(2, '0')).join(':')
}

export function JobTimeline({ jobs, now }: { jobs: ScheduledJob[]; now: number }) {
  const { t } = useLanguage()
  const [hours, setHours] = useState(24)
  const span = hours * 3600000
  const from = now - span
  const until = now + span / 4
  const width = (ms: number) => percent(ms / (until - from))
  const position = (ms: number) => width(ms - from)
  const collisions = overlaps(jobs, from, now)
  const ticks = Array.from({ length: 6 }, (_, index) => from + span * index / 4)
  const labels = {
    success: t('Dokončeno', 'Completed'), failed: t('Chyba', 'Failure'),
    running: t('Běží', 'Running'), planned: t('Plán', 'Planned'), overlap: t('Překryv', 'Overlap'),
  }
  const colors = { success: '#0d9488', failed: '#dc4646', running: '#4078d4', planned: '#8861cb', overlap: '#d97706' }
  return (
    <section className="card" style={{ minWidth: 0, padding: 18 }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
        <h2 style={{ marginRight: 'auto', fontSize: 17 }}>{t('Časová osa', 'Timeline')} · UTC</h2>
        {[1, 6, 24].map(h => <button key={h} type="button" aria-pressed={hours === h}
          className={hours === h ? 'btn btn-primary btn-sm' : 'btn btn-secondary btn-sm'}
          onClick={() => setHours(h)}>{h} h</button>)}
      </div>
      <div style={{ display: 'flex', flexWrap: 'wrap', gap: 16, marginBottom: 16 }}>
        {Object.entries(labels).map(([key, label]) => (
          <small key={key}><span style={{ color: colors[key as keyof typeof colors] }}>{key === 'planned' ? '◆' : '■'}</span> {label}</small>
        ))}
      </div>
      <div style={{ overflowX: 'auto' }}>
        <div style={{ display: 'grid', gridTemplateColumns: '220px minmax(380px, 1fr) 108px', minWidth: 740, alignItems: 'center', gap: '8px 18px' }}>
          <small>{t('Priorita · Úloha', 'Priority · Job')}</small>
          <div style={{ position: 'relative', height: 24 }}>
            {ticks.map((tick, i) => <small key={tick} style={{ position: 'absolute', left: position(tick),
              transform: i === 0 ? undefined : i === 5 ? 'translateX(-100%)' : 'translateX(-50%)' }}>
              {i === 4 ? t('Teď', 'Now') : clock(tick).slice(0, 5)}
            </small>)}
          </div>
          <small>{t('Délka běhu', 'Duration')}</small>
          {jobs.map(row => {
            const { name, owner, source } = row.key
            const last = row.lastSuccessAt ? Date.parse(row.lastSuccessAt) : 0
            return (
              <div key={JSON.stringify(row.key)} style={{ display: 'contents' }}>
                <a href={'#' + [source, owner, name].join('-')} style={{ overflowWrap: 'anywhere' }}>
                  <strong>P{attention(row, now)}</strong> · {name}
                </a>
                <div style={{ position: 'relative', height: 36, background: 'var(--bg-secondary)', overflow: 'hidden' }}>
                  {ticks.map(tick => <span key={tick} style={{ position: 'absolute', left: position(tick), insetBlock: 0,
                    borderLeft: tick === now ? '2px solid currentColor' : '1px solid var(--border)' }} />)}
                  {row.attempts.map(run => {
                    const start = Date.parse(run.startedAt ?? '')
                    // A dispatch exactly at the snapshot is visible but has no elapsed overlap yet.
                    const interval = run.outcome === 'RUNNING' && start === now
                      ? { start, end: now } : clipAttempt(run, from, now)
                    if (!interval) return null
                    const color = run.outcome === 'FAILED' || run.outcome === 'PARTIAL' ? colors.failed
                      : run.outcome === 'RUNNING' ? colors.running : run.outcome === 'SUCCEEDED' ? colors.success : 'var(--text-muted)'
                    return <span key={run.id} title={run.id + ' · ' + clock(start) + ' · ' + duration(durationMs(run))}
                      style={{ position: 'absolute', left: position(interval.start), top: 10, height: 16,
                        width: width(interval.end - interval.start), minWidth: 4, background: color, borderRadius: 3 }} />
                  })}
                  {last >= from && last <= now && <span title={labels.success + ' · ' + clock(last)}
                    style={{ position: 'absolute', top: 10, left: position(last), width: 4, height: 16, background: colors.success }} />}
                  {[...row.attempts.map(run => run.scheduledAt), row.paused ? null : row.nextRunAt].map(value => {
                    const ms = Date.parse(value ?? '')
                    return ms >= from && ms < until && <span key={value} title={labels.planned + ' · ' + clock(ms)}
                      style={{ position: 'absolute', left: position(ms), color: colors.planned, top: 0 }}>◆</span>
                  })}
                  {collisions.filter(window => window.keys.includes(row.key)).map((window, index) => (
                    <span key={index} title={labels.overlap} style={{ position: 'absolute', bottom: 1, height: 5, minWidth: 4,
                      left: position(window.start), width: width(window.end - window.start), background: colors.overlap }} />
                  ))}
                </div>
                <code>{duration(durationMs(row.attempts[0]))}</code>
              </div>
            )
          })}
        </div>
      </div>
      {collisions.length > 0 && <ul>{collisions.map(({ keys, start, end }, i) => (
        <li key={i}>{keys.map(key => [key.source, key.owner, key.name].join('/')).join(' × ')} · {clock(start)}–{clock(end)} · {duration(end - start)}</li>
      ))}</ul>}
      <small>{t('P1 vyžaduje zásah, P2 kontrolu, P3 běžný dohled. Překryvy počítáme jen z doložených intervalů. Značka má minimální šířku 4 px.',
        'P1 needs action, P2 needs review, P3 is routine. Overlaps use observed intervals only. Marks are at least 4 px wide.')}</small>
    </section>
  )
}
