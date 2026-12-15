// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// Front-line hand-over of a client-supplied document for a protected-account request
// (account-service POST /protected-account-requests/{id}/client-documents, action
// account.protected.client-document). The document is stored UNVERIFIED and changes nothing on the
// request — the court's notice is still recorded and verified by legal. Rendered only for
// account:protected-client-document.

import { useState } from 'react'
import { useSession } from 'next-auth/react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { hasPermission } from '@/lib/auth/roles'
import { svcUrl } from '@/lib/services/bff'

export const CLIENT_DOCUMENT_MAX_BYTES = 5 * 1024 * 1024
export const CLIENT_DOCUMENT_TYPES = ['application/pdf', 'image/png', 'image/jpeg'] as const
const KINDS = ['COURT_LETTER_COPY', 'DEBTOR_REQUEST_COPY', 'IDENTITY_DOCUMENT', 'OTHER'] as const

/** Client-side pre-check; the service enforces the same limits. */
export function clientDocumentProblem(file: { size: number; type: string } | null): 'type' | 'size' | null {
  if (!file) return null
  if (!(CLIENT_DOCUMENT_TYPES as readonly string[]).includes(file.type)) return 'type'
  if (file.size <= 0 || file.size > CLIENT_DOCUMENT_MAX_BYTES) return 'size'
  return null
}

async function toBase64(file: File): Promise<string> {
  const bytes = new Uint8Array(await file.arrayBuffer())
  let binary = ''
  for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000))
  return btoa(binary)
}

export function ClientDocumentHandOver({ requestId }: { requestId: string }) {
  const { t } = useLanguage()
  const { data: session } = useSession()
  const can = hasPermission(session?.user?.roles ?? [], 'account:protected-client-document')
  const [kind, setKind] = useState<(typeof KINDS)[number]>('COURT_LETTER_COPY')
  const [reference, setReference] = useState('')
  const [file, setFile] = useState<File | null>(null)
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  if (!can) return null

  const kindLabel: Record<(typeof KINDS)[number], string> = {
    COURT_LETTER_COPY: t('Kopie dopisu soudu', 'Copy of a court letter'),
    DEBTOR_REQUEST_COPY: t('Kopie žádosti dlužníka', "Copy of the debtor's request"),
    IDENTITY_DOCUMENT: t('Doklad totožnosti', 'Identity document'),
    OTHER: t('Jiné', 'Other'),
  }

  async function submit() {
    setMessage('')
    const problem = clientDocumentProblem(file)
    if (problem === 'type') { setMessage(t('Povolené jsou PDF, PNG a JPEG.', 'Only PDF, PNG and JPEG are accepted.')); return }
    if (problem === 'size') { setMessage(t('Soubor je větší než 5 MiB.', 'The file is larger than 5 MiB.')); return }
    if (!reference.trim()) return
    setBusy(true)
    try {
      const body = {
        kind,
        reference: reference.trim(),
        ...(file ? { fileName: file.name.slice(0, 255), contentType: file.type, contentBase64: await toBase64(file) } : {}),
      }
      const res = await fetch(svcUrl('account-service', `/api/v1/protected-account-requests/${encodeURIComponent(requestId)}/client-documents`), {
        method: 'POST',
        cache: 'no-store',
        headers: { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() },
        body: JSON.stringify(body),
      })
      if (res.ok) {
        setMessage(t('Dokument předán jako NEOVĚŘENÝ. Oznámení soudu zaznamená a ověří právní oddělení.',
          'Document handed over as UNVERIFIED. Legal still records and verifies the court notice.'))
        setReference('')
        setFile(null)
      } else {
        setMessage(res.status === 403 ? t('Pro vaše role nedostupné.', 'Not available for your roles.')
          : t('Dokument se nepodařilo předat.', 'The document could not be handed over.'))
      }
    } catch {
      setMessage(t('Dokument se nepodařilo předat.', 'The document could not be handed over.'))
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className="grid gap-2 mt-3" aria-label={t('Předat dokument klienta', 'Hand over a client document')} data-testid="client-document-hand-over"
      onSubmit={e => { e.preventDefault(); void submit() }}>
      <h3>{t('Předat dokument klienta (neověřený)', 'Hand over a client document (unverified)')}</h3>
      <label htmlFor="pa-cd-kind">{t('Druh', 'Kind')}</label>
      <select id="pa-cd-kind" value={kind} onChange={e => setKind(e.target.value as (typeof KINDS)[number])}>
        {KINDS.map(k => <option key={k} value={k}>{kindLabel[k]}</option>)}
      </select>
      <label htmlFor="pa-cd-ref">{t('Reference předání', 'Hand-over reference')}</label>
      <input id="pa-cd-ref" required maxLength={128} value={reference} onChange={e => setReference(e.target.value)} />
      <label htmlFor="pa-cd-file">{t('Soubor (PDF/PNG/JPEG, max 5 MiB, nepovinné)', 'File (PDF/PNG/JPEG, max 5 MiB, optional)')}</label>
      <input id="pa-cd-file" type="file" accept={CLIENT_DOCUMENT_TYPES.join(',')} onChange={e => setFile(e.target.files?.[0] ?? null)} />
      {message && <p role="status">{message}</p>}
      <button className="btn btn-secondary" type="submit" disabled={busy}>{t('Předat', 'Hand over')}</button>
    </form>
  )
}
