// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

/** The UTC day of a timestamp, and whether it falls within that day instead of at its start. */
function utcDay(value: unknown): { day: string; withinDay: boolean } {
  const at = typeof value === 'string' ? new Date(value) : null
  if (!at || Number.isNaN(at.getTime())) return { day: '', withinDay: false }
  const day = at.toISOString().slice(0, 10)
  return { day, withinDay: at.getTime() !== Date.parse(`${day}T00:00:00Z`) }
}

/** Whole UTC days, because a product that accrues interest must start and end at midnight UTC. */
export function EffectivePeriodFields({ draft, disabled, className, onChange, t }: {
  draft: Record<string, unknown>
  disabled: boolean
  className?: string
  onChange: (name: 'effectiveFrom' | 'effectiveTo', value: string | null) => void
  t: (cs: string, en: string) => string
}) {
  const fields = [
    { name: 'effectiveFrom', label: t('Účinnost od', 'Effective from'),
      hint: t('Prázdné znamená okamžik publikace; vklad s pevnou sazbou den vyžaduje.', 'Empty means the moment of publication; a fixed-rate deposit needs a day.') },
    { name: 'effectiveTo', label: t('Účinnost do', 'Effective to'),
      hint: t('První den, kdy už revize neplatí. Nepovinné.', 'The first day on which the revision no longer applies. Optional.') },
  ] as const
  return <>{fields.map(({ name, label, hint }) => {
    const { day, withinDay } = utcDay(draft[name])
    return <div key={name} className={className}>
      <label htmlFor={`studio-${name}`}>{label} (00:00 UTC)</label>
      <input id={`studio-${name}`} className="input" type="date" value={day} disabled={disabled} aria-describedby={`studio-${name}-hint`}
        onChange={event => onChange(name, event.target.value ? `${event.target.value}T00:00:00Z` : null)} />
      <small id={`studio-${name}-hint`}>{withinDay ? `${t('Uložený čas', 'Saved time')}: ${String(draft[name])}. ` : ''}{hint}</small>
    </div>
  })}</>
}
