// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import Link from 'next/link'
import { useEffect, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { loadOverdue, type OverdueReport } from './overdueReturns'
import { catalogueLabel, subjectLabel } from './registerLabels'
import { StatusText, UncheckedText } from './RegisterText'
import { REGISTER_SOURCES, type RegisterSource } from './submissionRegister'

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

  // One live region for both states, so a screen reader hears the result and not only "checking".
  return <div aria-live="polite">{report ? <Result report={report} /> : <p>{t('Kontroluji zmeškané termíny…', 'Checking missed deadlines…')}</p>}</div>
}

function Result({ report }: { report: OverdueReport }) {
  const { t } = useLanguage()
  const names = (ids: RegisterSource[]) => ids.map(id => { const s = REGISTER_SOURCES.find(x => x.id === id)!; return t(s.label.cs, s.label.en) }).join(', ')
  const certain = report.unread.length === 0 && report.denied.length === 0 && report.neverStartedKnown && report.unchecked.length === 0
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
              {' · '}{item.status ? <StatusText status={item.status} /> : item.started ? t('nepodáno', 'not filed') : t('zatím nesestaveno', 'not assembled yet')}
              {catalogue && <> · <span title={item.catalogueId ?? undefined}>{t(catalogue.cs, catalogue.en)}</span></>}
              {subject && <> · <span title={item.subject ?? undefined}>{t(subject.cs, subject.en)}</span></>}
            </li>
          )
        })}
      </ul>}
      {report.items.length > SHOWN && <p>{t(`A dalších ${report.items.length - SHOWN}.`, `And ${report.items.length - SHOWN} more.`)}</p>}
      {!late && certain && <p>{t('Žádný sledovaný výkaz není po termínu.', 'No monitored return is overdue.')}</p>}
      {report.unread.length > 0 && <p>{t('Nepodařilo se úplně načíst:', 'Could not be read in full:')} {names(report.unread)}.{' '}
        {t('Mohou tu chybět zmeškané termíny.', 'Missed deadlines may be absent here.')}</p>}
      {report.denied.length > 0 && <p>{t('K těmto zdrojům vaše role nemá přístup:', 'Your role has no access to:')} {names(report.denied)}.{' '}
        {t('Zmeškané termíny z nich tu nejsou.', 'Their missed deadlines are not shown here.')}</p>}
      <UncheckedText items={report.unchecked} />
      {!report.neverStartedKnown && <p>{report.neverStartedDenied
        ? t('Kontrolu výkazů, které nikdo nezačal sestavovat, vaše role nevidí.', 'Your role cannot see the check for returns nobody has started.')
        : t('Výkazy, které nikdo ani nezačal sestavovat, teď nelze zkontrolovat.', 'Returns nobody has started cannot be checked right now.')}</p>}
      <p style={{ marginTop: 8, fontSize: 12, color: 'var(--text-secondary)' }}>
        {t('Hlídají se statutární výkazy a založené měsíce §38d. Měsíc §38d, ke kterému nepřišla žádná srážka, tu vidět není. FINREP/COREP a FAÚ termín v evidenci nemají.',
          'Statutory returns and opened §38d months are monitored. A §38d month with no remittance received is not visible here. FINREP/COREP and FAU filings carry no due date in the register.')}{' '}
        <Link href="/regulatory/submissions">{t('Otevřít registr podání', 'Open the submission register')}</Link>
      </p>
    </section>
  )
}
