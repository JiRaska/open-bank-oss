// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import Link from 'next/link'
import { useCallback, useEffect, useState } from 'react'
import { Can } from '@/components/auth/AuthGuard'
import { PageHeader } from '@/components/ui/PageHeader'
import { bankToday, isOverdue } from '@/components/regulatory/overdueReturns'
import { catalogueLabel, subjectLabel } from '@/components/regulatory/registerLabels'
import { Actor, StatusText, StepText, useOwnIds } from '@/components/regulatory/RegisterText'
import { ReportFormView } from '@/components/regulatory/ReportFormView'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import {
  downloadArtefact, EMPTY_FILTER, hasArtefact, isApproved, loadRegisterPage, loadRevisions, loadTimeline, REGISTER_SOURCES,
  loadFinrepEntry, runFinrepAction, toCsv,
  type Artefact, type Failure, type FinrepAction, type RegisterEntry, type RegisterFilter, type RegisterSource,
  type Stage, type TimelineEvent,
} from '@/components/regulatory/submissionRegister'

const STAGES: { id: Stage; cs: string; en: string }[] = [
  { id: 'PREPARING', cs: 'Rozpracováno', en: 'Preparing' },
  { id: 'AWAITING_APPROVAL', cs: 'Čeká na schválení', en: 'Awaiting approval' },
  { id: 'APPROVED', cs: 'Schváleno', en: 'Approved' },
  { id: 'FILED', cs: 'Podáno', en: 'Filed' },
  { id: 'ACCEPTED', cs: 'Přijato regulátorem', en: 'Accepted' },
  { id: 'REJECTED', cs: 'Zamítnuto regulátorem', en: 'Rejected' },
  { id: 'UNCERTAIN', cs: 'Výsledek nejistý', en: 'Outcome uncertain' },
  { id: 'WITHDRAWN', cs: 'Staženo', en: 'Withdrawn' },
]

const FIELD = { display: 'grid', gap: 4 } as const

type Loaded = { status: 'failed'; failure: Failure } | {
  status: 'ready'; entries: RegisterEntry[]; nextCursor: string | null; complete: boolean; loadingMore: boolean
}
type Rows = { status: 'loading' } | Loaded

export default function SubmissionRegisterPage() {
  const { t } = useLanguage()
  const [source, setSource] = useState<RegisterSource>('statutory')
  const [draft, setDraft] = useState<RegisterFilter>(EMPTY_FILTER)
  const [filter, setFilter] = useState<RegisterFilter>(EMPTY_FILTER)
  const [reloads, setReloads] = useState(0)
  // Results are keyed by the request that produced them, so a stale answer reads as loading.
  const requestKey = JSON.stringify([source, filter, reloads])
  const [loaded, setLoaded] = useState<{ key: string; rows: Loaded } | null>(null)
  const rows: Rows = loaded?.key === requestKey ? loaded.rows : { status: 'loading' }
  const [picked, setPicked] = useState<RegisterEntry | null>(null)
  const selected = picked?.source === source ? picked : null
  const setSelected = setPicked
  // After an action the open detail must show the row as it is now, even when the filter or the
  // page no longer contains it; without a fresh row the old one is re-read for its audit trail.
  const reload = useCallback((fresh: RegisterEntry | null) => {
    // Never move the selection: the user may have opened another row or closed the detail while the
    // action ran, and a detail that jumps back would put A's button where B's was.
    setPicked(p => (p && fresh && p.source === fresh.source && p.id === fresh.id ? fresh : p && { ...p }))
    setReloads(n => n + 1)
  }, [])

  useEffect(() => {
    let active = true
    loadRegisterPage(source, filter, null).then(page => {
      if (!active) return
      setLoaded({
        key: requestKey,
        rows: page.ok
          ? { status: 'ready', entries: page.entries, nextCursor: page.nextCursor, complete: page.complete, loadingMore: false }
          : { status: 'failed', failure: page },
      })
    })
    return () => { active = false }
  }, [source, filter, requestKey])

  // A filter chosen by the user starts a new look at the list, so a detail it may not contain closes.
  const applyFilter = (next: RegisterFilter) => { setFilter(next); setSelected(null) }
  const filtered = filter.stages.length > 0 || Boolean(filter.periodFrom || filter.periodTo || ((source === 'statutory' || source === 'finrep') && filter.code))

  const loadMore = async () => {
    if (rows.status !== 'ready' || !rows.nextCursor) return
    setLoaded({ key: requestKey, rows: { ...rows, loadingMore: true } })
    const page = await loadRegisterPage(source, filter, rows.nextCursor)
    // The user may have switched source or filter meanwhile; a late page must not replace their list.
    setLoaded(now => now?.key !== requestKey ? now : {
      key: requestKey,
      rows: page.ok
        ? { status: 'ready', entries: [...rows.entries, ...page.entries], nextCursor: page.nextCursor, complete: page.complete, loadingMore: false }
        : { status: 'failed', failure: page },
    })
  }

  const exportCsv = () => {
    if (rows.status !== 'ready') return
    saveText(`registr-podani-${source}-${new Date().toISOString().slice(0, 10)}.csv`, toCsv(rows.entries), 'text/csv;charset=utf-8')
  }

  const meta = REGISTER_SOURCES.find(s => s.id === source)!
  return (
    <div>
      <PageHeader
        title={t('Registr podání', 'Submission register')}
        subtitle={t('Historie všech regulatorních podání: kdo sestavil, kdo schválil, co přesně odešlo a co odpověděl regulátor',
          'Every regulatory filing: who prepared it, who approved it, exactly what was filed and what the regulator answered')}
        breadcrumb={<Link href="/regulatory">{t('Regulatorní výkaznictví', 'Regulatory reporting')}</Link>}
      />

      <div role="tablist" aria-label={t('Zdroj podání', 'Filing source')} style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginBottom: 12 }}>
        {REGISTER_SOURCES.map(s => (
          <button key={s.id} role="tab" type="button" aria-selected={s.id === source}
            className={s.id === source ? 'btn btn-primary' : 'btn btn-secondary'} onClick={() => { setSource(s.id); setSelected(null) }}>
            {t(s.label.cs, s.label.en)}
          </button>
        ))}
      </div>

      <form className="card" style={{ padding: 16, marginBottom: 16, display: 'flex', flexWrap: 'wrap', gap: 12, alignItems: 'end' }}
        aria-label={t('Filtr registru', 'Register filter')}
        onSubmit={e => { e.preventDefault(); applyFilter(draft) }}>
        <fieldset style={{ flexBasis: '100%', border: 0, padding: 0, display: 'flex', flexWrap: 'wrap', gap: 8 }}>
          <legend>{t('Stav', 'Stage')}</legend>
          {STAGES.map(stage => (
            <label key={stage.id} style={{ display: 'inline-flex', gap: 4, alignItems: 'center' }}>
              <input type="checkbox" checked={draft.stages.includes(stage.id)}
                onChange={e => setDraft({ ...draft, stages: e.target.checked ? [...draft.stages, stage.id] : draft.stages.filter(s => s !== stage.id) })} />
              {t(stage.cs, stage.en)}
            </label>
          ))}
        </fieldset>
        <label style={FIELD}>{t('Období od', 'Period from')}
          <input className="input" type="date" value={draft.periodFrom} onChange={e => setDraft({ ...draft, periodFrom: e.target.value })} />
        </label>
        <label style={FIELD}>{t('Období do', 'Period to')}
          <input className="input" type="date" value={draft.periodTo} onChange={e => setDraft({ ...draft, periodTo: e.target.value })} />
        </label>
        {(source === 'statutory' || source === 'finrep') && (
          <label style={FIELD}>{source === 'statutory' ? t('Kód výkazu', 'Return code') : t('Šablona', 'Template')}
            <input className="input" value={draft.code} placeholder={source === 'statutory' ? 'CEUSIFE10' : 'F01.01'}
              onChange={e => setDraft({ ...draft, code: e.target.value.trim() })} />
          </label>
        )}
        <button type="submit" className="btn btn-primary">{t('Filtrovat', 'Apply')}</button>
        <button type="button" className="btn btn-secondary" onClick={() => { setDraft(EMPTY_FILTER); applyFilter(EMPTY_FILTER) }}>
          {t('Zrušit filtr', 'Clear')}
        </button>
        <button type="button" className="btn btn-secondary" onClick={exportCsv} disabled={rows.status !== 'ready' || rows.entries.length === 0}>
          {t('Export CSV (zobrazené řádky)', 'Export CSV (rows shown)')}
        </button>
      </form>

      <section className="card" style={{ padding: 16, marginBottom: 16 }} aria-labelledby="register-heading">
        <h2 id="register-heading">{t(meta.label.cs, meta.label.en)} · {t(meta.regulator.cs, meta.regulator.en)}</h2>
        {source === 'finrep' && <Can permission="finrep-submissions:operate"><p>
          {t('Nové podání FINREP/COREP se zakládá v ', 'A new FINREP/COREP submission is opened from ')}
          <Link href="/regulatory">{t('náhledu šablon', 'the template preview')}</Link>.
        </p></Can>}
        {rows.status === 'loading' && <p role="status">{t('Načítání…', 'Loading…')}</p>}
        {rows.status === 'failed' && <SourceFailure failure={rows.failure} service={meta.service} />}
        {rows.status === 'ready' && <>
          {!rows.complete && <p role="status">{t('Zdroj nestránkuje; zobrazeno prvních 500 záznamů na stav. Zužte filtr.', 'This source does not page; the first 500 per state are shown. Narrow the filter.')}</p>}
          {rows.entries.length === 0
            ? <p>{filtered ? t('Filtru neodpovídá žádné podání.', 'No filing matches the filter.')
              : t('Zatím tu není žádné podání.', 'There is no filing here yet.')}</p>
            : <RegisterTable entries={rows.entries} selected={selected} onSelect={setSelected} />}
          {rows.nextCursor && (
            <button type="button" className="btn btn-secondary" onClick={() => void loadMore()} disabled={rows.loadingMore}>
              {rows.loadingMore ? t('Načítání…', 'Loading…') : t('Načíst další', 'Load more')}
            </button>
          )}
        </>}
      </section>

      {selected && <EntryDetail key={`${selected.source}/${selected.id}`} entry={selected} onChanged={reload} onClose={() => setSelected(null)} />}
    </div>
  )
}

function SourceFailure({ failure, service }: { failure: Failure; service: string }) {
  const { t } = useLanguage()
  const reason = failure.status === 401 || failure.status === 403
    ? t('Vaše role nemá k tomuto zdroji přístup.', 'Your role has no access to this source.')
    : failure.status === 0 ? t(`Služba ${service} je nedostupná.`, `${service} is unreachable.`)
    : failure.status === 400 || failure.status === 422 ? t('Služba filtr odmítla.', 'The service rejected the filter.')
    : t(`Služba ${service} odpověděla chybou ${failure.status}.`, `${service} answered ${failure.status}.`)
  return <p role="alert">{reason} {t('Nejde o potvrzení, že žádné podání neexistuje.', 'This is not a confirmation that no filing exists.')}
    {failure.message ? ` (${failure.message})` : ''}</p>
}

function RegisterTable({ entries, selected, onSelect }: { entries: RegisterEntry[]; selected: RegisterEntry | null; onSelect: (e: RegisterEntry) => void }) {
  const { t } = useLanguage()
  const today = bankToday()
  return (
    <table className="table">
      <thead>
        <tr>
          <th>{t('Výkaz', 'Return')}</th>
          <th>{t('Subjekt', 'Subject')}</th>
          <th>{t('Období', 'Period')}</th>
          <th>{t('Revize', 'Rev.')}</th>
          <th>{t('Stav', 'Status')}</th>
          <th>{t('Termín', 'Due')}</th>
          <th>{t('Připravil / schválil', 'Prepared / approved')}</th>
          <th>{t('Reference podání', 'Filing reference')}</th>
          <th>{t('Odpověď regulátora', 'Regulator answer')}</th>
        </tr>
      </thead>
      <tbody>
        {entries.map(entry => {
          const overdue = isOverdue(entry, today)
          const catalogue = entry.catalogue ? catalogueLabel(entry.catalogue.id) : null
          const subject = subjectLabel(entry.subject)
          return (
            <tr key={entry.id} aria-selected={selected?.id === entry.id} data-testid={`register-row-${entry.id}`}>
              <td><button type="button" className="btn btn-link" onClick={() => onSelect(entry)}>{entry.catalogue?.returnCode ?? entry.code}</button>
                {catalogue && <div title={entry.catalogue?.id} style={{ fontSize: 12, color: 'var(--text-secondary)' }}>{t(catalogue.cs, catalogue.en)}</div>}</td>
              <td title={entry.subject}>{t(subject.cs, subject.en)}</td>
              <td>{entry.period}</td>
              <td>{entry.revision ?? '—'}</td>
              <td><StatusText status={entry.status} /></td>
              <td>{entry.dueDate ?? '—'}{overdue ? ` · ${t('po termínu', 'overdue')}` : ''}</td>
              <td><Actor value={entry.preparedBy} /> / <Actor value={entry.approvedBy} /></td>
              <td>{entry.reference ?? '—'}</td>
              <td>{entry.answer ?? '—'}</td>
            </tr>
          )
        })}
      </tbody>
    </table>
  )
}

function EntryDetail({ entry, onChanged, onClose }: { entry: RegisterEntry; onChanged: (fresh: RegisterEntry | null) => void; onClose: () => void }) {
  const { t } = useLanguage()
  const [timeline, setTimeline] = useState<TimelineEvent[] | Failure | null>(null)
  const [revisions, setRevisions] = useState<RegisterEntry[] | null>(null)
  const [artefact, setArtefact] = useState<Artefact | Failure | null>(null)
  const [showForm, setShowForm] = useState(false)

  useEffect(() => {
    let active = true
    loadTimeline(entry).then(r => { if (active) setTimeline(r.ok ? r.events : r) })
    loadRevisions(entry).then(r => { if (active) setRevisions(r.ok ? r.revisions : null) })
    return () => { active = false }
  }, [entry])

  const download = async (save: boolean) => {
    const result = await downloadArtefact(entry)
    setArtefact(result.ok ? result.artefact : result)
    setShowForm(!save)
    if (result.ok && save) saveText(result.artefact.fileName, result.artefact.text, 'text/plain;charset=utf-8')
  }

  return (
    <section className="card" style={{ padding: 16 }} aria-labelledby="detail-heading">
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline' }}>
        <h2 id="detail-heading">{entry.catalogue?.returnCode ?? entry.code} · {entry.period}{entry.revision !== null ? ` · ${t('revize', 'revision')} ${entry.revision}` : ''}</h2>
        <button type="button" className="btn btn-secondary" onClick={onClose}>{t('Zavřít', 'Close')}</button>
      </div>
      <p>{t('Stav', 'Status')}: <strong><StatusText status={entry.status} /></strong>{entry.hash ? <> · SHA-256 <code>{entry.hash}</code></> : null}</p>

      {hasArtefact(entry) && <div style={{ marginBottom: 12 }}>
        <button type="button" className="btn btn-secondary" onClick={() => void download(true)}>
          {isApproved(entry) ? t('Stáhnout přesně to, co bylo schváleno', 'Download exactly what was approved')
            : t('Stáhnout návrh (zatím neschváleno)', 'Download the draft (not approved yet)')}
        </button>{' '}
        <button type="button" className="btn btn-secondary" onClick={() => void download(false)}>
          {t('Zobrazit výkaz', 'Show report')}
        </button>
        {artefact && ('ok' in artefact
          ? <p role="alert">{t('Stažení selhalo', 'Download failed')} ({artefact.status}){artefact.message ? `: ${artefact.message}` : ''}</p>
          : <p role="status">{artefact.verified
            ? isApproved(entry) ? t('Otisk souboru odpovídá schválenému otisku.', 'The file hash matches the attested hash.')
              : t('Otisk souboru odpovídá otisku v evidenci. Obsah zatím nikdo neschválil.', 'The file hash matches the recorded hash. Nobody has approved the content yet.')
            : artefact.sha256 === null
            ? t('Prohlížeč zde nemůže spočítat otisk (chybí Web Crypto); soubor NENÍ ověřen.', 'This browser cannot hash here (no Web Crypto); the file is NOT verified.')
            : t(`POZOR: otisk staženého souboru (${artefact.sha256}) neodpovídá otisku v evidenci (${artefact.expected ?? 'neuveden'}).`,
              `WARNING: the downloaded file hash (${artefact.sha256}) does not match the recorded one (${artefact.expected ?? 'none'}).`)}</p>)}
        {showForm && artefact && !('ok' in artefact) && (entry.source === 'finrep' || entry.source === 'statutory') &&
          <ReportFormView source={entry.source} text={artefact.text} />}
      </div>}

      <h3>{t('Auditní stopa', 'Audit trail')}</h3>
      {timeline === null ? <p role="status">{t('Načítání…', 'Loading…')}</p>
        : 'ok' in timeline ? <SourceFailure failure={timeline} service={entry.source} />
        : timeline.length === 0 ? <p>{t('Bez záznamu.', 'No record.')}</p>
        : <ol>{timeline.map((e, i) => (
          <li key={`${e.kind}-${i}`}>
            <time dateTime={e.at}>{e.at.replace('T', ' ').slice(0, 19)}</time> · <strong><StepText kind={e.kind} detail={e.detail} /></strong>
            {e.actor ? <> · <Actor value={e.actor} /></> : null}{e.detail ? ` · ${e.detail}` : ''}
          </li>))}</ol>}

      {revisions && revisions.length > 1 && <>
        <h3>{t('Revize téhož výkazu a období (opravy)', 'Revisions of the same return and period (corrections)')}</h3>
        <ul>{revisions.map(r => (
          <li key={r.id} aria-current={r.id === entry.id}>
            {t('revize', 'revision')} {r.revision} · <StatusText status={r.status} />{r.reference ? ` · ${r.reference}` : ''}{r.answer ? ` · ${r.answer}` : ''}
            {r.id === entry.id ? ` · ${t('(tato)', '(this one)')}` : ''}
          </li>))}</ul>
      </>}

      {entry.source === 'finrep' && <Can permission="finrep-submissions:operate"><FinrepActions entry={entry} onChanged={onChanged} /></Can>}
      {entry.source === 'statutory' && <p>
        <Link href="/regulatory/statutory-returns">{t('Schválení a záznam podání statutárních výkazů', 'Approve and record statutory returns')}</Link>
      </p>}
    </section>
  )
}

/** FINREP/COREP lifecycle: package → a second person approves → submit → regulator's answer. */
function FinrepActions({ entry, onChanged }: { entry: RegisterEntry; onChanged: (fresh: RegisterEntry | null) => void }) {
  const { t } = useLanguage()
  const me = useOwnIds()
  const [busy, setBusy] = useState(false)
  const [outcome, setOutcome] = useState<string | null>(null)
  const [reference, setReference] = useState('')
  const [message, setMessage] = useState('')
  const isPackager = Boolean(entry.preparedBy && me.includes(entry.preparedBy))

  const run = async (action: FinrepAction) => {
    setBusy(true)
    const result = await runFinrepAction(action)
    // A refusal can change the row too: a blocked package is recorded as VALIDATION_FAILED.
    const fresh = await loadFinrepEntry(entry.id)
    setBusy(false)
    onChanged(fresh)
    if (result.ok) { setOutcome(t('Hotovo.', 'Done.')); return }
    const why = result.status === 403 ? t('Odmítnuto: chybí oprávnění, nebo jste balíček sami připravili (čtyři oči).', 'Refused: no permission, or you packaged it yourself (four eyes).')
      : result.status === 409 ? t('Odmítnuto stavem podání.', 'Refused by the submission state.')
      : t('Akce selhala.', 'Action failed.')
    setOutcome(`${why}${result.message ? ` ${result.message}` : ''}`)
  }

  let controls: React.ReactNode = null
  switch (entry.status) {
    case 'DRAFT':
    case 'VALIDATION_FAILED':
      controls = <button type="button" className="btn btn-primary" disabled={busy} onClick={() => void run({ kind: 'package', id: entry.id })}>
        {t('Zmrazit čísla a zabalit', 'Freeze figures and package')}</button>
      break
    case 'PACKAGED':
      controls = isPackager
        ? <p>{t('Balíček jste připravili vy; schválit ho musí jiná osoba (čtyři oči).', 'You packaged this; another person must approve it (four eyes).')}</p>
        : <button type="button" className="btn btn-primary" disabled={busy} onClick={() => void run({ kind: 'approve', id: entry.id })}>
          {t('Schválit (druhá osoba)', 'Approve (second person)')}</button>
      break
    case 'APPROVED':
      controls = <button type="button" className="btn btn-primary" disabled={busy} onClick={() => void run({ kind: 'submit', id: entry.id })}>
        {t('Odeslat regulátorovi', 'Submit to the regulator')}</button>
      break
    case 'SUBMITTED':
      controls = <>
        <input aria-label={t('Reference odpovědi ČNB', 'ČNB answer reference')} value={reference} onChange={e => setReference(e.target.value)} />
        <input aria-label={t('Zpráva regulátora', 'Regulator message')} value={message} onChange={e => setMessage(e.target.value)} />
        <button type="button" className="btn btn-secondary" disabled={busy || !reference.trim()}
          onClick={() => void run({ kind: 'acknowledgement', id: entry.id, accepted: true, reference: reference.trim(), message })}>{t('Přijato', 'Accepted')}</button>
        <button type="button" className="btn btn-secondary" disabled={busy || !reference.trim()}
          onClick={() => void run({ kind: 'acknowledgement', id: entry.id, accepted: false, reference: reference.trim(), message })}>{t('Zamítnuto', 'Rejected')}</button>
      </>
      break
    case 'OUTCOME_UNKNOWN':
      controls = <p role="status">{t('Výsledek přenosu je nejistý. Ověřte u ČNB a nechte administrátora podání sesouhlasit; znovu odeslat nelze.',
        'The transmission outcome is uncertain. Check with ČNB and have an administrator reconcile it; it cannot be resubmitted.')}</p>
      break
  }
  if (!controls) return null
  return (
    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginTop: 12, alignItems: 'center' }}>
      {controls}
      {outcome && <p role="status" style={{ flexBasis: '100%' }}>{outcome}</p>}
    </div>
  )
}

function saveText(fileName: string, text: string, type: string) {
  const href = URL.createObjectURL(new Blob([text], { type }))
  const a = document.createElement('a')
  a.href = href
  a.download = fileName
  a.click()
  URL.revokeObjectURL(href)
}
