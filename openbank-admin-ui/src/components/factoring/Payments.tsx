// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useState, type FormEvent } from 'react'
import { Banknote, Plus } from 'lucide-react'
import { Drawer, EmptyState, LoadingState, LoadMoreControl, StatusBadge } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useCommand } from './api'
import { createdReceiptSchema, receiptPageSchema, type Receipt } from './contracts'
import { MatchDrawer } from './MatchDrawer'
import { amountCents, parseAmount, refusalText } from './model'
import { DrawerBody, FactoringUnavailable, NoticeCard, useFactoringFormat, type Notice } from './shared'
import { usePagedList } from './usePagedList'
import css from './factoring.module.css'

export function Payments({ canOperate, onChanged }: { canOperate: boolean; onChanged: () => void }) {
  const { t } = useLanguage()
  const { money, moment } = useFactoringFormat()
  const [search, setSearch] = useState('')
  const [onlyFree, setOnlyFree] = useState(true)
  const [matching, setMatching] = useState<Receipt | null>(null)
  const [recording, setRecording] = useState(false)
  const [notice, setNotice] = useState<Notice | null>(null)
  const list = usePagedList('/receipts', { unallocatedOnly: String(onlyFree), ...(search.trim() ? { search: search.trim() } : {}) }, receiptPageSchema)
  const done = (text: string) => {
    setMatching(null)
    setRecording(false)
    setNotice({ tone: 'success', text })
    void list.reload()
    onChanged()
  }

  return (
    <div className={css.stack}>
      <NoticeCard notice={notice} />
      <div className="card">
        <div className={css.toolbar}>
          <input className={`input ${css.grow}`} value={search} maxLength={64} onChange={event => setSearch(event.target.value)} aria-label={t('Hledat platbu', 'Find a payment')} placeholder={t('Číslo platby z výpisu', 'Payment number from the statement')} />
          <label className={css.grow} style={{ fontSize: 13 }}>
            <input type="checkbox" checked={onlyFree} onChange={event => setOnlyFree(event.target.checked)} /> {t('Jen platby, které čekají na přiřazení', 'Only payments waiting to be matched')}
          </label>
          {canOperate && <button type="button" className="btn btn-secondary btn-sm" onClick={() => setRecording(true)}><Plus size={14} aria-hidden="true" /> {t('Zaznamenat platbu', 'Record a payment')}</button>}
        </div>
        {list.unavailable ? (
          <FactoringUnavailable kind={list.unavailable} feature={t('platby', 'payments')} onRetry={() => void list.reload()} />
        ) : list.items === null ? <LoadingState label={t('Načítám platby', 'Loading payments')} /> : list.items.length === 0 ? (
          <EmptyState icon={<Banknote size={26} />} title={search.trim() ? t('Žádná platba neodpovídá hledání', 'No payment matches the search') : onlyFree ? t('Všechny platby jsou přiřazené', 'Every payment is matched') : t('Zatím žádná platba', 'No payment yet')} />
        ) : (
          <>
            <div className={css.scroll}>
              <table className="data-table" id="factoring-payments">
                <thead>
                  <tr>
                    <th scope="col">{t('Číslo platby z výpisu', 'Payment number from the statement')}</th>
                    <th scope="col">{t('Zaznamenána', 'Recorded')}</th>
                    <th scope="col" style={{ textAlign: 'right' }}>{t('Částka', 'Amount')}</th>
                    <th scope="col" style={{ textAlign: 'right' }}>{t('Přiřazeno', 'Matched')}</th>
                    <th scope="col" style={{ textAlign: 'right' }}>{t('Zbývá přiřadit', 'Left to match')}</th>
                    <th scope="col">{t('Stav', 'State')}</th>
                    <th scope="col"><span className="sr-only">{t('Akce', 'Action')}</span></th>
                  </tr>
                </thead>
                <tbody>
                  {list.items.map(item => {
                    const free = amountCents(item.availableAmount) > BigInt(0)
                    const booking = amountCents(item.reservedAmount) > BigInt(0)
                    return (
                      <tr key={item.id}>
                        <td style={{ fontWeight: 650 }}>{item.externalId}</td>{/* raw-id-ok: payment number printed on the bank statement */}
                        <td>{moment(item.receivedAt)}</td>
                        <td className={css.number}>{money(item.amount)}</td>
                        <td className={css.number}>{money(item.allocatedAmount)}</td>
                        <td className={css.number}>{money(item.availableAmount)}</td>
                        <td><StatusBadge status={free ? 'FREE' : booking ? 'BOOKING' : 'MATCHED'} tone={free ? 'warning' : booking ? 'info' : 'success'} label={free ? t('Čeká na přiřazení', 'Waiting to be matched') : booking ? t('Účtuje se', 'Being booked') : t('Celá přiřazená', 'Fully matched')} /></td>
                        <td>{canOperate && free && <button type="button" className="btn btn-primary btn-sm" onClick={() => setMatching(item)} aria-label={t(`Přiřadit platbu ${item.externalId} k faktuře`, `Match payment ${item.externalId} to an invoice`)}>{t('Přiřadit k faktuře', 'Match to an invoice')}</button>}</td>{/* raw-id-ok: payment number printed on the bank statement */}
                      </tr>
                    )
                  })}
                </tbody>
              </table>
            </div>
            <LoadMoreControl
              loaded={list.items.length} total={list.items.length} hasMore={list.hasMore} busy={list.busy} controls="factoring-payments"
              progressLabel={t(`Zobrazeno plateb: ${list.items.length}`, `Payments shown: ${list.items.length}`)}
              buttonLabel={t('Načíst další', 'Load more')} buttonAriaLabel={t('Načíst další platby', 'Load more payments')} onLoadMore={() => void list.loadMore()}
            />
          </>
        )}
      </div>
      {matching && <MatchDrawer payment={matching} onClose={() => setMatching(null)} onMatched={done} />}
      {recording && <RecordPayment onClose={() => setRecording(false)} onRecorded={done} />}
    </div>
  )
}

function RecordPayment({ onClose, onRecorded }: { onClose: () => void; onRecorded: (text: string) => void }) {
  const { t } = useLanguage()
  const { money } = useFactoringFormat()
  const send = useCommand()
  const [number, setNumber] = useState('')
  const [amount, setAmount] = useState('')
  const [busy, setBusy] = useState(false)
  const [checked, setChecked] = useState(false)
  const [asking, setAsking] = useState(false)
  const [notice, setNotice] = useState<Notice | null>(null)
  const value = parseAmount(amount)
  const title = t('Zaznamenat platbu od odběratele', 'Record a payment from a buyer')
  const submit = (event: FormEvent) => {
    event.preventDefault()
    setChecked(true)
    setNotice(null)
    setAsking(Boolean(number.trim() && value))
  }
  const record = async () => {
    if (!value) return
    setBusy(true)
    const result = await send('/receipts', { externalId: number.trim(), amount: value }, createdReceiptSchema)
    setBusy(false)
    setAsking(false)
    if (result.ok) onRecorded(t(`Platba ${number.trim()} na ${money(value)} je zaznamenaná. Teď ji přiřaďte k faktuře.`, `Payment ${number.trim()} of ${money(value)} is recorded. Now match it to an invoice.`))
    else setNotice({ tone: 'danger', text: refusalText(result, t) })
  }
  return (
    <Drawer title={title} onClose={onClose}>
      <DrawerBody title={title} onClose={onClose}>
        <p className={css.help}>{t('Opište platbu z bankovního výpisu. Stejné číslo platby systém podruhé nepřijme.', 'Copy the payment from the bank statement. The system does not accept the same payment number twice.')}</p>
        <form className={css.stack} onSubmit={submit} noValidate>
          <label className={css.field}>{t('Číslo platby z výpisu', 'Payment number from the statement')}
            <input className="input" value={number} maxLength={128} disabled={asking} aria-invalid={checked && !number.trim()} onChange={event => setNumber(event.target.value)} />
            {checked && !number.trim() && <span className={css.fieldError}>{t('Vyplňte číslo platby.', 'Enter the payment number.')}</span>}
          </label>
          <label className={css.field}>{t('Částka v Kč', 'Amount in CZK')}
            <input className="input" inputMode="decimal" value={amount} disabled={asking} aria-invalid={checked && !value} onChange={event => setAmount(event.target.value)} />
            {checked && !value && <span className={css.fieldError}>{t('Zadejte částku větší než nula, například 1 500,50.', 'Enter an amount above zero, for example 1500.50.')}</span>}
          </label>
          <NoticeCard notice={notice} />
          {asking && value ? (
            <div role="group" aria-label={t('Potvrzení platby', 'Confirm the payment')} className={css.actions}>
              <strong>{t(`Zaznamenat platbu ${number.trim()} na ${money(value)}? Smazat ji pak nejde.`, `Record payment ${number.trim()} of ${money(value)}? It cannot be deleted later.`)}</strong>
              <button type="button" className="btn btn-primary" disabled={busy} onClick={() => void record()}>{t('Ano, zaznamenat', 'Yes, record it')}</button>
              <button type="button" className="btn btn-secondary" autoFocus disabled={busy} onClick={() => setAsking(false)}>{t('Ne, opravit', 'No, change it')}</button>
            </div>
          ) : <button type="submit" className="btn btn-primary">{t('Zaznamenat platbu', 'Record the payment')}</button>}
        </form>
      </DrawerBody>
    </Drawer>
  )
}
