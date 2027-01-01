// SPDX-License-Identifier: Apache-2.0

'use client'

// Protected-account requests (o.s.ř. §304c; account-service ProtectedAccountResource). Front-line
// staff intentionally open a request by its id or record it here rather than browse the legal queue.
// Each action is shown only to the role the endpoint admits and hidden from the identity the service
// would refuse as maker (proposer, court-notice recorder, withdrawal recorder) — a hint; the service
// enforces it.

import { useState } from 'react'
import Link from 'next/link'
import { ShieldCheck } from 'lucide-react'
import { z } from 'zod'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useAuth } from '@/lib/auth/useAuth'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { PageHeader, StatusBadge } from '@/components/ui'
import { postJson, protectedActions, refusalText, protectedFailureText, type ProtectedAction } from '@/lib/legal/ui'
import { protectedRequestSchema, type ProtectedRequest } from '@/lib/legal/types'
import { ClientDocuments } from '@/components/legal/ClientDocuments'
import { ClientDocumentHandOver } from '@/components/legal/ClientDocumentHandOver'

const base = '/api/legal-protected-accounts'

export default function ProtectedAccountsPage() {
  const { t, language } = useLanguage()
  const auth = useAuth()
  const canRead = auth.hasPermission('legal:protected-read')
  const canRecord = auth.hasPermission('legal:protected-record')
  const [lookup, setLookup] = useState('')
  const [request, setRequest] = useState<ProtectedRequest | null>(null)
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  const [handedOver, setHandedOver] = useState(0)
  const [form, setForm] = useState({ partyId: '', debtorLegalName: '', requestedOn: '', enforcedAccountId: '', declared: false })
  const [reason, setReason] = useState('')
  const [documentReference, setDocumentReference] = useState('')
  const [notice, setNotice] = useState({ reference: '', receivedOn: '', payerAccount: '', enforcedAccount: '', sourceMessageId: '' })

  const statusLabel = (s: ProtectedRequest['status']) => ({
    AWAITING_COURT_NOTICE: t('Čeká na oznámení soudu', 'Awaiting court notice'),
    READY: t('Připraveno k návrhu', 'Ready to propose'),
    PENDING_APPROVAL: t('Čeká na schválení', 'Pending approval'),
    OPENING: t('Zřizuje se', 'Opening'),
    ESTABLISHED: t('Zřízeno', 'Established'),
    WITHDRAWN: t('Vzato zpět', 'Withdrawn'),
  })[s]

  async function open(id: string) {
    setMessage('')
    setRequest(null)
    if (!z.uuid().safeParse(id).success) { setMessage(t('Zadejte platné UUID žádosti.', 'Enter a valid request UUID.')); return }
    setBusy(true)
    try {
      const res = await fetch(`${base}/${id}`, { cache: 'no-store' })
      if (!res.ok) { setRequest(null); setMessage(t('Žádost není dostupná.', 'The request is not available.')); return }
      setRequest(protectedRequestSchema.parse(await res.json()))
    } catch {
      setMessage(t('Žádost se nepodařilo načíst.', 'The request could not be loaded.'))
    } finally {
      setBusy(false)
    }
  }

  async function send(path: string, body: unknown, done: string | ((updated: ProtectedRequest) => string)) {
    setBusy(true)
    setMessage('')
    try {
      const res = await postJson(path, body, crypto.randomUUID())
      if (res.ok) {
        const updated = protectedRequestSchema.parse(await res.json())
        setRequest(updated)
        setLookup(updated.id)
        setMessage(typeof done === 'function' ? done(updated) : done)
        setReason('')
        setDocumentReference('')
      } else {
        const relay = await res.json().catch(() => ({})) as { refusal?: string; code?: string }
        setMessage(protectedFailureText(t, res.status, relay))
      }
    } catch {
      setMessage(refusalText(t))
    } finally {
      setBusy(false)
    }
  }

  const actions: ProtectedAction[] = request ? protectedActions(request, auth.user, p => auth.hasPermission(p)) : []
  const run = (a: ProtectedAction) => {
    if (!request) return
    const path = `${base}/${request.id}/${a}`
    if (a === 'proposal') return send(path, undefined, t('Návrh odeslán ke schválení.', 'Proposed for approval.'))
    if (a === 'proposal/approve') return send(path, undefined, updated => updated.status === 'ESTABLISHED'
      ? t('Chráněný účet je zřízen.', 'Protected account established.')
      : t('Chráněný účet se zřizuje.', 'The protected account is being opened.'))
    if (a === 'proposal/reject') return reason.trim() && send(path, { reason: reason.trim() }, t('Návrh zamítnut.', 'Proposal rejected.'))
    if (a === 'withdrawal') return reason.trim() && documentReference.trim() && send(path, { reason: reason.trim(), documentReference: documentReference.trim() }, t('Zpětvzetí zaznamenáno.', 'Withdrawal recorded.'))
    if (a === 'withdrawal/confirm') return send(path, undefined, t('Zpětvzetí potvrzeno.', 'Withdrawal confirmed.'))
    if (a === 'withdrawal/decline') return send(path, undefined, t('Zpětvzetí odmítnuto.', 'Withdrawal declined.'))
  }
  const label: Record<ProtectedAction, string> = {
    'court-notice': t('Zaznamenat oznámení soudu', 'Record court notice'),
    proposal: t('Navrhnout zřízení', 'Propose opening'),
    'proposal/approve': request?.status === 'OPENING'
      ? t('Pokračovat ve zřizování', 'Resume opening')
      : t('Schválit návrh', 'Approve proposal'),
    'proposal/reject': t('Zamítnout návrh', 'Reject proposal'),
    withdrawal: t('Zaznamenat zpětvzetí', 'Record withdrawal'),
    'withdrawal/confirm': t('Potvrdit zpětvzetí', 'Confirm withdrawal'),
    'withdrawal/decline': t('Odmítnout zpětvzetí', 'Decline withdrawal'),
  }

  const savedNotice = request?.status === 'READY' && request.courtNoticeVerification === 'UNVERIFIED'
    && request.courtNoticeReference && request.courtNoticeReceivedOn && request.courtNoticePayerAccount
    && request.courtNoticeEnforcedAccount && request.courtNoticeSourceMessageId
    ? {
      reference: request.courtNoticeReference,
      receivedOn: request.courtNoticeReceivedOn,
      payerAccount: request.courtNoticePayerAccount,
      enforcedAccount: request.courtNoticeEnforcedAccount,
      sourceMessageId: request.courtNoticeSourceMessageId,
    }
    : null

  const noticeResult = (updated: ProtectedRequest) => updated.courtNoticeVerification === 'VERIFIED'
    ? t('Oznámení soudu ověřeno.', 'Court notice verified.')
    : t('Oznámení je uloženo a čeká na ověření dlužníka.', 'Court notice stored and awaiting debtor attestation.')

  return <>
    <PageHeader title={t('Chráněné účty', 'Protected accounts')}
      subtitle={t('Zaznamenejte žádost dlužníka, ověřte oznámení soudu a sledujte zřízení účtu.', "Record a debtor's request, review the court notice, and follow the account opening.")}
      icon={<ShieldCheck aria-hidden="true" size={23} />} />
    {message && <p role="status" className="card mb-4 p-4 text-sm">{message}</p>}
    {!canRead && !canRecord && <section className="card"><DataUnavailable kind="unauthorized" lang={language} dense
      title={t('Chybí oprávnění k žádostem o chráněný účet', 'Protected account request permission required')} /></section>}
    <div className="grid items-start gap-4 lg:grid-cols-2">
    {canRead && <form className="card grid gap-2 p-5 sm:p-6" aria-label={t('Otevřít žádost', 'Open request')} onSubmit={e => { e.preventDefault(); void open(lookup.trim()) }}>
      <h2 className="mb-2 text-base font-semibold">{t('Otevřít žádost', 'Open request')}</h2>
      <label htmlFor="pa-lookup" className="text-sm font-medium">{t('UUID žádosti', 'Request UUID')}</label>
      <input id="pa-lookup" value={lookup} disabled={busy} required spellCheck={false} onChange={e => setLookup(e.target.value)} />
      <button className="btn btn-secondary mt-2 justify-self-start" type="submit" disabled={busy}>{t('Otevřít', 'Open')}</button>
    </form>}
    {canRecord && <form className="card grid gap-3 p-5 sm:p-6" aria-label={t('Nová žádost', 'New request')} onSubmit={e => {
      e.preventDefault()
      const partyId = form.partyId.trim()
      const enforcedAccountId = form.enforcedAccountId.trim()
      if (!form.declared || !form.requestedOn || !form.debtorLegalName.trim()
        || !z.uuid().safeParse(partyId).success || (enforcedAccountId && !z.uuid().safeParse(enforcedAccountId).success)) {
        setMessage(t('Zkontrolujte identifikátory a povinná pole žádosti.', 'Check the identifiers and required request fields.'))
        return
      }
      void send(base, {
        partyId, debtorLegalName: form.debtorLegalName.trim(), declaredNoOtherProtectedAccount: true,
        requestedOn: form.requestedOn, ...(enforcedAccountId ? { enforcedAccountId } : {}),
      }, t('Žádost zaznamenána.', 'Request recorded.'))
    }}>
      <h2 className="mb-2 text-base font-semibold">{t('Zaznamenat žádost dlužníka', "Record a debtor's request")}</h2>
      <label htmlFor="pa-party">{t('UUID dlužníka', 'Debtor UUID')}</label>
      <input id="pa-party" required value={form.partyId} onChange={e => setForm({ ...form, partyId: e.target.value })} />
      <label htmlFor="pa-name">{t('Jméno dlužníka', 'Debtor legal name')}</label>
      <input id="pa-name" required maxLength={255} value={form.debtorLegalName} onChange={e => setForm({ ...form, debtorLegalName: e.target.value })} />
      <label htmlFor="pa-date">{t('Datum žádosti', 'Requested on')}</label>
      <input id="pa-date" type="date" required value={form.requestedOn} onChange={e => setForm({ ...form, requestedOn: e.target.value })} />
      <label htmlFor="pa-enforced">{t('UUID postiženého účtu (nepovinné)', 'Enforced account UUID (optional)')}</label>
      <input id="pa-enforced" value={form.enforcedAccountId} onChange={e => setForm({ ...form, enforcedAccountId: e.target.value })} />
      <label><input type="checkbox" checked={form.declared} onChange={e => setForm({ ...form, declared: e.target.checked })} /> {t('Dlužník prohlásil, že jiný chráněný účet nemá', 'The debtor declared no other protected account')}</label>
      <button className="btn btn-primary justify-self-start" type="submit" disabled={busy || !form.declared}>{t('Zaznamenat', 'Record')}</button>
    </form>}
    </div>
    {request && <section className="card mt-4 p-5 sm:p-6" aria-label={t('Detail žádosti', 'Request details')}>
      <div className="mb-5 flex flex-wrap items-center justify-between gap-2">
        <h2 className="text-base font-semibold">{t('Detail žádosti', 'Request details')}</h2>
        <StatusBadge status={request.status} label={statusLabel(request.status)} withDot
          tone={request.status === 'ESTABLISHED' ? 'success' : request.status === 'WITHDRAWN' ? 'neutral' : 'info'} />
      </div>
      <dl className="grid gap-4 text-sm sm:grid-cols-2 lg:grid-cols-3 [&_dt]:text-[var(--text-secondary)] [&_dd]:break-words [&_dd]:font-medium">
        <div><dt>{t('Zákonná lhůta', 'Statutory deadline')}</dt><dd>{request.dueBy}</dd></div>
        <div><dt>{t('Provozní lhůta', 'Operational deadline')}</dt><dd>{request.operationalDueBy}</dd></div>
        <div><dt>{t('Oznámení soudu', 'Court notice')}</dt><dd>{request.courtNoticeReference ?? '–'}</dd>
          {request.courtNoticeVerification && <dd><StatusBadge status={request.courtNoticeVerification}
            tone={request.courtNoticeVerification === 'VERIFIED' ? 'success' : 'warning'}
            label={request.courtNoticeVerification === 'VERIFIED' ? t('Ověřeno', 'Verified') : t('Čeká na ověření', 'Awaiting verification')} /></dd>}
        </div>
        <div><dt>{t('Žádost zaznamenal', 'Request filed by')}</dt><dd>{request.requestedBy ?? t('Neznámé', 'Unknown')}</dd></div>
        <div><dt>{t('UUID postiženého účtu v žádosti', 'Enforced account UUID on the request')}</dt><dd>{request.enforcedAccountId ?? t('Nezadáno', 'Not entered')}</dd></div>
        <div><dt>{t('Navrhl', 'Proposed by')}</dt><dd>{request.proposedBy ?? '–'}</dd></div>
        <div><dt>{t('Schválil', 'Approved by')}</dt><dd>{request.approvedBy ?? '–'}</dd></div>
        {request.withdrawalPending && <div><dt>{t('Zpětvzetí', 'Withdrawal')}</dt><dd>{t('čeká na potvrzení jinou osobou', 'pending a second identity')}</dd></div>}
        {request.lastRejectionReason && <div><dt>{t('Poslední zamítnutí', 'Last rejection')}</dt><dd>{request.lastRejectionReason}</dd></div>}
      </dl>
      {request.courtNoticeVerification === 'UNVERIFIED' && <div className="mt-4 grid justify-items-start gap-2 rounded-lg border border-[var(--border)] p-4 text-sm">
        <p>{t('Před návrhem zřízení účtu potvrďte dlužníka u původní zprávy v právní schránce.', 'Attest the debtor on the original inbox message before proposing the account.')}</p>
        <div className="flex flex-wrap gap-2">
          <Link className="btn btn-ghost" href="/legal-process/inbox">{t('Otevřít právní schránku', 'Open legal inbox')}</Link>
          {actions.includes('court-notice') && savedNotice && <button className="btn btn-secondary" type="button" disabled={busy}
            onClick={() => void send(`${base}/${request.id}/court-notice`, savedNotice, noticeResult)}>
            {t('Znovu ověřit oznámení', 'Recheck court notice')}
          </button>}
        </div>
      </div>}
      {request.status === 'AWAITING_COURT_NOTICE' && actions.includes('court-notice') && <form className="grid gap-2 mt-3" aria-label={label['court-notice']} onSubmit={e => {
        e.preventDefault()
        void send(`${base}/${request.id}/court-notice`, notice, noticeResult)
      }}>
        {(['reference', 'receivedOn', 'payerAccount', 'enforcedAccount', 'sourceMessageId'] as const).map(k => <label key={k} className="grid">
          {({ reference: t('Číslo jednací', 'Reference'), receivedOn: t('Doručeno', 'Received on'), payerAccount: t('Účet plátce', 'Payer account'), enforcedAccount: t('Postižený účet', 'Enforced account'), sourceMessageId: t('ID zprávy ISDS', 'ISDS message id') })[k]}
          <input required type={k === 'receivedOn' ? 'date' : 'text'} maxLength={128} value={notice[k]} onChange={e => setNotice({ ...notice, [k]: e.target.value })} />
        </label>)}
        <button className="btn btn-primary" type="submit" disabled={busy}>{label['court-notice']}</button>
      </form>}
      {(actions.includes('proposal/reject') || actions.includes('withdrawal')) && <div className="grid gap-2 mt-3">
        <label htmlFor="pa-reason">{t('Důvod', 'Reason')}</label>
        <input id="pa-reason" maxLength={500} value={reason} onChange={e => setReason(e.target.value)} />
        {actions.includes('withdrawal') && <>
          <label htmlFor="pa-doc">{t('Reference podepsaného zpětvzetí', 'Signed withdrawal reference')}</label>
          <input id="pa-doc" maxLength={128} value={documentReference} onChange={e => setDocumentReference(e.target.value)} />
        </>}
      </div>}
      <div className="flex flex-wrap gap-2 mt-3">
        {actions.filter(a => a !== 'court-notice').map(a => <button key={a} className={a.endsWith('approve') || a === 'proposal' ? 'btn btn-primary' : 'btn btn-secondary'} disabled={busy || ((a === 'proposal/reject' || a === 'withdrawal') && !reason.trim())
          || (a === 'withdrawal' && !documentReference.trim())} onClick={() => void run(a)}>{label[a]}</button>)}
      </div>
      <ClientDocuments requestId={request.id} refreshKey={handedOver} />
      {/* Keyed: a picked file must never carry over to another debtor's request. */}
      <ClientDocumentHandOver key={request.id} requestId={request.id} onHandedOver={() => setHandedOver(n => n + 1)} />
    </section>}
  </>
}
