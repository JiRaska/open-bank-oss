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
import { EmptyState, LoadingState, PageHeader, StatusBadge } from '@/components/ui'
import { LegalDetailDrawer } from '@/components/legal/LegalDetailDrawer'
import { classifyBffFailure } from '@/lib/services/bff'
import { canApproveReply, canWithdrawReply, isActor, postJson, refusalText, visibleToClearance } from '@/lib/legal/ui'
import { basisLabel, fieldLabel, replySchema, type Reply } from '@/lib/legal/types'

const PAGE = z.object({ items: z.array(replySchema), hasMore: z.boolean() })

export default function LegalRepliesPage() {
  return <Suspense fallback={null}><LegalRepliesRoute /></Suspense>
}

function LegalRepliesRoute() {
  const initial = z.uuid().safeParse(useSearchParams().get('reply')).data ?? null
  return <LegalReplies key={initial} initial={initial} />
}

function LegalReplies({ initial }: { initial: string | null }) {
  const { t, language } = useLanguage()
  const auth = useAuth()
  const canRead = auth.hasPermission('legal:replies')
  const canApprove = auth.hasPermission('legal:approve')
  const canDraft = auth.hasPermission('legal:reply-draft')
  const canRequeue = auth.hasPermission('legal:reply-requeue')
  const supervisor = auth.hasRole(ROLES.LEGAL_SUPERVISOR)
  const clearance = auth.hasPermission('legal:restricted')
  const [selectedId, setSelectedId] = useState(initial)
  const [reason, setReason] = useState('')
  const [offset, setOffset] = useState(0)
  const [page, setPage] = useState<z.infer<typeof PAGE> | null>(null)
  const [unavailable, setUnavailable] = useState<{ kind: UnavailableKind } | null>(null)
  const [reply, setReply] = useState<Reply | null>(null)
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)

  const load = useCallback((signal?: AbortSignal) => {
    if (!canRead) return
    return fetch(`/api/legal-process/replies?offset=${offset}`, { cache: 'no-store', signal })
      .then(async res => {
        if (!res.ok) {
          const kind = await classifyBffFailure(res)
          if (!signal?.aborted) setUnavailable({ kind })
          return
        }
        const next = PAGE.parse(await res.json())
        if (!signal?.aborted) {
          setPage(next)
          setUnavailable(null)
        }
      })
      .catch(() => {
        if (!signal?.aborted) setUnavailable({ kind: 'error' })
      })
  }, [offset, canRead])

  useEffect(() => {
    const controller = new AbortController()
    void load(controller.signal)
    return () => controller.abort()
  }, [load])

  const readReply = useCallback((replyId: string, signal?: AbortSignal) =>
    fetch(`/api/legal-process/replies/${replyId}`, { cache: 'no-store', signal }).then(async res => {
      if (!res.ok) throw new Error('Reply unavailable')
      const next = replySchema.parse(await res.json())
      if (next.replyId !== replyId || (next.restricted && !clearance)) throw new Error('Reply unavailable')
      if (!signal?.aborted) setReply(next)
    }), [clearance])

  useEffect(() => {
    if (!selectedId || !canRead) return
    const controller = new AbortController()
    void readReply(selectedId, controller.signal).catch(() => {
      if (!controller.signal.aborted) setMessage(t('Odpověď se nepodařilo načíst.', 'The reply could not be loaded.'))
    })
    return () => controller.abort()
  }, [selectedId, canRead, readReply, t])

  function open(id: string | null) {
    setReply(null)
    setMessage('')
    setReason('')
    setSelectedId(id)
  }

  function paginate(next: number) {
    setUnavailable(null)
    setPage(null)
    setOffset(next)
  }

  async function act(op: 'approval' | 'withdrawal' | 'requeue', r: Reply) {
    if (op === 'requeue' && (!canRequeue || r.status !== 'SEND_FAILED' || !reason.trim())) return
    setBusy(true)
    setMessage('')
    try {
      const body = {
        expectedVersion: r.version,
        ...(op === 'approval' ? { contentSha256: r.contentSha256 } : {}),
        ...(op === 'requeue' ? { reason: reason.trim() } : {}),
      }
      const res = await postJson(`/api/legal-process/replies/${r.replyId}/${op}`, body)
      if (res.ok) {
        setReply(replySchema.parse(await res.json()))
        const messages = {
          approval: t('Odpověď schválena a zařazena k odeslání.', 'Reply approved and queued for sending.'),
          withdrawal: t('Návrh stažen.', 'Draft withdrawn.'),
          requeue: t('Odpověď znovu zařazena k odeslání.', 'Reply queued for another send attempt.'),
        }
        setMessage(messages[op])
        setReason('')
        await load()
      } else {
        const relay = await res.json().catch(() => ({})) as { refusal?: string }
        if (res.status === 409) {
          setReply(null)
          await readReply(r.replyId).catch(() => undefined)
          await load()
        }
        setMessage(refusalText(t, relay.refusal))
      }
    } catch {
      setMessage(refusalText(t))
    } finally {
      setBusy(false)
    }
  }

  const rows = page && !unavailable ? visibleToClearance(page.items, clearance) : []
  const user = auth.user
  const labels = {
    DRAFT: t('Návrh', 'Draft'),
    APPROVED: t('Schváleno', 'Approved'),
    SENT: t('Odesláno', 'Sent'),
    SEND_FAILED: t('Odeslání selhalo', 'Send failed'),
    WITHDRAWN: t('Staženo', 'Withdrawn'),
  }
  const formatDueDate = (due: string) => new Date(due).toLocaleDateString(language === 'cs' ? 'cs-CZ' : 'en-GB', { timeZone: 'UTC' })

  return <>
    <PageHeader title={t('Odpovědi orgánům', 'Legal replies')}
      subtitle={t('Sledujte lhůty, zkontrolujte podklady a schvalujte odpovědi k odeslání.', 'Track deadlines, review disclosure details, and approve replies for sending.')}
      icon={<MailCheck aria-hidden="true" size={23} />} />
    {!canRead && <DataUnavailable kind="unauthorized" service="legal-process-service" feature={t('odpovědi', 'replies')} lang={language} dense />}
    {canRead && <section className="card overflow-hidden" aria-labelledby="reply-list">
      <div className="p-4 sm:px-6">
        <h2 id="reply-list" className="text-base font-semibold">{t('Otevřené odpovědi', 'Open replies')}</h2>
      </div>
      {unavailable && <DataUnavailable kind={unavailable.kind} feature={t('odpovědi', 'replies')} lang={language} dense
        title={t('Odpovědi se nepodařilo načíst', 'Could not load replies')}>
        <button className="btn btn-secondary" onClick={() => { setPage(null); setUnavailable(null); void load() }}>{t('Zkusit znovu', 'Retry')}</button>
      </DataUnavailable>}
      {!unavailable && page === null && <LoadingState label={t('Načítání…', 'Loading…')} />}
      {!unavailable && page && rows.length === 0 && <EmptyState title={t('Žádné otevřené odpovědi', 'No open replies')} />}
      {rows.length > 0 && <div className="overflow-x-auto"><table className="data-table">
        <thead><tr><th scope="col">{t('Věc', 'Subject')}</th><th scope="col">{t('Stav', 'Status')}</th><th scope="col">{t('Lhůta', 'Due')}</th><th scope="col">{t('Právní základ', 'Legal basis')}</th></tr></thead>
        <tbody>{rows.map(r => <tr key={r.replyId}>
          <td><button className="btn btn-ghost font-semibold" aria-haspopup="dialog" onClick={() => open(r.replyId)}>{r.annotation}</button></td>
          <td><StatusBadge status={r.status} label={labels[r.status]} tone={r.status === 'SEND_FAILED' ? 'danger' : undefined} withDot /></td>
          <td><time dateTime={r.dueDate}>{formatDueDate(r.dueDate)}</time></td><td>{basisLabel(t, r.legalBasis)}</td>
        </tr>)}</tbody>
      </table></div>}
      {(offset > 0 || page?.hasMore) && <div className="flex gap-2 p-3">
        <button className="btn btn-secondary" disabled={offset === 0 || (!page && !unavailable)} onClick={() => paginate(Math.max(0, offset - 50))}>{t('Předchozí', 'Previous')}</button>
        <button className="btn btn-secondary" disabled={!page?.hasMore || !!unavailable} onClick={() => paginate(offset + 50)}>{t('Další', 'Next')}</button>
      </div>}
    </section>}
    {selectedId && canRead && <LegalDetailDrawer title={reply?.annotation ?? t('Odpověď orgánu', 'Reply to authority')}
      description={t('Detail odpovědi', 'Reply details')} busy={busy} onClose={() => open(null)}>
      {message && <p role="status" className="rounded-lg border border-[var(--border)] p-3 text-sm">{message}</p>}
      {!message && !reply && <LoadingState label={t('Načítání…', 'Loading…')} />}
      {reply && <>
        <dl className="grid gap-4 text-sm sm:grid-cols-2 [&_dt]:mb-1 [&_dt]:text-[var(--text-secondary)] [&_dd]:break-words [&_dd]:font-medium">
          <div><dt>{t('Stav', 'Status')}</dt><dd><StatusBadge status={reply.status} label={labels[reply.status]}
            tone={reply.status === 'SEND_FAILED' ? 'danger' : undefined} withDot /></dd></div>
          <div><dt>{t('Verze', 'Version')}</dt><dd>{reply.version}</dd></div>
          <div className="sm:col-span-2"><dt>{t('Otisk obsahu (SHA-256)', 'Content digest (SHA-256)')}</dt><dd><code className="break-all">{reply.contentSha256}</code></dd></div>
          <div><dt>{t('Právní základ', 'Legal basis')}</dt><dd>{basisLabel(t, reply.legalBasis)}</dd></div>
          <div><dt>{t('Sdělované údaje', 'Disclosed fields')}</dt><dd>{reply.disclosedFields.map(f => fieldLabel(t, f)).join(', ')}</dd></div>
          <div><dt>{t('Datová schránka příjemce', 'Recipient data box')}</dt><dd>{reply.recipientBox}</dd></div>
          <div><dt>{t('Lhůta', 'Due')}</dt><dd><time dateTime={reply.dueDate}>{formatDueDate(reply.dueDate)}</time></dd></div>
          <div><dt>{t('Autor', 'Maker')}</dt><dd>{reply.makerSubject}</dd></div>
        </dl>
        {!!reply.attachments.length && <section>
          <h3 className="mb-2 font-semibold">{t('Přílohy', 'Attachments')}</h3>
          <ul className="grid gap-2 text-sm">{reply.attachments.map(a => <li key={a.position} className="break-all">
            <a className="underline" href={`/api/legal-process/replies/${reply.replyId}/attachments/${a.position}`} download={a.fileName}>{a.fileName}</a> · {a.size} B
          </li>)}</ul>
        </section>}
        {reply.status === 'SEND_FAILED' && canRequeue && <form className="grid justify-items-start gap-2 border-t border-[var(--border)] pt-4"
          onSubmit={event => { event.preventDefault(); void act('requeue', reply) }}>
          <label htmlFor="reply-requeue-reason" className="font-medium">{t('Důvod opakovaného odeslání', 'Reason for retrying the send')}</label>
          <textarea id="reply-requeue-reason" className="w-full" rows={3} maxLength={500} required disabled={busy}
            value={reason} onChange={event => setReason(event.target.value)} />
          <button type="submit" className="btn btn-primary" disabled={busy || !reason.trim()}>{t('Zařadit k opakovanému odeslání', 'Queue another send attempt')}</button>
        </form>}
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
    </LegalDetailDrawer>}
  </>
}
