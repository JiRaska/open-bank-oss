// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { EmptyState, LoadingState, LoadMoreControl } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { debtorPageSchema, facilityPageSchema } from './contracts'
import { FactoringUnavailable, UsageBar, useFactoringFormat } from './shared'
import { usePagedList } from './usePagedList'
import css from './factoring.module.css'

/** Read only: a limit decides how much the bank risks, and the service has no second approver for it yet. */
export function Limits() {
  const { t } = useLanguage()
  const { money, percent } = useFactoringFormat()
  const suppliers = usePagedList('/facilities', {}, facilityPageSchema)
  const buyers = usePagedList('/debtor-limits', {}, debtorPageSchema)
  return (
    <div className={css.stack}>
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
                  </tr></thead>
                  <tbody>
                    {buyers.items.map(item => (
                      <tr key={item.debtorIco}>
                        <td style={{ fontWeight: 650 }}>{item.debtorIco}</td>
                        <td className={css.number}>{money(item.creditLimit)}</td>
                        <td className={css.number}>{money(item.used)}</td>
                        <td><UsageBar used={item.used} limit={item.creditLimit} label={t(`Využití limitu ${item.debtorIco}`, `Limit usage of ${item.debtorIco}`)} /></td>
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
