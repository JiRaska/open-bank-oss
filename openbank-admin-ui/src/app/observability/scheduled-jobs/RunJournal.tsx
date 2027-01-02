// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { RunRecord } from '@/lib/observability/runJournal'
import type { BankPlan } from '@/lib/observability/scheduledJobs'

const utc = (ms: number) => new Date(ms).toISOString().slice(5, 23).replace('T', ' ')

export function RunJournal({ entry, onRecords }: { entry: BankPlan; onRecords: (rows: RunRecord[]) => void }) {
  const { t } = useLanguage()
  const [results, setResults] = useState<RunRecord[]>([])
  const [state, setState] = useState('idle')
  const [before, setBefore] = useState<string>()
  const [related, setRelated] = useState<string>()
  async function load(cursor?: string, relation?: string) {
    setState('loading')
    const params = new URLSearchParams({ journal: entry.name, owner: entry.owner, kind: entry.kind })
    if (cursor) params.set('before', cursor)
    if (relation) params.set('related', relation)
    try {
      const response = await fetch('/api/observability/scheduled-jobs?' + params, {
        cache: 'no-store', signal: AbortSignal.timeout(10000),
      })
      if (!response.ok) throw new Error()
      const data = await response.json()
      const rows = new Map((cursor ? results : []).map(row => [row.id, row]))
      for (const row of data.items as RunRecord[]) {
        if (!rows.get(row.id)?.end) rows.set(row.id, row)
      }
      if (!relation) onRecords([...rows.values()])
      setRelated(relation)
      setResults([...rows.values()].sort((a,b) => b.start - a.start))
      setBefore(data.before)
      setState(data.truncated ? 'partial' : 'loaded')
    } catch {
      setResults([])
      setBefore(undefined)
      setState('error')
    }
  }
  const busy = state === 'loading'
  return <div>
    <button type="button" disabled={busy} onClick={() => load()}>
      {busy ? '…' : t('Načíst běhy z provozních záznamů', 'Load execution journal')}</button>
    {state === 'error' && <p>{t('Záznamy nedostupné', 'Journal unavailable')}</p>}
    {(state === 'loaded' || state === 'partial') && <>
      <p>{related ? t('Vazby běhu', 'Run relationships') : entry.name} · {results.length} ·
        {t(' Záznamy přijaté za 24 h. Výpadky sběru mohou způsobit mezery. Časy UTC.',
          ' Records collected over 24 h. Collection gaps are possible. UTC times.')}</p>
      <div style={{ maxHeight: 320, overflow: 'auto' }}>
        {results.map(run => <details key={run.id}>
          <summary>{utc(run.start)} · {run.name} · {run.status}</summary>
          <p>{run.id} {run.end > 0 && ' → ' + utc(run.end)}</p>
          {run.scheduled > 0 && <p>{t('Plánovaný start', 'Scheduled start')} · {utc(run.scheduled)}</p>}
          {run.next > 0 && <p>{t('Následující termín při tomto běhu', 'Next trigger at observation')} · {utc(run.next)}</p>}
          {run.parent && <button type="button" disabled={busy} onClick={() => load(undefined, run.parent)}>
            {t('Rodič', 'Parent')} · {run.parent}</button>}
          {entry.kind === 'Temporal' && <button type="button" disabled={busy} onClick={() => load(undefined, run.id)}>
            {t('Ukázat potomky', 'Find children')}</button>}
        </details>)}
      </div>
      {state === 'partial' && <p>{t('Výpis je neúplný.', 'Partial list.')}</p>}
      {before && <button type="button" onClick={() => load(before, related)}>{t('Načíst starší', 'Load earlier')}</button>}
    </>}
  </div>
}
