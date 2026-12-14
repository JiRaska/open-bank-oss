// SPDX-License-Identifier: Apache-2.0

'use client'

// Legal cases (ADR-0397 D4): list, detail with instruments, the append-only timeline and
// assignment. Restricted cases render only with legal:restricted (ADR-0397 D5); the service
// answers 404 for them otherwise, indistinguishable from nonexistence.

import { useCallback, useEffect, useState } from 'react'
import { LockKeyhole, Plus, Scale } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useAuth } from '@/lib/auth/useAuth'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { EmptyState, LoadingState, PageHeader, StatusBadge } from '@/components/ui'
import { LegalCaseInstrumentForm } from '@/components/legal/LegalCaseInstrumentForm'
import { LegalDetailDrawer } from '@/components/legal/LegalDetailDrawer'
import { classifyBffFailure } from '@/lib/services/bff'
import { postJson, refusalText, visibleToClearance } from '@/lib/legal/ui'
import { legalCaseSchema, legalInstrumentSnapshotSchema, timelineSchema, type LegalCase, type LegalInstrumentSnapshot, type Timeline } from '@/lib/legal/types'
import { z } from 'zod'

const PAGE = z.object({ items: z.array(legalCaseSchema), hasMore: z.boolean() })

export default function LegalCasesPage() {
  const { t, language } = useLanguage()
  const auth = useAuth()
  const canRead = auth.hasPermission('legal:cases')
  const canWrite = auth.hasPermission('legal:case-write')
  const clearance = auth.hasPermission('legal:restricted')
  const [creating, setCreating] = useState(false)
  const [reference, setReference] = useState('')
  const [restricted, setRestricted] = useState(false)
  const [editingInstrument, setEditingInstrument] = useState<string | null>(null)
  const [offset, setOffset] = useState(0)
  const [page, setPage] = useState<z.infer<typeof PAGE> | null>(null)
  const [unavailable, setUnavailable] = useState<{ kind: UnavailableKind } | null>(null)
  const [selected, setSelected] = useState<Pick<LegalCase, 'caseId' | 'reference'> | null>(null)
  const [timeline, setTimeline] = useState<Timeline | null>(null)
  const [assignee, setAssignee] = useState('')
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  const fmt = (v: string) => new Date(v).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')

  const load = useCallback((signal?: AbortSignal) => {
    if (!canRead) return
    return fetch(`/api/legal-process/cases?offset=${offset}`, { cache: 'no-store', signal })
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

  const readTimeline = useCallback((caseId: string, signal?: AbortSignal) =>
    fetch(`/api/legal-process/cases/${caseId}/timeline`, { cache: 'no-store', signal }).then(async res => {
      if (!res.ok) throw new Error('Case timeline unavailable')
      const next = timelineSchema.parse(await res.json())
      if (next.case.caseId !== caseId || (next.case.restricted && !clearance)) {
        throw new Error('Case timeline unavailable')
      }
      if (!signal?.aborted) {
        setTimeline(next)
        setAssignee(next.case.assignee ?? '')
      }
    }), [clearance])

  useEffect(() => {
    if (!selected || !canRead) return
    const controller = new AbortController()
    void readTimeline(selected.caseId, controller.signal).catch(() => {
      if (!controller.signal.aborted) setMessage(t('Případ se nepodařilo načíst.', 'The case could not be loaded.'))
    })
    return () => controller.abort()
  }, [selected, canRead, readTimeline, t])

  function open(c: Pick<LegalCase, 'caseId' | 'reference'>) {
    setTimeline(null)
    setMessage('')
    setEditingInstrument(null)
    setSelected({ caseId: c.caseId, reference: c.reference })
  }

  function paginate(next: number) {
    setUnavailable(null)
    setPage(null)
    setOffset(next)
  }

  async function create(snapshot: LegalInstrumentSnapshot) {
    if (!reference.trim()) {
      setMessage(t('Zadejte spisovou značku.', 'Enter a case reference.'))
      return
    }
    setBusy(true)
    setMessage('')
    try {
      const res = await postJson('/api/legal-process/cases', {
        reference: reference.trim(),
        restricted: clearance && restricted,
        instrument: snapshot,
      })
      if (res.ok) {
        const created = legalCaseSchema.parse(await res.json())
        setCreating(false)
        open(created)
        setMessage(t('Případ založen.', 'Case created.'))
        if (offset > 0) paginate(0)
        else await load()
      } else {
        setMessage(res.status === 409
          ? t('Případ s touto spisovou značkou už existuje.', 'A case with this reference already exists.')
          : refusalText(t))
      }
    } catch {
      setMessage(refusalText(t))
    } finally {
      setBusy(false)
    }
  }

  async function saveRevision(path: string, body: unknown, caseId: string, success: string) {
    setBusy(true)
    setMessage('')
    try {
      const res = await postJson(path, body)
      if (res.ok || res.status === 409) {
        setEditingInstrument(null)
        setTimeline(null)
        const refreshed = await readTimeline(caseId).then(() => true, () => false)
        if (!res.ok) setMessage(refusalText(t, 'VERSION_CONFLICT'))
        else setMessage(refreshed ? success : t('Změna uložena. Obnovte detail případu.', 'Change saved. Refresh the case details.'))
        await load()
      } else {
        setMessage(refusalText(t))
      }
    } catch {
      setMessage(refusalText(t))
    } finally {
      setBusy(false)
    }
  }

  function assign(c: LegalCase) {
    if (!assignee.trim()) return
    void saveRevision(`/api/legal-process/cases/${c.caseId}/assignment`,
      { expectedRevision: c.revision, assignee: assignee.trim() }, c.caseId, t('Přidělení uloženo.', 'Assignment saved.'))
  }

  const rows = page && !unavailable ? visibleToClearance(page.items, clearance) : []
  const c = timeline?.case

  return <>
    <PageHeader title={t('Právní případy', 'Legal cases')}
      subtitle={t('Vyhledejte spis v seznamu, ověřte jeho historii a přidělte řešitele.', 'Open a case to review its instruments, see its history, and assign an owner.')}
      icon={<Scale aria-hidden="true" size={23} />}
      actions={canWrite && <button className="btn btn-primary" aria-haspopup="dialog" onClick={() => {
        setSelected(null)
        setMessage('')
        setReference('')
        setRestricted(false)
        setCreating(true)
      }}><Plus size={16} aria-hidden="true" />{t('Nový případ', 'New case')}</button>} />
    {!canRead && <DataUnavailable kind="unauthorized" service="legal-process-service" feature={t('právní případy', 'legal cases')} lang={language} dense />}
    {canRead && <section className="card overflow-hidden" aria-labelledby="case-list">
      <div className="p-4 sm:px-6">
        <h2 id="case-list" className="text-base font-semibold">{t('Seznam případů', 'Case list')}</h2>
      </div>
      {unavailable && <DataUnavailable kind={unavailable.kind} feature={t('právní případy', 'legal cases')} lang={language} dense
        title={t('Právní případy se nepodařilo načíst', 'Could not load legal cases')}>
        <button className="btn btn-secondary" onClick={() => { setPage(null); setUnavailable(null); void load() }}>{t('Zkusit znovu', 'Retry')}</button>
      </DataUnavailable>}
      {!unavailable && page === null && <LoadingState label={t('Načítání…', 'Loading…')} />}
      {!unavailable && page && rows.length === 0 && <EmptyState title={t('Žádné případy', 'No cases')} />}
      {rows.length > 0 && <>
        <ul className="divide-y divide-[var(--border)] border-t border-[var(--border)] sm:hidden">
          {rows.map(r => <li key={r.caseId} className="grid gap-3 p-4">
            <div className="flex items-start justify-between gap-2">
              <button className="btn btn-ghost min-w-0 text-left font-semibold" aria-haspopup="dialog" onClick={() => open(r)}>
                <span className="break-all">{r.reference}</span>
              </button>
              {r.restricted && <StatusBadge status="RESTRICTED" tone="neutral" label={t('Omezený přístup', 'Restricted')}
                leading={<LockKeyhole size={12} />} />}
            </div>
            <dl className="grid grid-cols-2 gap-3 pl-2 text-sm [&_dt]:text-[var(--text-secondary)]">
              <div><dt>{t('Řešitel', 'Assignee')}</dt><dd className="break-all">{r.assignee ?? t('Nepřiděleno', 'Unassigned')}</dd></div>
              <div><dt>{t('Instrumenty', 'Instruments')}</dt><dd>{r.instruments.length}</dd></div>
              <div className="col-span-2"><dt>{t('Založeno', 'Created')}</dt><dd><time dateTime={r.createdAt}>{fmt(r.createdAt)}</time></dd></div>
            </dl>
          </li>)}
        </ul>
        <div className="hidden overflow-x-auto sm:block"><table className="data-table">
          <thead><tr><th scope="col">{t('Spisová značka', 'Reference')}</th><th scope="col">{t('Řešitel', 'Assignee')}</th><th scope="col">{t('Instrumenty', 'Instruments')}</th><th scope="col">{t('Založeno', 'Created')}</th></tr></thead>
        <tbody>{rows.map(r => <tr key={r.caseId}>
          <td><div className="flex items-center gap-2">
            <button className="btn btn-ghost font-semibold" aria-haspopup="dialog" onClick={() => open(r)}>{r.reference}</button>
            {r.restricted && <StatusBadge status="RESTRICTED" tone="neutral" label={t('Omezený přístup', 'Restricted')}
              leading={<LockKeyhole size={12} />} />}
          </div></td>
          <td>{r.assignee ?? t('Nepřiděleno', 'Unassigned')}</td><td>{r.instruments.length}</td><td><time dateTime={r.createdAt}>{fmt(r.createdAt)}</time></td>
        </tr>)}</tbody>
        </table></div>
      </>}
      {(offset > 0 || page?.hasMore) && <div className="flex gap-2 p-3">
        <button className="btn btn-secondary" disabled={offset === 0 || (!page && !unavailable)} onClick={() => paginate(Math.max(0, offset - 50))}>{t('Předchozí', 'Previous')}</button>
        <button className="btn btn-secondary" disabled={!page?.hasMore || !!unavailable} onClick={() => paginate(offset + 50)}>{t('Další', 'Next')}</button>
      </div>}
    </section>}
    {creating && canWrite && <LegalDetailDrawer title={t('Nový právní případ', 'New legal case')}
      description={t('Spis a počáteční instrument', 'Case and initial instrument')} busy={busy} onClose={() => {
        setCreating(false)
        setMessage('')
      }}>
      {message && <p role="alert" className="rounded-lg border border-[var(--border)] p-3 text-sm">{message}</p>}
      <LegalCaseInstrumentForm busy={busy} onSubmit={snapshot => void create(snapshot)} submitLabel={t('Založit případ', 'Create case')}>
      <div className="grid gap-2">
        <label htmlFor="case-reference" className="font-medium">{t('Spisová značka', 'Case reference')}</label>
        <input id="case-reference" maxLength={200} required disabled={busy} value={reference} onChange={event => setReference(event.target.value)} />
        {clearance && <label className="flex items-center gap-2 text-sm"><input type="checkbox" checked={restricted}
          disabled={busy} onChange={event => setRestricted(event.target.checked)} />
          {t('Omezit přístup k případu', 'Restrict case access')}
        </label>}
      </div>
      </LegalCaseInstrumentForm>
    </LegalDetailDrawer>}
    {selected && canRead && <LegalDetailDrawer title={selected.reference} description={t('Detail případu', 'Case details')}
      busy={busy} onClose={() => { setSelected(null); setTimeline(null); setMessage('') }}>
      {message && <div role="status" className="rounded-lg border border-[var(--border)] p-3 text-sm">
        {message}
        {!c && <button className="btn btn-secondary ml-2" onClick={() => open(selected)}>{t('Obnovit detail', 'Refresh details')}</button>}
      </div>}
      {!c && !message && <LoadingState label={t('Načítání…', 'Loading…')} />}
      {c && timeline && <>
        <dl className="grid grid-cols-2 gap-3 text-sm">
          <div><dt className="tone-text-neutral">{t('Revize', 'Revision')}</dt><dd className="font-semibold">{c.revision}</dd></div>
          <div><dt className="tone-text-neutral">{t('Řešitel', 'Assignee')}</dt><dd className="break-all font-semibold">{c.assignee ?? t('Nepřiděleno', 'Unassigned')}</dd></div>
        </dl>
        <section>
          <h3 className="mb-2 font-semibold">{t('Instrumenty', 'Instruments')}</h3>
          {!c.instruments.length && <p className="text-sm tone-text-neutral">{t('Případ zatím nemá žádné instrumenty.', 'This case has no instruments yet.')}</p>}
          <ul className="grid gap-2">{c.instruments.map(i => {
            const snapshot = legalInstrumentSnapshotSchema.safeParse(i.snapshot)
            return <li className="grid gap-2 rounded-lg border border-[var(--border)] p-3" key={i.instrumentId + i.revision}>
              <p className="break-words font-medium">{i.snapshot.authorityReference}</p>
              <p className="text-sm tone-text-neutral">{i.snapshot.kind} · {i.snapshot.jurisdiction} · <code>{i.digest.slice(0, 12)}</code></p>
              <div><StatusBadge status={i.verification.status} withDot
                label={i.verification.status === 'REVIEW_REQUIRED' ? t('Vyžaduje kontrolu', 'Review required') : undefined}
                tone={i.verification.status === 'REVIEW_REQUIRED' ? 'warning' : undefined} /></div>
              {canWrite && editingInstrument !== i.instrumentId && <button type="button" className="btn btn-secondary justify-self-start"
                disabled={busy || !snapshot.success} aria-expanded={false} onClick={() => setEditingInstrument(i.instrumentId)}>
                {t('Přidat revizi instrumentu', 'Add instrument revision')}
              </button>}
              {canWrite && editingInstrument === i.instrumentId && snapshot.success && <>
                <LegalCaseInstrumentForm initial={snapshot.data} busy={busy} onSubmit={instrument => void saveRevision(
                  `/api/legal-process/cases/${c.caseId}/instruments/${i.instrumentId}/revisions`,
                  { expectedRevision: i.revision, instrument }, c.caseId,
                  t('Revize instrumentu uložena.', 'Instrument revision saved.'),
                )} submitLabel={t('Uložit revizi', 'Save revision')} />
                <button type="button" className="btn btn-ghost justify-self-start" disabled={busy} onClick={() => setEditingInstrument(null)}>{t('Zrušit úpravu', 'Cancel editing')}</button>
              </>}
            </li>
          })}</ul>
        </section>
        {canWrite && <form className="grid justify-items-start gap-2 border-y border-[var(--border)] py-4" aria-label={t('Přidělení případu', 'Case assignment')} onSubmit={e => { e.preventDefault(); void assign(c) }}>
          <label htmlFor="case-assignee">{t('Řešitel', 'Assignee')}</label>
          <input id="case-assignee" className="w-full" maxLength={255} value={assignee} disabled={busy} onChange={e => setAssignee(e.target.value)} />
          <button className="btn btn-primary" type="submit" disabled={busy || !assignee.trim()}>{t('Přidělit', 'Assign')}</button>
        </form>}
        <section>
          <h3 className="mb-3 font-semibold">{t('Časová osa', 'Timeline')}</h3>
          <ol className="grid gap-4 border-l border-[var(--border)] pl-4 text-sm">
          {[
            ...timeline.caseRevisions.map(r => ({ at: r.recordedAt, text: `${t('Případ', 'Case')} r${r.revision} · ${r.assignee ?? '–'} · ${r.actorSubject}` })),
            ...timeline.instrumentRevisions.map(r => ({ at: r.recordedAt, text: `${t('Instrument', 'Instrument')} ${r.snapshot.kind} r${r.revision} · ${r.actorSubject}` })),
            ...timeline.audit.map(a => ({ at: a.recordedAt, text: `${t('Audit', 'Audit')} ${a.action} · ${a.actorSubject}` })),
          ].sort((a, b) => Date.parse(b.at) - Date.parse(a.at)).map((e, n) => <li key={n}>
            <time className="block text-xs tone-text-neutral" dateTime={e.at}>{fmt(e.at)}</time>
            <span className="break-words">{e.text}</span>
          </li>)}
          </ol>
        </section>
      </>}
    </LegalDetailDrawer>}
  </>
}
