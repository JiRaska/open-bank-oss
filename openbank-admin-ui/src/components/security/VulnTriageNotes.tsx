// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// ADR-0408 D4: the watcher's triage notes. Everything here is text the model wrote from a public
// advisory: it is labelled as such and rendered as plain text. How the last run ended is always
// shown, so an empty list cannot pass for "nothing affects us".

import { useEffect, useState } from 'react'
import { StatusBadge } from '@/components/ui/StatusBadge'
import type { Tone } from '@/components/ui/tone'
import { bi, type Bilingual } from '@/lib/i18n/bilingual'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { NOTES_UNAVAILABLE, type NotesState, type VulnNotes } from '@/lib/security/vulnNotes'

const STATE: Record<NotesState, { label: Bilingual; tone: Tone }> = {
  ok: { label: bi('Poslední běh v pořádku', 'Last run succeeded'), tone: 'success' },
  partial: { label: bi('Poslední běh neprošel vše', 'Last run did not cover everything'), tone: 'warning' },
  degraded: { label: bi('Poslední běh se nezdařil', 'Last run failed'), tone: 'warning' },
  stale: { label: bi('Agent déle než den neběžel', 'Agent has not run for over a day'), tone: 'warning' },
  'never-ran': { label: bi('Agent ještě neběžel', 'Agent has not run yet'), tone: 'neutral' },
  disabled: { label: bi('Agent je vypnutý', 'Agent is switched off'), tone: 'neutral' },
  unavailable: { label: bi('Agent neodpovídá', 'Agent is not responding'), tone: 'warning' },
}

export function VulnTriageNotes() {
  const { t, language } = useLanguage()
  const [data, setData] = useState<VulnNotes | null>(null)
  useEffect(() => {
    fetch('/api/security/vulns/notes', { cache: 'no-store' })
      .then(async r => {
        const body = r.ok ? await r.json() as VulnNotes : NOTES_UNAVAILABLE
        setData(Object.hasOwn(STATE, body.state) ? body : NOTES_UNAVAILABLE)
      })
      .catch(() => setData(NOTES_UNAVAILABLE))
  }, [])
  if (!data) return null
  const when = (iso: string) => new Date(iso).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')
  const state = STATE[data.state]
  return <section aria-label={t('Poznámky agenta', 'Agent notes')} data-testid="vuln-notes" style={{ margin: '16px 0' }}>
    <h2>{t('Poznámky agenta k novým kritickým zranitelnostem', 'Agent notes on new critical vulnerabilities')}</h2>
    <p>
      <StatusBadge status={data.state} label={state.label[language]} tone={state.tone} />
      {data.lastRunAt && <> {t('Poslední běh', 'Last run')}: {when(data.lastRunAt)}</>}
      {(data.state === 'degraded' || data.state === 'partial') && data.reason && <> · {data.reason}</>}
    </p>
    <p style={{ fontSize: 13, color: 'var(--text-secondary)' }}>
      {t('Agent denně porovnává kritické nálezy s veřejnými zprávami OSV. Text napsal jazykový model, před použitím ho ověřte. Rozhoduje člověk.',
        'Every day the agent compares critical findings with public OSV advisories. The text was written by a language model: verify it before use. A human decides.')}
    </p>
    {data.notes.length === 0 && data.state === 'ok' && <p>{t('Žádná nově zveřejněná kritická zranitelnost neodpovídá tomu, co běží.', 'No newly published critical vulnerability matches what is running.')}</p>}
    {data.notes.length === 0 && data.state !== 'ok' && <p>{t('Žádné poznámky. To neznamená, že se nás nic netýká.', 'No notes. This does not mean that nothing affects us.')}</p>}
    {data.notes.map(n => <article key={n.vulnId} style={{ borderTop: '1px solid var(--border)', padding: '10px 0' }}>
      <h3 style={{ fontSize: 14, margin: 0 }}>
        {n.advisoryUrl ? <a href={`https://osv.dev/vulnerability/${encodeURIComponent(n.vulnId)}`} target="_blank" rel="noopener noreferrer">{n.vulnId}</a> : n.vulnId}
      </h3>
      {n.summary ? <p>{n.summary}</p> : <p>{t('Model poznámku nedodal, nález ale platí.', 'The model gave no note; the finding still stands.')}</p>}
      {n.mitigation && <p><strong>{t('Návrh nápravy', 'Proposed mitigation')}:</strong> {n.mitigation}</p>}
      <p style={{ fontSize: 12, color: 'var(--text-secondary)' }}>
        {n.affectedImages.length > 0 && <>{t('V době nálezu běžela v', 'Ran at the time in')}: {n.affectedImages.join(', ')} · </>}
        {when(n.recordedAt)}{n.modelId && ` · ${n.modelId}`}
      </p>
    </article>)}
  </section>
}
