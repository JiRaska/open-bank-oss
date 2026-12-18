// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import Link from 'next/link'
import { useEffect, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { loadOverdue, type OverdueReport } from './overdueReturns'
import { catalogueLabel, subjectLabel } from './registerLabels'
import { StatusText } from './RegisterText'
import { REGISTER_SOURCES } from './submissionRegister'

const SHOWN = 10

/** Missed deadlines, above the calendar of upcoming ones: the next date of a return hides the one it missed. */
export function OverduePanel() {
  const { t } = useLanguage()
  const [report, setReport] = useState<OverdueReport | null>(null)

  useEffect(() => {
    let active = true
    void loadOverdue().then(r => { if (active) setReport(r) })
    return () => { active = false }
  }, [])

  if (!report) return <p role="status">{t('Kontroluji zmeškané termíny…', 'Checking missed deadlines…')}</p>
  const certain = report.unread.length === 0 && report.neverStartedKnown
  const late = report.items.length > 0
  return (
    <section className="card" aria-labelledby="overdue-heading"
      style={{ padding: 16, marginBottom: 20, borderLeft: `3px solid var(${late ? '--danger-border' : certain ? '--success-border' : '--warning-border'})` }}>
      <h2 id="overdue-heading" style={{ fontSize: 14, fontWeight: 700, marginBottom: 8 }}>
        {t('Po termínu', 'Overdue')}{late ? ` (${report.items.length})` : ''}
      </h2>
      {late && <ul style={{ display: 'grid', gap: 6, fontSize: 13 }}>
        {report.items.slice(0, SHOWN).map(item => {
          const catalogue = item.catalogueId ? catalogueLabel(item.catalogueId) : null
          const subject = item.subject ? subjectLabel(item.subject) : null
          return (
            <li key={item.key}>
              <strong>{item.code} · {item.period}</strong>
              {' · '}{t('termín byl', 'was due')} {item.dueDate}
              {' · '}{item.status ? <StatusText status={item.status} /> : t('zatím nesestaveno', 'not assembled yet')}
              {catalogue ? ` · ${t(catalogue.cs, catalogue.en)}` : ''}{subject ? ` · ${t(subject.cs, subject.en)}` : ''}
            </li>
          )
        })}
      </ul>}
      {report.items.length > SHOWN && <p>{t(`A dalších ${report.items.length - SHOWN}.`, `And ${report.items.length - SHOWN} more.`)}</p>}
      {!late && certain && <p>{t('Žádný sledovaný výkaz není po termínu.', 'No monitored return is overdue.')}</p>}
      {report.unread.length > 0 && <p role="status">{t('Nepodařilo se úplně načíst:', 'Could not be read in full:')}{' '}
        {report.unread.map(id => { const s = REGISTER_SOURCES.find(x => x.id === id)!; return t(s.label.cs, s.label.en) }).join(', ')}.{' '}
        {t('Mohou tu chybět zmeškané termíny.', 'Missed deadlines may be absent here.')}</p>}
      {!report.neverStartedKnown && <p role="status">{t('Výkazy, které nikdo ani nezačal sestavovat, teď nelze zkontrolovat.',
        'Returns nobody has started cannot be checked right now.')}</p>}
      <p style={{ marginTop: 8, fontSize: 12, color: 'var(--text-secondary)' }}>
        {t('Hlídají se statutární výkazy a §38d; FINREP/COREP a FAÚ termín v evidenci nemají.',
          'Statutory returns and §38d are monitored; FINREP/COREP and FAU filings carry no due date in the register.')}{' '}
        <Link href="/regulatory/submissions">{t('Otevřít registr podání', 'Open the submission register')}</Link>
      </p>
    </section>
  )
}
