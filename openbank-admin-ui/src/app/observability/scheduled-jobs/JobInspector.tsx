// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { jobFlags } from '@/lib/observability/jobTimeline'
import type { ScheduledJob } from '@/lib/observability/scheduledJobs'
import styles from './JobTimeline.module.css'

export function jobMessage(row: ScheduledJob, now: number, t: (cs: string, en: string) => string) {
  const flags = jobFlags(row, now)
  const latest = row.attempts[0]
  if (flags.drift) return t('Rozdíl v datech', 'Data drift')
  if (flags.failed) return t('Chyba běhu', 'Run failed')
  if (flags.paused) return t('Pozastaveno', 'Paused')
  if (flags.overdue) return t('Chybí včasné potvrzení', 'Success overdue')
  if (flags.running) return t('Běží', 'Running')
  if (latest?.outcome === 'SKIPPED') return t('Přeskočeno', 'Skipped')
  if (latest?.outcome === 'SUCCEEDED') return t('Dokončeno', 'Completed')
  if (latest?.scheduledAt && Date.parse(latest.scheduledAt) < now && !latest.startedAt) {
    return t('Start nepotvrzen', 'Start unconfirmed')
  }
  return row.lastSuccessAt ? t('Signál úspěchu', 'Success signal') : t('Chybí data', 'No evidence')
}

export function Comparison() {
  const { t } = useLanguage()
  const [state, setState] = useState<'idle' | 'confirm' | 'waiting' | 'done' | 'drift' | 'unknown' | 'denied'>('idle')
  async function submit() {
    setState('waiting')
    try {
      const result = await fetch('/api/observability/scheduled-jobs', {
        method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Job-Action': 'reconcile' },
      })
      if (result.status === 403 || result.status === 409) return setState('denied')
      if (result.ok) {
        const { status } = await result.json()
        if (status === 'IN_SYNC') return setState('done')
        if (status === 'DRIFT') return setState('drift')
      }
    } catch {
      // The service can finish even when the response is lost.
    }
    setState('unknown')
  }
  const feedback = {
    waiting: t('Čekám na výsledek…', 'Waiting for result…'),
    done: t('Ruční kontrola dokončena. Data souhlasí.', 'Manual comparison complete. Data matches.'),
    drift: t('Ruční kontrola zjistila rozdíly.', 'Manual comparison found discrepancies.'),
    denied: t('Služba požadavek odmítla.', 'The service rejected the request.'),
    unknown: t('Výsledek neznámý. Před dalším pokusem ověřte stav u vlastníka.', 'Outcome unknown. Check with the owner before retrying.'),
  }
  if (state === 'idle') return <button type="button" onClick={() => setState('confirm')}>{t('Spustit kontrolu znovu', 'Run comparison again')}</button>
  if (state === 'confirm') return <div>
    <p>{t('Porovnat aktuální data a zapsat nový výsledek? Tím se nahradí poslední report.', 'Compare current data and record a new result? This replaces the latest report.')}</p>
    <button type="button" onClick={submit}>{t('Potvrdit spuštění', 'Confirm run')}</button>
    <button type="button" onClick={() => setState('idle')}>{t('Zrušit', 'Cancel')}</button>
  </div>
  return <p role="status">{feedback[state]}</p>
}

export function JobInspector({ row, id, now, canReconcile, onSelect, onClose }: {
  row: ScheduledJob; id?: string; now: number; canReconcile: boolean
  onSelect: (id: string) => void; onClose: () => void
}) {
  const { t } = useLanguage()
  const stamp = (value: string | null) => value && Number.isFinite(Date.parse(value)) ? new Date(value).toISOString().slice(0, 19).replace('T', ' ') : '—'
  const selected = row.attempts.find(run => run.id === id)
  const results = {
    SUCCEEDED: t('Dokončeno', 'Completed'), RUNNING: t('Běží', 'Running'), FAILED: t('Chyba', 'Failure'),
    PARTIAL: t('Částečně', 'Partial'), UNKNOWN: t('Neznámý', 'Unknown'), SKIPPED: t('Přeskočeno', 'Skipped'),
  }
  return <div className={styles.inspector}>
    <div className={styles.header}>
      <h3>{row.key.name}</h3>
      <button type="button" onClick={onClose}>{t('Zavřít', 'Close')} ×</button>
    </div>
    <p>{row.key.owner} · {row.key.source} · {jobMessage(row, now, t)}</p>
    <p>{t('Plán', 'Schedule')} · {row.schedule ?? (row.expectedIntervalSeconds ? row.expectedIntervalSeconds + ' s' : '—')} {row.timeZone}</p>
    <p>{t('Další start', 'Next start')} · {row.paused ? '—' : stamp(row.nextRunAt)} UTC</p>
    <p>{t('Poslední signál úspěchu', 'Last success signal')} · {stamp(row.lastSuccessAt)} UTC</p>
    {selected && <div>
      <strong>{results[selected.outcome]} · {selected.id}</strong>
      <p>{t('Plán', 'Schedule')} {stamp(selected.scheduledAt)} · {t('Start', 'Start')} {stamp(selected.startedAt)} · {t('Konec', 'End')} {stamp(selected.finishedAt)} UTC</p>
    </div>}
    <h4>{t('Dostupná historie', 'Available history')} · {row.attempts.length}</h4>
    {row.attempts.map(run => <button key={run.id} type="button" aria-pressed={id === run.id} onClick={() => onSelect(run.id)}>
      {stamp(run.startedAt)} · {results[run.outcome]} · {run.id}
    </button>)}
    {!row.attempts.length && <p>{t('Zdroj neposkytuje jednotlivé běhy.', 'The source does not supply individual attempts.')}</p>}
    {canReconcile && row.key.source === 'QUARKUS' && row.key.name === 'analytics-reconciliation' &&
      row.key.owner === 'analytics-sink' && !jobFlags(row, now).running && !row.paused && <Comparison />}
  </div>
}
