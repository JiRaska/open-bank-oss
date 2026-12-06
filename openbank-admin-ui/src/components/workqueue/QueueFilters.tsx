// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { FilterValues } from './filters'

export type QueueFilter<K extends string> = {
  key: K
  label: string
  options: ReadonlyArray<{ value: string; label: string }>
}

type Props<K extends string> = {
  filters: ReadonlyArray<QueueFilter<K>>
  values: FilterValues<K>
  onChange: (next: FilterValues<K>) => void
  /** Honest scope note, e.g. that filtering applies to the loaded page only. */
  scopeNote?: string
  disabled?: boolean
}

export function QueueFilters<K extends string>({ filters, values, onChange, scopeNote, disabled }: Props<K>) {
  const { t } = useLanguage()
  return <div className="flex flex-wrap gap-3 items-end p-3" role="group" aria-label={t('Filtry fronty', 'Queue filters')}>
    {filters.map(filter => <label key={filter.key} className="grid gap-1">{filter.label}
      <select className="form-input" disabled={disabled} value={values[filter.key] ?? ''}
        onChange={event => onChange({ ...values, [filter.key]: event.target.value })}>
        <option value="">{t('Vše', 'All')}</option>
        {filter.options.map(option => <option key={option.value} value={option.value}>{option.label}</option>)}
      </select>
    </label>)}
    {scopeNote && <p className="text-sm">{scopeNote}</p>}
  </div>
}
