// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useEffect, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { StatusBadge } from '@/components/ui'
import { calendarCountdown, dueState, type DueInput } from './due'

type Props = DueInput & {
  /** Injectable clock for tests; the badge otherwise ticks once a minute. */
  now?: Date
}

const TONE = { overdue: 'danger', 'due-soon': 'warning', 'on-track': 'neutral', invalid: 'neutral' } as const

/** Deadline badge with a live countdown. Business days are shown only when the server sent them. */
export function DueDateBadge({ now: fixedNow, ...input }: Props) {
  const { t, language } = useLanguage()
  const [tick, setTick] = useState(() => new Date())
  useEffect(() => {
    if (fixedNow) return
    const id = setInterval(() => setTick(new Date()), 60_000)
    return () => clearInterval(id)
  }, [fixedNow])
  const now = fixedNow ?? tick
  const state = dueState(input, now)
  if (state === 'invalid') return <StatusBadge status="UNKNOWN" tone="neutral" label={t('Lhůta neznámá', 'Deadline unknown')} />

  const c = calendarCountdown(input.dueAt, now)
  const span = c.days > 0 ? `${c.days} d ${c.hours} h` : c.hours > 0 ? `${c.hours} h ${c.minutes} min` : `${c.minutes} min`
  const bd = input.businessDaysRemaining
  const label = c.overdue
    ? t(`Po lhůtě ${span}`, `Overdue by ${span}`)
    : bd != null && Number.isInteger(bd) && bd >= 0
      ? t(`${bd} prac. dní (${span})`, `${bd} business days (${span})`)
      : t(`Zbývá ${span}`, `${span} left`)
  const exact = new Date(input.dueAt).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')
  return <span title={t(`Lhůta: ${exact}`, `Deadline: ${exact}`)}>
    <StatusBadge status={state.toUpperCase()} tone={TONE[state]} label={label} />
  </span>
}
