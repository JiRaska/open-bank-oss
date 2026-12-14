// SPDX-License-Identifier: Apache-2.0

'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import Link from 'next/link'
import { z } from 'zod'
import { Inbox } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { EmptyState, HumanReference, LoadingState, PageHeader, StatusBadge } from '@/components/ui'
import { AssignmentControl, QueueFilters, applyQueueFilters, type FilterValues } from '@/components/workqueue'
import { useAuth } from '@/lib/auth/useAuth'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { LegalDetailDrawer } from '@/components/legal/LegalDetailDrawer'
import { ReceiptTriage } from '@/components/legal/ReceiptTriage'

const base = '/api/legal-inbox'
const teams = ['ENFORCEMENT_CZ', 'LEGAL_REVIEW_CZ'] as const
const extraction = z.enum(['DRAFT', 'MANUAL_REVIEW'])
const receipt = z.object({
  receiptId: z.uuid(),
  deliveryId: z.string(),
  recordedAt: z.iso.datetime({ offset: true }),
  revision: z.number().int().nonnegative(),
  team: z.enum(teams).nullable(),
  extractionStatus: extraction.nullable(),
})
const queue = z.object({ items: z.array(receipt), hasMore: z.boolean() })
const detail = z.object({
  receipt,
  draft: z.object({
    status: extraction,
    subject: z.string().nullable(),
    senderReference: z.string().nullable(),
    attachmentCount: z.number().int().nonnegative().nullable(),
  }).nullable(),
  canReadEvidence: z.boolean(),
  canAssign: z.boolean(),
})

type Team = (typeof teams)[number]
type Receipt = z.infer<typeof receipt>

class RequestFailure extends Error {
  constructor(readonly status: number) { super('Legal inbox request failed') }
}

async function checkedFetch(path: string, options?: RequestInit) {
  const result = await fetch(base + path, { cache: 'no-store', ...options })
  if (!result.ok) throw new RequestFailure(result.status)
  return result
}

export default function LegalInboxPage() {
  const { t, language } = useLanguage()
  const [offset, setOffset] = useState(0)
  const [records, setRecords] = useState<z.infer<typeof queue> | null>(null)
  const [listError, setListError] = useState<'blocked' | 'load' | null>(null)
  const [selected, setSelected] = useState<Receipt | null>(null)
  const [opened, setOpened] = useState<z.infer<typeof detail> | null>(null)
  const [filters, setFilters] = useState<FilterValues<'team' | 'extraction'>>({})
  const auth = useAuth()
  const canIntake = auth.hasPermission('legal:intake')
  const canEvidence = auth.hasPermission('legal:evidence')
  const [message, setMessage] = useState('')
  const [debtorPartyId, setDebtorPartyId] = useState('')
  const [debtorError, setDebtorError] = useState(false)
  const [busy, setBusy] = useState(false)
  const actionInFlight = useRef(false)

  const readQueue = useCallback(async (signal?: AbortSignal) => {
    try {
      const response = await checkedFetch('?offset=' + offset, { signal })
      const next = queue.parse(await response.json())
      if (!signal?.aborted) {
        setRecords(next)
        setListError(null)
      }
    } catch (error) {
      if (!signal?.aborted) {
        setRecords(null)
        setListError(error instanceof RequestFailure && [401, 403].includes(error.status) ? 'blocked' : 'load')
      }
    }
  }, [offset])

  useEffect(() => {
    const abort = new AbortController()
    void readQueue(abort.signal)
    return () => abort.abort()
  }, [readQueue])

  const readDetail = useCallback(async (id: string, signal?: AbortSignal) => {
    const response = await checkedFetch('/' + id, { signal })
    const next = detail.parse(await response.json())
    if (next.receipt.receiptId !== id) throw new Error('Unexpected receipt')
    if (!signal?.aborted) {
      setOpened(next)
    }
  }, [])

  const id = selected?.receiptId
  useEffect(() => {
    if (!id) return
    const abort = new AbortController()
    void readDetail(id, abort.signal).catch(() => {
      if (!abort.signal.aborted) setMessage('detail')
    })
    return () => abort.abort()
  }, [id, readDetail])

  function select(row: Receipt | null) {
    setSelected(row)
    setOpened(null)
    setMessage('')
    setDebtorPartyId('')
    setDebtorError(false)
  }

  async function action(operation: 'extract' | 'assignment' | 'court-notice-attestation', body?: object) {
    if (!id || actionInFlight.current) return
    actionInFlight.current = true
    setBusy(true)
    setMessage('')
    try {
      await checkedFetch('/' + id + '/' + operation, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: body === undefined ? undefined : JSON.stringify(body),
      })
      try {
        await readDetail(id)
        setMessage(operation === 'assignment' ? 'assigned' : operation === 'extract' ? 'extracted' : 'attested')
      } catch {
        setOpened(null)
        setMessage('refresh')
      }
      await readQueue()
    } catch (error) {
      if (error instanceof RequestFailure && error.status === 409) {
        await readDetail(id).catch(() => setOpened(null))
        await readQueue()
        setMessage('conflict')
      } else if (error instanceof RequestFailure && error.status === 404) {
        setOpened(null)
        setMessage('gone')
      } else if (error instanceof RequestFailure && [401, 403].includes(error.status)) {
        setOpened(null)
        setMessage('denied')
      } else {
        setMessage('error')
      }
    } finally {
      actionInFlight.current = false
      setBusy(false)
    }
  }

  async function download(file: 'message' | 'delivery') {
    if (!id || actionInFlight.current) return
    actionInFlight.current = true
    setBusy(true)
    setMessage('')
    try {
      const response = await checkedFetch('/' + id + '/originals/' + file)
      if (response.headers.get('Content-Type')?.split(';')[0] !== 'application/octet-stream') throw new Error('Unexpected media')
      const url = URL.createObjectURL(await response.blob())
      const link = document.createElement('a')
      link.href = url
      link.download = `isds-${file}.zfo`
      link.click()
      setTimeout(() => URL.revokeObjectURL(url), 1000)
    } catch {
      setMessage('download')
    } finally {
      actionInFlight.current = false
      setBusy(false)
    }
  }

  const labels: Record<string, string> = {
    detail: t('Zprávu nelze načíst.', 'The message could not be loaded.'),
    error: t('Výsledek operace se nepodařilo potvrdit. Obnovte zprávu.', 'The action could not be confirmed. Refresh the message.'),
    refresh: t('Operace proběhla, detail se nepodařilo obnovit.', 'The action succeeded, but the details could not be refreshed.'),
    conflict: t('Zprávu mezitím změnil jiný operátor. Zkontrolujte aktuální stav.', 'Another operator changed the message. Review the current state.'),
    assigned: t('Přidělení uloženo.', 'Assignment saved.'),
    extracted: t('Vytěžení dokončeno.', 'Extraction finished.'),
    attested: t('Dlužník byl k soudní výzvě potvrzen.', 'The debtor was attested for the court notice.'),
    download: t('Originál se nepodařilo stáhnout.', 'The original could not be downloaded.'),
    gone: t('Zpráva už pro vás není dostupná.', 'This message is no longer available to you.'),
    denied: t('Tuto operaci nemáte oprávnění provést.', 'You are not permitted to perform this action.'),
  }
  const visible = records ? applyQueueFilters(records.items, filters, (row, key) =>
    (key === 'team' ? row.team : row.extractionStatus) ?? 'NONE') : []
  const teamName = (value: Team | null) => value === null
    ? t('Nepřiděleno', 'Unassigned')
    : value === 'ENFORCEMENT_CZ' ? t('Exekuce CZ', 'Enforcement CZ') : t('Právní kontrola CZ', 'Legal review CZ')
  const status = (value: Receipt['extractionStatus']) => value === 'DRAFT'
    ? t('Neověřený návrh', 'Unverified draft')
    : value === 'MANUAL_REVIEW' ? t('Ruční kontrola', 'Manual review') : t('Čeká na vytěžení', 'Awaiting extraction')

  return <>
    <PageHeader title={t('Doručené právní zprávy', 'Legal inbox')}
      subtitle={t('Otevřete doručenou zprávu, ověřte její podklady a předejte ji k vyřízení.', 'Open incoming messages to review their evidence and route them for handling.')}
      icon={<Inbox aria-hidden="true" size={23} />}
      actions={<Link className="btn btn-secondary" href="/legal-process/connectors">{t('Historie datových schránek', 'Mailbox history')}</Link>}
    />
    <section className="card overflow-hidden" aria-labelledby="legal-inbox-queue">
      <div className="p-4 sm:px-6">
        <h2 id="legal-inbox-queue" className="text-base font-semibold">{t('Fronta ISDS', 'ISDS queue')}</h2>
      </div>
      {listError === 'blocked' && <DataUnavailable kind="unauthorized" lang={language} dense
        title={t('Nemáte přístup k datové schránce.', 'You do not have access to a data mailbox.')} />}
      {listError === 'load' && <DataUnavailable kind="error" lang={language} dense
        title={t('Frontu nelze načíst.', 'The queue could not be loaded.')}>
        <button className="btn btn-secondary" onClick={() => { setListError(null); void readQueue() }}>{t('Zkusit znovu', 'Retry')}</button>
      </DataUnavailable>}
      {!listError && records === null && <LoadingState label={t('Načítání…', 'Loading…')} />}
      {records?.items.length === 0 && <EmptyState title={t('V této části fronty nejsou zprávy', 'There are no messages on this page')} />}
      {!!records?.items.length && <QueueFilters
        disabled={busy}
        values={filters}
        onChange={setFilters}
        scopeNote={t('Filtr platí jen pro zobrazenou stránku fronty.', 'Filters apply to the page shown only.')}
        filters={[
          { key: 'team', label: t('Tým', 'Team'), options: [...teams.map(value => ({ value, label: teamName(value) })), { value: 'NONE', label: teamName(null) }] },
          { key: 'extraction', label: t('Vytěžení', 'Extraction'), options: (['DRAFT', 'MANUAL_REVIEW', 'NONE'] as const).map(value => ({ value, label: status(value === 'NONE' ? null : value) })) },
        ]}
      />}
      {!!records?.items.length && <div className="overflow-x-auto">
        <table className="data-table">
          <thead><tr><th scope="col">{t('Zpráva ISDS', 'ISDS message')}</th><th scope="col">{t('Importováno', 'Imported')}</th><th scope="col">{t('Tým', 'Team')}</th><th scope="col">{t('Vytěžení', 'Extraction')}</th></tr></thead>
          <tbody>{visible.length === 0 && <tr><td colSpan={4}>{t('Filtru neodpovídá žádná zpráva na této stránce.', 'No message on this page matches the filter.')}</td></tr>}
            {visible.map(row => <tr key={row.receiptId}>
            <td><button className="btn btn-ghost font-semibold" disabled={busy} aria-haspopup="dialog" onClick={() => { if (id !== row.receiptId) select(row) }}>{row.deliveryId}</button></td>
            <td>{new Date(row.recordedAt).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')}</td>
            <td>{teamName(row.team)}</td><td><StatusBadge status={row.extractionStatus} label={status(row.extractionStatus)}
              tone={row.extractionStatus === 'DRAFT' ? 'info' : row.extractionStatus === 'MANUAL_REVIEW' ? 'warning' : 'neutral'} withDot /></td>
          </tr>)}</tbody>
        </table>
      </div>}
      {(offset > 0 || records?.hasMore) && <div className="flex flex-wrap gap-2 p-3">
        <button className="btn btn-secondary" disabled={busy || offset === 0} onClick={() => { select(null); setRecords(null); setOffset(offset - 50) }}>{t('Předchozí', 'Previous')}</button>
        <button className="btn btn-secondary" disabled={busy || !records?.hasMore} onClick={() => { select(null); setRecords(null); setOffset(offset + 50) }}>{t('Další', 'Next')}</button>
      </div>}
    </section>
    {selected && <LegalDetailDrawer title={t('Zpráva ISDS', 'ISDS message')}
      description={t('Detail zprávy', 'Message details')} busy={busy} onClose={() => select(null)}>
      <HumanReference label={t('ID zprávy', 'Message ID')} reference={selected.deliveryId}
        copyLabel={t('Zkopírovat ID zprávy', 'Copy message ID')} />
      {message && <p className="rounded-lg border border-[var(--border)] p-3 text-sm"
        role={['assigned', 'extracted', 'attested'].includes(message) ? 'status' : 'alert'}>{labels[message]}</p>}
      {!opened && !message && <LoadingState label={t('Načítání…', 'Loading…')} />}
      {opened && <>
        <p className="mb-3"><StatusBadge status={opened.receipt.extractionStatus ?? 'PENDING'} label={status(opened.receipt.extractionStatus)} tone={opened.receipt.extractionStatus ? 'warning' : 'neutral'} /></p>
        {opened.canReadEvidence && canEvidence && <div className="flex flex-wrap gap-2 mb-3">
          <button className="btn btn-secondary" disabled={busy} onClick={() => void download('message')}>{t('Stáhnout originál ZFO', 'Download original ZFO')}</button>
          <button className="btn btn-secondary" disabled={busy} onClick={() => void download('delivery')}>{t('Stáhnout doručenku ZFO', 'Download receipt ZFO')}</button>
          <button className="btn btn-secondary" disabled={busy || opened.receipt.extractionStatus !== null} onClick={() => void action('extract')}>{t('Vytěžit obálku', 'Extract envelope')}</button>
        </div>}
        {opened.draft?.status === 'DRAFT' && <dl className="grid gap-3 text-sm">
          <div><dt>{t('Věc', 'Subject')}</dt><dd className="break-words">{opened.draft.subject || '–'}</dd></div>
          <div><dt>{t('Reference odesílatele', 'Sender reference')}</dt><dd className="break-words">{opened.draft.senderReference || '–'}</dd></div>
          <div><dt>{t('Počet příloh', 'Attachments')}</dt><dd>{opened.draft.attachmentCount}</dd></div>
        </dl>}
        {opened.draft?.status === 'MANUAL_REVIEW' && <p>{t('Obálku musí posoudit operátor.', 'An operator must review the envelope.')}</p>}
        {opened.draft?.status === 'DRAFT' && canIntake && <form className="grid gap-3 text-sm" onSubmit={event => {
          event.preventDefault()
          const parsed = z.uuid().safeParse(debtorPartyId.trim())
          setDebtorError(!parsed.success)
          if (parsed.success) void action('court-notice-attestation', {
            debtorPartyId: parsed.data,
            expectedRevision: opened.receipt.revision,
          })
        }}>
          <label htmlFor="court-notice-debtor">{t('UUID dlužníka pro soudní výzvu', 'Debtor UUID for the court notice')}</label>
          <input id="court-notice-debtor" value={debtorPartyId} disabled={busy} required
            aria-invalid={debtorError} aria-describedby={debtorError ? 'court-notice-debtor-error' : undefined}
            onChange={event => { setDebtorPartyId(event.target.value); setDebtorError(false) }} />
          {debtorError && <p id="court-notice-debtor-error" role="alert">{t('Zadejte platné UUID dlužníka.', 'Enter a valid debtor UUID.')}</p>}
          <button className="btn btn-primary" type="submit" disabled={busy}>
            {busy ? t('Ukládání…', 'Saving…') : t('Potvrdit dlužníka', 'Attest debtor')}
          </button>
        </form>}
        {opened.canAssign && canIntake && <AssignmentControl
          label={t('Přidělit týmu', 'Assign to team')}
          options={teams.map(value => ({ value, label: teamName(value) }))}
          current={opened.receipt.team}
          busy={busy}
          onAssign={value => void action('assignment', { team: value, expectedRevision: opened.receipt.revision })}
        />}
        <ReceiptTriage key={opened.receipt.receiptId} receiptId={opened.receipt.receiptId} />
      </>}
    </LegalDetailDrawer>}
  </>
}
