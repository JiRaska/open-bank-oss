// SPDX-License-Identifier: Apache-2.0

'use client'

// Replies to authorities (ADR-0397 D4 "Responses"): open replies by due date, the reviewed digest and
// version an approver signs off, and withdrawal. The approve control is hidden from the reply's
// maker — a UI hint only; legal-process-service refuses MAKER_IS_CHECKER itself.

import { Suspense, useCallback, useEffect, useState } from 'react'
import { useSearchParams } from 'next/navigation'
import { MailCheck } from 'lucide-react'
import { z } from 'zod'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useAuth } from '@/lib/auth/useAuth'
import { ROLES } from '@/lib/auth/roles'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { EmptyState, LoadingState, PageHeader } from '@/components/ui'
import { classifyBffFailure } from '@/lib/services/bff'
import { canApproveReply, canWithdrawReply, isActor, postJson, refusalText, visibleToClearance } from '@/lib/legal/ui'
import { basisLabel, fieldLabel, replySchema, type Reply } from '@/lib/legal/types'

const PAGE = z.object({ items: z.array(replySchema), hasMore: z.boolean() })

export default function LegalRepliesPage() {
  return <Suspense fallback={null}><LegalReplies /></Suspense>
}

function LegalReplies() {
  const { t, language } = useLanguage()
  const auth = useAuth()
  const canRead = auth.hasPermission('legal:replies')
  const canApprove = auth.hasPermission('legal:approve')
  const canDraft = auth.hasPermission('legal:reply-draft')
  const supervisor = auth.hasRole(ROLES.LEGAL_SUPERVISOR)
  const clearance = auth.hasPermission('legal:restricted')
  const initial = useSearchParams().get('reply')
  const [offset, setOffset] = useState(0)
  const [page, setPage] = useState<z.infer<typeof PAGE> | null>(null)
  const [unavailable, setUnavailable] = useState<{ kind: UnavailableKind } | null>(null)
  const [reply, setReply] = useState<Reply | null>(null)
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)

  const load = useCallback(async () => {
    if (!canRead) return
    try {
      const res = await fetch(`/api/legal-process/replies?offset=${offset}`, { cache: 'no-store' })
      if (!res.ok) { setUnavailable({ kind: await classifyBffFailure(res) }); return }
      setPage(PAGE.parse(await res.json()))
      setUnavailable(null)
    } catch {
      setUnavailable({ kind: 'unreachable' })
    }
  }, [offset, canRead])
  useEffect(() => { void load() }, [load])

  const open = useCallback(async (replyId: string) => {
    setMessage('')
    try {
      const res = await fetch(`/api/legal-process/replies/${replyId}`, { cache: 'no-store' })
      if (!res.ok) { setReply(null); setMessage(t('Odpověď není dostupná.', 'The reply is not available.')); return }
      const next = replySchema.parse(await res.json())
      setReply(next.restricted && !clearance ? null : next)
    } catch {
      setMessage(t('Odpověď se nepodařilo načíst.', 'The reply could not be loaded.'))
    }
  }, [clearance, t])
  useEffect(() => { if (initial && canRead && /^[0-9a-f-]{36}$/i.test(initial)) void open(initial) }, [initial, canRead, open])

  async function act(op: 'approval' | 'withdrawal', r: Reply) {
    setBusy(true)
    try {
      const body = op === 'approval' ? { expectedVersion: r.version, contentSha256: r.contentSha256 } : { expectedVersion: r.version }
      const res = await postJson(`/api/legal-process/replies/${r.replyId}/${op}`, body)
      if (res.ok) {
        setReply(replySchema.parse(await res.json()))
        setMessage(op === 'approval' ? t('Odpověď schválena, odeslání zařazeno.', 'Reply approved; the send is queued.') : t('Návrh stažen.', 'Draft withdrawn.'))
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

  const rows = page ? visibleToClearance(page.items, clearance) : []
  const user = auth.user

  return <>
    <PageHeader title={t('Odpovědi orgánům', 'Legal replies')} icon={<MailCheck aria-hidden="true" size={23} />} />
    {!canRead && <DataUnavailable kind="unauthorized" service="legal-process-service" feature={t('odpovědi', 'replies')} lang={language} dense />}
    {canRead && <section className="card" aria-label={t('Otevřené odpovědi', 'Open replies')}>
      {unavailable && <DataUnavailable kind={unavailable.kind} service="legal-process-service" feature={t('odpovědi', 'replies')} lang={language} dense />}
      {!unavailable && page === null && <LoadingState label={t('Načítání…', 'Loading…')} />}
      {page && rows.length === 0 && <EmptyState title={t('Žádné otevřené odpovědi', 'No open replies')} />}
      {rows.length > 0 && <div className="overflow-x-auto"><table className="data-table">
        <thead><tr><th scope="col">{t('Věc', 'Subject')}</th><th scope="col">{t('Stav', 'Status')}</th><th scope="col">{t('Lhůta', 'Due')}</th><th scope="col">{t('Právní základ', 'Legal basis')}</th></tr></thead>
        <tbody>{rows.map(r => <tr key={r.replyId}>
          <td><button className="btn btn-secondary" aria-pressed={reply?.replyId === r.replyId} onClick={() => void open(r.replyId)}>{r.annotation}</button></td>
          <td>{r.status}</td><td>{r.dueDate}</td><td>{basisLabel(t, r.legalBasis)}</td>
        </tr>)}</tbody>
      </table></div>}
      {(offset > 0 || page?.hasMore) && <div className="flex gap-2 p-3">
        <button className="btn btn-secondary" disabled={offset === 0} onClick={() => setOffset(Math.max(0, offset - 50))}>{t('Předchozí', 'Previous')}</button>
        <button className="btn btn-secondary" disabled={!page?.hasMore} onClick={() => setOffset(offset + 50)}>{t('Další', 'Next')}</button>
      </div>}
    </section>}
    {(reply || message) && <section className="card p-4 mt-4" aria-label={t('Detail odpovědi', 'Reply details')}>
      {message && <p role="status">{message}</p>}
      {reply && <>
        <h2>{reply.annotation}</h2>
        <dl className="grid gap-2">
          <div><dt>{t('Stav', 'Status')}</dt><dd>{reply.status}</dd></div>
          <div><dt>{t('Verze', 'Version')}</dt><dd>{reply.version}</dd></div>
          <div><dt>{t('Otisk obsahu (SHA-256)', 'Content digest (SHA-256)')}</dt><dd><code className="break-all">{reply.contentSha256}</code></dd></div>
          <div><dt>{t('Právní základ', 'Legal basis')}</dt><dd>{basisLabel(t, reply.legalBasis)}</dd></div>
          <div><dt>{t('Sdělované údaje', 'Disclosed fields')}</dt><dd>{reply.disclosedFields.map(f => fieldLabel(t, f)).join(', ')}</dd></div>
          <div><dt>{t('Datová schránka příjemce', 'Recipient data box')}</dt><dd>{reply.recipientBox}</dd></div>
          <div><dt>{t('Lhůta', 'Due')}</dt><dd>{reply.dueDate}</dd></div>
          <div><dt>{t('Autor', 'Maker')}</dt><dd>{reply.makerSubject}</dd></div>
        </dl>
        <ul className="mt-2">{reply.attachments.map(a => <li key={a.position}>
          <a href={`/api/legal-process/replies/${reply.replyId}/attachments/${a.position}`} download={a.fileName}>{a.fileName}</a> · {a.size} B
        </li>)}</ul>
        {reply.status === 'DRAFT' && canApprove && isActor(user, reply.makerSubject) && <p role="note">
          {t('Návrh jste připravili vy — schválit jej musí jiný schvalovatel.', 'You drafted this reply — a different approver must approve it.')}
        </p>}
        <div className="flex flex-wrap gap-2 mt-3">
          {canApproveReply(reply, user, canApprove) && <button className="btn btn-primary" disabled={busy} onClick={() => void act('approval', reply)}>
            {t(`Schválit verzi ${reply.version} (${reply.contentSha256.slice(0, 12)}…)`, `Approve version ${reply.version} (${reply.contentSha256.slice(0, 12)}…)`)}
          </button>}
          {canWithdrawReply(reply, user, canDraft, supervisor) && <button className="btn btn-secondary" disabled={busy} onClick={() => void act('withdrawal', reply)}>{t('Stáhnout návrh', 'Withdraw draft')}</button>}
        </div>
      </>}
    </section>}
  </>
}
