// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { Aging, Overview, ReceivableStatus } from './contracts'
import { AGING_BUCKETS } from './contracts'
import { amountCents, amountRatio, bucketLabel, stageOf, stageWorker, statusLabel, type View } from './model'
import { useFactoringFormat } from './shared'
import css from './factoring.module.css'

const FLOW: ReceivableStatus[] = ['SUBMITTED', 'VERIFIED', 'APPROVED', 'FUNDING_PENDING', 'FUNDED', 'SETTLED']
const RETURNS: ReceivableStatus[] = ['RECOURSE_PENDING', 'RECOURSED']

type Props = { overview: Overview; view: View | null; onView: (view: View) => void; onPayments: () => void }

/** Where every invoice is. Each stage is a button that shows its invoices below. */
export function InvoiceFlow({ overview, view, onView }: Omit<Props, 'onPayments'>) {
  const { t } = useLanguage()
  const { money } = useFactoringFormat()
  const shown = [...FLOW, ...RETURNS.filter(status => stageOf(overview, status))]
  return (
    <section className={`card ${css.panel}`} aria-labelledby="factoring-flow">
      <h2 id="factoring-flow" className={css.section}>{t('Kde faktury jsou', 'Where the invoices are')}</h2>
      <p className={css.help}>{t('Faktura jde zleva doprava. Kliknutím na krok se dole ukážou jeho faktury.', 'An invoice moves from left to right. Click a step to list its invoices below.')}</p>
      <ol className={css.flow}>
        {shown.map(status => {
          const stage = stageOf(overview, status)
          return (
            <li key={status}>
              <button type="button" className={css.stage} aria-pressed={view === status} onClick={() => onView(view === status ? 'all' : status)}>
                <span className={css.stageName}>{statusLabel(status, t)}</span>
                <span className={css.stageCount}>{stage?.count ?? 0}</span>
                <span className={css.stageMeta}>{money(stage?.originalValue ?? '0.00')}</span>
                <span className={css.stageMeta}>{stageWorker(status, t)}</span>
              </button>
            </li>
          )
        })}
      </ol>
    </section>
  )
}

/** Only what needs a person. Nothing to solve is said plainly instead of showing zeros. */
export function Attention({ overview, view, onView, onPayments }: Props) {
  const { t } = useLanguage()
  const { money } = useFactoringFormat()
  const { accountingFailed: failed, overdue, unallocatedCash: cash } = overview
  const running = overview.accountingInProgress > 0 && t(`Právě se účtuje: ${overview.accountingInProgress}.`, `Being booked now: ${overview.accountingInProgress}.`)
  if (failed === 0 && overdue.count === 0 && cash.count === 0) {
    return (
      <div role="status" className={`card ${css.panel} ${css.edge}`} data-tone="success">
        {t('Žádný problém k řešení: žádné účtování se nezastavilo, nic není po splatnosti a všechny platby jsou přiřazené.', 'No problems to solve: no booking has stopped, nothing is overdue and every payment is matched.')} {running}
      </div>
    )
  }
  return (
    <section aria-labelledby="factoring-attention">
      <h2 id="factoring-attention" className={css.section}>{t('Vyžaduje pozornost', 'Needs attention')}</h2>
      <div className={css.attention}>
        {failed > 0 && (
          <button type="button" className={css.alertTile} data-tone="danger" aria-pressed={view === 'failed'} onClick={() => onView('failed')}>
            <span className={css.stageName}>{t('Účtování zastavené chybou', 'Bookings stopped by an error')}</span>
            <span className={css.stageCount}>{failed}</span>
            <span className={css.stageMeta}>{t('Zkontrolujte příčinu a další postup u faktury', 'Review the cause and next step on the invoice')}</span>
          </button>
        )}
        {overdue.count > 0 && (
          <button type="button" className={css.alertTile} data-tone="danger" aria-pressed={view === 'overdue'} onClick={() => onView('overdue')}>
            <span className={css.stageName}>{t('Faktury po splatnosti', 'Overdue invoices')}</span>
            <span className={css.stageCount}>{overdue.count}</span>
            <span className={css.stageMeta}>{t(`Odběratelé dluží ${money(overdue.amount)}`, `Buyers owe ${money(overdue.amount)}`)}</span>
          </button>
        )}
        {cash.count > 0 && (
          <button type="button" className={css.alertTile} data-tone="warning" onClick={onPayments}>
            <span className={css.stageName}>{t('Nepřiřazené platby', 'Unmatched payments')}</span>
            <span className={css.stageCount}>{cash.count}</span>
            <span className={css.stageMeta}>{t(`K přiřazení zbývá ${money(cash.amount)}`, `${money(cash.amount)} left to match`)}</span>
          </button>
        )}
      </div>
      {running && <p className={css.help} style={{ marginTop: 8 }}>{running}</p>}
    </section>
  )
}

export function AgingBars({ aging }: { aging: Aging }) {
  const { t } = useLanguage()
  const { money } = useFactoringFormat()
  const rows = AGING_BUCKETS.map(bucket => aging.find(item => item.bucket === bucket) ?? { bucket, count: 0, outstanding: '0.00' })
  const highest = rows.reduce((max, row) => {
    const outstanding = amountCents(row.outstanding)
    return outstanding > max ? outstanding : max
  }, BigInt(100))
  return (
    <section className={`card ${css.panel}`} aria-labelledby="factoring-aging">
      <h2 id="factoring-aging" className={css.section}>{t('Kolik zbývá zaplatit podle splatnosti', 'What is still to be paid, by due date')}</h2>
      <p className={css.help}>{t('Jen faktury, na které banka dala zálohu.', 'Only invoices the bank has advanced money on.')}</p>
      <div className={css.bars}>
        {rows.map(row => (
          <div key={row.bucket} className={css.bar}>
            <span>{bucketLabel(row.bucket, t)}</span>
            <div className={css.track} aria-hidden="true">
              <div className={css.fill} data-tone={row.bucket === 'CURRENT' ? undefined : row.bucket === 'DAYS_1_30' ? 'warning' : 'danger'} style={{ width: `${amountRatio(amountCents(row.outstanding), highest) * 100}%` }} />
            </div>
            <span className={css.number}>{`${money(row.outstanding)} (${row.count})`}</span>
          </div>
        ))}
      </div>
    </section>
  )
}
