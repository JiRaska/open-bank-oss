// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useMemo, useState, type FormEvent } from 'react'
import Link from 'next/link'
import { FileText, Search } from 'lucide-react'
import { EmptyState, LoadingState, LoadMoreControl, StatusBadge } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { receivablePageSchema } from './contracts'
import { scopedQuery, type InvoiceScope } from './invoiceScope'
import { badge, daysOverdue, daysText, rowHint, VIEWS, viewLabel, type View } from './model'
import { FactoringUnavailable, useFactoringFormat } from './shared'
import { usePagedList } from './usePagedList'
import css from './factoring.module.css'

export function InvoiceList({ view, search, scope, businessDate, canOperate, onView, onSearch, onClear }: {
  view: View; search: string; scope?: InvoiceScope; businessDate?: string; canOperate: boolean; onView: (view: View) => void; onSearch: (text: string) => void; onClear: () => void
}) {
  const { t } = useLanguage()
  const { money, day } = useFactoringFormat()
  const [text, setText] = useState(search)
  // Reject the entire page if an older upstream ignored the company filter, including on load more.
  const schema = useMemo(() => scope ? receivablePageSchema.refine(page => page.items.every(({ receivable }) =>
    'facilityId' in scope ? receivable.facilityId === scope.facilityId : receivable.debtorIco === scope.debtorIco,
  )) : receivablePageSchema, [scope])
  const list = usePagedList('/receivables', { ...scope, ...VIEWS[view], ...(search ? { search } : {}) }, schema)
  const returnQuery = scope ? scopedQuery(scope, view, search) : ''
  const submit = (event: FormEvent) => { event.preventDefault(); onSearch(text.trim()) }

  return (
    <div className="card">
      <form className={css.toolbar} onSubmit={submit}>
        <label htmlFor="factoring-view" className="sr-only">{t('Zobrazit', 'Show')}</label>
        <select id="factoring-view" className="input" style={{ width: 'auto' }} value={view} onChange={event => onView(event.target.value as View)}>
          {(Object.keys(VIEWS) as View[]).map(item => <option key={item} value={item}>{viewLabel(item, t)}</option>)}
        </select>
        <input
          className={`input ${css.grow}`} value={text} maxLength={64} onChange={event => setText(event.target.value)}
          aria-label={t('Hledat fakturu', 'Find an invoice')} placeholder={t('Číslo faktury, IČO odběratele nebo dodavatel', 'Invoice number, buyer ICO or supplier')}
        />
        <button type="submit" className="btn btn-secondary btn-sm"><Search size={14} aria-hidden="true" /> {t('Hledat', 'Search')}</button>
        {(search || view !== 'all') && (
          <button type="button" className="btn btn-ghost btn-sm" onClick={() => { setText(''); onClear() }}>{t('Zrušit filtr', 'Clear filter')}</button>
        )}
      </form>
      {list.unavailable ? (
        <FactoringUnavailable kind={list.unavailable} feature={t('faktury', 'invoices')} onRetry={() => void list.reload()} />
      ) : list.items === null ? (
        <LoadingState label={t('Načítám faktury', 'Loading invoices')} />
      ) : list.items.length === 0 ? (
        <EmptyState
          icon={<FileText size={26} />} title={t('Žádná faktura neodpovídá výběru', 'No invoice matches the selection')}
          description={view !== 'all' || search ? t('Zkuste zrušit filtr.', 'Try clearing the filter.') : !canOperate ? undefined : t('Novou fakturu založíte tlačítkem nahoře.', 'Create an invoice with the button above.')}
        />
      ) : (
        <>
          <div className={css.scroll}>
            <table className="data-table" id="factoring-invoices" aria-busy={list.busy}>
              <thead>
                <tr>
                  <th scope="col">{t('Faktura', 'Invoice')}</th>
                  <th scope="col">{t('Dodavatel', 'Supplier')}</th>
                  <th scope="col">{t('Odběratel (IČO)', 'Buyer (ICO)')}</th>
                  <th scope="col" style={{ textAlign: 'right' }}>{t('Hodnota', 'Value')}</th>
                  <th scope="col" style={{ textAlign: 'right' }}>{t('Zbývá zaplatit', 'Still to pay')}</th>
                  <th scope="col">{t('Splatnost', 'Due')}</th>
                  <th scope="col">{t('Stav', 'State')}</th>
                  <th scope="col">{t('Co dál', 'What next')}</th>
                </tr>
              </thead>
              <tbody>
                {list.items.map(row => {
                  const { receivable } = row
                  const late = businessDate ? daysOverdue(receivable, businessDate) : 0
                  const failed = row.accounting?.status === 'FAILED'
                  return (
                    <tr key={receivable.id}>
                      <td style={{ minWidth: 108 }}><Link href={`/factoring/invoices/${encodeURIComponent(receivable.id)}${returnQuery}`} style={{ fontWeight: 650, overflowWrap: 'anywhere' }}>{receivable.invoiceNumber}</Link></td>
                      <td>{receivable.sellerId}</td>{/* raw-id-ok: supplier name entered with the limit, the service holds no other */}
                      <td>{receivable.debtorIco}</td>
                      <td className={css.number}>{money(receivable.originalValue)}</td>
                      <td className={css.number}>{money(receivable.outstandingValue)}</td>
                      <td>
                        <div>{day(receivable.dueDate)}</div>
                        {late > 0 && <div className={css.late}>{t(`${daysText(late, t)} po splatnosti`, `${daysText(late, t)} overdue`)}</div>}
                      </td>
                      <td><StatusBadge status={receivable.status} {...badge(receivable, row.accounting, t)} /></td>
                      <td className={failed ? css.late : undefined}>{rowHint(row, t)}</td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
          <LoadMoreControl
            loaded={list.items.length} total={list.items.length} hasMore={list.hasMore} busy={list.busy} controls="factoring-invoices"
            progressLabel={t(`Zobrazeno faktur: ${list.items.length}`, `Invoices shown: ${list.items.length}`)}
            buttonLabel={t('Načíst další', 'Load more')} busyLabel={t('Načítám…', 'Loading…')} buttonAriaLabel={t('Načíst další faktury', 'Load more invoices')}
            onLoadMore={() => void list.loadMore()}
          />
        </>
      )}
    </div>
  )
}
