// SPDX-License-Identifier: Apache-2.0

'use client'

// Receipt triage and replies inside the legal inbox detail (ADR-0397 D4 "Responses"). Classification
// is intake/counsel only; drafting is officer/supervisor. Restricted replies never render without
// legal:restricted, and the service answers 404 for them anyway.

import { useCallback, useEffect, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useAuth } from '@/lib/auth/useAuth'
import { postJson, refusalText, visibleToClearance } from '@/lib/legal/ui'
import { LEGAL_BASES, DISCLOSURE_FIELDS, basisLabel, fieldLabel, type Reply } from '@/lib/legal/types'

const MAX_ATTACHMENT_BYTES = 10_000_000

async function toBase64(file: File): Promise<string> {
  const bytes = new Uint8Array(await file.arrayBuffer())
  let binary = ''
  for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000))
  return btoa(binary)
}

export function ReceiptTriage({ receiptId }: { receiptId: string }) {
  const { t } = useLanguage()
  const auth = useAuth()
  const canClassify = auth.hasPermission('legal:classify')
  const canReplies = auth.hasPermission('legal:replies')
  const canDraft = auth.hasPermission('legal:reply-draft')
  const clearance = auth.hasPermission('legal:restricted')
  const base = `/api/legal-process/receipts/${receiptId}`

  const [replies, setReplies] = useState<Reply[] | null>(null)
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  const [restricted, setRestricted] = useState(false)
  const [bases, setBases] = useState<string[]>([])
  const [reason, setReason] = useState('')
  const [basis, setBasis] = useState<string>(LEGAL_BASES[0])
  const [fields, setFields] = useState<string[]>([])
  const [annotation, setAnnotation] = useState('')
  const [files, setFiles] = useState<File[]>([])

  const load = useCallback(async () => {
    if (!canReplies) return
    try {
      const res = await fetch(base + '/replies', { cache: 'no-store' })
      setReplies(res.ok ? await res.json() as Reply[] : null)
    } catch {
      setReplies(null)
    }
  }, [base, canReplies])

  useEffect(() => { void load() }, [load])

  async function submit(path: string, body: unknown, ok: string) {
    setBusy(true)
    setMessage('')
    try {
      const res = await postJson(base + path, body)
      if (res.ok) {
        setMessage(ok)
        await load()
      } else {
        const relay = await res.json().catch(() => ({})) as { refusal?: string }
        setMessage(refusalText(t, relay.refusal))
      }
    } catch {
      setMessage(refusalText(t))
    } finally {
      setBusy(false)
    }
  }

  const toggle = (list: string[], value: string) => list.includes(value) ? list.filter(v => v !== value) : [...list, value]
  const shown = replies ? visibleToClearance(replies, clearance) : []

  return <div className="grid gap-4 mt-4">
    {message && <p role="status">{message}</p>}
    {canClassify && <form aria-label={t('Třídění zprávy', 'Receipt classification')} className="grid gap-2" onSubmit={e => {
      e.preventDefault()
      if (bases.length === 0 || !reason.trim()) return
      void submit('/classification', { restricted, allowedBases: bases, reason: reason.trim() }, t('Třídění uloženo.', 'Classification saved.'))
    }}>
      <h3>{t('Třídění', 'Classification')}</h3>
      <label><input type="checkbox" checked={restricted} disabled={busy} onChange={e => setRestricted(e.target.checked)} /> {t('Vyhrazená věc', 'Restricted matter')}</label>
      <fieldset><legend>{t('Povolené právní základy', 'Allowed legal bases')}</legend>
        {LEGAL_BASES.map(b => <label key={b} className="block"><input type="checkbox" checked={bases.includes(b)} disabled={busy} onChange={() => setBases(toggle(bases, b))} /> {basisLabel(t, b)}</label>)}
      </fieldset>
      <label htmlFor="classification-reason">{t('Odůvodnění', 'Reason')}</label>
      <input id="classification-reason" maxLength={500} value={reason} disabled={busy} required onChange={e => setReason(e.target.value)} />
      <button className="btn btn-primary" type="submit" disabled={busy || bases.length === 0}>{t('Uložit třídění', 'Save classification')}</button>
    </form>}
    {canReplies && <section aria-label={t('Odpovědi', 'Replies')}>
      <h3>{t('Odpovědi', 'Replies')}</h3>
      {shown.length === 0
        ? <p>{t('K této zprávě nejsou odpovědi.', 'There are no replies to this message.')}</p>
        : <ul>{shown.map(r => <li key={r.replyId}><a href={`/legal-process/replies?reply=${r.replyId}`}>{basisLabel(t, r.legalBasis)}</a> · {r.status} · v{r.version}</li>)}</ul>}
    </section>}
    {canDraft && <form aria-label={t('Návrh odpovědi', 'Draft reply')} className="grid gap-2" onSubmit={async e => {
      e.preventDefault()
      if (fields.length === 0 || !annotation.trim() || files.length === 0) return
      if (files.some(f => f.size > MAX_ATTACHMENT_BYTES)) { setMessage(t('Příloha je příliš velká.', 'An attachment is too large.')); return }
      const attachments = await Promise.all(files.map(async f => ({ fileName: f.name.slice(0, 124), mimeType: 'application/pdf', contentBase64: await toBase64(f) })))
      void submit('/replies', { legalBasis: basis, disclosedFields: fields, restricted, annotation: annotation.trim(), attachments }, t('Návrh odpovědi uložen.', 'Reply drafted.'))
    }}>
      <h3>{t('Návrh odpovědi', 'Draft reply')}</h3>
      <label htmlFor="reply-basis">{t('Právní základ', 'Legal basis')}</label>
      <select id="reply-basis" value={basis} disabled={busy} onChange={e => setBasis(e.target.value)}>
        {LEGAL_BASES.map(b => <option key={b} value={b}>{basisLabel(t, b)}</option>)}
      </select>
      <fieldset><legend>{t('Sdělované údaje', 'Disclosed fields')}</legend>
        {DISCLOSURE_FIELDS.map(f => <label key={f} className="block"><input type="checkbox" checked={fields.includes(f)} disabled={busy} onChange={() => setFields(toggle(fields, f))} /> {fieldLabel(t, f)}</label>)}
      </fieldset>
      <label htmlFor="reply-annotation">{t('Věc', 'Subject')}</label>
      <input id="reply-annotation" maxLength={255} value={annotation} disabled={busy} required onChange={e => setAnnotation(e.target.value)} />
      <label htmlFor="reply-files">{t('Přílohy (PDF)', 'Attachments (PDF)')}</label>
      <input id="reply-files" type="file" accept="application/pdf" multiple disabled={busy} onChange={e => setFiles(Array.from(e.target.files ?? []).slice(0, 20))} />
      <button className="btn btn-primary" type="submit" disabled={busy || fields.length === 0 || files.length === 0}>{t('Uložit návrh', 'Save draft')}</button>
    </form>}
  </div>
}
