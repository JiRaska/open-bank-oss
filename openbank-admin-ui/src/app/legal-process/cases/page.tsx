// SPDX-License-Identifier: Apache-2.0

'use client'

// Legal cases (ADR-0397 D4): list, detail with instruments, the append-only timeline and
// assignment. Restricted cases render only with legal:restricted (ADR-0397 D5); the service
// answers 404 for them otherwise, indistinguishable from nonexistence.

import { useCallback, useEffect, useState } from 'react'
import { Scale } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useAuth } from '@/lib/auth/useAuth'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { EmptyState, LoadingState, PageHeader } from '@/components/ui'
import { classifyBffFailure } from '@/lib/services/bff'
import { postJson, refusalText, visibleToClearance } from '@/lib/legal/ui'
import { legalCaseSchema, timelineSchema, type LegalCase, type Timeline } from '@/lib/legal/types'
import { z } from 'zod'

const PAGE = z.object({ items: z.array(legalCaseSchema), hasMore: z.boolean() })

export default function LegalCasesPage() {
  const { t, language } = useLanguage()
  const auth = useAuth()
  const canRead = auth.hasPermission('legal:cases')
  const canWrite = auth.hasPermission('legal:case-write')
  const clearance = auth.hasPermission('legal:restricted')
  const [offset, setOffset] = useState(0)
  const [page, setPage] = useState<z.infer<typeof PAGE> | null>(null)
  const [unavailable, setUnavailable] = useState<{ kind: UnavailableKind } | null>(null)
  const [selected, setSelected] = useState<string | null>(null)
  const [timeline, setTimeline] = useState<Timeline | null>(null)
  const [assignee, setAssignee] = useState('')
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  const fmt = (v: string) => new Date(v).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')

  const load = useCallback(async () => {
    if (!canRead) return
    try {
      const res = await fetch(`/api/legal-process/cases?offset=${offset}`, { cache: 'no-store' })
      if (!res.ok) { setUnavailable({ kind: await classifyBffFailure(res) }); return }
      setPage(PAGE.parse(await res.json()))
      setUnavailable(null)
    } catch {
      setUnavailable({ kind: 'unreachable' })
    }
  }, [offset, canRead])
  useEffect(() => { void load() }, [load])

  const open = useCallback(async (caseId: string) => {
    setSelected(caseId)
    setTimeline(null)
    setMessage('')
    try {
      const res = await fetch(`/api/legal-process/cases/${caseId}/timeline`, { cache: 'no-store' })
      if (!res.ok) { setMessage(t('Případ není dostupný.', 'The case is not available.')); return }
      const next = timelineSchema.parse(await res.json())
      if (next.case.restricted && !clearance) { setSelected(null); return }
      setTimeline(next)
      setAssignee(next.case.assignee ?? '')
    } catch {
      setMessage(t('Případ se nepodařilo načíst.', 'The case could not be loaded.'))
    }
  }, [clearance, t])

  async function assign(c: LegalCase) {
    if (!assignee.trim()) return
    setBusy(true)
    try {
      const res = await postJson(`/api/legal-process/cases/${c.caseId}/assignment`, { expectedRevision: c.revision, assignee: assignee.trim() })
      if (res.ok) { setMessage(t('Přidělení uloženo.', 'Assignment saved.')); await open(c.caseId); await load() }
      else setMessage(res.status === 409 ? refusalText(t, 'VERSION_CONFLICT') : refusalText(t))
    } catch {
      setMessage(refusalText(t))
    } finally {
      setBusy(false)
    }
  }

  const rows = page ? visibleToClearance(page.items, clearance) : []
  const c = timeline?.case

  return <>
    <PageHeader title={t('Právní případy', 'Legal cases')} icon={<Scale aria-hidden="true" size={23} />} />
    {!canRead && <DataUnavailable kind="unauthorized" service="legal-process-service" feature={t('právní případy', 'legal cases')} lang={language} dense />}
    {canRead && <section className="card" aria-label={t('Seznam případů', 'Case list')}>
      {unavailable && <DataUnavailable kind={unavailable.kind} service="legal-process-service" feature={t('právní případy', 'legal cases')} lang={language} dense />}
      {!unavailable && page === null && <LoadingState label={t('Načítání…', 'Loading…')} />}
      {page && rows.length === 0 && <EmptyState title={t('Žádné případy', 'No cases')} />}
      {rows.length > 0 && <div className="overflow-x-auto"><table className="data-table">
        <thead><tr><th scope="col">{t('Spisová značka', 'Reference')}</th><th scope="col">{t('Řešitel', 'Assignee')}</th><th scope="col">{t('Instrumenty', 'Instruments')}</th><th scope="col">{t('Založeno', 'Created')}</th></tr></thead>
        <tbody>{rows.map(r => <tr key={r.caseId}>
          <td><button className="btn btn-secondary" aria-pressed={selected === r.caseId} onClick={() => void open(r.caseId)}>{r.reference}</button></td>
          <td>{r.assignee ?? t('Nepřiděleno', 'Unassigned')}</td><td>{r.instruments.length}</td><td>{fmt(r.createdAt)}</td>
        </tr>)}</tbody>
      </table></div>}
      {(offset > 0 || page?.hasMore) && <div className="flex gap-2 p-3">
        <button className="btn btn-secondary" disabled={offset === 0} onClick={() => setOffset(Math.max(0, offset - 50))}>{t('Předchozí', 'Previous')}</button>
        <button className="btn btn-secondary" disabled={!page?.hasMore} onClick={() => setOffset(offset + 50)}>{t('Další', 'Next')}</button>
      </div>}
    </section>}
    {selected && <section className="card p-4 mt-4" aria-label={t('Detail případu', 'Case details')}>
      {message && <p role="status">{message}</p>}
      {!c && !message && <LoadingState label={t('Načítání…', 'Loading…')} />}
      {c && timeline && <>
        <h2>{c.reference} · {t('revize', 'revision')} {c.revision}</h2>
        <h3 className="mt-3">{t('Instrumenty', 'Instruments')}</h3>
        <ul>{c.instruments.map(i => <li key={i.instrumentId + i.revision}>
          {i.snapshot.kind} · {i.snapshot.jurisdiction} · {i.snapshot.authorityReference} · {t('ověření', 'verification')}: {i.verification.status} · <code>{i.digest.slice(0, 12)}</code>
        </li>)}</ul>
        {canWrite && <form className="grid gap-2 mt-3" aria-label={t('Přidělení případu', 'Case assignment')} onSubmit={e => { e.preventDefault(); void assign(c) }}>
          <label htmlFor="case-assignee">{t('Řešitel', 'Assignee')}</label>
          <input id="case-assignee" maxLength={255} value={assignee} disabled={busy} onChange={e => setAssignee(e.target.value)} />
          <button className="btn btn-primary" type="submit" disabled={busy || !assignee.trim()}>{t('Přidělit', 'Assign')}</button>
        </form>}
        <h3 className="mt-3">{t('Časová osa', 'Timeline')}</h3>
        <ol>
          {[
            ...timeline.caseRevisions.map(r => ({ at: r.recordedAt, text: `${t('Případ', 'Case')} r${r.revision} · ${r.assignee ?? '–'} · ${r.actorSubject}` })),
            ...timeline.instrumentRevisions.map(r => ({ at: r.recordedAt, text: `${t('Instrument', 'Instrument')} ${r.snapshot.kind} r${r.revision} · ${r.actorSubject}` })),
            ...timeline.audit.map(a => ({ at: a.recordedAt, text: `${t('Audit', 'Audit')} ${a.action} · ${a.actorSubject}` })),
          ].sort((a, b) => a.at.localeCompare(b.at)).map((e, n) => <li key={n}>{fmt(e.at)} — {e.text}</li>)}
        </ol>
      </>}
    </section>}
  </>
}
