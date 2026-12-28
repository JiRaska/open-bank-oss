// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useState } from 'react'
import { useAuth } from '@/lib/auth/useAuth'
import { EmptyState, LoadingState, LoadMoreControl } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { debtorPageSchema, facilityPageSchema } from './contracts'
import { FactoringUnavailable, UsageBar, useFactoringFormat } from './shared'
import { usePagedList } from './usePagedList'
import { LimitReviews } from './reviews/LimitReviews'
import type { Buyer } from './reviews/contracts'
import css from './factoring.module.css'

export function Limits() {
  const auth = useAuth()
  const canPropose = auth.hasPermission('factoring:operate')
  const canApprove = auth.hasPermission('factoring:approve')
  // An operator change must discard the previous officer's queue, command keys and confirmation.
  if (!auth.user?.id || auth.user.error || !auth.isAuthenticated) return null
  return <OfficerLimits key={JSON.stringify([auth.user.id, canPropose, canApprove])} canPropose={canPropose} canApprove={canApprove} />
}

function OfficerLimits({ canPropose, canApprove }: { canPropose: boolean; canApprove: boolean }) {
  const { t } = useLanguage()
  const [buyer, setBuyer] = useState<Buyer | null>(null)
  const { money, percent } = useFactoringFormat()
  const suppliers = usePagedList('/facilities', {}, facilityPageSchema)
  const buyers = usePagedList('/debtor-limits', {}, debtorPageSchema)
  return (
    <div className={css.stack}>
      {(canPropose || canApprove) && (
        <LimitReviews
          canPropose={canPropose} canApprove={canApprove} buyer={buyer} disclosed={buyers.unavailable ? [] : buyers.items ?? []}
          clearBuyer={() => setBuyer(null)} refreshBuyers={() => void buyers.reload()}
        />
      )}
      <section className="card" aria-labelledby="factoring-suppliers">
        <div className={css.heading}>
          <h2 id="factoring-suppliers" className={css.section}>{t('Dodavatelé', 'Suppliers')}</h2>
          <p className={css.help}>{t('Kolik může banka jednomu dodavateli nejvýš předfinancovat a kolik z toho už dala.', 'The most the bank may advance to one supplier, and how much of it is out already.')}</p>
        </div>
        {suppliers.unavailable ? <FactoringUnavailable kind={suppliers.unavailable} feature={t('limity dodavatelů', 'supplier limits')} onRetry={() => void suppliers.reload()} />
          : suppliers.items === null ? <LoadingState label={t('Načítám limity', 'Loading limits')} />
          : suppliers.items.length === 0 ? <EmptyState title={t('Žádný dodavatel nemá limit', 'No supplier has a limit')} />
          : (
            <>
              <div className={css.scroll}>
                <table className="data-table" id="factoring-supplier-limits">
                  <thead><tr>
                    <th scope="col">{t('Dodavatel', 'Supplier')}</th>
                    <th scope="col" style={{ textAlign: 'right' }}>{t('Limit', 'Limit')}</th>
                    <th scope="col" style={{ textAlign: 'right' }}>{t('Čerpáno', 'Used')}</th>
                    <th scope="col">{t('Využití', 'Usage')}</th>
                    <th scope="col" style={{ textAlign: 'right' }}>{t('Záloha z faktury', 'Advance on an invoice')}</th>
                    <th scope="col" style={{ textAlign: 'right' }}>{t('Poplatek', 'Fee')}</th>
                  </tr></thead>
                  <tbody>
                    {suppliers.items.map(item => (
                      <tr key={item.id}>
                        <td style={{ fontWeight: 650 }}>{item.sellerId}</td>{/* raw-id-ok: supplier name entered with the limit, the service holds no other */}
                        <td className={css.number}>{money(item.creditLimit)}</td>
                        <td className={css.number}>{money(item.used)}</td>
                        <td><UsageBar used={item.used} limit={item.creditLimit} label={t(`Využití limitu ${item.sellerId}`, `Limit usage of ${item.sellerId}`)} /></td>{/* raw-id-ok: supplier name entered with the limit, the service holds no other */}
                        <td className={css.number}>{percent(item.advanceRate)}</td>
                        <td className={css.number}>{percent(item.feeRate)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              <LoadMoreControl loaded={suppliers.items.length} total={suppliers.items.length} hasMore={suppliers.hasMore} busy={suppliers.busy} controls="factoring-supplier-limits"
                progressLabel={t(`Zobrazeno dodavatelů: ${suppliers.items.length}`, `Suppliers shown: ${suppliers.items.length}`)} buttonLabel={t('Načíst další', 'Load more')} buttonAriaLabel={t('Načíst další dodavatele', 'Load more suppliers')} onLoadMore={() => void suppliers.loadMore()} />
            </>
          )}
      </section>
      <section className="card" aria-labelledby="factoring-buyers">
        <div className={css.heading}>
          <h2 id="factoring-buyers" className={css.section}>{t('Odběratelé', 'Buyers')}</h2>
          <p className={css.help}>{t('Kolik smí jeden odběratel dlužit přes všechny dodavatele dohromady.', 'The most one buyer may owe across all suppliers together.')}</p>
        </div>
        {buyers.unavailable ? <FactoringUnavailable kind={buyers.unavailable} feature={t('limity odběratelů', 'buyer limits')} onRetry={() => void buyers.reload()} />
          : buyers.items === null ? <LoadingState label={t('Načítám limity', 'Loading limits')} />
          : buyers.items.length === 0 ? <EmptyState title={t('Žádný odběratel nemá limit', 'No buyer has a limit')} />
          : (
            <>
              <div className={css.scroll}>
                <table className="data-table" id="factoring-buyer-limits">
                  <thead><tr>
                    <th scope="col">{t('IČO odběratele', 'Buyer ICO')}</th>
                    <th scope="col" style={{ textAlign: 'right' }}>{t('Limit', 'Limit')}</th>
                    <th scope="col" style={{ textAlign: 'right' }}>{t('Čerpáno', 'Used')}</th>
                    <th scope="col">{t('Využití', 'Usage')}</th>
                    {canPropose && <th scope="col">{t('Změna limitu', 'Limit change')}</th>}
                  </tr></thead>
                  <tbody>
                    {buyers.items.map(item => (
                      <tr key={item.debtorIco}>
                        <td style={{ fontWeight: 650 }}>{item.debtorIco}</td>
                        <td className={css.number}>{money(item.creditLimit)}</td>
                        <td className={css.number}>{money(item.used)}</td>
                        <td><UsageBar used={item.used} limit={item.creditLimit} label={t(`Využití limitu ${item.debtorIco}`, `Limit usage of ${item.debtorIco}`)} /></td>
                        {canPropose && (
                          <td>
                            <button type="button" className="btn btn-secondary btn-sm" onClick={() => setBuyer(item)}
                              aria-label={t(`Navrhnout změnu limitu pro IČO ${item.debtorIco}`, `Propose a limit change for ICO ${item.debtorIco}`)}>
                              {t('Navrhnout změnu', 'Propose change')}
                            </button>
                          </td>
                        )}
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              <LoadMoreControl loaded={buyers.items.length} total={buyers.items.length} hasMore={buyers.hasMore} busy={buyers.busy} controls="factoring-buyer-limits"
                progressLabel={t(`Zobrazeno odběratelů: ${buyers.items.length}`, `Buyers shown: ${buyers.items.length}`)} buttonLabel={t('Načíst další', 'Load more')} buttonAriaLabel={t('Načíst další odběratele', 'Load more buyers')} onLoadMore={() => void buyers.loadMore()} />
            </>
          )}
      </section>
    </div>
  )
}
