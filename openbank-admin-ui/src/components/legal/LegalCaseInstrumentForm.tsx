// SPDX-License-Identifier: Apache-2.0

'use client'

import { useId, useState, type FormEvent, type ReactNode } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import {
  LEGAL_INSTRUMENT_KINDS, legalInstrumentSnapshotSchema, type LegalInstrumentSnapshot,
} from '@/lib/legal/types'

type Props = {
  initial?: LegalInstrumentSnapshot
  busy: boolean
  onSubmit: (snapshot: LegalInstrumentSnapshot) => void
  submitLabel: string
  children?: ReactNode
}

type StringField = Exclude<keyof LegalInstrumentSnapshot, 'kind' | 'reviewData'>

export function LegalCaseInstrumentForm({ initial, busy, onSubmit, submitLabel, children }: Props) {
  const { t } = useLanguage()
  const dateHint = useId()
  const [kind, setKind] = useState(initial?.kind ?? 'ENFORCEMENT')
  const [reviewData, setReviewData] = useState(() => {
    const initialData = Object.entries(initial?.reviewData ?? {})
    return (initialData.length ? initialData : [['', '']]).map(([key, text], id) => ({ id, key, text }))
  })
  const [invalid, setInvalid] = useState(false)
  const [nextId, setNextId] = useState(reviewData.length)
  const usesPublication = kind === 'INSOLVENCY'

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    const value = (key: StringField) => String(form.get(key) ?? '').trim()
    const entries = reviewData.map(({ key, text }) => [key, text] as const)
    const data = Object.fromEntries(entries)
    const snapshot = legalInstrumentSnapshotSchema.safeParse({
      kind,
      jurisdiction: value('jurisdiction'),
      subjectPartyId: value('subjectPartyId'),
      issuedAt: value('issuedAt'),
      servedAt: usesPublication ? null : value('servedAt'),
      publishedAt: usesPublication ? value('publishedAt') : null,
      triggerAt: value('triggerAt'),
      knownAt: value('knownAt'),
      authorityReference: value('authorityReference'),
      evidenceReference: value('evidenceReference'),
      evidenceDigest: value('evidenceDigest'),
      packRevision: value('packRevision'),
      reviewData: data,
    })
    if (!snapshot.success || Object.keys(data).length !== entries.length ||
        Date.parse(snapshot.data.triggerAt) < Date.parse(snapshot.data.issuedAt) ||
        Date.parse(snapshot.data.knownAt) < Date.parse(snapshot.data.triggerAt)) {
      setInvalid(true)
      return
    }
    setInvalid(false)
    onSubmit(snapshot.data)
  }

  const field = (name: StringField, label: string, options: { maxLength?: number; pattern?: string; date?: boolean } = {}) => (
    <label key={name} className="grid gap-1">
      {label}
      <input name={name} required defaultValue={initial?.[name] ?? ''} maxLength={options.maxLength}
        pattern={options.pattern} aria-describedby={options.date ? dateHint : undefined} />
    </label>
  )
  const kindLabels = {
    ENFORCEMENT: t('Výkon rozhodnutí', 'Enforcement'),
    INFO_REQUEST: t('Žádost o informace', 'Information request'),
    INSOLVENCY: t('Insolvence', 'Insolvency'),
  }

  return <form className="grid gap-3" onSubmit={submit}>
    {children}
    <fieldset className="grid gap-3">
      <legend>{t('Podklady právního instrumentu', 'Legal instrument details')}</legend>
      <label className="grid gap-1">
        {t('Druh instrumentu', 'Instrument kind')}
        <select value={kind} onChange={event => {
          const selected = LEGAL_INSTRUMENT_KINDS.find(item => item === event.target.value)
          if (selected) setKind(selected)
        }}>
          {LEGAL_INSTRUMENT_KINDS.map(item => <option key={item} value={item}>{kindLabels[item]}</option>)}
        </select>
      </label>
      {field('jurisdiction', t('Kód jurisdikce', 'Jurisdiction code'), { maxLength: 2, pattern: '[A-Z]{2}' })}
      {field('subjectPartyId', t('UUID dotčené osoby', 'Subject party UUID'))}
      <p id={dateHint}>{t('Uveďte datum, čas a časové pásmo ve formátu ISO 8601 (např. 2026-01-15T10:00:00+01:00).',
        'Enter each date, time and time zone in ISO 8601 format (e.g. 2026-01-15T10:00:00+01:00).')}</p>
      {field('issuedAt', t('Vydáno', 'Issued at'), { date: true })}
      {usesPublication
        ? field('publishedAt', t('Zveřejněno', 'Published at'), { date: true })
        : field('servedAt', t('Doručeno', 'Served at'), { date: true })}
      {field('triggerAt', t('Rozhodný okamžik', 'Trigger time'), { date: true })}
      {field('knownAt', t('Zjištěno bankou', 'Known to the bank at'), { date: true })}
      {field('authorityReference', t('Reference orgánu', 'Authority reference'), { maxLength: 200 })}
      {field('evidenceReference', t('Reference důkazu', 'Evidence reference'), { maxLength: 512 })}
      {field('evidenceDigest', t('SHA-256 důkazu', 'Evidence SHA-256'), { maxLength: 64, pattern: '[a-f0-9]{64}' })}
      {field('packRevision', t('Revize právního balíčku', 'Legal pack revision'), { maxLength: 128 })}
    </fieldset>
    <fieldset className="grid gap-2">
      <legend>{t('Údaje k posouzení', 'Review data')}</legend>
      {reviewData.map(({ id, key, text }) => <div key={id} className="grid gap-2">
        <label className="grid gap-1">
          {t('Název údaje', 'Field name')}
          <input required value={key} onChange={event => {
            const value = event.target.value
            setReviewData(current => current.map(entry => entry.id === id ? { ...entry, key: value } : entry))
          }} />
        </label>
        <label className="grid gap-1">
          {t('Hodnota údaje', 'Field value')}
          <input required value={text} onChange={event => {
            const value = event.target.value
            setReviewData(current => current.map(entry => entry.id === id ? { ...entry, text: value } : entry))
          }} />
        </label>
        <button type="button" className="btn btn-secondary" onClick={() => {
          setReviewData(current => current.filter(entry => entry.id !== id))
        }}>{t('Odebrat údaj', 'Remove field')}</button>
      </div>)}
      <button type="button" className="btn btn-secondary" onClick={() => {
        setReviewData(current => [...current, { id: nextId, key: '', text: '' }])
        setNextId(nextId + 1)
      }}>{t('Přidat údaj k posouzení', 'Add review field')}</button>
    </fieldset>
    {invalid && <p role="alert">{t('Zkontrolujte formát a pořadí časů, UUID osoby a údaje k posouzení s jedinečnými názvy.',
      'Check the timestamp format and order, subject UUID, and review data with unique field names.')}</p>}
    <button className="btn btn-primary" type="submit" disabled={busy}>{submitLabel}</button>
  </form>
}
