// SPDX-License-Identifier: Apache-2.0

'use client'

import { useEffect, useId, useState } from 'react'
import { FileCheck2, Inbox } from 'lucide-react'
import { z } from 'zod'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { EmptyState, LoadingState } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'

const PAGE_SIZE = 50
const receiptSchema = z.object({
  receiptId: z.uuid(),
  deliveryId: z.string(),
  recordedAt: z.iso.datetime({ offset: true }),
})
const receiptPageSchema = z.object({ items: z.array(receiptSchema), hasMore: z.boolean() })

export type CaseEvidenceReceipt = z.infer<typeof receiptSchema>

export function LegalCaseEvidencePicker({ selected, onSelect, busy }: {
  selected: CaseEvidenceReceipt | null
  onSelect: (receipt: CaseEvidenceReceipt | null) => void
  busy: boolean
}) {
  const { t, language } = useLanguage()
  const selectId = useId()
  const [offset, setOffset] = useState(0)
  const [refresh, setRefresh] = useState(0)
  const [page, setPage] = useState<z.infer<typeof receiptPageSchema> | null>(null)
  const [failure, setFailure] = useState<'unauthorized' | 'error' | null>(null)
  const date = (value: string) => new Date(value).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')

  useEffect(() => {
    const controller = new AbortController()

    void fetch(`/api/legal-inbox?offset=${offset}`, { cache: 'no-store', signal: controller.signal })
      .then(async response => {
        if (!response.ok) {
          if (!controller.signal.aborted) {
            setFailure(response.status === 401 || response.status === 403 ? 'unauthorized' : 'error')
          }
          return
        }
        const next = receiptPageSchema.parse(await response.json())
        if (!controller.signal.aborted) setPage(next)
      })
      .catch(() => {
        if (!controller.signal.aborted) setFailure('error')
      })

    return () => controller.abort()
  }, [offset, refresh])

  function navigate(next: number) {
    setPage(null)
    setFailure(null)
    setOffset(next)
  }

  return <div className="grid gap-3">
    {selected && <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-[var(--border)] p-3 text-sm">
      <div className="flex min-w-0 items-center gap-2">
        <FileCheck2 size={18} aria-hidden="true" />
        <p><span className="font-semibold">{t('Vybraná zpráva ISDS', 'Selected ISDS message')} {selected.deliveryId}</span>
          <span className="block tone-text-neutral">{date(selected.recordedAt)}</span>
        </p>
      </div>
      <button type="button" className="btn btn-ghost" onClick={() => onSelect(null)} disabled={busy}>{t('Odebrat výběr', 'Clear selection')}</button>
    </div>}
    {failure && <DataUnavailable kind={failure} lang={language} dense title={t('Právní schránku se nepodařilo načíst', 'Could not load the legal inbox')}>
      <button type="button" className="btn btn-secondary" disabled={busy} onClick={() => {
        setFailure(null)
        setRefresh(value => value + 1)
      }}>{t('Zkusit znovu', 'Retry')}</button>
    </DataUnavailable>}
    {!failure && !page && <LoadingState label={t('Načítání zpráv…', 'Loading messages…')} />}
    {page?.items.length === 0 && <EmptyState icon={<Inbox aria-hidden="true" />}
      title={t('Na této stránce nejsou zprávy', 'No messages on this page')} />}
    {!!page?.items.length && <div className="grid gap-1">
      <label htmlFor={selectId} className="text-sm font-medium">{t('Doručená zpráva ISDS', 'Incoming ISDS message')}</label>
      <select id={selectId} className="w-full" disabled={busy}
        value={page.items.some(item => item.receiptId === selected?.receiptId) ? selected?.receiptId : ''}
        onChange={event => {
          const receipt = page.items.find(item => item.receiptId === event.target.value) ?? null
          onSelect(receipt)
        }}>
        <option value="">{t('Vyberte zprávu', 'Choose a message')}</option>
        {page.items.map(item => <option key={item.receiptId} value={item.receiptId}>{item.deliveryId} · {date(item.recordedAt)}</option>)}
      </select>
    </div>}
    {(offset > 0 || page?.hasMore) && <div className="flex flex-wrap gap-2">
      <button type="button" className="btn btn-secondary" disabled={busy || offset === 0 || (!page && !failure)}
        onClick={() => navigate(Math.max(0, offset - PAGE_SIZE))}>{t('Novější zprávy', 'Newer messages')}</button>
      <button type="button" className="btn btn-secondary" disabled={busy || !page?.hasMore}
        onClick={() => navigate(offset + PAGE_SIZE)}>{t('Starší zprávy', 'Older messages')}</button>
    </div>}
  </div>
}
