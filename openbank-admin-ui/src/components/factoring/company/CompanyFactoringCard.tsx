// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

'use client'

import Link from 'next/link'
import { z } from 'zod'
import { ArrowRight } from 'lucide-react'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { EmptyState, LoadingState } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useServiceResource } from '@/lib/services/useServiceResource'
import { debtorSchema, facilitySchema } from '../contracts'
import { FactoringUnavailable, UsageBar, useFactoringFormat } from '../shared'
import css from '../factoring.module.css'

const companySchema = z.object({
  partyId: z.string(),
  facility: facilitySchema.pick({ id: true, creditLimit: true, used: true }).extend({ id: z.string().uuid() }).nullable(),
  debtor: debtorSchema.extend({ debtorIco: z.string().regex(/^[0-9]{8}$/) }).nullable(),
})

function LimitSummary({ title, limit, href, linkLabel }: {
  title: string
  limit: { used: string; creditLimit: string }
  href: string
  linkLabel: string
}) {
  const { t } = useLanguage()
  const { money } = useFactoringFormat()
  return (
    <div>
      <div className={css.actions}>
        <h3 className={css.section}>{title}</h3>
        <Link prefetch={false} href={href} className="btn btn-secondary btn-sm" style={{ marginInlineStart: 'auto' }}>
          {linkLabel} <ArrowRight size={14} aria-hidden="true" />
        </Link>
      </div>
      <dl className={css.facts} style={{ marginBottom: 8 }}>
        <div className={css.fact}><dt>{t('Limit', 'Limit')}</dt><dd>{money(limit.creditLimit)}</dd></div>
        <div className={css.fact}><dt>{t('Čerpáno', 'Used')}</dt><dd>{money(limit.used)}</dd></div>
      </dl>
      <UsageBar used={limit.used} limit={limit.creditLimit} label={t(`Čerpání limitu: ${title}`, `Limit usage: ${title}`)} />
    </div>
  )
}

/** Only the server can match a company to a facility or a buyer limit. */
export function CompanyFactoringCard({ partyId }: { partyId: string }) {
  const { t, language } = useLanguage()
  const { data, unavailable, loading, reload } = useServiceResource(
    `/api/factoring/companies/${encodeURIComponent(partyId)}`,
    { select: raw => companySchema.extend({ partyId: z.literal(partyId) }).parse(raw) },
  )
  const title = t('Faktoring', 'Factoring')
  return (
    <section className={`card ${css.panel}`} style={{ gridColumn: '1 / -1' }} aria-labelledby="company-factoring">
      <h2 className={css.section} id="company-factoring">{title}</h2>
      {loading ? <LoadingState label={t('Načítám faktoringové limity', 'Loading factoring limits')} />
        : unavailable?.kind === 'unauthorized' ? (
          <DataUnavailable kind="unauthorized" lang={language} dense
            title={t('Přístup k faktoringu je omezen', 'Factoring access is restricted')}
            detail={t('Ověřte své přihlášení a oprávnění k zobrazení limitů.', 'Check your session and permission to view limits.')} />
        ) : unavailable || !data ? (
          <FactoringUnavailable kind={unavailable?.kind ?? 'error'} feature={title} onRetry={reload} />
        ) : !data.facility && !data.debtor ? (
          <EmptyState title={t(
            'U tohoto subjektu není ověřena vazba na žádný faktoringový limit',
            'No verified link to a factoring limit for this party',
          )} />
        ) : (
          <div className={css.columns}>
            {data.facility ? (
              <LimitSummary title={t('Dodavatel', 'Supplier')} limit={data.facility}
                href={`/factoring?facilityId=${encodeURIComponent(data.facility.id)}`}
                linkLabel={t('Vystavené faktury', 'Sales invoices')} />
            ) : (
              <p className={css.help}>{t('Vazba na limit dodavatele není ověřena.', 'No verified link to a supplier limit.')}</p>
            )}
            {data.debtor ? (
              <LimitSummary title={t('Odběratel', 'Buyer')} limit={data.debtor}
                href={`/factoring?debtorIco=${encodeURIComponent(data.debtor.debtorIco)}`}
                linkLabel={t('Přijaté faktury', 'Purchase invoices')} />
            ) : (
              <p className={css.help}>{t('Vazba na limit odběratele není ověřena.', 'No verified link to a buyer limit.')}</p>
            )}
          </div>
        )}
    </section>
  )
}
