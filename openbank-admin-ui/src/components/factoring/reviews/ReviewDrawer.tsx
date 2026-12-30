// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useState, type FormEvent } from 'react'
import { Drawer } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { useCommand } from '../api'
import { amountCents, parseAmount, refusalText } from '../model'
import { DrawerBody, type Notice, useFactoringFormat } from '../shared'
import css from '../factoring.module.css'
import { reviewSchema, validReason, type Editor, type Buyer } from './contracts'

type Props = {
  editor: Editor
  disclosed: readonly Buyer[]
  send: ReturnType<typeof useCommand>
  onClose: () => void
  onResult: (notice: Notice) => void
}

export function ReviewDrawer({ editor, disclosed, send, onClose, onResult }: Props) {
  const { t } = useLanguage()
  const { money, moment } = useFactoringFormat()
  const review = editor.kind === 'decision' ? editor.review : null
  const buyer = editor.kind === 'proposal' ? editor.buyer : null
  const [ico, setIco] = useState(review?.debtorIco ?? buyer?.debtorIco ?? '')
  const [amount, setAmount] = useState('')
  const [reason, setReason] = useState('')
  const [decision, setDecision] = useState<'APPROVE' | 'REJECT' | null>(null)
  const [confirmation, setConfirmation] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [uncertain, setUncertain] = useState(false)
  const title = review ? t('Posoudit návrh limitu', 'Review limit proposal') : t('Návrh limitu odběratele', 'Buyer limit proposal')
  // The list is paged. Absence from the loaded rows cannot prove there is no existing agreement.
  // A late list response may change the editable draft, but must never change a retry.
  const [submittedBuyer, setSubmittedBuyer] = useState<Buyer>()
  const frozen = busy || uncertain
  const current = frozen ? submittedBuyer : buyer ?? disclosed.find(row => row.debtorIco === ico)
  const baseline = review ? review.baselineLimit : current?.creditLimit
  const limit = review ? review.proposedLimit : parseAmount(amount)
  const icoOk = /^\d{8}$/.test(ico)
  const used = review?.used ?? current?.used
  const belowUsed = used && limit && amountCents(limit) < amountCents(used)
  const valid = review ? review.canDecide && decision !== null && (decision === 'REJECT' || !belowUsed) && validReason(reason)
    : icoOk && !!limit && limit !== baseline && !belowUsed
  const basis = JSON.stringify([ico, baseline, used, limit, decision, review?.id, review?.baselineVersion])
  const confirmed = confirmation === basis
  const clearConfirmation = () => setConfirmation(null)
  const close = () => {
    if (busy) return
    if (uncertain) onResult({ tone: 'danger', text: t('Výsledek je nejistý. Před dalším krokem ověřte stav návrhu.', 'The outcome is uncertain. Check the proposal before proceeding.') })
    else onClose()
  }

  async function submit(event: FormEvent) {
    event.preventDefault()
    if (!valid || !confirmed || busy || !limit) return
    if (review && !uncertain && Date.parse(review.expiresAt) <= Date.now()) {
      onResult({ tone: 'danger', text: t('Čas pro rozhodnutí vypršel. Obnovili jsme návrhy.', 'The decision window expired. The proposals have been refreshed.') })
      return
    }
    if (!uncertain) setSubmittedBuyer(current)
    setBusy(true)
    // Keep an ambiguous retry on the exact proposal, terms and key the officer confirmed.
    const expected = reviewSchema.refine(row => row.debtorIco === ico && row.proposedLimit === limit &&
      (!review || (row.id === review.id && row.baselineVersion === review.baselineVersion &&
        row.baselineLimit === review.baselineLimit && row.status === (decision === 'APPROVE' ? 'APPROVED' : 'REJECTED'))))
    const result = review
      ? await send(`/debtor-limit-reviews/${review.id}/decision`, { decision, reason: reason.trim() }, expected)
      : await send('/debtor-limits', { debtorIco: ico, creditLimit: limit }, expected)
    setBusy(false)
    if (!result.ok) {
      if (result.kind === 'unknown') { setUncertain(true); return }
      if (result.kind === 'forbidden' && review) {
        onResult({
          tone: 'danger',
          text: t('Rozhodnutí vyžaduje oprávnění schvalovatele a vícefaktorové ověření. Znovu se přihlaste a ověřte své oprávnění.',
            'Decisions require approval rights and multi-factor authentication. Sign in again and check your permissions.'),
        })
        return
      }
      const text = result.kind === 'refused'
        ? t('Požadavek neprošel. Zkontrolujte aktuální návrhy, limit a čerpání. O návrhu může rozhodnout jen jiná osoba.',
          'The request was declined. Check the latest proposals, limit and usage. Only a different person can decide.')
        : refusalText(result, t)
      onResult({ tone: 'danger', text })
      return
    }
    const messages = {
      PENDING: t('Návrh čeká na schválení druhou osobou.', 'The proposal awaits a second person’s approval.'),
      APPROVED: t('Návrh byl schválen.', 'The proposal was approved.'),
      REJECTED: t('Návrh byl zamítnut.', 'The proposal was rejected.'),
      EXPIRED: t('Platnost návrhu vypršela.', 'The proposal expired.'),
    }
    onResult({ tone: result.data.status === 'EXPIRED' ? 'danger' : 'success', text: messages[result.data.status] })
  }

  return (
    <Drawer title={title} onClose={close}>
      <DrawerBody title={title} onClose={close}>
        <form className={css.stack} onSubmit={event => void submit(event)} noValidate>
          {review || buyer ? (
            <dl className={css.facts}>
              <div className={css.fact}><dt>{t('IČO odběratele', 'Buyer ICO')}</dt><dd>{ico}</dd></div>
              <div className={css.fact}><dt>{t('Původní limit', 'Original limit')}</dt><dd>{baseline ? money(baseline) : t('Dosud nenastaven', 'Not yet set')}</dd></div>
              {used && <div className={css.fact}><dt>{t('Čerpáno', 'Used')}</dt><dd>{money(used)}</dd></div>}
              {review && (
                <>
                  <div className={css.fact}><dt>{t('Navržený limit', 'Proposed limit')}</dt><dd>{money(review.proposedLimit)}</dd></div>
                  <div className={css.fact}><dt>{t('Platí do', 'Expires')}</dt><dd>{moment(review.expiresAt)}</dd></div>
                </>
              )}
            </dl>
          ) : (
            <label className={css.field}>{t('IČO odběratele', 'Buyer ICO')}
              <input className="input" inputMode="numeric" value={ico} disabled={frozen} aria-invalid={!!ico && !icoOk} onChange={event => { setIco(event.target.value); clearConfirmation() }} />
              {!icoOk && <span className={css.help}>{t('Zadejte osm číslic včetně počátečních nul.', 'Enter eight digits including leading zeros.')}</span>}
            </label>
          )}
          {!buyer && !review && icoOk && (
            current ? (
              <dl className={css.facts}>
                <div className={css.fact}><dt>{t('Původní limit', 'Original limit')}</dt><dd>{money(current.creditLimit)}</dd></div>
                <div className={css.fact}><dt>{t('Čerpáno', 'Used')}</dt><dd>{money(current.used)}</dd></div>
              </dl>
            ) : (
              <p className={css.help}>
                {t('IČO není v načtené části seznamu. Ověřte limit a čerpání před odesláním.',
                  'This ICO is outside the loaded list. Check the existing limit and usage before submitting.')}
              </p>
            )
          )}
          {review && belowUsed && (
            <p role="alert" className={css.fieldError}>
              {t('Navržený limit je nižší než aktuální čerpání. Návrh můžete zamítnout nebo znovu načíst čerpání.',
                'The proposed limit is below current usage. Reject the proposal or refresh the usage.')}
            </p>
          )}
          {review ? (
            <>
              <fieldset className={css.stack} disabled={frozen}>
                <legend>{t('Rozhodnutí', 'Decision')}</legend>
                <label><input type="radio" name="decision" disabled={!!belowUsed} checked={decision === 'APPROVE'} onChange={() => { setDecision('APPROVE'); clearConfirmation() }} /> {t('Schválit a nastavit limit', 'Approve and apply the limit')}</label>
                <label><input type="radio" name="decision" checked={decision === 'REJECT'} onChange={() => { setDecision('REJECT'); clearConfirmation() }} /> {t('Zamítnout a ponechat původní stav', 'Reject and keep the original limit')}</label>
              </fieldset>
              <label className={css.field}>{t('Důvod rozhodnutí', 'Decision reason')}
                <input className="input" maxLength={500} value={reason} disabled={frozen} onChange={event => { setReason(event.target.value); clearConfirmation() }} />
                {!validReason(reason) && <span className={css.help}>{t('Uveďte důvod v rozsahu 1 až 500 znaků.', 'Give a reason in 1 to 500 characters.')}</span>}
              </label>
            </>
          ) : (
            <>
              <label className={css.field}>{t('Navržený limit v Kč', 'Proposed limit in CZK')}
                <input className="input" inputMode="decimal" value={amount} disabled={frozen} onChange={event => { setAmount(event.target.value); clearConfirmation() }} />
                {!limit && <span className={css.help}>{t('Zadejte kladnou částku s nejvýše dvěma desetinnými místy.', 'Enter a positive amount with up to two decimal places.')}</span>}
                {limit === baseline && <span className={css.fieldError}>{t('Tento limit už platí.', 'This limit is already in effect.')}</span>}
                {belowUsed && <span className={css.fieldError}>{t('Limit musí pokrýt čerpanou částku.', 'The limit must cover the amount used.')}</span>}
              </label>
              <p className={css.help}>{t('Návrh může změnit i dříve nastavený limit. Změnu musí schválit druhá osoba.', 'A proposal can replace an existing limit. A second person must approve the change.')}</p>
            </>
          )}
          {valid && limit && (
            <label>
              <input type="checkbox" checked={confirmed} disabled={frozen} onChange={event => setConfirmation(event.target.checked ? basis : null)} />{' '}
              {decision === 'REJECT'
                ? t(`Potvrzuji zamítnutí návrhu ${money(limit)} pro IČO ${ico}.`, `I confirm rejecting the proposed ${money(limit)} for ICO ${ico}.`)
                : decision === 'APPROVE'
                  ? t(`Potvrzuji nastavení limitu ${money(limit)} pro IČO ${ico}.`, `I confirm applying the ${money(limit)} limit for ICO ${ico}.`)
                  : t(`Potvrzuji návrh limitu ${money(limit)} pro IČO ${ico}.`, `I confirm proposing a ${money(limit)} limit for ICO ${ico}.`)}
            </label>
          )}
          {uncertain && <p role="alert" className={css.help}>{t('Výsledek je nejistý. Zkontrolujte stav. Ověření použije stejný požadavek a klíč.', 'The outcome is uncertain. Check the status. Retrying uses the same request and key.')}</p>}
          <button type="submit" className={decision === 'REJECT' ? 'btn btn-danger' : 'btn btn-primary'} disabled={!valid || !confirmed || busy}>
            {uncertain ? t('Zopakovat stejný požadavek', 'Retry the same request')
              : decision === 'APPROVE' ? t('Schválit limit', 'Approve limit')
                : decision === 'REJECT' ? t('Zamítnout návrh', 'Reject proposal') : t('Odeslat návrh', 'Submit proposal')}
          </button>
        </form>
      </DrawerBody>
    </Drawer>
  )
}
