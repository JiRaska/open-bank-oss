// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'

type Props<V extends string> = {
  options: ReadonlyArray<{ value: V; label: string }>
  /** Current assignee as the server reported it; null when unassigned. */
  current: V | null
  /** Called with the new assignee. Optimistic concurrency (revision) is the caller's business. */
  onAssign: (value: V) => void
  busy?: boolean
  label?: string
}

/** Assign a work item to a team or person. Submitting the current value is a no-op. */
export function AssignmentControl<V extends string>({ options, current, onAssign, busy, label }: Props<V>) {
  const { t } = useLanguage()
  // The pick is remembered per server value, so a refreshed assignment resets it without an effect.
  const [picked, setPicked] = useState<{ for: V | null; value: V | '' }>({ for: current, value: current ?? '' })
  const value = picked.for === current ? picked.value : (current ?? '')
  const setValue = (next: V | '') => setPicked({ for: current, value: next })
  const unchanged = !value || value === current
  return <form className="flex flex-wrap gap-2 items-end" onSubmit={event => {
    event.preventDefault()
    if (!unchanged && value) onAssign(value)
  }}>
    <label className="grid gap-1">{label ?? t('Přidělit', 'Assign to')}
      <select className="form-input" disabled={busy} value={value} required
        onChange={event => setValue(event.target.value as V | '')}>
        <option value="">{t('Vyberte', 'Select')}</option>
        {options.map(option => <option key={option.value} value={option.value}>{option.label}</option>)}
      </select>
    </label>
    <button type="submit" className="btn btn-primary" disabled={busy || unchanged}>{t('Uložit přidělení', 'Save assignment')}</button>
  </form>
}
