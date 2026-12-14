// SPDX-License-Identifier: Apache-2.0

'use client'

// Receipt triage and replies inside the legal inbox detail (ADR-0397 D4 "Responses"). Classification
// is intake/counsel only; drafting is officer/supervisor. Restricted replies never render without
// legal:restricted, and the service answers 404 for them anyway.

import { useCallback, useEffect, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useAuth } from '@/lib/auth/useAuth'
import { postJson, refusalText, visibleToClearance } from '@/lib/legal/ui'
import { replyDraftFitsUpload } from '@/lib/legal/reply-upload'
import { LEGAL_BASES, DISCLOSURE_FIELDS, basisLabel, fieldLabel, type Reply } from '@/lib/legal/types'

const MAX_ATTACHMENTS = 20
const ATTACHMENT_NAME = /^[\p{L}\p{N} ._()-]{1,120}\.(pdf|zfo)$/u
const ISDS_MIME_TYPE = 'application/vnd.software602.filler.form-xml-zip'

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

  async function submit(
    path: string,
    makeBody: () => Record<string, unknown> | Promise<Record<string, unknown>>,
    ok: string,
  ) {
    setBusy(true)
    setMessage('')
    try {
      const res = await postJson(base + path, await makeBody())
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
      void submit('/classification', () => ({ restricted, allowedBases: bases, reason: reason.trim() }), t('Třídění uloženo.', 'Classification saved.'))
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
    {canDraft && <form aria-label={t('Návrh odpovědi', 'Draft reply')} className="grid gap-2" onSubmit={e => {
      e.preventDefault()
      if (fields.length === 0 || !annotation.trim() || files.length === 0) return
      if (files.length > MAX_ATTACHMENTS) {
        setMessage(t('Přiložte nejvýše 20 souborů.', 'Attach up to 20 files.'))
        return
      }
      if (files.some(file => !ATTACHMENT_NAME.test(file.name) || file.size === 0)) {
        setMessage(t('Použijte neprázdné soubory PDF/A (.pdf) nebo ZFO (.zfo) s platnými názvy.',
          'Use nonempty PDF/A (.pdf) or ZFO (.zfo) files with valid names.'))
        return
      }
      const draft = {
        legalBasis: basis,
        disclosedFields: fields,
        restricted,
        annotation: annotation.trim(),
        attachments: files.map(file => ({
          fileName: file.name,
          mimeType: file.name.endsWith('.zfo') ? ISDS_MIME_TYPE : 'application/pdf',
          contentBase64: '',
        })),
      }
      if (!replyDraftFitsUpload(draft, files.map(file => file.size))) {
        setMessage(t('Přílohy se do limitu pro odeslání nevejdou. Vyberte menší soubory.',
          'The attachments exceed the upload limit. Choose smaller files.'))
        return
      }
      void submit('/replies', async () => ({
        ...draft,
        attachments: await Promise.all(draft.attachments.map(async (attachment, index) => ({
          ...attachment,
          contentBase64: await toBase64(files[index]),
        }))),
      }), t('Návrh odpovědi uložen.', 'Reply drafted.'))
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
      <label htmlFor="reply-files">{t('Přílohy (PDF/A nebo ZFO)', 'Attachments (PDF/A or ZFO)')}</label>
      <input id="reply-files" type="file" accept=".pdf,.zfo" multiple disabled={busy} aria-describedby="reply-files-limit"
        onChange={e => setFiles(Array.from(e.target.files ?? []))} />
      <p id="reply-files-limit">{t('Nejvýše 20 souborů, dohromady přibližně 768 KiB. Přesný limit závisí na dalších údajích odpovědi.',
        'Up to 20 files, approximately 768 KiB combined. The exact limit depends on the reply details.')}</p>
      <button className="btn btn-primary" type="submit" disabled={busy || fields.length === 0 || files.length === 0}>{t('Uložit návrh', 'Save draft')}</button>
    </form>}
  </div>
}
