// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// Front-line hand-over of a client-supplied document for a protected-account request
// (account-service POST /protected-account-requests/{id}/client-documents, action
// account.protected.client-document). The document is stored UNVERIFIED and changes nothing on the
// request — the court's notice is still recorded and verified by legal. Rendered only for
// account:protected-client-document.

import { useRef, useState } from 'react'
import { useSession } from 'next-auth/react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { hasPermission } from '@/lib/auth/roles'
import { CLIENT_DOCUMENT_KINDS, clientDocumentKindLabel } from '@/lib/legal/clientDocuments'
import { useIdempotencyKey, useSingleFlight } from '@/lib/mutations/singleFlight'
import { svcUrl } from '@/lib/services/bff'

export const CLIENT_DOCUMENT_MAX_BYTES = 5 * 1024 * 1024
export const CLIENT_DOCUMENT_TYPES = ['application/pdf', 'image/png', 'image/jpeg'] as const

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

export function ClientDocumentHandOver({ requestId, onHandedOver }: { requestId: string; onHandedOver?: () => void }) {
  const { t } = useLanguage()
  const { data: session } = useSession()
  const can = hasPermission(session?.user?.roles ?? [], 'account:protected-client-document')
  const [kind, setKind] = useState<string>('COURT_LETTER_COPY')
  const [reference, setReference] = useState('')
  const [file, setFile] = useState<File | null>(null)
  const [message, setMessage] = useState('')
  const flight = useSingleFlight()
  // One key per distinct payload, kept across failures: a retry after a lost answer must not store a
  // second copy. Any change of kind, reference or file mints a new key.
  const idempotency = useIdempotencyKey()
  const fileInput = useRef<HTMLInputElement>(null)
  if (!can) return null

  async function submit() {
    setMessage('')
    const problem = clientDocumentProblem(file)
    if (problem === 'type') { setMessage(t('Povolené jsou PDF, PNG a JPEG.', 'Only PDF, PNG and JPEG are accepted.')); return }
    if (problem === 'size') { setMessage(t('Soubor je větší než 5 MiB.', 'The file is larger than 5 MiB.')); return }
    if (!reference.trim()) return
    try {
      const body = {
        kind,
        reference: reference.trim(),
        ...(file ? { fileName: file.name.slice(0, 255), contentType: file.type, contentBase64: await toBase64(file) } : {}),
      }
      const res = await fetch(svcUrl('account-service', `/api/v1/protected-account-requests/${encodeURIComponent(requestId)}/client-documents`), {
        method: 'POST',
        cache: 'no-store',
        headers: { 'Content-Type': 'application/json', 'Idempotency-Key': idempotency.forPayload({ requestId, ...body }) },
        body: JSON.stringify(body),
      })
      if (res.ok) {
        idempotency.clear()
        setMessage(t('Dokument předán jako NEOVĚŘENÝ. Oznámení soudu zaznamená a ověří právní oddělení.',
          'Document handed over as UNVERIFIED. Legal still records and verifies the court notice.'))
        setReference('')
        setFile(null)
        // The file input is uncontrolled: without this it keeps naming a file that is no longer attached.
        if (fileInput.current) fileInput.current.value = ''
        onHandedOver?.()
      } else {
        setMessage(res.status === 403 ? t('Pro vaše role nedostupné.', 'Not available for your roles.')
          : t('Dokument se nepodařilo předat.', 'The document could not be handed over.'))
      }
    } catch {
      setMessage(t('Dokument se nepodařilo předat.', 'The document could not be handed over.'))
    }
  }

  return (
    <form className="mt-6 grid gap-2" aria-label={t('Předat dokument klienta', 'Hand over a client document')} data-testid="client-document-hand-over"
      onSubmit={e => { e.preventDefault(); void flight.run('hand-over', submit) }}>
      <h3 className="text-sm font-semibold">{t('Předat dokument klienta (neověřený)', 'Hand over a client document (unverified)')}</h3>
      <label htmlFor="pa-cd-kind" className="text-sm font-medium">{t('Druh', 'Kind')}</label>
      <select id="pa-cd-kind" className="input" value={kind} onChange={e => setKind(e.target.value)}>
        {CLIENT_DOCUMENT_KINDS.map(k => <option key={k} value={k}>{clientDocumentKindLabel(t, k)}</option>)}
      </select>
      <label htmlFor="pa-cd-ref" className="text-sm font-medium">{t('Reference předání', 'Hand-over reference')}</label>
      <input id="pa-cd-ref" className="input" required maxLength={128} value={reference} onChange={e => setReference(e.target.value)} />
      <label htmlFor="pa-cd-file" className="text-sm font-medium">{t('Soubor (PDF/PNG/JPEG, max 5 MiB, nepovinné)', 'File (PDF/PNG/JPEG, max 5 MiB, optional)')}</label>
      <input id="pa-cd-file" ref={fileInput} className="input" type="file" accept={CLIENT_DOCUMENT_TYPES.join(',')} onChange={e => setFile(e.target.files?.[0] ?? null)} />
      {message && <p role="status" className="text-sm">{message}</p>}
      <button className="btn btn-secondary mt-2 justify-self-start" type="submit" disabled={flight.busy}>{t('Předat', 'Hand over')}</button>
    </form>
  )
}
