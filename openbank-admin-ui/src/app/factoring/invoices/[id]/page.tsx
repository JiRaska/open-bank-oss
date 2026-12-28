// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// One invoice: where it is, the single next step and who does it, the money, the bookings, the history.
import { Suspense, use, useCallback, useEffect, useRef, useState, type FormEvent } from 'react'
import Link from 'next/link'
import { useSearchParams } from 'next/navigation'
import { invoiceScope, scopedQuery } from '@/components/factoring/invoiceScope'
import { ArrowLeft, Check, CircleDashed, CircleDot, HandCoins, TriangleAlert } from 'lucide-react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { factoringUrl, useCommand, type CommandResult } from '@/components/factoring/api'
import {
  accountingListSchema, accountingSchema, availabilitySchema, eventListSchema, receivableSchema,
  type Accounting, type FactoringEvent, type Receivable,
} from '@/components/factoring/contracts'
import css from '@/components/factoring/factoring.module.css'
import { MatchDrawer } from '@/components/factoring/MatchDrawer'
import {
  accountingLabel, accountingState, isView, amountCents, badge, blockingAccounting, eventFacts, eventLabel, failureText, isSystemActor, nextStep,
  parseAmount, refusalText, steps, type Action, type Limits,
} from '@/components/factoring/model'
import { FactoringUnavailable, NoticeCard, useFactoringFormat, type Notice } from '@/components/factoring/shared'
import type { UnavailableKind } from '@/components/feedback/DataUnavailable'
import { HumanReference, LoadingState, PageHeader, StatusBadge } from '@/components/ui'
import { principalNameFromToken } from '@/lib/auth/principal'
import { useAuth } from '@/lib/auth/useAuth'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { getJson } from '@/lib/services/resourceClient'

const REFRESH_MS = 5_000
// Booking takes seconds. After five minutes something is wrong, and reloading by hand is clearer.
const MAX_REFRESHES = 60

export default function FactoringInvoicePage({ params }: { params: Promise<{ id: string }> }) {
  const { id } = use(params)
  return <AuthGuard permission="factoring:view"><Invoice key={id} id={id} /></AuthGuard>
}

function InvoiceBackLink() {
  const { t } = useLanguage()
  const params = useSearchParams()
  const scope = params && invoiceScope(params)
  if (scope === 'invalid') return null
  const view = params?.get('view') ?? null
  const query = scope ? scopedQuery(scope, isView(view) ? view : 'all', params?.get('search') ?? '') : ''
  return (
    <Link href={`/factoring${query}`} prefetch={false} className="btn btn-secondary btn-sm">
      <ArrowLeft size={14} aria-hidden="true" /> {t('Zpět na faktoring', 'Back to factoring')}
    </Link>
  )
}

type Loaded = { invoice: Receivable; operations: Accounting[] | null; events: FactoringEvent[] | null }

function Invoice({ id }: { id: string }) {
  const { t } = useLanguage()
  const { money, day, moment } = useFactoringFormat()
  const auth = useAuth()
  const send = useCommand()
  const path = `/receivables/${encodeURIComponent(id)}`
  const [data, setData] = useState<Loaded | null>(null)
  const [limits, setLimits] = useState<Limits | null>(null)
  const [unavailable, setUnavailable] = useState<UnavailableKind | null>(null)
  const [confirming, setConfirming] = useState<Action | null>(null)
  const [matching, setMatching] = useState(false)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState<Notice | null>(null)
  const [refreshes, setRefreshes] = useState(0)
  const [stale, setStale] = useState(false)
  const shown = useRef(false)
  const request = useRef({ sequence: 0 })
  const active = useRef(false)
  const [refreshing, setRefreshing] = useState(false)

  const load = useCallback(async () => {
    if (!active.current) return
    const current = ++request.current.sequence
    setRefreshing(true)
    setConfirming(null)
    setMatching(false)
    const [invoice, operations, events] = await Promise.all([
      getJson(factoringUrl(path), receivableSchema),
      getJson(factoringUrl(`${path}/accounting-operations`), accountingListSchema),
      getJson(factoringUrl(`${path}/events`), eventListSchema),
    ])
    if (current !== request.current.sequence) return
    // One failed refresh must not wipe what the person is reading, nor stop the refreshing.
    if (!invoice.ok) { setRefreshing(false); if (shown.current) setStale(true); else setUnavailable(invoice.kind); return }
    shown.current = true
    // Without the bookings nobody can tell whether one is running: keep the last known ones, say so, read again.
    setStale(!operations.ok)
    setUnavailable(null)
    setData(previous => ({
      invoice: invoice.data,
      operations: operations.ok ? operations.data : previous?.operations ?? null,
      events: events.ok ? events.data : previous?.events ?? null,
    }))
    const beforeAdvance = ['SUBMITTED', 'VERIFIED', 'APPROVED'].includes(invoice.data.status)
    if (!beforeAdvance) { setLimits(null); setRefreshing(false); return }
    setLimits('loading')
    const free = await getJson(factoringUrl(`/facilities/${encodeURIComponent(invoice.data.facilityId)}/availability`, {
      debtorIco: invoice.data.debtorIco, invoiceValue: invoice.data.originalValue,
    }), availabilitySchema)
    if (current !== request.current.sequence) return
    setLimits(free.ok ? free.data : 'failed')
    setRefreshing(false)
  }, [path])
  useEffect(() => {
    active.current = true
    const pending = request.current
    const timer = setTimeout(() => { void load() }, 0)
    return () => {
      active.current = false
      pending.sequence++
      clearTimeout(timer)
    }
  }, [load])

  const blocking = blockingAccounting(data?.operations ?? [])
  const running = Boolean(blocking && blocking.status !== 'FAILED')
  useEffect(() => {
    if (!(running || stale) || refreshes >= MAX_REFRESHES) return
    const timer = setTimeout(() => { setRefreshes(previous => previous + 1); void load() }, REFRESH_MS)
    return () => clearTimeout(timer)
  }, [running, stale, refreshes, load])
  // "Sent for booking" is out of date the moment the booking ends.
  useEffect(() => (running ? () => setNotice(null) : undefined), [running])
  const refreshNow = () => { setRefreshes(0); void load() }

  const back = <Suspense fallback={null}><InvoiceBackLink /></Suspense>
  if (unavailable === 'not_found') {
    return (
      <div className={css.stack}>
        <PageHeader title={t('Faktura nenalezena', 'Invoice not found')} icon={<HandCoins size={20} aria-hidden="true" />} subtitle={t('Faktura s touto adresou neexistuje.', 'There is no invoice at this address.')} actions={back} />
      </div>
    )
  }
  if (unavailable) {
    return (
      <div className={css.stack}>
        <PageHeader title={t('Faktura', 'Invoice')} icon={<HandCoins size={20} aria-hidden="true" />} actions={back} />
        <div className="card"><FactoringUnavailable kind={unavailable} feature={t('faktura', 'invoice')} onRetry={() => void load()} /></div>
      </div>
    )
  }
  if (!data) return <LoadingState label={t('Načítám fakturu', 'Loading the invoice')} />

  const { invoice, operations, events } = data
  const accountingKnown = operations !== null && !stale && !refreshing
  const person = { actor: principalNameFromToken(auth.accessToken), roles: auth.roles }
  const next = nextStep(invoice, blocking, person, t, limits, accountingKnown)
  const known = limits && typeof limits === 'object' ? limits : null
  const advance = known ? money(known.eligibleAdvance) : null

  const finish = (result: CommandResult<unknown>, success: string, tone: Notice['tone'] = 'success') => {
    if (!active.current) return
    setBusy(false)
    setConfirming(null)
    setRefreshes(0)
    setNotice(result.ok ? { tone, text: success } : { tone: 'danger', text: refusalText(result, t) })
    void load()
  }
  const verifyAccounting = async (expected: Accounting | null) => {
    if (!active.current || !accountingKnown) return false
    const current = request.current.sequence
    const result = await getJson(factoringUrl(`${path}/accounting-operations`), accountingListSchema)
    if (current !== request.current.sequence || !result.ok) return false
    const actual = blockingAccounting(result.data)
    return expected === null ? actual === null : actual?.id === expected.id && actual.status === expected.status
      && actual.failure === expected.failure && actual.journalId === expected.journalId
  }
  const unverified = { ok: false, kind: 'unverified', message: null } as const
  const run = async (action: Exclude<Action, 'allocate'>) => {
    if (next.action !== action || !accountingKnown) return
    setBusy(true)
    setNotice(null)
    if ((action === 'retry' || action === 'fund') && !await verifyAccounting(blocking)) { finish(unverified, ''); return }
    if (action === 'retry') {
      if (!blocking || next.action !== 'retry') { setBusy(false); setConfirming(null); return }
      const result = await send(`/accounting-operations/${encodeURIComponent(blocking.id)}/retry`, {}, accountingSchema, events?.length)
      if (result.ok && result.data.status === 'FAILED') {
        finish(result, t('Účtování je stále zastavené chybou. Ověřte aktuální stav s účtárnou.', 'Booking is still stopped by an error. Check the current state with the accounting team.'), 'danger')
      } else if (result.ok && result.data.status === 'RECORDED') {
        finish(result, t('Účtování je dokončeno.', 'Booking is complete.'))
      } else {
        finish(result, t('Účtování bylo předáno ke zpracování.', 'Booking was submitted for processing.'))
      }
      return
    }
    const target = { verify: 'verification', approve: 'approval', fund: 'funding' }[action]
    const success = {
      verify: t('Faktura je ověřená. Teď ji schválí kreditní riziko.', 'The invoice is verified. Credit risk approves it next.'),
      approve: t('Financování je schválené. Operátor může zaúčtovat zálohu.', 'The financing is approved. An operator can book the advance.'),
      fund: t('Záloha je předaná k zaúčtování.', 'The advance was sent for booking.'),
    }[action]
    finish(await send(`${path}/${target}`, {}, receivableSchema), success)
  }

  const labels: Record<Action, string> = {
    verify: t('Potvrdit ověření', 'Confirm the verification'), approve: t('Schválit financování', 'Approve the financing'),
    fund: t('Zaúčtovat zálohu', 'Book the advance'), retry: t('Zopakovat účtování', 'Retry the booking'), allocate: t('Přiřadit platbu', 'Match a payment'),
  }
  const questions: Record<Exclude<Action, 'allocate'>, string> = {
    verify: t(`Potvrzujete, že faktura ${invoice.invoiceNumber} je pravá a dodání proběhlo?`, `Do you confirm that invoice ${invoice.invoiceNumber} is genuine and the goods were delivered?`),
    approve: t(`Schválit financování faktury ${invoice.invoiceNumber} za ${money(invoice.originalValue)}${advance ? `, záloha ${advance}` : ''}?`, `Approve the financing of invoice ${invoice.invoiceNumber} for ${money(invoice.originalValue)}${advance ? `, advance ${advance}` : ''}?`),
    fund: t(`Zaúčtovat zálohu${advance ? ` ${advance}` : ''}? Zápis v hlavní knize nelze vzít zpět.`, `Book the advance${advance ? ` of ${advance}` : ''}? The ledger entry cannot be taken back.`),
    retry: t('Ověřili jste s účtárnou hlavní knihu i transakční evidenci a odstranili příčinu chyby?', 'Have you checked the ledger and customer transaction records with the accounting team and resolved the cause of the error?'),
  }

  return (
    <div className={css.stack}>
      <PageHeader
        title={t(`Faktura ${invoice.invoiceNumber}`, `Invoice ${invoice.invoiceNumber}`)} icon={<HandCoins size={20} aria-hidden="true" />}
        subtitle={<><StatusBadge status={invoice.status} {...badge(invoice, blocking, t)} /> {t(`${money(invoice.originalValue)}, splatnost ${day(invoice.dueDate)}`, `${money(invoice.originalValue)}, due ${day(invoice.dueDate)}`)}</>}
        actions={back}
      />

      <ol className={css.steps} aria-label={t('Průběh faktury', 'Progress of the invoice')}>
        {steps(invoice, blocking, t).map(step => (
          <li key={step.label} className={css.step} data-state={step.state} aria-current={step.state === 'current' || step.state === 'failed' ? 'step' : undefined}>
            {step.state === 'done' ? <Check size={16} aria-hidden="true" /> : step.state === 'failed' ? <TriangleAlert size={16} aria-hidden="true" /> : step.state === 'current' ? <CircleDot size={16} aria-hidden="true" /> : <CircleDashed size={16} aria-hidden="true" />}
            <span>{step.label}<span className="sr-only">{step.state === 'done' ? t(' – hotovo', ' – done') : step.state === 'failed' ? t(' – zastaveno chybou', ' – stopped by an error') : step.state === 'current' ? t(' – teď', ' – now') : t(' – zatím ne', ' – not yet')}</span></span>
          </li>
        ))}
      </ol>

      <NoticeCard notice={notice} />

      <section className={`card ${css.next} ${css.edge}`} data-tone={next.tone} aria-labelledby="factoring-next">
        <h2 id="factoring-next" className={css.nextTitle}>{next.title}</h2>
        <p className={css.help}>{next.text}</p>
        {blocking?.status === 'FAILED' && <FailureCause failure={blocking.failure ?? ''} />}
        {stale && operations && <p role="status" className={css.late}>{t('Poslední obnovení se nepovedlo, údaje nemusí být aktuální.', 'The last refresh failed, so the data may be out of date.')}</p>}
        {running && refreshes >= MAX_REFRESHES && <p role="status" className={css.late}>{t('Účtování trvá déle než pět minut. Obrazovka se už sama neobnovuje, zkuste to později nebo to předejte podpoře.', 'The booking has taken more than five minutes. This screen no longer refreshes by itself, try later or pass it on to support.')}</p>}
        {operations === null && <p className={css.help}>{t('Stav účtování se teď nepodařilo načíst, nemusí tu být celý obraz.', 'The booking state could not be loaded, so this may not be the whole picture.')}</p>}
        {next.blocked ? <p role="note" className={css.late}>{next.blocked}</p> : confirming && confirming !== 'allocate' && confirming === next.action ? (
          <div role="group" aria-label={t('Potvrzení kroku', 'Confirm the step')} className={css.actions}>
            <strong>{questions[confirming]}</strong>
            <button type="button" className="btn btn-primary" disabled={busy} onClick={() => void run(confirming)}>{busy ? t('Odesílám…', 'Sending…') : t('Ano, potvrdit', 'Yes, confirm')}</button>
            <button type="button" className="btn btn-secondary" autoFocus disabled={busy} onClick={() => setConfirming(null)}>{t('Ne, zpět', 'No, go back')}</button>
          </div>
        ) : next.action ? (
          <div className={css.actions}>
            <button type="button" className="btn btn-primary" disabled={busy} onClick={() => next.action === 'allocate' ? setMatching(true) : setConfirming(next.action ?? null)}>{labels[next.action]}</button>
          </div>
        ) : next.who && <p className={css.muted}>{t(`Tento krok dělá: ${next.who}.`, `Done by: ${next.who}.`)}</p>}
        {(stale || limits === 'failed' || (running && refreshes >= MAX_REFRESHES)) && <div><button type="button" className="btn btn-secondary btn-sm" onClick={refreshNow}>{t('Načíst znovu', 'Load again')}</button></div>}
      </section>

      <div className={css.columns}>
        <section className={`card ${css.panel}`} aria-labelledby="factoring-money">
          <h2 id="factoring-money" className={css.section}>{t('Peníze', 'Money')}</h2>
          <dl className={css.facts}>
            <Fact name={t('Hodnota faktury', 'Invoice value')} value={money(invoice.originalValue)} />
            {limits
              ? <Fact name={t('Záloha, kterou dodavatel dostane', 'Advance the supplier will get')} value={known ? money(known.eligibleAdvance) : limits === 'loading' ? t('načítám', 'loading') : t('nepodařilo se zjistit', 'could not be found out')} />
              : <Fact name={t('Záloha dodavateli', 'Advance to the supplier')} value={money(invoice.fundedAmount)} />}
            <Fact name={t('Zaplatil odběratel', 'Paid by the buyer')} value={money(invoice.collectedAmount)} />
            {amountCents(invoice.creditedAmount) > BigInt(0) && <Fact name={t('Dobropisy', 'Credit notes')} value={money(invoice.creditedAmount)} />}
            {amountCents(invoice.recourseAmount) > BigInt(0) && <Fact name={t('Vráceno dodavateli', 'Returned to the supplier')} value={money(invoice.recourseAmount)} />}
            <Fact name={t('Zbývá zaplatit', 'Still to pay')} value={money(invoice.outstandingValue)} />
            {known && <Fact name={t('Volný limit dodavatele', 'Free limit of the supplier')} value={money(known.facilityHeadroom)} />}
            {known && <Fact name={t('Volný limit odběratele', 'Free limit of the buyer')} value={money(known.debtorHeadroom)} />}
          </dl>
        </section>
        <section className={`card ${css.panel}`} aria-labelledby="factoring-people">
          <h2 id="factoring-people" className={css.section}>{t('Kdo je kdo', 'Who is who')}</h2>
          <dl className={css.facts}>
            <Fact name={t('Dodavatel (prodal fakturu)', 'Supplier (sold the invoice)')} value={invoice.sellerId} />
            <Fact name={t('Odběratel (má zaplatit), IČO', 'Buyer (should pay), ICO')} value={invoice.debtorIco} />
            <Fact name={t('Ověřil(a)', 'Verified by')} value={invoice.verifiedBy ?? t('zatím nikdo', 'nobody yet')} />
            <Fact name={t('Schválil(a)', 'Approved by')} value={invoice.approvedBy ?? t('zatím nikdo', 'nobody yet')} />
          </dl>
        </section>
      </div>

      {invoice.status === 'FUNDED' && operations && accountingKnown && !blocking && auth.hasPermission('factoring:operate') && (
        <CreditNote outstanding={invoice.outstandingValue} onSend={async amount => await verifyAccounting(null) ? send(`${path}/credit-notes`, { amount }, receivableSchema, operations.length) : unverified} onDone={result => finish(result, t('Dobropis je předaný k zaúčtování.', 'The credit note was sent for booking.'))} />
      )}

      <section className="card" aria-labelledby="factoring-bookings">
        <div className={css.heading}>
          <h2 id="factoring-bookings" className={css.section}>{t('Účtování', 'Bookings')}</h2>
          {operations?.length === 0 && <p className={css.help}>{t('Zatím se nic neúčtovalo. První zápis vznikne se zálohou.', 'Nothing was booked yet. The first entry comes with the advance.')}</p>}
          {operations === null && <p className={css.help}>{t('Účtování se nepodařilo načíst.', 'The bookings could not be loaded.')}</p>}
        </div>
        {operations && operations.length > 0 && (
          <div className={css.scroll}>
            <table className="data-table">
              <thead><tr>
                <th scope="col">{t('Co', 'What')}</th><th scope="col" style={{ textAlign: 'right' }}>{t('Částka', 'Amount')}</th>
                <th scope="col">{t('Účetní den', 'Booking day')}</th><th scope="col">{t('Stav', 'State')}</th><th scope="col">{t('Zápis v hlavní knize', 'Ledger entry')}</th>
              </tr></thead>
              <tbody>
                {operations.map(item => {
                  const state = accountingState(item.status, t)
                  return (
                    <tr key={item.id}>
                      <td>{accountingLabel(item.kind, t)}</td>
                      <td className={css.number}>{money(item.amount)}</td>
                      <td>{day(item.entryDate)}</td>
                      <td><StatusBadge status={item.status} tone={state.tone} label={state.label} /></td>
                      <td>{item.journalId ? <HumanReference label={t('Zápis', 'Entry')} reference={item.journalId} copyLabel={t('Kopírovat číslo zápisu', 'Copy the entry number')} /> : '—'}</td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        )}
      </section>

      <section className={`card ${css.panel}`} aria-labelledby="factoring-history">
        <h2 id="factoring-history" className={css.section}>{t('Historie', 'History')}</h2>
        {events === null ? <p className={css.help}>{t('Historii se nepodařilo načíst.', 'The history could not be loaded.')}</p> : (
          <ol className={css.history}>
            {[...events].reverse().map(event => {
              const facts = eventFacts(event)
              return (
                <li key={event.id}>
                  <strong>{eventLabel(event.type, t)}</strong>{facts.amount && ` · ${money(facts.amount)}`}
                  <div className={css.muted}>{`${moment(event.occurredAt)} · ${isSystemActor(event.actor) ? t('systém', 'system') : event.actor}`}</div>
                  {facts.reason && <div className={css.late}>{failureText(facts.reason, t).text}</div>}
                </li>
              )
            })}
          </ol>
        )}
      </section>

      {matching && next.action === 'allocate' && <MatchDrawer invoice={invoice} onClose={() => setMatching(false)} onMatched={text => { setMatching(false); setRefreshes(0); setNotice({ tone: 'success', text }); void load() }} />}
    </div>
  )
}

function FailureCause({ failure }: { failure: string }) {
  const { t } = useLanguage()
  const { text, code } = failureText(failure, t)
  return (
    <p className={css.help}>
      <strong>{t('Příčina: ', 'Cause: ')}</strong>{text}
      {code && <span className={css.muted}><br />{t('Kód pro podporu: ', 'Code for support: ')}<span lang="en">{code}</span></span>}
    </p>
  )
}

function Fact({ name, value }: { name: string; value: string }) {
  return <div className={css.fact}><dt>{name}</dt><dd>{value}</dd></div>
}

function CreditNote({ outstanding, onSend, onDone }: { outstanding: string; onSend: (amount: string) => Promise<CommandResult<unknown>>; onDone: (result: CommandResult<unknown>) => void }) {
  const { t } = useLanguage()
  const { money } = useFactoringFormat()
  const [text, setText] = useState('')
  const [confirming, setConfirming] = useState<string | null>(null)
  const [invalid, setInvalid] = useState(false)
  const [busy, setBusy] = useState(false)
  const submit = (event: FormEvent) => {
    event.preventDefault()
    const amount = parseAmount(text)
    const ok = amount !== null && amountCents(amount) <= amountCents(outstanding)
    setInvalid(!ok)
    if (ok) setConfirming(amount)
  }
  const confirm = async (amount: string) => {
    setBusy(true)
    const result = await onSend(amount)
    setBusy(false)
    setConfirming(null)
    if (result.ok) setText('')
    onDone(result)
  }
  return (
    <details className={`card ${css.panel}`}>
      <summary style={{ cursor: 'pointer', fontWeight: 650 }}>{t('Dodavatel vystavil dobropis', 'The supplier issued a credit note')}</summary>
      <p className={css.help} style={{ marginTop: 10 }}>{t('Dobropis sníží, kolik má odběratel zaplatit. Strhne se z rezervy dodavatele.', 'A credit note lowers what the buyer has to pay. It is taken from the supplier\'s reserve.')}</p>
      <form className={css.actions} style={{ marginTop: 10 }} onSubmit={submit} noValidate>
        {confirming ? (
          <>
            <strong>{t(`Zaúčtovat dobropis ${money(confirming)}? Zápis nelze vzít zpět.`, `Book a credit note of ${money(confirming)}? The entry cannot be taken back.`)}</strong>
            <button type="button" className="btn btn-primary btn-sm" disabled={busy} onClick={() => void confirm(confirming)}>{t('Ano, zaúčtovat', 'Yes, book it')}</button>
            <button type="button" className="btn btn-secondary btn-sm" autoFocus disabled={busy} onClick={() => setConfirming(null)}>{t('Ne, zpět', 'No, go back')}</button>
          </>
        ) : (
          <>
            <input className="input" style={{ width: 200 }} inputMode="decimal" value={text} aria-invalid={invalid} aria-label={t('Částka dobropisu v Kč', 'Credit note amount in CZK')} placeholder={t('Částka v Kč', 'Amount in CZK')} onChange={event => setText(event.target.value)} />
            <button type="submit" className="btn btn-secondary btn-sm">{t('Pokračovat', 'Continue')}</button>
            {invalid && <span role="alert" className={css.fieldError}>{t(`Zadejte částku od 0,01 do ${money(outstanding)}.`, `Enter an amount from 0.01 to ${money(outstanding)}.`)}</span>}
          </>
        )}
      </form>
    </details>
  )
}
