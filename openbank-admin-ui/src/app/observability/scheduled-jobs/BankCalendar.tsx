// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { useMemo, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { calendarSlots } from '@/lib/observability/bankCalendar'
import type { BankPlan } from '@/lib/observability/scheduledJobs'
import styles from './JobTimeline.module.css'

const time = (ms: number) => new Date(ms).toISOString().slice(11, 16)

function PlanChange({ entry, from }: { entry: BankPlan; from: number }) {
  const { t } = useLanguage()
  const [draft, setDraft] = useState(entry.schedule)
  const [paused, setPaused] = useState(entry.paused)
  const preview = calendarSlots({ ...entry, schedule: draft, paused: false }, from)
  const changed = draft.trim() !== entry.schedule || paused !== entry.paused
  return <div className={styles.proposal}>
    <h4>{t('Návrh změny', 'Propose a change')}</h4>
    <label>{t('Nový plán', 'New schedule')} <input maxLength={96} value={draft} onChange={event => setDraft(event.target.value)} /></label>
    <label><input type="checkbox" checked={paused} onChange={event => setPaused(event.target.checked)} /> {t('Pozastavit', 'Pause')}</label>
    <p>{!preview ? t('Nepodporovaný výraz', 'Unsupported expression') : paused ? t('Plán bude pozastaven', 'Plan will be paused')
      : t('Starty po změně', 'Starts after change') + ' · ' + (preview.slice(0, 6).map(time).join(' · ') || '—') + ' UTC'}</p>
    {changed && preview && <>
      <button type="button" onClick={() => { setDraft(entry.schedule); setPaused(entry.paused) }}>{t('Obnovit plán', 'Reset schedule')}</button>
      <p>{t('Návrh platí jen zde. Zkopírujte ho do manifestu a odešlete ke schválení.', 'Local draft. Copy it to the manifest and submit it for review.')}</p>
      <pre>{'schedule: "' + draft.trim() + '"\nsuspend: ' + paused}</pre>
    </>}
    <a target="_blank" rel="noreferrer" href={'https://github.com/JiRaska/open-bank-oss' + '/edit/main/' + entry.file}>
              {t('Upravit plán v GitHubu a navrhnout změnu přes PR', 'Edit schedule on GitHub and propose a PR')}
            </a>
  </div>
}

export function BankCalendar({ entries, now, editable }: { entries: BankPlan[]; now: number; editable: boolean }) {
  const { t } = useLanguage()
  const [query, setQuery] = useState('')
  const [kind, setKind] = useState('all')
  const [day, setDay] = useState(0)
  const [hour, setHour] = useState<number>()
  const from = Math.ceil(now / 60000) * 60000 + day * 86400000
  const plans = useMemo(() => entries.map(entry => ({ entry, times: calendarSlots(entry, from) }))
    .sort((a, b) => (a.times?.[0] ?? Infinity) - (b.times?.[0] ?? Infinity)), [entries, from])
  const matches = plans.filter(({ entry }) => (kind === 'all' || entry.kind === kind) && [entry.owner, entry.name, entry.kind].join(' ').toLowerCase().includes(query.trim().toLowerCase()))
  const bucket = (ms: number) => Math.floor((ms - from) / 3600000)
  const counts = Array<number>(24).fill(0)
  for (const { times } of matches) for (const ms of times ?? []) counts[bucket(ms)]++
  const max = Math.max(1, ...counts)
  const shown = matches.filter(({ times }) => hour === undefined || times?.some(ms => bucket(ms) === hour))
  return (
    <details className={styles.calendar}>
      <summary>{t('Celá banka', 'Whole bank')} · {entries.length} {t('plánů z GitOps', 'GitOps schedules')}</summary>
      <p>{t('Plány z manifestů této verze. Časy bez explicitní zóny předpokládají UTC. Skutečné běhy jsou na ose zvlášť.',
        'Plans from this build’s manifests. UTC assumed for unspecified zones. Observed runs are shown separately.')}</p>
      <div className={styles.tools}>
        <input type="search" aria-label={t('Vyhledat plán', 'Search plans')} placeholder={t('Název, tým, typ…', 'Name, team, type…')}
          value={query} onChange={event => { setQuery(event.target.value); setHour(undefined) }} />
        <select value={kind} aria-label={t('Typ plánu', 'Schedule kind')} onChange={event => { setKind(event.target.value); setHour(undefined) }}>
          <option value="all">{t('Všechny činnosti', 'All activities')}</option>
          <option value="CronJob">{t('Provozní úlohy', 'Operational jobs')}</option>
          <option value="ScheduledBackup">{t('Zálohy', 'Backups')}</option>
        </select>
        {[0, 1, 2].map(n => <button key={n} type="button" aria-pressed={day === n}
          onClick={() => { setDay(n); setHour(undefined) }}>{n ? '+' + n * 24 + ' h' : t('Dalších 24 h', 'Next 24 h')}</button>)}
      </div>
      <p>{new Date(from).toISOString().slice(0, 10)} · {time(from)} UTC · {counts.reduce((sum, n) => sum + n, 0)} {t('plánovaných startů', 'scheduled starts')}</p>
      <div className={styles.histogram}>
        {counts.map((count, i) => <button type="button" key={i} aria-pressed={hour === i}
          onClick={() => setHour(hour === i ? undefined : i)} title={time(from + i * 3600000) + ' UTC · ' + count}>
          {count}<i style={{ height: 4 + 56 * count / max }} />{time(from + i * 3600000).slice(0, 2)}
        </button>)}
      </div>
      <p>{t('Úlohy', 'Jobs')} · {shown.length} {hour !== undefined && <button type="button" onClick={() => setHour(undefined)}>
        {time(from + hour * 3600000)} UTC ×</button>}</p>
      <div className={styles.plans}>
        {shown.map(({ entry, times }) => (
          <details key={entry.file + '/' + entry.name}>
            <summary><span className={styles.kind} data-kind={entry.kind}>
              {entry.kind === 'ScheduledBackup' ? t('Záloha', 'Backup') : t('Úloha', 'Job')}</span>
              <strong>{entry.name}</strong> · {entry.owner} · {entry.paused ? t('Pozastaveno', 'Paused')
              : times === null ? t('Neznámý plán', 'Unknown schedule') : times.length ? time(times.find(ms => hour === undefined || bucket(ms) === hour) ?? times[0]) + ' UTC' : t('Mimo okno', 'Outside window')}</summary>
            <p>{entry.kind} · <code>{entry.schedule}</code> · {entry.zone ?? t('Zóna neuvedena', 'Zone unspecified')}</p>
            <p>{times?.filter(ms => hour === undefined || bucket(ms) === hour).map(time).join(' · ')}</p>
            <p>{t('Historie vyžaduje napojení na zdroj běhů.', 'Run history requires a telemetry source.')}</p>
            {editable && <PlanChange entry={entry} from={from} />}
          </details>
        ))}
      </div>
    </details>
  )
}
