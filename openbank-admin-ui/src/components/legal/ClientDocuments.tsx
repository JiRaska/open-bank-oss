// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// Client-supplied documents of a protected-account request, and their GDPR erasure (account-service
// ClientDocumentErasureResource). Rendered, and fetched, only for compliance and legal counsel; the
// service enforces the same. The list carries no reference, file name or content, so none is shown.
// A failed read is never presented as "no documents".

import { useEffect, useRef, useState } from 'react'
import { useSession } from 'next-auth/react'
import { FileText, RefreshCw, Trash2 } from 'lucide-react'
import { z } from 'zod'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { Drawer, EmptyState, HumanReference, LoadingState, StatusBadge } from '@/components/ui'
import { hasPermission } from '@/lib/auth/roles'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { clientDocumentKindLabel } from '@/lib/legal/clientDocuments'
import { postJson } from '@/lib/legal/ui'
import { useIdempotencyKey, useSingleFlight } from '@/lib/mutations/singleFlight'
import { classifyBffFailure } from '@/lib/services/bff'

const documentSchema = z.object({
  id: z.uuid(),
  kind: z.string(),
  suppliedAt: z.iso.datetime({ offset: true }),
  erasedAt: z.iso.datetime({ offset: true }).nullable(),
})
type ClientDocument = z.infer<typeof documentSchema>

type Load =
  | { kind: 'loading' }
  | { kind: 'ok'; documents: ClientDocument[] }
  | { kind: 'denied' }
  | { kind: 'failed'; reason: UnavailableKind }

/** RETENTION_EXPIRED belongs to the retention sweep; the service rejects it from a person. */
const ERASURE_REASONS = ['DATA_SUBJECT_REQUEST', 'LEGAL_ORDER'] as const
type ErasureReason = (typeof ERASURE_REASONS)[number]

const documentsPath = (requestId: string) =>
  `/api/legal-protected-accounts/${encodeURIComponent(requestId)}/client-documents`

async function loadDocuments(requestId: string): Promise<Load> {
  try {
    const res = await fetch(documentsPath(requestId), { cache: 'no-store', signal: AbortSignal.timeout(15_000) })
    if (res.status === 403) return { kind: 'denied' }
    if (!res.ok) return { kind: 'failed', reason: await classifyBffFailure(res) }
    const parsed = z.array(documentSchema).safeParse(await res.json())
    return parsed.success ? { kind: 'ok', documents: parsed.data } : { kind: 'failed', reason: 'error' }
  } catch {
    return { kind: 'failed', reason: 'unreachable' }
  }
}

/** `refreshKey` changes when this screen stores a new document, so the list is read again. */
export function ClientDocuments({ requestId, refreshKey = 0 }: { requestId: string; refreshKey?: number }) {
  const { data: session } = useSession()
  return hasPermission(session?.user?.roles ?? [], 'account:protected-client-document-erase')
    ? <ClientDocumentList key={requestId} requestId={requestId} refreshKey={refreshKey} /> : null
}

function ClientDocumentList({ requestId, refreshKey }: { requestId: string; refreshKey: number }) {
  const { t, language } = useLanguage()
  const [load, setLoad] = useState<Load>({ kind: 'loading' })
  const [attempt, setAttempt] = useState(0)
  const [target, setTarget] = useState<ClientDocument | null>(null)
  const [message, setMessage] = useState('')
  const heading = useRef<HTMLHeadingElement>(null)

  useEffect(() => {
    let live = true
    setLoad({ kind: 'loading' })
    void loadDocuments(requestId).then(next => { if (live) setLoad(next) })
    return () => { live = false }
  }, [requestId, refreshKey, attempt])

  const dateTime = (value: string) => new Date(value).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')
  const title = t('Dokumenty klienta', 'Client documents')
  const retry = <button type="button" className="btn btn-secondary" onClick={() => setAttempt(n => n + 1)}>
    <RefreshCw size={14} aria-hidden="true" />{t('Zkusit znovu', 'Try again')}
  </button>

  function erased(document: ClientDocument) {
    setLoad(current => current.kind === 'ok'
      ? { kind: 'ok', documents: current.documents.map(d => d.id === document.id ? { ...d, erasedAt: document.erasedAt } : d) }
      : current)
    setTarget(null)
    setMessage(t('Dokument byl nevratně vymazán.', 'The document was permanently erased.'))
    // The erase button that opened the drawer is gone, so focus has to land somewhere stable.
    setTimeout(() => heading.current?.focus(), 0)
  }

  return (
    <section className="mt-6 grid gap-3" aria-labelledby="client-documents-title" data-testid="client-documents">
      <h3 id="client-documents-title" ref={heading} tabIndex={-1} className="text-sm font-semibold">{title}</h3>
      {message && <p role="status" className="text-sm">{message}</p>}
      {load.kind === 'loading' && <LoadingState label={t('Načítám dokumenty klienta…', 'Loading client documents…')} />}
      {load.kind === 'denied' && <DataUnavailable kind="unauthorized" lang={language} dense
        title={t('Dokumenty klienta nemůžete zobrazit', 'You may not view the client documents')}
        detail={t('Seznam je dostupný jen compliance a právnímu poradci. Nelze říct, zda k žádosti nějaké dokumenty existují.',
          'The list is available to compliance and legal counsel only. Whether this request has any documents is not known.')} />}
      {load.kind === 'failed' && (load.reason === 'not_found'
        ? <DataUnavailable kind="not_found" lang={language} dense
          title={t('Žádost nebyla nalezena', 'The request was not found')}
          detail={t('Dokumenty nelze načíst, protože služba tuto žádost nezná.', 'The documents cannot be loaded because the service does not know this request.')}>{retry}</DataUnavailable>
        : <DataUnavailable kind={load.reason} service="account-service" feature={title} lang={language} dense
          title={load.reason === 'unauthorized' ? undefined : t('Seznam dokumentů se nepodařilo načíst', 'The document list could not be loaded')}
          detail={load.reason === 'unauthorized' ? undefined : t('Nelze říct, zda k žádosti nějaké dokumenty existují. Zkuste to prosím znovu.',
            'Whether this request has any documents is not known. Please try again.')}>{retry}</DataUnavailable>)}
      {load.kind === 'ok' && load.documents.length === 0 && <EmptyState icon={<FileText size={20} />}
        title={t('Žádné dokumenty klienta', 'No client documents')}
        description={t('K této žádosti nebyl předán žádný dokument.', 'No document was handed over for this request.')} />}
      {load.kind === 'ok' && load.documents.length > 0 && <div className="table-scroll-region" role="region" tabIndex={0}
        aria-label={t('Posuvná tabulka dokumentů klienta', 'Scrollable client documents table')}>
        <table className="data-table">
          <thead><tr>
            <th scope="col">{t('Dokument', 'Document')}</th>
            <th scope="col">{t('Předáno', 'Handed over')}</th>
            <th scope="col">{t('Stav', 'Status')}</th>
            <th scope="col">{t('Akce', 'Actions')}</th>
          </tr></thead>
          <tbody>{load.documents.map(document => {
            const kind = clientDocumentKindLabel(t, document.kind)
            const suppliedAt = dateTime(document.suppliedAt)
            return <tr key={document.id}>
              <td><HumanReference label={kind} reference={document.id} copyLabel={t('Kopírovat ID dokumentu', 'Copy document ID')} /></td>
              <td>{suppliedAt}</td>
              <td>{document.erasedAt
                ? <StatusBadge status="ERASED" tone="neutral" label={t(`Vymazáno ${dateTime(document.erasedAt)}`, `Erased ${dateTime(document.erasedAt)}`)} />
                : <StatusBadge status="STORED" tone="info" label={t('Uloženo', 'Stored')} />}</td>
              <td>{!document.erasedAt && <button type="button" className="btn btn-secondary btn-sm"
                aria-label={t(`Vymazat: ${kind}, předáno ${suppliedAt}`, `Erase: ${kind}, handed over ${suppliedAt}`)}
                onClick={() => { setMessage(''); setTarget(document) }}>
                <Trash2 size={13} aria-hidden="true" />{t('Vymazat', 'Erase')}
              </button>}</td>
            </tr>
          })}</tbody>
        </table>
      </div>}
      {target && <ErasureDrawer requestId={requestId} document={target} suppliedAt={dateTime(target.suppliedAt)}
        onClose={() => setTarget(null)} onErased={erased} />}
    </section>
  )
}

function ErasureDrawer({ requestId, document, suppliedAt, onClose, onErased }: {
  requestId: string
  document: ClientDocument
  suppliedAt: string
  onClose: () => void
  onErased: (document: ClientDocument) => void
}) {
  const { t } = useLanguage()
  const flight = useSingleFlight()
  const idempotency = useIdempotencyKey()
  const [reason, setReason] = useState<ErasureReason | ''>('')
  const [confirmed, setConfirmed] = useState(false)
  const [error, setError] = useState('')
  const title = t('Nevratně vymazat dokument?', 'Permanently erase this document?')
  const warning = t('Obsah, název souboru i reference budou smazány a nelze je obnovit. V evidenci zůstane jen záznam, kdo, kdy a proč dokument vymazal.',
    'The content, file name and reference are deleted and cannot be restored. Only a record of who erased the document, when and why remains.')
  const reasonLabel: Record<ErasureReason, string> = {
    DATA_SUBJECT_REQUEST: t('Žádost subjektu údajů (čl. 17 GDPR)', 'Data-subject request (GDPR Art. 17)'),
    LEGAL_ORDER: t('Příkaz soudu nebo úřadu', 'Legal order'),
  }

  async function erase() {
    if (!reason || !confirmed) return
    await flight.run(document.id, async () => {
      setError('')
      try {
        const res = await postJson(`${documentsPath(requestId)}/${encodeURIComponent(document.id)}/erasure`, { reason },
          idempotency.forPayload({ documentId: document.id, reason }))
        if (res.ok) {
          const parsed = documentSchema.safeParse(await res.json())
          // Only the returned tombstone proves the erasure.
          if (parsed.success && parsed.data.id === document.id && parsed.data.erasedAt) {
            idempotency.clear()
            onErased(parsed.data)
            return
          }
        } else if (res.status === 401) {
          setError(t('Vaše přihlášení vypršelo. Dokument nebyl vymazán.', 'Your session has expired. The document was not erased.'))
          return
        } else if (res.status === 403) {
          setError(t('K vymazání nemáte oprávnění. Dokument nebyl vymazán.', 'You are not permitted to erase this document. It was not erased.'))
          return
        } else if (res.status === 404) {
          setError(t('Služba tento dokument u žádosti nezná.', 'The service does not know this document for the request.'))
          return
        }
      } catch {
        // The answer was lost; the erasure may have happened.
      }
      setError(t('Vymazání se nepodařilo potvrdit. Opakování je bezpečné.', 'The erasure could not be confirmed. Trying again is safe.'))
    })
  }

  return (
    <Drawer title={title} description={warning} onClose={() => { if (!flight.busy) onClose() }}>
      <form className="grid gap-4 p-6" aria-busy={flight.busy} data-testid="client-document-erasure"
        onSubmit={e => { e.preventDefault(); void erase() }}>
        <h2 className="text-base font-semibold">{title}</h2>
        <p className="text-sm">{clientDocumentKindLabel(t, document.kind)} · {t('předáno', 'handed over')} {suppliedAt}</p>
        <p className="text-sm">{warning}</p>
        <div className="grid gap-2">
          <label htmlFor="client-document-erasure-reason" className="text-sm font-medium">{t('Důvod vymazání', 'Reason for erasure')}</label>
          <select id="client-document-erasure-reason" className="input" required value={reason} disabled={flight.busy}
            onChange={e => setReason(e.target.value as ErasureReason | '')}>
            <option value="">{t('Vyberte důvod', 'Select a reason')}</option>
            {ERASURE_REASONS.map(r => <option key={r} value={r}>{reasonLabel[r]}</option>)}
          </select>
        </div>
        <label className="flex items-start gap-2 text-sm">
          <input type="checkbox" required checked={confirmed} disabled={flight.busy} onChange={e => setConfirmed(e.target.checked)} />
          {t('Rozumím, že vymazání nelze vrátit.', 'I understand that the erasure cannot be undone.')}
        </label>
        {error && <p role="alert" className="tone-text-danger text-sm">{error}</p>}
        <div className="flex flex-wrap justify-end gap-2">
          <button type="button" className="btn btn-secondary" data-drawer-initial-focus disabled={flight.busy} onClick={onClose}>
            {t('Ponechat dokument', 'Keep the document')}
          </button>
          <button type="submit" className="btn btn-danger" disabled={flight.busy || !reason || !confirmed}>
            {flight.busy ? t('Mažu…', 'Erasing…') : t('Nevratně vymazat', 'Erase permanently')}
          </button>
        </div>
      </form>
    </Drawer>
  )
}
