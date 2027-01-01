// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { useMemo, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { calendarSlots } from '@/lib/observability/bankCalendar'
import type { BankPlan } from '@/lib/observability/scheduledJobs'
import { Maintenance } from './Maintenance'
import { dependencies } from '@/lib/observability/jobTraces'
import type { RunRecord } from '@/lib/observability/runJournal'
import { RunJournal } from './RunJournal'
import styles from './JobTimeline.module.css'

const time = (ms: number) => new Date(ms).toISOString().slice(11, ms % 60000 ? 19 : 16)

function TraceLinks({ entry }: { entry: BankPlan }) {
  const { t } = useLanguage()
  const [edges, setEdges] = useState<string[]>()
  const [state, setState] = useState('idle')
  return <div>
    <button type="button" disabled={state === 'loading'} onClick={async () => {
      setState('loading')
      setEdges(undefined)
      try { setEdges(await dependencies(entry)); setState('done') } catch { setState('error') }
    }}>{state === 'loading' ? '…' : t('Ověřit návaznosti v Tempo', 'Check dependencies in Tempo')}</button>
    {state === 'error' && <p>{t('Trasy nejsou dostupné.', 'Traces unavailable.')}</p>}
    {edges && <p>{t('Vzorek až 5 tras za 24 h', 'Sample of up to 5 traces over 24 h')} ·
      {edges.length ? edges.join(' · ') : t('Žádná potvrzená vazba. Závislosti nelze vyloučit.', 'No confirmed edges. Dependencies remain possible.')}</p>}
  </div>
}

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
  const [campaigns, setCampaigns] = useState<BankPlan[]>([])
  const [state, setState] = useState<'idle' | 'loading' | 'loaded' | 'error'>('idle')
  async function loadCampaigns() {
    setState('loading')
    try {
      const result = await fetch('/api/campaigns/planning', { cache: 'no-store', signal: AbortSignal.timeout(6000) })
      if (!result.ok) throw new Error()
      const data = await result.json()
      if (data.state !== 'ok' || !Array.isArray(data.items)) throw new Error()
      const rows: BankPlan[] = []
      for (const item of data.items) {
        const nextWindow = Date.parse(item.nextScheduledWindowAt)
        if (item.state !== 'ACTIVE' || item.entry !== 'SCHEDULED' || !Number.isFinite(nextWindow)) continue
        rows.push({ name: item.name, file: item.campaignId, owner: 'campaign-service', kind: 'Temporal',
          nextWindow, zone: item.zone, paused: false, schedule: item.cadenceHumanForm ?? '' })
      }
      setCampaigns(rows)
      setState('loaded')
    } catch { setState('error') }
  }
  const [maintenance, setMaintenance] = useState(false)
  const [journal, setJournal] = useState<Record<string, RunRecord[]>>({})
  const inventory = useMemo(() => [...entries, ...campaigns].map(entry => {
    const rows = journal[entry.file + '/' + entry.name]
    if (!rows?.length) return entry
    const history = [...(entry.history ?? [])]
    for (const row of rows) {
      if (row.status === 'SKIPPED') continue
      history.push({ at: row.start, signal: 'start' })
      if (row.end && ['FAILED', 'TIMED_OUT', 'TERMINATED'].includes(row.status)) history.push({ at: row.end, signal: 'failure' })
      if (row.end && ['SUCCEEDED', 'COMPLETED'].includes(row.status)) history.push({ at: row.end, signal: 'completed' })
    }
    const latest = rows.reduce((a,b) => a.start > b.start ? a : b)
    return { ...entry, history, liveNext: latest.next >= now ? latest.next : undefined }
  }), [entries, campaigns, journal, now])
  const [chain, setChain] = useState('')
  const [failures, setFailures] = useState(false)
  const from = Math.ceil(now / 60000) * 60000 + day * 86400000
  const plans = useMemo(() => inventory.map(entry => {
    const parent = entry.kind === 'Temporal' ? entries.find(row => row.owner === entry.owner && row.target === entry.name) : undefined
    const slots = calendarSlots(entry, from)
    const next = entry.liveNext
    const times = entry.livePaused ? [] : next === undefined ? slots :
      [...(next >= from && next < from + 86400000 ? [next] : []), ...(slots ?? []).filter(time => time > next)]
    return { entry, parent, times }
  })
    .sort((a, b) => (a.times?.[0] ?? Infinity) - (b.times?.[0] ?? Infinity)), [entries, inventory, from])
  const matches = plans.filter(({ entry, parent }) =>
    (!failures || entry.history?.some(event => event.signal === 'failure' || event.signal === 'failedStart')) &&
    (!chain || chain === entry.owner + '/' + (parent ? entry.name : entry.target)) && (kind === 'all' || entry.kind === kind) && [entry.owner, entry.name, entry.kind, entry.metric, entry.target, parent?.name].join(' ').toLowerCase().includes(query.trim().toLowerCase()))
  const bucket = (ms: number) => Math.floor((ms - from) / 3600000)
  const counts = Array<number>(24).fill(0)
  for (const { times } of matches) for (const ms of times ?? []) counts[bucket(ms)]++
  const max = Math.max(1, ...counts)
  const shown = matches.filter(({ times }) => hour === undefined || times?.some(ms => bucket(ms) === hour))
  return (
    <details open className={styles.calendar}>
      <summary>{t('Celá banka', 'Whole bank')} · {entries.length + campaigns.length} {t('úloh a typů workflow', 'jobs and workflow types')}</summary>
      <p>{t('Vlevo jsou pozorování za 24 h, vpravo plán podle této verze. Časy bez zóny předpokládají UTC. Konfigurace v provozu se může lišit.',
        'Last 24 hours of observations on the left, build defaults on the right. UTC assumed for unspecified zones. Runtime settings may differ.')}</p>
      {entries.some(row => row.missingHistory) && <p role="status">{t('Část historie se nepodařilo načíst.', 'Some history could not be loaded.')}</p>}
      <button type="button" aria-expanded={maintenance} onClick={() => setMaintenance(!maintenance)}>
        {t('Naplánovat odstávku / prověřit výpadek', 'Plan maintenance / review outage')}</button>
      {maintenance && <Maintenance entries={inventory} now={now} inspect={name => {
        setKind('all'); setQuery(name); setFailures(false); setChain(''); setHour(undefined); setMaintenance(false)
      }} />}
      <div className={styles.tools}>
        <input type="search" aria-label={t('Vyhledat plán', 'Search plans')} placeholder={t('Název, tým, typ…', 'Name, team, type…')}
          value={query} onChange={event => { setQuery(event.target.value); setHour(undefined) }} />
        <select value={kind} aria-label={t('Typ plánu', 'Schedule kind')} onChange={event => { setKind(event.target.value); setHour(undefined) }}>
          <option value="all">{t('Všechny činnosti', 'All activities')}</option>
          <option>Quarkus</option><option>Temporal</option>
          <option value="CronJob">{t('Provozní úlohy', 'Operational jobs')}</option>
          <option value="ScheduledBackup">{t('Zálohy', 'Backups')}</option>
        </select>
        <button type="button" disabled={state === 'loading' || state === 'loaded'} onClick={loadCampaigns}>
          {state === 'error' ? t('Kampaně nedostupné · opakovat', 'Campaigns unavailable · retry') :
            state === 'loaded' ? t('Okna kampaní', 'Campaign windows') + ' · ' + campaigns.length :
              state === 'loading' ? '…' : t('Načíst okna kampaní', 'Load campaign windows')}</button>
        <button type="button" aria-pressed={failures} onClick={() => { setFailures(!failures); setHour(undefined) }}>
          {t('Chyby za 24 h', 'Failures in 24 h')}</button>
        {chain && <button type="button" onClick={() => setChain('')}>{chain} ×</button>}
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
      <p>{t('🟢 Potvrzení / úspěch　🔵 Start　🔴 Chyba　│　Barva služby označuje plán, čárkování interval. Prázdné místo znamená chybějící signál.', '🟢 Heartbeat / success　🔵 Start　🔴 Failure　│　Service color marks plans, dashed lines show intervals. Blank means no signal.')}</p>
      <div className={styles.plans}>
        <div className={styles.axis}><span>{t('Služba / úloha', 'Service / job')}</span>
          <span>−24 h　 ·　 −12 h</span><strong>{t('Teď', 'Now')}{day ? ' / +' + day * 24 + ' h' : ''}</strong><span>+{24 * (day + 1)} h</span></div>
        {shown.map(({ entry, times, parent }) => {
          const linked = entry.target ?? parent?.name
          const color = ['#7dd3fc', '#c4b5fd', '#5eead4', '#fcd34d', '#f9a8d4', '#a5b4fc'][
            Array.from(entry.owner).reduce((n, c) => n * 31 + c.charCodeAt(0) >>> 0, 0) % 6]
          const history = entry.history ?? []
          const observed = (signal: string) => history.filter(h => h.signal === signal && h.at >= now - 86400000 && h.at <= now)
            .map(h => 'M' + (500 + (h.at - now) / 172800) + ' 4v16').join('')
          return (
          <details key={entry.file + '/' + entry.name + '/' + entry.schedule}>
            <summary className={styles.lane}>
              <span><span className={styles.kind} data-kind={entry.kind}>{entry.kind}</span>{entry.owner}
                <strong style={{ color }}>{entry.name}{linked ? ' ⇄' : ''}</strong></span>
              <svg viewBox="0 0 1000 24" preserveAspectRatio="none" aria-hidden="true">
                <path d={observed('start')} stroke="#8acbff" strokeWidth="4" />
                <path d={observed('heartbeat') + observed('success') + observed('completed')} stroke="#50eac5" strokeWidth="4" />
                <path d={observed('failure') + observed('failedStart')} stroke="#ff617d" strokeWidth="7" />
                <path d={times?.map(ms => 'M' + (500 + (ms - from) / 172800) + ' 4v16').join('')} stroke={color} strokeWidth="4" />
                {entry.interval && !entry.paused && <path d="M500 12H1000" stroke={color} opacity=".6" strokeDasharray="5 6" strokeWidth="3" />}
                {entry.liveNext !== undefined && entry.liveNext >= from && entry.liveNext < from + 86400000 &&
                  <circle cx={500 + (entry.liveNext - from) / 172800} cy="12" r="7" fill="white" />}
                <path d="M500 0v24" stroke="white" strokeWidth="2" />
              </svg>
              <span className={styles.when}>{(entry.livePaused ?? entry.paused) ? t('Pozastaveno', 'Paused')
                : entry.interval ? '↻ ' + entry.schedule : times === null ? (parent ? '↳ Quarkus' : t('Dynamicky / neurčeno', 'Dynamic / unknown'))
                : times.length ? time(times.find(ms => hour === undefined || bucket(ms) === hour) ?? times[0]) + ' UTC' : t('Mimo okno', 'Outside window')}</span>
            </summary>
            <p>{entry.kind} · <code>{entry.schedule || '—'}</code> · {entry.zone ?? t('Zóna neuvedena', 'Zone unspecified')}</p>
            {entry.nextWindow === undefined && (entry.kind === 'Quarkus' || entry.kind === 'Temporal') && <RunJournal entry={entry}
              onRecords={rows => setJournal(previous => ({ ...previous, [entry.file + '/' + entry.name]: rows }))} />}
            {entry.nextWindow === undefined && <TraceLinks entry={entry} />}
            {entry.livePaused && <p>{t('Pozastaveno v Kubernetes', 'Suspended in Kubernetes')}</p>}
            {entry.liveNext && <p>{t('Termín podle plánovače', 'Scheduler-reported time')} · {new Date(entry.liveNext).toISOString()}</p>}
            {entry.runs?.map((run, i) => <p key={i}>{new Date(run.start).toISOString()} → {run.failed ? t('Chyba', 'Failed') :
              run.active ? t('Běží', 'Active') : run.end ? new Date(run.end).toISOString() : t('Bez výsledku', 'Unknown outcome')}</p>)}
            {entry.interval && <p>{t('Přesný čas závisí na spuštění instance.', 'Exact timing depends on instance startup.')}</p>}
            {linked && <button type="button" onClick={() => {
              setKind('all'); setQuery(''); setFailures(false); setHour(undefined)
              setChain(entry.owner + '/' + (entry.target ?? entry.name))
            }}>{parent ? linked + ' → ' + entry.name : entry.name + ' → ' + linked}</button>}
            {parent && <p>{t('Plán spouštěče', 'Trigger schedule')} · {parent.schedule} {parent.zone}</p>}
            <p>{times?.filter(ms => hour === undefined || bucket(ms) === hour).map(time).join(' · ')}</p>
            <p>{t('Historie', 'History')} · {history.length ? t('Signály z metrik, nikoli úplný seznam běhů. Okna končí v uvedený čas UTC.', 'Metric samples, partial history. Windows end at the indicated UTC time.')
              : t('Bez dat o běhu. Výsledek nelze určit.', 'No run data. Outcome unknown.')}</p>
            {!entry.runs && [...history].sort((a,b) => b.at - a.at).map(event => <div key={event.at + event.signal}>
              {new Date(event.at).toISOString().slice(5, 19).replace('T', ' ')} · {{
                success: t('Úspěch během 15 min', 'Success within 15 min'), failure: t('Chyba během 15 min', 'Failure within 15 min'),
                failedStart: t('Start neúspěšné úlohy', 'Failed job start'), completed: t('Dokončení', 'Completed'),
                start: t('Zachycený start', 'Observed start'), heartbeat: t('Poslední potvrzení služby', 'Service heartbeat'),
              }[event.signal]}</div>)}
            {editable && (entry.kind === 'CronJob' || entry.kind === 'ScheduledBackup') && <PlanChange entry={entry} from={from} />}
          </details>
        )})}
      </div>
    </details>
  )
}
