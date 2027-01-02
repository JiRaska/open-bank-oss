// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { JobInspector, jobMessage } from './JobInspector'
import styles from './JobTimeline.module.css'
import { ChevronLeft, ChevronRight, Layers, LocateFixed } from 'lucide-react'
import { useRef, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { attention, category, clipAttempt, durationMs, overlaps } from '@/lib/observability/jobTimeline'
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

export function JobTimeline({ jobs, now, canReconcile = false }: { jobs: ScheduledJob[]; now: number; canReconcile?: boolean }) {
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
  const domains = {
    interest: t('Připsání úroků', 'Interest accrual'),
    analytics: t('Kontrola dat', 'Data reconciliation'),
    controls: t('Kontrola služeb', 'Service check'),
    channels: t('Dostupnost webu', 'Website availability'),
  }
  const dialog = useRef<HTMLDialogElement>(null)
  const [selection, select] = useState<{ key: string; id?: string }>()
  const selected = jobs.find(job => JSON.stringify(job.key) === selection?.key)
  function inspect(job: ScheduledJob, id?: string) {
    select({ key: JSON.stringify(job.key), id })
    dialog.current?.showModal()
  }
  const groups = {
    interest: t('Úroky', 'Interest'), analytics: t('Data', 'Data'),
    controls: t('Kontroly', 'Controls'), channels: t('Kanály', 'Channels'),
  }
  const [offset, setOffset] = useState(0)
  const cursor = now + offset
  const events = Array.from(new Set([from, now, ...jobs.flatMap(row => [
    row.lastSuccessAt, row.paused ? null : row.nextRunAt,
    ...row.attempts.flatMap(run => [run.startedAt, run.finishedAt, run.scheduledAt]),
  ].map(value => Date.parse(value ?? '')).filter(ms => ms >= from && ms < until))])).sort((a, b) => a - b)
  const previous = events.filter(ms => ms < cursor).pop()
  const next = events.find(ms => ms > cursor)
  const day = new Date(cursor).toISOString().slice(0, 10)
  const timecode = day + ' · ' + clock(cursor) + ' UTC'
  const atCursor = jobs.map(row => row.attempts.find(run => Date.parse(run.startedAt ?? '') <= cursor &&
    (run.outcome === 'RUNNING' ? cursor <= now : cursor < Math.min(now, Date.parse(run.finishedAt ?? '')))))
  return (
    <section className={styles.panel}>
      <dialog aria-label={t('Detail úlohy', 'Job details')} className={styles.dialog} ref={dialog} onClose={() => select(undefined)}>
        {selected && <JobInspector key={selection?.key} row={selected} now={now} id={selection?.id}
          canReconcile={canReconcile} onSelect={id => inspect(selected, id)} onClose={() => dialog.current?.close()} />}
      </dialog>
      <div className={styles.header}>
        <Layers size={21} />
        <h2>{t('Časová osa', 'Timeline')}</h2>
        <div className={styles.zoom}>
          {[1, 6, 24].map(h => <button key={h} type="button" aria-pressed={hours === h}
            onClick={() => { setHours(h); setOffset(0) }}>{h} h</button>)}
        </div>
      </div>
      <div className={styles.transport}>
        <button type="button" aria-label={t('Předchozí událost', 'Previous event')} disabled={previous === undefined}
          onClick={() => previous !== undefined && setOffset(previous - now)}><ChevronLeft size={17} /></button>
        <output>{timecode}</output>
        <button type="button" aria-label={t('Další událost', 'Next event')} disabled={next === undefined}
          onClick={() => next !== undefined && setOffset(next - now)}><ChevronRight size={17} /></button>
        <button type="button" onClick={() => setOffset(0)}><LocateFixed size={15} />{t('Teď', 'Now')}</button>
        <div className={styles.legend}>
          {Object.entries(labels).map(([key, label]) => (
            <small key={key}><i className={styles[key]} />{label}</small>
          ))}
        </div>
      </div>
      <div className={styles.scroll}>
        <div className={styles.grid}>
          <div className={styles.ruler} style={{ gridRow: '1 / span ' + (jobs.length + 1) }}>
            <div className={styles.future} />
            <span className={styles.head} style={{ left: position(cursor) }} />
            <input type="range" min={from} max={until} step="any" value={cursor} aria-valuetext={timecode}
              aria-label={t('Čas na ose', 'Timeline position')}
              onKeyDown={event => {
                if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
                  event.preventDefault()
                  setOffset((event.key === 'ArrowLeft' ? previous ?? from : next ?? until) - now)
                }
              }}
              onChange={event => setOffset(Math.round(event.currentTarget.valueAsNumber) - now)} />
          </div>
          <small style={{ gridRow: 1, gridColumn: 1 }}>{t('Úloha', 'Job')}</small>
          <div className={styles.ticks}>
            {ticks.map((tick, i) => <small key={tick} style={{ position: 'absolute', left: position(tick),
              transform: i === 0 ? undefined : i === 5 ? 'translateX(-100%)' : 'translateX(-50%)' }}>
              {i === 4 ? t('Teď', 'Now') : clock(tick).slice(0, 5)}
            </small>)}
          </div>
          <small style={{ gridRow: 1, gridColumn: 3 }}>{t('Na kurzoru', 'At cursor')}</small>
          {jobs.map((row, index) => {
            const { name, owner, source } = row.key
            const last = Date.parse(row.lastSuccessAt ?? '')
            const domain = category(row.key).domain
            const active = atCursor[index]
            return (
              <div key={JSON.stringify(row.key)} className={styles.row} data-domain={domain}>
                <a onClick={event => { event.preventDefault(); inspect(row, active?.id) }} style={{ gridRow: index + 2, gridColumn: 1 }} href={'#' + [source, owner, name].join('-')}>
                  <strong>{domain === 'unknown' ? name : domains[domain]}</strong>
                  <small>{domain === 'unknown' ? owner : groups[domain]} · {jobMessage(row, now, t)}</small>
                </a>
                <div className={styles.track} style={{ gridRow: index + 2 }}>
                  {row.attempts.map(run => {
                    const start = Date.parse(run.startedAt ?? '')
                    const interval = run.outcome === 'RUNNING' && start === now
                      ? { start, end: now } : clipAttempt(run, from, now)
                    if (!interval) return null
                    const color = run.outcome === 'FAILED' || run.outcome === 'PARTIAL' ? styles.failed
                      : run.outcome === 'RUNNING' ? styles.running : run.outcome === 'SUCCEEDED' ? styles.success : styles.unknown
                    return <button type="button" onClick={() => inspect(row, run.id)}
                      aria-label={name + ' · ' + run.outcome + ' · ' + clock(start)} key={run.id} title={run.id + ' · ' + clock(start) + ' · ' + duration(durationMs(run))}
                      className={styles.clip + ' ' + color} data-selected={active === run}
                      style={{ left: position(interval.start), width: width(interval.end - interval.start) }}>
                      <span>{run.outcome === 'RUNNING' ? labels.running : duration(durationMs(run))}</span>
                    </button>
                  })}
                  {last >= from && last <= now && <span title={t('Dokončeno', 'Completed') + ' · ' + clock(last)}
                    className={styles.signal} style={{ left: position(last) }} />}
                  {Array.from(new Set([...row.attempts.map(run => run.scheduledAt), row.paused ? null : row.nextRunAt])).map(value => {
                    const ms = Date.parse(value ?? '')
                    return ms >= from && ms < until && <span key={value} title={labels.planned + ' · ' + clock(ms)}
                      className={styles.marker} style={{ left: position(ms) }} />
                  })}
                  {collisions.filter(window => window.keys.includes(row.key)).map((window, index) => (
                    <span key={index} title={labels.overlap} className={styles.band}
                      style={{ left: position(window.start), width: width(window.end - window.start) }} />
                  ))}
                </div>
                <code style={{ gridRow: index + 2, gridColumn: 3 }}>{active?.outcome === 'RUNNING' ? labels.running : duration(durationMs(active))}</code>
              </div>
            )
          })}
        </div>
      </div>
      <div className={styles.alerts}>
        {jobs.map(row => {
          const domain = category(row.key).domain
          const missing = row.attempts.find(run => run.scheduledAt && Date.parse(run.scheduledAt) < now && !run.startedAt)
          const latest = row.attempts[0]
          const skipped = latest?.outcome === 'SKIPPED'
          if (attention(row, now) !== 1 && !missing && !skipped) return null
          return <button type="button" key={JSON.stringify(row.key)} onClick={() => inspect(row, missing?.id ?? latest?.id)}>
            ⚠ {domain === 'unknown' ? row.key.name : domains[domain]} · {missing && !skipped ? t('Start nepotvrzen', 'Start unconfirmed') : jobMessage(row, now, t)}
          </button>
        })}
      </div>
      <div className={styles.footer}>
        <strong>{t('V čase kurzoru', 'At cursor')} · {clock(cursor)}</strong>
        {jobs.map((row, index) => atCursor[index] &&
          <button type="button" key={JSON.stringify(row.key)} onClick={() => inspect(row, atCursor[index]?.id)}>
            {row.key.name} ↗
          </button>)}
        {!atCursor.some(Boolean) && (cursor > now ? t('Budoucí starty podle zdroje', 'Upcoming starts from source')
          : t('Žádný doložený běh', 'No observed runs'))}
      </div>
      {collisions.length > 0 && <details open className={styles.collisions}>
        <summary>{labels.overlap} · {collisions.length}</summary><ul>{collisions.map(({ keys, start, end }, i) => (
        <li key={i}><button type="button" onClick={() => setOffset(start - now)}>
          {keys.map(key => [key.source, key.owner, key.name].join('/')).join(' × ')} · {clock(start)}–{clock(end)} · {duration(end - start)}
        </button></li>
      ))}</ul></details>}
      <small>{t('Vyberte úlohu nebo běh pro detail. Překryv znamená souběh v čase. Značka má nejméně 4 px.',
        'Select a job or run for details. Overlap indicates concurrency. Marks are at least 4 px wide.')}</small>
    </section>
  )
}
