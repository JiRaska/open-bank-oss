// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useEffect, useState } from 'react'
import { EmptyState, LoadingState } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { getJson, type Loaded } from '@/lib/services/resourceClient'
import { factoringUrl, useCommand } from '../api'
import { FactoringUnavailable, NoticeCard, type Notice, useFactoringFormat } from '../shared'
import css from '../factoring.module.css'
import { pendingSchema, type Buyer, type Editor, type Review } from './contracts'
import { ReviewDrawer } from './ReviewDrawer'

type Props = {
  canPropose: boolean
  canApprove: boolean
  buyer: Buyer | null
  disclosed: readonly Buyer[]
  clearBuyer: () => void
  refreshBuyers: () => void
}

export function LimitReviews({ canPropose, canApprove, buyer, disclosed, clearBuyer, refreshBuyers }: Props) {
  const { t } = useLanguage()
  const send = useCommand()
  const [revision, setRevision] = useState(0)
  const [notice, setNotice] = useState<Notice | null>(null)
  const [editor, setEditor] = useState<Editor | null>(null)
  const target = buyer ? { kind: 'proposal' as const, buyer } : editor
  const close = () => {
    clearBuyer()
    setEditor(null)
  }
  const refresh = () => {
    setRevision(previous => previous + 1)
    refreshBuyers()
  }

  return (
    <section className="card" aria-labelledby="factoring-limit-reviews">
      <div className={css.toolbar}>
        <div className={css.grow}>
          <h2 className={css.section} id="factoring-limit-reviews">{t('Návrhy limitů odběratelů', 'Buyer limit proposals')}</h2>
          <p className={css.help}>{t('Limit se změní až po schválení druhou osobou. Zobrazuje se až 100 nejstarších návrhů.', 'A second person must approve each change. The list shows up to 100 oldest proposals.')}</p>
        </div>
        <button type="button" className="btn btn-secondary btn-sm" onClick={refresh}>{t('Obnovit návrhy', 'Refresh proposals')}</button>
        {canPropose && (
          <button type="button" className="btn btn-primary btn-sm" onClick={() => setEditor({ kind: 'proposal' })}>
            {t('Navrhnout limit', 'Propose limit')}
          </button>
        )}
      </div>
      <NoticeCard notice={notice} />
      <PendingQueue key={revision} canApprove={canApprove} onRetry={refresh} onDecide={review => setEditor({ kind: 'decision', review })} />
      {target && (target.kind === 'proposal' ? canPropose : canApprove) && (
        <ReviewDrawer editor={target} disclosed={disclosed} send={send} onClose={close} onResult={result => {
          close()
          setNotice(result)
          refresh()
        }} />
      )}
    </section>
  )
}

function PendingQueue({ canApprove, onRetry, onDecide }: {
  canApprove: boolean; onRetry: () => void; onDecide: (review: Review) => void
}) {
  const { t } = useLanguage()
  const { money, moment } = useFactoringFormat()
  const [queue, setQueue] = useState<Loaded<Review[]> | null>(null)
  useEffect(() => {
    let current = true
    void getJson(factoringUrl('/debtor-limit-reviews'), pendingSchema).then(result => {
      if (current) setQueue(result)
    })
    return () => { current = false }
  }, [])

  if (!queue) return <LoadingState label={t('Načítám návrhy', 'Loading proposals')} />
  if (!queue.ok) return <FactoringUnavailable kind={queue.kind} feature={t('návrhy limitů', 'limit proposals')} onRetry={onRetry} />
  if (!queue.data.length) return <EmptyState title={t('Žádné návrhy nečekají na rozhodnutí', 'No proposals awaiting a decision')} />
  return (
    <div className={css.scroll}>
      <table className="data-table">
        <thead><tr>
          <th scope="col">{t('IČO odběratele', 'Buyer ICO')}</th>
          <th scope="col" className={css.number}>{t('Původní limit', 'Original limit')}</th>
          <th scope="col" className={css.number}>{t('Navržený limit', 'Proposed limit')}</th>
          <th scope="col">{t('Podáno', 'Submitted')}</th>
          <th scope="col">{t('Platí do', 'Expires')}</th>
          <th scope="col">{t('Rozhodnutí', 'Decision')}</th>
        </tr></thead>
        <tbody>
          {queue.data.map(row => (
            <tr key={row.id}>
              <th scope="row">{row.debtorIco}</th>
              <td className={css.number}>{row.baselineLimit === null ? t('Dosud nenastaven', 'Not yet set') : money(row.baselineLimit)}</td>
              <td className={css.number}>{money(row.proposedLimit)}</td>
              <td>{moment(row.proposedAt)}</td>
              <td>{moment(row.expiresAt)}</td>
              <td>
                {canApprove && row.canDecide ? (
                  <button type="button" className="btn btn-secondary btn-sm" onClick={() => onDecide(row)}
                    aria-label={t(`Posoudit návrh pro IČO ${row.debtorIco}`, `Review proposal for ICO ${row.debtorIco}`)}>
                    {t('Posoudit', 'Review')}
                  </button>
                ) : <span className={css.muted}>{t('Čeká na další osobu', 'Awaiting another reviewer')}</span>}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}
