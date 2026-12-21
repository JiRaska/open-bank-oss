// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// What an officer needs to know about an invoice: where it is, what happens next, who does it.
// Pure functions, so every state and role is covered by a test and not by clicking.
import type { Tone } from '@/components/ui'
import { hasPermission } from '@/lib/auth/roles'
import type { CommandResult } from './api'
import type { Accounting, Aging, Availability, FactoringEvent, Overview, Receivable, ReceivableRow, ReceivableStatus } from './contracts'

type Translate = (cs: string, en: string) => string

export const STATUS_TONE: Record<ReceivableStatus, Tone> = {
  SUBMITTED: 'warning', VERIFIED: 'warning', APPROVED: 'warning', FUNDING_PENDING: 'info',
  FUNDED: 'accent', RECOURSE_PENDING: 'info', RECOURSED: 'neutral', SETTLED: 'success',
}

export function statusLabel(status: ReceivableStatus, t: Translate): string {
  const labels: Record<ReceivableStatus, string> = {
    SUBMITTED: t('Čeká na ověření', 'Waiting for verification'),
    VERIFIED: t('Čeká na schválení', 'Waiting for approval'),
    APPROVED: t('Čeká na zálohu', 'Waiting for the advance'),
    FUNDING_PENDING: t('Účtuje se záloha', 'Advance being booked'),
    FUNDED: t('Čeká na úhradu', 'Waiting for payment'),
    RECOURSE_PENDING: t('Účtuje se vrácení', 'Return being booked'),
    RECOURSED: t('Vrácená dodavateli', 'Returned to the supplier'),
    SETTLED: t('Uhrazená', 'Paid'),
  }
  return labels[status]
}

/** The state a person reads. A stopped booking is not "being booked", whatever the invoice status says. */
export function badge(receivable: Receivable, accounting: Accounting | null | undefined, t: Translate): { label: string; tone: Tone } {
  return accounting?.status === 'FAILED'
    ? { label: t('Zastaveno chybou', 'Stopped by an error'), tone: 'danger' }
    : { label: statusLabel(receivable.status, t), tone: STATUS_TONE[receivable.status] }
}

/** List filters. `to-…` views are work for a person; the rest describe the portfolio. */
export const VIEWS = {
  all: {},
  SUBMITTED: { status: 'SUBMITTED' },
  VERIFIED: { status: 'VERIFIED' },
  APPROVED: { status: 'APPROVED' },
  FUNDING_PENDING: { status: 'FUNDING_PENDING' },
  FUNDED: { status: 'FUNDED' },
  SETTLED: { status: 'SETTLED' },
  RECOURSE_PENDING: { status: 'RECOURSE_PENDING' },
  RECOURSED: { status: 'RECOURSED' },
  overdue: { overdue: 'true' },
  failed: { accountingFailed: 'true' },
} as const satisfies Record<string, Record<string, string>>
export type View = keyof typeof VIEWS
export const isView = (value: string | null): value is View => value !== null && Object.hasOwn(VIEWS, value)

export function viewLabel(view: View, t: Translate): string {
  if (view === 'all') return t('Všechny faktury', 'All invoices')
  if (view === 'overdue') return t('Po splatnosti', 'Overdue')
  if (view === 'failed') return t('Zastavené chybou účtování', 'Stopped by an accounting error')
  return statusLabel(view, t)
}

export function stageWorker(status: ReceivableStatus, t: Translate): string {
  switch (status) {
    case 'SUBMITTED': return t('ověří operátor', 'operator verifies')
    case 'VERIFIED': return t('schválí kreditní riziko', 'credit risk approves')
    case 'APPROVED': return t('zaúčtuje operátor', 'operator books')
    case 'FUNDING_PENDING': case 'RECOURSE_PENDING': return t('běží samo', 'runs by itself')
    case 'FUNDED': return t('platí odběratel', 'the buyer pays')
    default: return t('hotovo', 'done')
  }
}

export function daysText(days: number, t: Translate): string {
  return t(`${days} ${days === 1 ? 'den' : days < 5 ? 'dny' : 'dní'}`, `${days} ${days === 1 ? 'day' : 'days'}`)
}

// Amounts are decimal strings with two places, so cents are exact whole numbers.
export const amountCents = (amount: string) => BigInt(amount.replace('.', ''))
export function lowerAmount(a: string, b: string): string { return amountCents(a) <= amountCents(b) ? a : b }
export function subtractAmount(a: string, b: string): string {
  const rest = String(amountCents(a) - amountCents(b)).padStart(3, '0')
  return `${rest.slice(0, -2)}.${rest.slice(-2)}`
}

/** Currency formatting preserves every digit of the positive CZK wire amount. */
export function formatFactoringMoney(amount: string, locale: string): string {
  const [whole, fraction] = amount.split('.')
  return new Intl.NumberFormat(locale, { style: 'currency', currency: 'CZK', minimumFractionDigits: 2, maximumFractionDigits: 2 })
    .formatToParts(BigInt(whole))
    .map(part => part.type === 'fraction' ? fraction : part.value)
    .join('')
}

/** Rounded hundredths of a percent, kept as an integer even far above 100%. */
function percentCents(numerator: bigint, denominator: bigint): bigint {
  if (denominator === BigInt(0)) return BigInt(0)
  return (numerator * BigInt(20_000) + denominator) / (denominator * BigInt(2))
}

/** A bounded visual bar ratio; numeric conversion happens only after clamping. */
export function amountRatio(numerator: bigint, denominator: bigint): number {
  return Number(percentCents(numerator > denominator ? denominator : numerator, denominator)) / 10_000
}

export function formatAmountPercentage(numerator: bigint, denominator: bigint, locale: string): string {
  const rounded = percentCents(numerator, denominator)
  const whole = rounded / BigInt(100)
  const fraction = String(rounded % BigInt(100)).padStart(2, '0').replace(/0+$/, '')
  const decimal = new Intl.NumberFormat(locale, { minimumFractionDigits: fraction.length, maximumFractionDigits: fraction.length })
    .formatToParts(whole)
    .map(part => part.type === 'fraction' ? fraction : part.value)
    .join('')
  return new Intl.NumberFormat(locale, { style: 'percent' }).formatToParts(0)
    .map(part => part.type === 'integer' ? decimal : part.value)
    .join('')
}

export function usageTone(used: bigint, limit: bigint): 'danger' | 'warning' | undefined {
  if (limit === BigInt(0)) return undefined
  if (used >= limit) return 'danger'
  if (used * BigInt(5) >= limit * BigInt(4)) return 'warning'
  return undefined
}

export function daysOverdue(receivable: Pick<Receivable, 'status' | 'dueDate'>, businessDate: string): number {
  if (receivable.status !== 'FUNDED') return 0
  return Math.max(0, Math.round((Date.parse(businessDate) - Date.parse(receivable.dueDate)) / 86_400_000))
}

export type StepState = 'done' | 'current' | 'failed' | 'waiting'
export type Step = { label: string; state: StepState }

/** The five steps of every invoice. A returned invoice ends differently, so its last step says so. */
export function steps(receivable: Receivable, accounting: Accounting | null, t: Translate): Step[] {
  const returned = receivable.status === 'RECOURSE_PENDING' || receivable.status === 'RECOURSED'
  const labels = [
    t('Přijetí', 'Intake'), t('Ověření', 'Verification'), t('Schválení', 'Approval'), t('Záloha', 'Advance'),
    returned ? t('Vrácení dodavateli', 'Return to the supplier') : t('Úhrada', 'Payment'),
  ]
  const finished: Record<ReceivableStatus, number> = {
    SUBMITTED: 1, VERIFIED: 2, APPROVED: 3, FUNDING_PENDING: 3, FUNDED: 4, RECOURSE_PENDING: 4, RECOURSED: 5, SETTLED: 5,
  }
  // A closed invoice with an unfinished booking still owes the supplier the rest of the reserve.
  const done = finished[receivable.status] - (accounting && finished[receivable.status] === labels.length ? 1 : 0)
  return labels.map((label, index) => ({
    label,
    state: index < done ? 'done' : index > done ? 'waiting' : accounting?.status === 'FAILED' ? 'failed' : 'current',
  }))
}

/** The operation that blocks the invoice: a failed one first, then one still running. */
export function blockingAccounting(operations: Accounting[]): Accounting | null {
  return operations.find(item => item.status === 'FAILED') ?? operations.find(item => item.status !== 'RECORDED') ?? null
}

export function accountingLabel(kind: Accounting['kind'], t: Translate): string {
  const labels: Record<Accounting['kind'], string> = {
    FUNDING: t('Záloha dodavateli', 'Advance to the supplier'),
    COLLECTION: t('Úhrada od odběratele', 'Payment from the buyer'),
    CREDIT_NOTE: t('Dobropis', 'Credit note'),
    RECOURSE: t('Vrácení faktury dodavateli', 'Return to the supplier'),
    RESERVE_RELEASE: t('Doplatek rezervy dodavateli', 'Reserve paid to the supplier'),
  }
  return labels[kind]
}

export function accountingState(status: Accounting['status'], t: Translate): { label: string; tone: Tone } {
  switch (status) {
    case 'RECORDED': return { label: t('Zaúčtováno', 'Booked'), tone: 'success' }
    case 'FAILED': return { label: t('Zastaveno chybou', 'Stopped by an error'), tone: 'danger' }
    case 'POSTED': return { label: t('V hlavní knize, dokončuje se', 'In the ledger, finishing'), tone: 'info' }
    default: return { label: t('Čeká na zaúčtování', 'Waiting to be booked'), tone: 'info' }
  }
}

export type Action = 'verify' | 'approve' | 'fund' | 'retry' | 'allocate'
export type NextStep = {
  title: string
  text: string
  tone: Tone
  /** Who does it, for a person who cannot. */
  who: string
  /** Present only when the signed-in person may do it. */
  action?: Action
  /** Why the signed-in person cannot, when the role alone would allow it. */
  blocked?: string
}

type Person = { actor: string | null; roles: string[] }

/** Free limits: not read yet, not readable, or known. They decide about money, so unknown is never shown as zero. */
export type Limits = Availability | 'loading' | 'failed'

/** One sentence about now, one person, one button. The service still decides every command. */
const lockedDateRefusal = /^LEDGER_REFUSED:409:(ACCOUNTING_DAY_CLOSED|ACCOUNTING_PERIOD_FROZEN|ACCOUNTING_YEAR_CLOSED)$/

export function nextStep(
  receivable: Receivable, accounting: Accounting | null, person: Person, t: Translate, limits?: Limits | null, accountingKnown = true,
): NextStep {
  const operator = t('operátor', 'an operator')
  const operate = hasPermission(person.roles, 'factoring:operate')
  if (!accountingKnown) return {
    tone: 'warning', who: operator, title: t('Stav účtování nelze ověřit', 'Booking state unavailable'),
    text: t('Před dalším krokem obnovte stav účtování.', 'Refresh the booking state before taking another action.'),
  }
  if (accounting?.status === 'FAILED') {
    if (!accounting.journalId && lockedDateRefusal.test(accounting.failure ?? '')) {
      return {
        tone: 'danger', who: t('účtárna', 'the accounting team'),
        title: t('Účtování vyžaduje zásah účtárny', 'The booking requires accounting intervention'),
        text: t(
          'Účetní datum zápisu je uzamčené. Opakování by použilo stejné datum. Účtárna musí nejprve ověřit účetní evidenci a určit bezpečný postup opravy. Do té doby nelze k faktuře přiřadit platbu ani dobropis.',
          'The entry has a locked accounting date. Retrying would use the same date. The accounting team must first check the accounting records and determine a safe correction. Until then the invoice accepts no payment or credit note.',
        ),
      }
    }
    return {
      tone: 'danger', who: operator, action: operate ? 'retry' : undefined,
      title: t('Účtování se zastavilo', 'Booking has stopped'),
      text: t(
        `Účtování „${accountingLabel(accounting.kind, t)}“ se nedokončilo. Zápis už může být v hlavní knize. Před opakováním ověřte hlavní knihu i transakční evidenci s účtárnou a odstraňte příčinu uvedenou níže. Opakování znovu požádá o zpracování stejné účetní operace. Do té doby nelze k faktuře přiřadit platbu ani dobropis.`,
        `${accountingLabel(accounting.kind, t)} did not finish. An entry may already exist in the ledger. Before retrying, check the ledger and customer transaction records with the accounting team and resolve the cause shown below. A retry requests processing of the same accounting operation. Until then the invoice accepts no payment or credit note.`,
      ),
    }
  }
  if (accounting) {
    return {
      tone: 'info', who: t('systém', 'the system'), title: t('Účtuje se, nic nedělejte', 'Booking in progress, nothing to do'),
      text: t(
        `${accountingLabel(accounting.kind, t)}: zápis do hlavní knihy právě probíhá. Obrazovka se sama obnoví.`,
        `${accountingLabel(accounting.kind, t)}: the ledger entry is being made. This screen refreshes by itself.`,
      ),
    }
  }
  const limitsUnknown = limits === 'loading' ? t('Načítám volné limity.', 'Loading the free limits.')
    : limits === 'failed' ? t(
      'Volné limity se nepodařilo zjistit, takže teď nelze rozhodnout. Buď služba neodpověděla, nebo je limit dodavatele či odběratele nižší než už vyplacené zálohy. Limity najdete na záložce Limity.',
      'The free limits could not be found out, so nothing can be decided now. Either the service did not answer, or the limit of the supplier or the buyer is lower than the advances already paid. See the Limits tab.',
    ) : undefined
  switch (receivable.status) {
    case 'SUBMITTED':
      return {
        tone: 'warning', who: operator, action: operate ? 'verify' : undefined, title: t('Ověřte fakturu', 'Verify the invoice'),
        text: t(
          'Zkontrolujte, že faktura existuje, dodání proběhlo a odběratel dluh uznává. Kdo fakturu ověří, nesmí ji pak schválit.',
          'Check that the invoice exists, the goods were delivered and the buyer accepts the debt. The person who verifies it may not approve it.',
        ),
      }
    case 'VERIFIED': {
      const allowed = hasPermission(person.roles, 'factoring:approve')
      const own = person.actor !== null && person.actor === receivable.verifiedBy
      return {
        tone: 'warning', who: t('kreditní riziko', 'credit risk'), action: allowed && !own && !limitsUnknown ? 'approve' : undefined,
        blocked: !allowed ? undefined : own ? t('Fakturu jste ověřili vy, schválit ji musí někdo jiný.', 'You verified this invoice, so somebody else must approve it.') : limitsUnknown,
        title: t('Rozhodněte o financování', 'Decide on the financing'),
        text: t(
          `Fakturu ověřil(a) ${receivable.verifiedBy ?? '—'}. Posuďte odběratele, splatnost a volné limity.`,
          `${receivable.verifiedBy ?? '—'} verified the invoice. Consider the buyer, the due date and the free limits.`,
        ),
      }
    }
    case 'APPROVED': {
      const short = limits && typeof limits === 'object' ? amountCents(limits.availableAdvance) < amountCents(limits.eligibleAdvance) : false
      return {
        tone: 'warning', who: operator, action: operate && !short && !limitsUnknown ? 'fund' : undefined,
        blocked: limitsUnknown && operate ? limitsUnknown : short ? t(
          'Volný limit dodavatele nebo odběratele na celou zálohu nestačí. Uvolní se, až odběratel zaplatí jinou fakturu, nebo po navýšení limitu.',
          'The free limit of the supplier or the buyer does not cover the whole advance. It frees up when the buyer pays another invoice, or when the limit is raised.',
        ) : undefined,
        title: t('Zaúčtujte zálohu', 'Book the advance'),
        text: t('Faktura je schválená. Zaúčtováním zálohy se z ní stane pohledávka banky.', 'The invoice is approved. Booking the advance makes it a claim of the bank.'),
      }
    }
    case 'FUNDED':
      return {
        tone: 'accent', who: operator, action: operate ? 'allocate' : undefined, title: t('Čeká se na platbu odběratele', 'Waiting for the buyer to pay'),
        text: t('Až platba dorazí, přiřaďte ji k faktuře. Po celé úhradě systém sám doplatí dodavateli zbytek rezervy.', 'When the payment arrives, match it to the invoice. Once it is fully paid, the system pays the rest of the reserve to the supplier by itself.'),
      }
    case 'RECOURSED':
      return { tone: 'neutral', who: '', title: t('Faktura je uzavřená', 'The invoice is closed'), text: t('Neuhrazená část se vrátila dodavateli.', 'The unpaid part went back to the supplier.') }
    case 'SETTLED':
      return { tone: 'success', who: '', title: t('Faktura je uzavřená', 'The invoice is closed'), text: t('Na faktuře už nic nezbývá k zaplacení, není co dělat.', 'Nothing is left to be paid on the invoice, nothing to do.') }
    default:
      return { tone: 'info', who: t('systém', 'the system'), title: t('Účtuje se, nic nedělejte', 'Booking in progress, nothing to do'), text: t('Zápis do hlavní knihy právě probíhá.', 'The ledger entry is being made.') }
  }
}

/** The short form of the next step for a list row. */
export function rowHint(row: ReceivableRow, t: Translate): string {
  if (row.accounting === undefined) return t('Stav účtování není dostupný', 'Booking state unavailable')
  if (row.accounting?.status === 'FAILED') return t('Ověřit účetní evidenci', 'Check the accounting records')
  if (row.accounting) return t('Účtuje se', 'Being booked')
  switch (row.receivable.status) {
    case 'SUBMITTED': return t('Ověřit', 'Verify')
    case 'VERIFIED': return t('Schválit', 'Approve')
    case 'APPROVED': return t('Zaúčtovat zálohu', 'Book the advance')
    case 'FUNDED': return t('Přiřadit platbu', 'Match a payment')
    default: return '—'
  }
}

/** "1 234,50" and "1234.5" both mean 1234.50. Null for anything that is not a positive amount. */
export function parseAmount(input: string): string | null {
  const match = /^(\d+)(?:[.,](\d{1,2}))?$/.exec(input.replace(/[\s\u00a0\u202f]/g, ''))
  if (!match) return null
  const whole = match[1].replace(/^0+(?=\d)/, '')
  if (whole.length > 17) return null
  const amount = `${whole}.${(match[2] ?? '').padEnd(2, '0')}`
  return amountCents(amount) > BigInt(0) ? amount : null
}

/** The service explains a refusal in English; a known one is said in the officer's words. */
export function refusalText(result: Extract<CommandResult<unknown>, { ok: false }>, t: Translate): string {
  if (result.kind === 'unverified') return t('Stav účtování se změnil nebo jej nelze ověřit. Žádný požadavek nebyl odeslán.', 'The booking state changed or could not be verified. No request was sent.')
  if (result.kind === 'forbidden') return t('Na tento krok nemáte oprávnění.', 'You are not allowed to do this step.')
  if (result.kind === 'signed_out') return t('Přihlášení vypršelo. Přihlaste se znovu a krok zopakujte.', 'Your sign-in has expired. Sign in again and repeat the step.')
  if (result.kind === 'unknown') {
    return t(
      'Výsledek neznáme, služba neodpověděla. Nejdřív zkontrolujte, jestli se krok neprovedl. Když ne, zopakujte ho tady na stejné obrazovce, neprovede se dvakrát.',
      'The outcome is unknown, the service did not answer. Check first whether the step was done. If not, repeat it here on the same screen, it will not run twice.',
    )
  }
  const known: [string, string][] = [
    ['Approver must differ', t('Fakturu nemůže schválit ten, kdo ji ověřil.', 'The person who verified the invoice cannot approve it.')],
    ['exceeds its limit', t('Limit dodavatele nebo odběratele je nižší než už vyplacené zálohy.', 'The limit of the supplier or the buyer is lower than the advances already paid.')],
    ['two decimal places', t('Částka může mít nejvýš dvě desetinná místa.', 'An amount has at most two decimal places.')],
    ['too large', t('Částka je příliš vysoká.', 'The amount is too large.')],
    ['headroom', t('Volný limit dodavatele nebo odběratele na zálohu nestačí.', 'The free limit of the supplier or the buyer does not cover the advance.')],
    ['Only a ', t('Faktura je už v jiném stavu. Někdo krok mezitím udělal.', 'The invoice is already in another state. Somebody did the step in the meantime.')],
    ['Only an ', t('Faktura je už v jiném stavu. Někdo krok mezitím udělal.', 'The invoice is already in another state. Somebody did the step in the meantime.')],
    ['not funded', t('Faktura ještě nemá potvrzenou zálohu, nebo už je uzavřená.', 'The advance has not been confirmed, or the invoice is already closed.')],
    ['not finished', t('Předchozí účtování této faktury ještě neskončilo.', 'The previous booking of this invoice has not finished.')],
    ['remaining reserve', t('Dobropis je vyšší než zbývající rezerva dodavatele.', 'The credit note is higher than the remaining reserve of the supplier.')],
    ['Duplicate seller', t('Tuto fakturu už v systému máme, podruhé ji financovat nelze.', 'This invoice is already in the system and cannot be financed twice.')],
    ['Duplicate external', t('Platba s tímto číslem už je zaznamenaná.', 'A payment with this number is already recorded.')],
    ['Allocation amount changed', t('Částka se mezitím změnila. Zavřete přiřazení, obnovte údaje a potvrďte znovu.', 'The amount has changed. Close the match, refresh the data and confirm again.')],
    ['no unallocated cash', t('Platba je už celá přiřazená.', 'The payment is already fully matched.')],
    ['debtor limit not found', t('Odběratel nemá nastavený limit.', 'The buyer has no limit.')],
  ]
  return known.find(([part]) => result.message?.includes(part))?.[1]
    ?? t(`Službě se požadavek nezdá správný: ${result.message ?? 'bez udání důvodu'}`, `The service refused the request: ${result.message ?? 'no reason given'}`)
}

/**
 * Why a booking stopped, in the officer's words, plus the code support needs. The service stores
 * `LEDGER_REFUSED:409:ACCOUNTING_DAY_CLOSED`; a cause we do not know is called unknown, not guessed.
 */
export function failureText(failure: string, t: Translate): { text: string; code: string } {
  const [, party, status, code] = /^(LEDGER|TRANSACTION|FACTORING)_REFUSED(?::(\d{3})(?::([A-Z0-9_]+))?)?/.exec(failure) ?? []
  const reasons: Record<string, string> = {
    ACCOUNTING_DAY_CLOSED: t('Účetní den tohoto zápisu je uzavřený. Obraťte se na účtárnu.', 'The accounting day of this entry is closed. Contact the accounting team.'),
    ACCOUNTING_PERIOD_FROZEN: t('Účetní období tohoto zápisu je uzamčené. Obraťte se na účtárnu.', 'The accounting period of this entry is frozen. Contact the accounting team.'),
    ACCOUNTING_YEAR_CLOSED: t('Účetní rok tohoto zápisu je uzavřený. Obraťte se na účtárnu.', 'The accounting year of this entry is closed. Contact the accounting team.'),
  }
  const where = party === 'LEDGER' ? t('Hlavní kniha odmítla pokus o zápis', 'The ledger refused a posting attempt')
    : party === 'TRANSACTION' ? t('Služba transakcí odmítla pokus o zápis. Transakce na účtu klienta už může existovat', 'The transaction service refused a recording attempt. A customer transaction may already exist')
      : party === 'FACTORING' ? t('Zápis neodpovídá současnému stavu faktury', 'The entry does not fit the current state of the invoice')
        : t('Příčinu neznáme', 'The cause is unknown')
  const cause = (lockedDateRefusal.test(failure) ? reasons[code ?? ''] : undefined) ?? (status === '401' || status === '403'
    ? t('Faktoring k tomu nemá oprávnění. Předejte to podpoře.', 'Factoring is not allowed to do it. Pass it on to support.')
    : t('Předejte to podpoře i s kódem níže.', 'Pass it on to support with the code below.'))
  return { text: `${where}. ${cause}`, code: failure }
}

export function eventLabel(type: string, t: Translate): string {
  const labels: Record<string, string> = {
    RECEIVABLE_SUBMITTED: t('Faktura přijata', 'Invoice received'),
    RECEIVABLE_VERIFY: t('Faktura ověřena', 'Invoice verified'),
    RECEIVABLE_APPROVE: t('Financování schváleno', 'Financing approved'),
    FUNDING_REQUESTED: t('Záloha předána k zaúčtování', 'Advance sent for booking'),
    RECEIVABLE_FUNDED: t('Záloha zaúčtována', 'Advance booked'),
    COLLECTION_REQUESTED: t('Platba přiřazena, účtuje se', 'Payment matched, being booked'),
    CASH_ALLOCATED: t('Platba zaúčtována', 'Payment booked'),
    CREDIT_NOTE_REQUESTED: t('Dobropis přijat, účtuje se', 'Credit note accepted, being booked'),
    RECEIVABLE_CREDIT_NOTE: t('Dobropis zaúčtován', 'Credit note booked'),
    RECOURSE_REQUESTED: t('Vrácení dodavateli předáno k zaúčtování', 'Return sent for booking'),
    RECEIVABLE_RECOURSE: t('Faktura vrácena dodavateli', 'Invoice returned to the supplier'),
    RESERVE_RELEASE_REQUESTED: t('Doplatek rezervy předán k zaúčtování', 'Reserve sent for booking'),
    RESERVE_RELEASED: t('Rezerva doplacena dodavateli', 'Reserve paid to the supplier'),
    ACCOUNTING_FAILED: t('Účtování se zastavilo', 'Booking stopped'),
    ACCOUNTING_RETRY_REQUESTED: t('Účtování zopakováno', 'Booking retried'),
  }
  return labels[type] ?? t('Jiná událost', 'Other event')
}

/** The technical `key=value` details hold two things worth reading: an amount and a failure reason. */
export function eventFacts(event: FactoringEvent): { amount: string | null; reason: string | null } {
  return {
    amount: /(?:^|,)(?:amount|advance|value)=(\d+\.\d{2})/.exec(event.details)?.[1] ?? null,
    reason: event.type === 'ACCOUNTING_FAILED' ? /reason=([\s\S]*)$/.exec(event.details)?.[1] ?? null : null,
  }
}

export const isSystemActor = (actor: string) => actor === 'accounting-worker'

export function bucketLabel(bucket: Aging[number]['bucket'], t: Translate): string {
  const labels: Record<Aging[number]['bucket'], string> = {
    CURRENT: t('Před splatností', 'Not due yet'), DAYS_1_30: t('1–30 dní po', '1–30 days over'),
    DAYS_31_60: t('31–60 dní po', '31–60 days over'), DAYS_61_90: t('61–90 dní po', '61–90 days over'),
    OVER_90: t('Více než 90 dní po', 'Over 90 days'),
  }
  return labels[bucket]
}

export const stageOf = (overview: Overview, status: ReceivableStatus) => overview.stages.find(item => item.status === status)
