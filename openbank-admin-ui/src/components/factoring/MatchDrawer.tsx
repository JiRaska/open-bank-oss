// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useEffect, useRef, useState } from 'react'
import { Drawer, EmptyState, LoadingState } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { getJson } from '@/lib/services/resourceClient'
import { factoringUrl, useCommand } from './api'
import { accountingListSchema, allocationSchema, receiptPageSchema, receivablePageSchema, type Receipt, type Receivable } from './contracts'
import { amountCents, blockingAccounting, lowerAmount, refusalText, subtractAmount } from './model'
import { DrawerBody, FactoringUnavailable, NoticeCard, useFactoringFormat, type Notice } from './shared'
import { usePagedList } from './usePagedList'
import css from './factoring.module.css'

type Props = { onClose: () => void; onMatched: (text: string) => void } & (
  | { invoice: Receivable; payment?: undefined }
  | { payment: Receipt; invoice?: undefined }
)

/** Joins one payment with one invoice, from either side. The service takes the lower of the two amounts. */
export function MatchDrawer({ invoice, payment, onClose, onMatched }: Props) {
  const { t } = useLanguage()
  const title = invoice
    ? t(`Přiřadit platbu k faktuře ${invoice.invoiceNumber}`, `Match a payment to invoice ${invoice.invoiceNumber}`)
    : t(`Přiřadit platbu ${payment.externalId}`, `Match payment ${payment.externalId}`) // raw-id-ok: payment number printed on the bank statement
  return (
    <Drawer title={title} onClose={onClose} width={560}>
      <DrawerBody title={title} onClose={onClose}>
        {invoice
          ? <PaymentChoice invoice={invoice} onMatched={onMatched} />
          : <InvoiceChoice payment={payment} onMatched={onMatched} />}
      </DrawerBody>
    </Drawer>
  )
}

function useMatch(onMatched: Props['onMatched']) {
  const { t } = useLanguage()
  const { money } = useFactoringFormat()
  const send = useCommand()
  const active = useRef(false)
  useEffect(() => {
    active.current = true
    return () => { active.current = false }
  }, [])
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState<Notice | null>(null)
  const match = async (payment: Receipt, invoice: Receivable) => {
    setBusy(true)
    setNotice(null)
    const operations = await getJson(factoringUrl(`/receivables/${encodeURIComponent(invoice.id)}/accounting-operations`), accountingListSchema)
    if (!active.current) return
    if (!operations.ok || blockingAccounting(operations.data)) {
      setBusy(false)
      setNotice({ tone: 'danger', text: refusalText({ ok: false, kind: 'unverified', message: null }, t) })
      return
    }
    const result = await send(`/receipts/${encodeURIComponent(payment.id)}/allocations`, { receivableId: invoice.id, expectedAmount: lowerAmount(payment.availableAmount, invoice.outstandingValue) }, allocationSchema)
    if (!active.current) return
    setBusy(false)
    if (result.ok) {
      onMatched(t(`${money(result.data.amount)} přiřazeno k faktuře ${invoice.invoiceNumber}. Zůstatek se změní po zaúčtování.`, `${money(result.data.amount)} matched to invoice ${invoice.invoiceNumber}. The balance changes once it is booked.`))
    } else setNotice({ tone: 'danger', text: refusalText(result, t) })
  }
  return { busy, notice, match }
}

/**
 * Booking a match cannot be undone, so the first click only asks. Suppliers number invoices alike, so the
 * question repeats both sides in full and says what the match leaves behind.
 */
function Choice({ name, detail, payment, invoice, busy, onTake }: { name: string; detail: string; payment: Receipt; invoice: Receivable; busy: boolean; onTake: () => void }) {
  const { t } = useLanguage()
  const { money } = useFactoringFormat()
  const [asking, setAsking] = useState(false)
  const take = lowerAmount(payment.availableAmount, invoice.outstandingValue)
  const left = subtractAmount(invoice.outstandingValue, take)
  const free = subtractAmount(payment.availableAmount, take)
  return (
    <li className={css.option}>
      <div><strong>{name}</strong><div className={css.muted}>{detail}</div>
        {asking && (
          <p className={css.help}>
            {t(`Zaúčtovat ${money(take)} z platby ${payment.externalId} na fakturu ${invoice.invoiceNumber}, dodavatel ${invoice.sellerId}, odběratel IČO ${invoice.debtorIco}?`, `Book ${money(take)} from payment ${payment.externalId} to invoice ${invoice.invoiceNumber}, supplier ${invoice.sellerId}, buyer ICO ${invoice.debtorIco}?`)}{/* raw-id-ok: payment number and supplier name a person entered */}{' '}
            {amountCents(left) > BigInt(0) ? t(`Na faktuře zbude zaplatit ${money(left)}.`, `${money(left)} will be left to pay on the invoice.`) : t('Faktura tím bude celá zaplacená.', 'The invoice will be fully paid.')}{' '}
            {amountCents(free) > BigInt(0) && t(`Z platby zůstane volných ${money(free)}. `, `${money(free)} of the payment stays free. `)}
            <strong>{t('Nelze vzít zpět.', 'This cannot be taken back.')}</strong>
          </p>
        )}</div>
      {asking ? (
        <div className={css.actions} style={{ flexWrap: 'nowrap' }}>
          <button type="button" className="btn btn-primary btn-sm" disabled={busy} onClick={onTake}>{t('Ano, přiřadit', 'Yes, match')}</button>
          <button type="button" className="btn btn-secondary btn-sm" autoFocus disabled={busy} onClick={() => setAsking(false)}>{t('Ne', 'No')}</button>
        </div>
      ) : (
        <button type="button" className="btn btn-primary btn-sm" disabled={busy} onClick={() => setAsking(true)} aria-label={t(`Přiřadit ${money(take)}, ${name}`, `Match ${money(take)}, ${name}`)}>
          {t(`Přiřadit ${money(take)}`, `Match ${money(take)}`)}
        </button>
      )}
    </li>
  )
}

function PaymentChoice({ invoice, onMatched }: { invoice: Receivable; onMatched: Props['onMatched'] }) {
  const { t } = useLanguage()
  const { money, moment } = useFactoringFormat()
  const { busy, notice, match } = useMatch(onMatched)
  const [search, setSearch] = useState('')
  const list = usePagedList('/receipts', { unallocatedOnly: 'true', ...(search.trim() ? { search: search.trim() } : {}) }, receiptPageSchema)
  return (
    <>
      <p className={css.help}>{t(`Na faktuře zbývá zaplatit ${money(invoice.outstandingValue)}. Vyberte platbu, která k ní patří.`, `${money(invoice.outstandingValue)} is still to be paid on the invoice. Choose the payment that belongs to it.`)}</p>
      <NoticeCard notice={notice} />
      <input className="input" value={search} maxLength={64} onChange={event => setSearch(event.target.value)} aria-label={t('Hledat platbu', 'Find a payment')} placeholder={t('Číslo platby z výpisu', 'Payment number from the statement')} />
      {list.unavailable ? <FactoringUnavailable kind={list.unavailable} feature={t('platby', 'payments')} onRetry={() => void list.reload()} />
        : list.items === null ? <LoadingState label={t('Načítám platby', 'Loading payments')} />
        : list.items.length === 0 ? <EmptyState title={search.trim() ? t('Žádná volná platba neodpovídá hledání', 'No free payment matches the search') : t('Žádná volná platba', 'No free payment')} description={t('Novou platbu zaznamenáte na záložce Platby.', 'Record a payment on the Payments tab.')} />
        : (
          <ul id="factoring-payment-choice">
            {list.items.map(item => (
              <Choice key={item.id} name={item.externalId} detail={t(`volných ${money(item.availableAmount)} z ${money(item.amount)}, zaznamenána ${moment(item.receivedAt)}`, `${money(item.availableAmount)} free of ${money(item.amount)}, recorded ${moment(item.receivedAt)}`)} payment={item} invoice={invoice} busy={busy || list.busy} onTake={() => void match(item, invoice)} />
            ))}
          </ul>
        )}
      {list.hasMore && <button type="button" className="btn btn-secondary btn-sm" disabled={list.busy} onClick={() => void list.loadMore()}>{t('Načíst další', 'Load more')}</button>}
    </>
  )
}

function InvoiceChoice({ payment, onMatched }: { payment: Receipt; onMatched: Props['onMatched'] }) {
  const { t } = useLanguage()
  const { money, day } = useFactoringFormat()
  const { busy, notice, match } = useMatch(onMatched)
  const [search, setSearch] = useState('')
  const list = usePagedList('/receivables', { status: 'FUNDED', ...(search.trim() ? { search: search.trim() } : {}) }, receivablePageSchema)
  return (
    <>
      <p className={css.help}>{t(`Z platby je volných ${money(payment.availableAmount)}. Vyberte fakturu, kterou odběratel zaplatil.`, `${money(payment.availableAmount)} of the payment is free. Choose the invoice the buyer paid.`)}</p>
      <NoticeCard notice={notice} />
      <input className="input" value={search} maxLength={64} onChange={event => setSearch(event.target.value)} aria-label={t('Hledat fakturu', 'Find an invoice')} placeholder={t('Číslo faktury, IČO odběratele nebo dodavatel', 'Invoice number, buyer ICO or supplier')} />
      {list.unavailable ? <FactoringUnavailable kind={list.unavailable} feature={t('faktury', 'invoices')} onRetry={() => void list.reload()} />
        : list.items === null ? <LoadingState label={t('Načítám faktury', 'Loading invoices')} />
        : list.items.length === 0 ? <EmptyState title={search.trim() ? t('Žádná faktura neodpovídá hledání', 'No invoice matches the search') : t('Žádná faktura nečeká na úhradu', 'No invoice waits for payment')} />
        : (
          <ul id="factoring-invoice-choice">
            {list.items.map(({ receivable, accounting }) => (
              <Choice
                key={receivable.id} name={receivable.invoiceNumber} busy={busy || list.busy || accounting !== null} payment={payment} invoice={receivable}
                detail={accounting === undefined
                  ? t('Stav účtování není dostupný', 'Booking state unavailable')
                  : accounting
                  ? t(`${receivable.sellerId}, předchozí účtování ještě neskončilo`, `${receivable.sellerId}, the previous booking has not finished`) // raw-id-ok: supplier name entered with the limit, the service holds no other
                  : t(`${receivable.sellerId}, odběratel IČO ${receivable.debtorIco}, zbývá ${money(receivable.outstandingValue)}, splatnost ${day(receivable.dueDate)}`, `${receivable.sellerId}, buyer ICO ${receivable.debtorIco}, ${money(receivable.outstandingValue)} left, due ${day(receivable.dueDate)}`)} // raw-id-ok: supplier name entered with the limit, the service holds no other
                onTake={() => void match(payment, receivable)}
              />
            ))}
          </ul>
        )}
      {list.hasMore && <button type="button" className="btn btn-secondary btn-sm" disabled={list.busy} onClick={() => void list.loadMore()}>{t('Načíst další', 'Load more')}</button>}
    </>
  )
}
