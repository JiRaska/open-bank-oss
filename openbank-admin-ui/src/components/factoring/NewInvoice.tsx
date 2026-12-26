// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useState, type FormEvent } from 'react'
import { Drawer, LoadingState } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useCommand } from './api'
import { debtorPageSchema, facilityPageSchema, receivableSchema } from './contracts'
import { parseAmount, refusalText } from './model'
import { DrawerBody, FactoringUnavailable, NoticeCard, type Notice } from './shared'
import { usePagedList } from './usePagedList'
import css from './factoring.module.css'

/** Supplier and buyer are chosen from those with a limit, so nobody types an internal number. */
export function NewInvoice({ onClose, onCreated }: { onClose: () => void; onCreated: (id: string) => void }) {
  const { t } = useLanguage()
  const send = useCommand()
  const suppliers = usePagedList('/facilities', {}, facilityPageSchema)
  const buyers = usePagedList('/debtor-limits', {}, debtorPageSchema)
  const [form, setForm] = useState({ facilityId: '', debtorIco: '', invoiceNumber: '', amount: '', dueDate: '' })
  const [checked, setChecked] = useState(false)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState<Notice | null>(null)
  const set = (field: keyof typeof form) => (event: { target: { value: string } }) => setForm(previous => ({ ...previous, [field]: event.target.value }))
  const amount = parseAmount(form.amount)
  const title = t('Nová faktura k financování', 'New invoice to finance')
  const problem = suppliers.unavailable ?? buyers.unavailable

  const submit = async (event: FormEvent) => {
    event.preventDefault()
    setChecked(true)
    const numberOk = /[\p{L}\p{N}]/u.test(form.invoiceNumber)
    if (!form.facilityId || !form.debtorIco || !numberOk || !amount || !form.dueDate) return
    setBusy(true)
    const result = await send('/receivables', { ...form, invoiceNumber: form.invoiceNumber.trim(), amount }, receivableSchema)
    setBusy(false)
    if (result.ok) onCreated(result.data.id)
    else setNotice({ tone: 'danger', text: refusalText(result, t) })
  }
  const missing = (bad: boolean, text: string) => checked && bad ? <span className={css.fieldError}>{text}</span> : null
  const more = (list: { hasMore: boolean; busy: boolean; loadMore: () => Promise<void> }, label: string) => list.hasMore
    ? <button type="button" className="btn btn-ghost btn-sm" disabled={list.busy} onClick={() => void list.loadMore()}>{label}</button> : null

  return (
    <Drawer title={title} onClose={onClose}>
      <DrawerBody title={title} onClose={onClose}>
        {problem ? (
          <FactoringUnavailable kind={problem} feature={t('limity', 'limits')} onRetry={() => { void suppliers.reload(); void buyers.reload() }} />
        ) : !suppliers.items || !buyers.items ? <LoadingState label={t('Načítám dodavatele a odběratele', 'Loading suppliers and buyers')} /> : (
          <form className={css.stack} onSubmit={event => void submit(event)} noValidate>
            <label className={css.field}>{t('Dodavatel, který fakturu prodává', 'Supplier selling the invoice')}
              <select className="input" value={form.facilityId} onChange={set('facilityId')}>
                <option value="">{t('Vyberte dodavatele', 'Choose a supplier')}</option>
                {suppliers.items.map(item => <option key={item.id} value={item.id}>{item.sellerId}</option>)}{/* raw-id-ok: supplier name entered with the limit, the service holds no other */}
              </select>
              {missing(!form.facilityId, t('Vyberte dodavatele.', 'Choose a supplier.'))}
              {more(suppliers, t('Další dodavatelé', 'More suppliers'))}
            </label>
            <label className={css.field}>{t('IČO odběratele, který má platit', 'ICO of the buyer who should pay')}
              <select className="input" value={form.debtorIco} onChange={set('debtorIco')}>
                <option value="">{t('Vyberte odběratele', 'Choose a buyer')}</option>
                {buyers.items.map(item => <option key={item.debtorIco} value={item.debtorIco}>{item.debtorIco}</option>)}
              </select>
              {missing(!form.debtorIco, t('Vyberte odběratele.', 'Choose a buyer.'))}
              {more(buyers, t('Další odběratelé', 'More buyers'))}
            </label>
            <label className={css.field}>{t('Číslo faktury', 'Invoice number')}
              <input className="input" value={form.invoiceNumber} maxLength={128} onChange={set('invoiceNumber')} />
              {missing(!/[\p{L}\p{N}]/u.test(form.invoiceNumber), t('Vyplňte číslo faktury.', 'Enter the invoice number.'))}
            </label>
            <label className={css.field}>{t('Částka faktury v Kč', 'Invoice amount in CZK')}
              <input className="input" inputMode="decimal" value={form.amount} onChange={set('amount')} />
              {missing(!amount, t('Zadejte částku větší než nula, například 25 000,00.', 'Enter an amount above zero, for example 25000.00.'))}
            </label>
            <label className={css.field}>{t('Datum splatnosti', 'Due date')}
              <input className="input" type="date" value={form.dueDate} onChange={set('dueDate')} />
              {missing(!form.dueDate, t('Vyberte datum splatnosti.', 'Choose the due date.'))}
            </label>
            <p className={css.help}>{t('Dodavatel nebo odběratel v seznamu chybí? Nejdřív musí mít nastavený limit.', 'Is the supplier or buyer missing? They need a limit first.')}</p>
            <NoticeCard notice={notice} />
            <button type="submit" className="btn btn-primary" disabled={busy}>{t('Přijmout fakturu', 'Accept the invoice')}</button>
          </form>
        )}
      </DrawerBody>
    </Drawer>
  )
}
