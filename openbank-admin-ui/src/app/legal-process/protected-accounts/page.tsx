// SPDX-License-Identifier: Apache-2.0

'use client'

// Protected-account requests (o.s.ř. §304c; account-service ProtectedAccountResource). account-service
// offers no list endpoint, so a request is opened by its id or recorded here. Each action is shown
// only to the role the endpoint admits and hidden from the identity the service would refuse as
// maker (proposer, court-notice recorder, withdrawal recorder) — a hint; the service enforces it.

import { useState } from 'react'
import { ShieldCheck } from 'lucide-react'
import { z } from 'zod'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useAuth } from '@/lib/auth/useAuth'
import { PageHeader } from '@/components/ui'
import { postJson, protectedActions, refusalText, protectedFailureText, type ProtectedAction } from '@/lib/legal/ui'
import { protectedRequestSchema, type ProtectedRequest } from '@/lib/legal/types'
import { ClientDocumentHandOver } from '@/components/legal/ClientDocumentHandOver'

const base = '/api/legal-protected-accounts'

export default function ProtectedAccountsPage() {
  const { t } = useLanguage()
  const auth = useAuth()
  const canRead = auth.hasPermission('legal:protected-read')
  const canRecord = auth.hasPermission('legal:protected-record')
  const [lookup, setLookup] = useState('')
  const [request, setRequest] = useState<ProtectedRequest | null>(null)
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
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
    if (!z.uuid().safeParse(id).success) { setMessage(t('Zadejte platné UUID žádosti.', 'Enter a valid request UUID.')); return }
    try {
      const res = await fetch(`${base}/${id}`, { cache: 'no-store' })
      if (!res.ok) { setRequest(null); setMessage(t('Žádost není dostupná.', 'The request is not available.')); return }
      setRequest(protectedRequestSchema.parse(await res.json()))
    } catch {
      setMessage(t('Žádost se nepodařilo načíst.', 'The request could not be loaded.'))
    }
  }

  async function send(path: string, body: unknown, done: string) {
    setBusy(true)
    setMessage('')
    try {
      const res = await postJson(path, body, crypto.randomUUID())
      if (res.ok) { setRequest(protectedRequestSchema.parse(await res.json())); setMessage(done); setReason(''); setDocumentReference('') }
      else {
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
    if (a === 'proposal/approve') return send(path, undefined, t('Schváleno, chráněný účet se zřizuje.', 'Approved; the protected account is being opened.'))
    if (a === 'proposal/reject') return reason.trim() && send(path, { reason: reason.trim() }, t('Návrh zamítnut.', 'Proposal rejected.'))
    if (a === 'withdrawal') return reason.trim() && documentReference.trim() && send(path, { reason: reason.trim(), documentReference: documentReference.trim() }, t('Zpětvzetí zaznamenáno.', 'Withdrawal recorded.'))
    if (a === 'withdrawal/confirm') return send(path, undefined, t('Zpětvzetí potvrzeno.', 'Withdrawal confirmed.'))
    if (a === 'withdrawal/decline') return send(path, undefined, t('Zpětvzetí odmítnuto.', 'Withdrawal declined.'))
  }
  const label: Record<ProtectedAction, string> = {
    'court-notice': t('Zaznamenat oznámení soudu', 'Record court notice'),
    proposal: t('Navrhnout zřízení', 'Propose opening'),
    'proposal/approve': t('Schválit návrh', 'Approve proposal'),
    'proposal/reject': t('Zamítnout návrh', 'Reject proposal'),
    withdrawal: t('Zaznamenat zpětvzetí', 'Record withdrawal'),
    'withdrawal/confirm': t('Potvrdit zpětvzetí', 'Confirm withdrawal'),
    'withdrawal/decline': t('Odmítnout zpětvzetí', 'Decline withdrawal'),
  }

  return <>
    <PageHeader title={t('Chráněné účty', 'Protected accounts')} icon={<ShieldCheck aria-hidden="true" size={23} />} />
    {message && <p role="status" className="mb-3">{message}</p>}
    {canRead && <form className="card p-4 grid gap-2" aria-label={t('Otevřít žádost', 'Open request')} onSubmit={e => { e.preventDefault(); void open(lookup.trim()) }}>
      <label htmlFor="pa-lookup">{t('UUID žádosti', 'Request UUID')}</label>
      <input id="pa-lookup" value={lookup} onChange={e => setLookup(e.target.value)} />
      <button className="btn btn-secondary" type="submit">{t('Otevřít', 'Open')}</button>
    </form>}
    {canRecord && <form className="card p-4 grid gap-2 mt-4" aria-label={t('Nová žádost', 'New request')} onSubmit={e => {
      e.preventDefault()
      if (!form.declared || !z.uuid().safeParse(form.partyId).success || !form.requestedOn) return
      void send(base, {
        partyId: form.partyId, debtorLegalName: form.debtorLegalName.trim(), declaredNoOtherProtectedAccount: true,
        requestedOn: form.requestedOn, ...(form.enforcedAccountId ? { enforcedAccountId: form.enforcedAccountId } : {}),
      }, t('Žádost zaznamenána.', 'Request recorded.'))
    }}>
      <h2>{t('Zaznamenat žádost dlužníka', "Record a debtor's request")}</h2>
      <label htmlFor="pa-party">{t('UUID dlužníka', 'Debtor UUID')}</label>
      <input id="pa-party" required value={form.partyId} onChange={e => setForm({ ...form, partyId: e.target.value })} />
      <label htmlFor="pa-name">{t('Jméno dlužníka', 'Debtor legal name')}</label>
      <input id="pa-name" required maxLength={255} value={form.debtorLegalName} onChange={e => setForm({ ...form, debtorLegalName: e.target.value })} />
      <label htmlFor="pa-date">{t('Datum žádosti', 'Requested on')}</label>
      <input id="pa-date" type="date" required value={form.requestedOn} onChange={e => setForm({ ...form, requestedOn: e.target.value })} />
      <label htmlFor="pa-enforced">{t('UUID postiženého účtu (nepovinné)', 'Enforced account UUID (optional)')}</label>
      <input id="pa-enforced" value={form.enforcedAccountId} onChange={e => setForm({ ...form, enforcedAccountId: e.target.value })} />
      <label><input type="checkbox" checked={form.declared} onChange={e => setForm({ ...form, declared: e.target.checked })} /> {t('Dlužník prohlásil, že jiný chráněný účet nemá', 'The debtor declared no other protected account')}</label>
      <button className="btn btn-primary" type="submit" disabled={busy || !form.declared}>{t('Zaznamenat', 'Record')}</button>
    </form>}
    {request && <section className="card p-4 mt-4" aria-label={t('Detail žádosti', 'Request details')}>
      <h2>{statusLabel(request.status)}</h2>
      <dl className="grid gap-2">
        <div><dt>{t('Zákonná lhůta', 'Statutory deadline')}</dt><dd>{request.dueBy}</dd></div>
        <div><dt>{t('Provozní lhůta', 'Operational deadline')}</dt><dd>{request.operationalDueBy}</dd></div>
        <div><dt>{t('Oznámení soudu', 'Court notice')}</dt><dd>{request.courtNoticeReference ?? '–'} {request.courtNoticeVerification ?? ''}</dd></div>
        <div><dt>{t('Navrhl', 'Proposed by')}</dt><dd>{request.proposedBy ?? '–'}</dd></div>
        <div><dt>{t('Schválil', 'Approved by')}</dt><dd>{request.approvedBy ?? '–'}</dd></div>
        {request.withdrawalPending && <div><dt>{t('Zpětvzetí', 'Withdrawal')}</dt><dd>{t('čeká na potvrzení jinou osobou', 'pending a second identity')}</dd></div>}
        {request.lastRejectionReason && <div><dt>{t('Poslední zamítnutí', 'Last rejection')}</dt><dd>{request.lastRejectionReason}</dd></div>}
      </dl>
      {actions.includes('court-notice') && <form className="grid gap-2 mt-3" aria-label={label['court-notice']} onSubmit={e => {
        e.preventDefault()
        void send(`${base}/${request.id}/court-notice`, notice, t('Oznámení soudu zaznamenáno.', 'Court notice recorded.'))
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
        {actions.filter(a => a !== 'court-notice').map(a => <button key={a} className={a.endsWith('approve') || a === 'proposal' ? 'btn btn-primary' : 'btn btn-secondary'} disabled={busy} onClick={() => void run(a)}>{label[a]}</button>)}
      </div>
      <ClientDocumentHandOver requestId={request.id} />
    </section>}
  </>
}
