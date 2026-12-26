// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import type { ReactNode } from 'react'
import { X } from 'lucide-react'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { amountCents, amountRatio, formatAmountPercentage, formatFactoringMoney, usageTone } from './model'
import css from './factoring.module.css'

export function useFactoringFormat() {
  const { language } = useLanguage()
  const locale = language === 'cs' ? 'cs-CZ' : 'en-GB'
  return {
    money: (value: string) => formatFactoringMoney(value, locale),
    amountPercent: (used: bigint, limit: bigint) => formatAmountPercentage(used, limit, locale),
    percent: (value: number) => value.toLocaleString(locale, { style: 'percent', maximumFractionDigits: 2 }),
    // A due date is a calendar day, so it must not move with the reader's time zone.
    day: (value: string) => new Date(`${value}T00:00:00Z`).toLocaleDateString(locale, { timeZone: 'UTC' }),
    moment: (value: string) => new Date(value).toLocaleString(locale, { dateStyle: 'medium', timeStyle: 'short' }),
  }
}

export function FactoringUnavailable({ kind, feature, onRetry }: { kind: UnavailableKind; feature: string; onRetry: () => void }) {
  const { t, language } = useLanguage()
  // An older service version has no such list: say that, not "nothing found".
  const outdated = kind === 'not_found'
  return (
    <DataUnavailable
      kind={kind} service="factoring-service" feature={feature} lang={language} dense
      title={outdated ? t('Nasazená verze faktoringu tento přehled ještě neumí', 'The deployed factoring version has no such overview yet') : undefined}
      detail={outdated ? t('Data nejsou ztracená. Přehled se objeví po nasazení nové verze služby.', 'No data is lost. The overview appears once the new version of the service is deployed.') : undefined}
    >
      <button type="button" className="btn btn-secondary btn-sm" onClick={onRetry}>{t('Zkusit znovu', 'Try again')}</button>
    </DataUnavailable>
  )
}

export type Notice = { tone: 'success' | 'danger'; text: string }

export function NoticeCard({ notice }: { notice: Notice | null }) {
  if (!notice) return null
  return (
    <div role={notice.tone === 'danger' ? 'alert' : 'status'} className={`card ${css.panel} ${css.edge}`} data-tone={notice.tone}>
      {notice.text}
    </div>
  )
}

export function DrawerBody({ title, onClose, children }: { title: string; onClose: () => void; children: ReactNode }) {
  const { t } = useLanguage()
  return (
    <div className={`${css.stack} ${css.drawer}`}>
      <div className={css.option}>
        <h2 className={css.section}>{title}</h2>
        <button type="button" className="btn btn-ghost btn-sm" data-drawer-initial-focus onClick={onClose} aria-label={t('Zavřít', 'Close')}>
          <X size={16} aria-hidden="true" />
        </button>
      </div>
      {children}
    </div>
  )
}

/** How much of a limit is used, in words and as a bar. */
export function UsageBar({ used, limit, label }: { used: string; limit: string; label: string }) {
  const usedCents = amountCents(used)
  const limitCents = amountCents(limit)
  const share = amountRatio(usedCents, limitCents)
  const { amountPercent } = useFactoringFormat()
  const shareText = amountPercent(usedCents, limitCents)
  return (
    <div role="img" aria-label={`${label}: ${shareText}`} style={{ minWidth: 120 }}>
      <div className={css.track}>
        <div className={css.fill} data-tone={usageTone(usedCents, limitCents)} style={{ width: `${Math.min(100, share * 100)}%` }} />
      </div>
      <span className={css.muted}>{shareText}</span>
    </div>
  )
}
