// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { useMemo, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { assessWindow } from '@/lib/observability/maintenance'
import type { BankPlan } from '@/lib/observability/scheduledJobs'
import styles from './JobTimeline.module.css'

const stamp = (ms: number) => new Date(ms).toISOString().slice(0, 16)

export function Maintenance({ entries, now, inspect }: {
  entries: BankPlan[]; now: number; inspect: (name: string) => void
}) {
  const { t } = useLanguage()
  const [date, setDate] = useState(stamp(Math.ceil(now / 3600000) * 3600000))
  const [minutes, setMinutes] = useState(60)
  const [owner, setOwner] = useState('')
  const from = Date.parse(date + 'Z')
  const rows = useMemo(() => entries.filter(row => !owner || row.owner === owner), [owner, entries])
  const report = useMemo(() => assessWindow(rows, from, minutes, now), [rows, from, minutes, now])
  const guidance = {
    CronJob: t('Navrhnout suspend nebo změnu schedule přes GitOps. Ověřit aktivní Jobs a před obnovením zkontrolovat zmeškané starty a limit pro dohnání.',
      'Propose suspend or a schedule change via GitOps. Check active Jobs, missed starts and the catch-up deadline before resuming.'),
    Quarkus: t('S vlastníkem ověřit identitu triggeru a možnost pauzy na všech replikách. Nechat běhy doběhnout. Ověřit zpracované období před ručním doplněním.',
      'Verify trigger identity and pause support on every replica with the owner. Drain runs. Verify the processed period before manual recovery.'),
    Temporal: t('Ověřit zdroj spuštění. Pozastavit existující Schedule nebo jeho spouštěč. Zkontrolovat běžící workflow, časovače, frontu a pravidla dohánění.',
      'Verify the trigger. Pause the existing Schedule or its upstream trigger. Inspect active workflows, timers, queues and catch-up rules.'),
    ScheduledBackup: t('Ověřit poslední obnovitelnou zálohu a přípustnou ztrátu dat. Domluvit náhradní termín a po obnově ověřit dokončení zálohy.',
      'Check the last recoverable backup and recovery point objective. Arrange a replacement and verify completion after recovery.'),
  }
  return <section className={styles.proposal}>
    <p>{t('Simulace bez změn v provozu. Výpočet ignoruje filtry osy. Časy v UTC, konec okna se nezapočítává.',
      'Read-only simulation independent of timeline filters. UTC times, end excluded.')}</p>
    <div className={styles.tools}>
      <label>{t('Začátek', 'Start')} <input type="datetime-local" value={date} onChange={e => setDate(e.target.value)} /></label>
      <label>{t('Minut', 'Minutes')} <input type="number" min={1} max={720} value={minutes} onChange={e => setMinutes(Number(e.target.value))} /></label>
      <select aria-label={t('Rozsah odstávky', 'Maintenance scope')} value={owner} onChange={e => setOwner(e.target.value)}>
        <option value="">{t('Celá banka', 'Whole bank')}</option>
        {[...new Set(entries.map(row => row.owner))].sort().map(name => <option key={name}>{name}</option>)}
      </select>
      <button type="button" onClick={() => setDate(stamp(now - minutes * 60000))}>{t('Výpadek do teď', 'Outage ending now')}</button>
    </div>
    {!report ? <p role="alert">{t('Vyberte čas a 1 až 720 minut.', 'Choose a time and 1 to 720 minutes.')}</p> : <>
      <h3>{stamp(from).replace('T', ' ')} → {stamp(report.until).replace('T', ' ')} UTC</h3>
      <p role="status">{t('Dotčené řádky', 'Affected rows')} <b>{report.impacted.length}</b> · {t('Plánované starty', 'Planned starts')} <b>{report.starts}</b> ·
        {' '}{t('Nejisté plány', 'Uncertain plans')} <b>{report.unknown.length}</b></p>
      {report.alternative && <button type="button" onClick={() => setDate(stamp(report.alternative!.from))}>
        {t('Porovnat okno s méně starty', 'Compare a window with fewer starts')} · {stamp(report.alternative.from).replace('T', ' ')} UTC · {report.alternative.starts}×
      </button>}
      <p>{from < now ? t('Po výpadku ověřte dostupnost služeb, fronty, výsledky a duplicity. Chybějící signál nedokazuje vynechání. Platební úlohy neopakujte bez kontroly zaúčtování.',
        'After an outage verify availability, queues, results and duplicates. Missing evidence does not prove a missed run. Verify postings before replaying payments.') :
        t('Před odstávkou potvrďte vlastníky, termíny a dokončení rozběhnutých úloh. Po obnově ověřte první úspěšný běh a zůstatek front.',
          'Confirm owners, deadlines and drained work before maintenance. Verify the first successful run and queue depth after recovery.')}</p>
      {report.alternative && <p>{t('Porovnání po 15 minutách v dalších 24 h počítá pouze známé termíny. Kritičnost ověřte s vlastníky.', 'Compared every 15 minutes over 24 h using known times only. Confirm criticality with owners.')}</p>}
      <p>{t('Historie pokrývá nejvýše posledních 24 h. Intervaly, rozběhnuté úlohy a neznámé vazby vyžadují kontrolu i při nulovém počtu startů.',
        'History covers at most 24 h. Check intervals, active jobs and unknown dependencies even with zero planned starts.')}</p>
      {([report.impacted, report.unknown] as const).map((group, i) => <details key={i} open={!i}>
        <summary>{i ? t('Vyžaduje ověření', 'Needs verification') : t('Dopady a postup', 'Impact and recovery')} · {group.length}</summary>
        <div style={{ maxHeight: 320, overflow: 'auto' }}>
          {group.map(({ entry, starts, active, failure, observed, evidence }) => <details key={entry.file + entry.name + entry.schedule}>
            <summary>{failure ? '⚠ ' : ''}{entry.owner} · {entry.name} {entry.target && '→ ' + entry.target} · {starts.length}× {active && t('Běží nyní', 'Active now')}</summary>
            <p>{guidance[entry.kind]}</p>
            <p>{entry.kind} · {entry.schedule} {entry.zone} · {entry.concurrency} {entry.deadline !== undefined && ' · startingDeadlineSeconds ' + entry.deadline}</p>
            <p>{t('Běhy / signály', 'Runs / signals')} {observed.length} / {evidence.length} · {starts.slice(0, 6).map(ms => stamp(ms).slice(11)).join(' · ')}</p>
            <button type="button" onClick={() => inspect(entry.name)}>{t('Zobrazit na ose', 'Show on timeline')}</button>
          </details>)}
        </div>
      </details>)}
    </>}
  </section>
}
