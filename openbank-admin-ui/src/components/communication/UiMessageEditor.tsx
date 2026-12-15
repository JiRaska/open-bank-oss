// SPDX-License-Identifier: Apache-2.0
'use client'

import { useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { bi, type Bilingual } from '@/lib/i18n/bilingual'

/** Reviewed app keys, in the same order as UiMessages.keys and AppCopy.KEYS. */
export const UI_MESSAGE_KEYS = [
  ["status.loading", bi("Načítání přehledu", "Loading overview")],
  ["status.unavailable", bi("Výpadek služby", "Service unavailable")],
  ["err.loadAccounts", bi("Nelze načíst zůstatky", "Balances unavailable")],
  ["err.staleAccounts", bi("Neaktuální zůstatky", "Stale balances")],
  ["err.session", bi("Vypršelé přihlášení", "Session expired")],
  ["prod.loading", bi("Načítání produktů", "Loading products")],
  ["prod.unavailable", bi("Produkty nedostupné", "Products unavailable")],
  ["prod.retry", bi("Tlačítko opakování", "Retry button")],
  ["send.processing", bi("Zpracování platby", "Processing payment")],
  ["send.accepted.sub", bi("Čekání na dokončení platby", "Awaiting payment completion")],
  ["aml.err.failed", bi("Uložení se nepovedlo. Zkuste to znovu.", "Saving did not work. Please try again.")],
  ["aml.err.invalid", bi("Banka údaje nepřijala. Zkontrolujte je prosím.", "The bank did not accept the details. Please check them.")],
  ["aml.loading", bi("Načítáme…", "Loading…")],
  ["app.sessionExpired", bi("Vaše přihlášení vypršelo. Přihlaste se prosím znovu.", "Your session has expired. Please sign in again.")],
  ["bot.failAuth", bi("Přihlášení vypršelo, tak jsem se nedostal k tvým datům. Přihlas se prosím znovu.", "Your session expired, so I couldn't reach your data. Please sign in again.")],
  ["bot.failNet", bi("Nepodařilo se mi spojit se serverem. Zkontroluj připojení.", "I couldn't reach the server. Check your connection.")],
  ["bot.failOff", bi("Asistent je teď nedostupný. Zkus to prosím za chvíli.", "The assistant is unavailable right now. Try again in a moment.")],
  ["cards.dead.expired", bi("Kartě vypršela platnost.", "This card has expired.")],
  ["cards.empty.cta", bi("Vydat kartu", "Issue a card")],
  ["cards.empty.title", bi("Zatím tu žádná karta není", "No card here yet")],
  ["cards.err.generic", bi("Nepovedlo se to. Zkus to prosím znovu.", "That didn't work. Please try again.")],
  ["cards.err.network", bi("Tuto kartovou síť účet nepodporuje.", "This account doesn't support that card network.")],
  ["cards.err.notFound", bi("Kartu se nepodařilo najít.", "We couldn't find that card.")],
  ["cards.err.productDisabled", bi("K tomuto účtu karty nepatří.", "This account doesn't come with cards.")],
  ["cards.err.quota", bi("Vyčerpal jsi počet karet pro tento účet.", "You've used up the cards for this account.")],
  ["cards.err.reveal", bi("Údaje se nepodařilo načíst.", "We couldn't load the details.")],
  ["cards.err.reveal.network", bi("Nepodařilo se spojit se serverem. Zkus to prosím znovu.", "Couldn't reach the server. Please try again.")],
  ["cards.err.reveal.notLive", bi("Karta je zablokovaná nebo zrušená, údaje už neukazujeme.", "This card is blocked or closed, so we no longer show its details.")],
  ["cards.err.reveal.notStored", bi("Tahle karta vznikla dřív, než jsme začali čísla ukládat, takže je nemáme z čeho ", "This card was issued before we started storing numbers, so there is nothing to ")],
  ["cards.err.reveal.physical", bi("U fyzické karty najdeš číslo přímo na kartě.", "A physical card's number is printed on the card itself.")],
  ["cards.err.sca", bi("Ověření se nepovedlo. Zkus to prosím znovu.", "Verification failed. Please try again.")],
  ["cards.err.scaRejected", bi("Ověření jsi odmítl.", "You declined the verification.")],
  ["cards.state.blocked", bi("zablokováno", "blocked")],
  ["cards.state.cancelled", bi("zrušeno", "closed")],
  ["cards.state.expired", bi("vypršelo", "expired")],
  ["cards.state.pending", bi("čeká na aktivaci", "not active yet")],
  ["cardtx.pending", bi("Zatím jen blokace — konečná částka se ještě může změnit (spropitné, čerpací stanice, hotely).", "Still a hold — the final amount can change (tips, fuel pumps, hotels).")],
  ["cardtx.status.booked", bi("Zaúčtováno", "Booked")],
  ["cardtx.status.pending", bi("Blokace", "Hold")],
  ["cardtx.status.rejected", bi("Zamítnuto", "Rejected")],
  ["cmp.submitFailed", bi("Nepodařilo se odeslat. ", "Couldn't submit. ")],
  ["deleg.activity.empty", bi("Zatím žádná aktivita.", "No activity yet.")],
  ["deleg.empty.byMe", bi("Zatím nikomu nic nesdílíte.", "You are not sharing anything yet.")],
  ["deleg.empty.byMe.hint", bi("Můžete dát někomu blízkému náhled do účtu, aniž byste mu dali své přihlášení.", "You can give someone close a view of an account without giving them your sign-in.")],
  ["deleg.empty.withMe", bi("Nikdo s vámi zatím nic nesdílí.", "Nobody is sharing anything with you yet.")],
  ["deleg.err.ELIGIBILITY", bi("Druhá strana zatím nesplňuje podmínky pro sdílení.", "The other person does not meet the conditions for sharing yet.")],
  ["deleg.err.NETWORK", bi("Nedaří se spojit s bankou.", "Connection to the bank is unavailable right now.")],
  ["deleg.err.NOT_ALLOWED", bi("Tuhle akci teď provést nelze.", "That action is not possible right now.")],
  ["deleg.err.SCA", bi("Ověření se nepodařilo dokončit. Zkuste to prosím znovu.", "The approval could not be completed. Please try again.")],
  ["deleg.err.SERVER", bi("Něco se nepovedlo. Zkuste to prosím znovu.", "Something went wrong. Please try again.")],
  ["deleg.err.UNAUTHORIZED", bi("Přihlaste se prosím znovu.", "Please sign in again.")],
  ["deleg.err.detail", bi("Technický detail", "Technical detail")],
  ["deleg.err.load", bi("Sdílení se nepodařilo načíst.", "Sharing could not be loaded.")],
  ["deleg.st.DECLINED", bi("Odmítnuto", "Declined")],
  ["deleg.st.EXPIRED", bi("Platnost vypršela", "Expired")],
  ["docs.empty", bi("Zatím tu nic není.", "Nothing here yet.")],
  ["docs.loadFailed", bi("Dokumenty se nepodařilo načíst — zkus to znovu.", "Couldn't load your documents — try again.")],
  ["docs.loading", bi("Načítám dokument…", "Loading document…")],
  ["docsign.error", bi("Podpis se nezdařil. Zkus to prosím znovu.", "Signing failed. Please try again.")],
  ["docsign.loading", bi("Připravuji dokument…", "Preparing document…")],
  ["err.addCurrency", bi("Měnu se nepodařilo přidat — zkus to znovu.", "Couldn't add that currency — try again.")],
  ["err.exchange", bi("Směnu se nepodařilo provést — zkus to znovu.", "The exchange didn't go through — try again.")],
  ["err.loadApprovals", bi("Čekající schválení se nepodařilo načíst", "Couldn't load pending approvals")],
  ["err.loadApprovalsBody", bi("Zkontroluj připojení a zkus to znovu.", "Check your connection and try again.")],
  ["err.loadCards", bi("Karty se nepodařilo načíst — zkus to znovu.", "Couldn't load cards — try again.")],
  ["err.loadConsents", bi("Přístupy se nepodařilo načíst", "Couldn't load third-party access")],
  ["err.loadDisputes", bi("Reklamace se nepodařilo načíst", "Couldn't load disputes")],
  ["err.loadFees", bi("Poplatky se nepodařilo načíst", "Couldn't load fees")],
  ["err.loadFeesBody", bi("Zkontroluj připojení a zkus to znovu.", "Check your connection and try again.")],
  ["err.loadInbox", bi("Zprávy se nepodařilo načíst", "Couldn't load messages")],
  ["err.loadInboxBody", bi("Zkontroluj připojení a zkus to znovu.", "Check your connection and try again.")],
  ["err.loadLoans", bi("Půjčky se nepodařilo načíst", "Couldn't load loans")],
  ["err.loadLoansBody", bi("Zkontroluj připojení a zkus to znovu.", "Check your connection and try again.")],
  ["err.loadRecall", bi("Platby se nepodařilo načíst", "Couldn't load payments")],
  ["err.loadRecallBody", bi("Zkontroluj připojení a zkus to znovu.", "Check your connection and try again.")],
  ["err.loadSchedule", bi("Kalendář se nepodařilo načíst — zkus to znovu.", "Couldn't load the schedule — try again.")],
  ["err.loadSdd", bi("Inkasa se nepodařilo načíst — zkus to znovu.", "Couldn't load direct debits — try again.")],
  ["err.loadStanding", bi("Trvalé příkazy se nepodařilo načíst — zkontroluj připojení.", "Couldn't load standing orders — check your connection.")],
  ["err.moveUnsupported", bi("Převod mezi různými účty a měnami zároveň neumíme — směň měnu na jednom účtu, pak převeď.", "We can't move between two accounts and change currency at once — ")],
  ["fb.failed", bi("Nepodařilo se odeslat. ", "Couldn't send. ")],
  ["fx.empty", bi("Žádné kurzy k zobrazení", "No rates to show")],
  ["fx.emptyHint", bi("Kurzovní lístek se právě připravuje.", "The rate sheet is being prepared.")],
  ["fx.error", bi("Kurzy se nepodařilo načíst", "Couldn't load rates")],
  ["fx.history.empty", bi("Žádná historická data", "No historical data")],
  ["fx.history.error", bi("Historii se nepodařilo načíst", "Couldn't load history")],
  ["fx.trend.empty", bi("Pro tento pár zatím není dost historických fixingů.", "There are not enough historical fixings for this pair yet.")],
  ["fx.trend.error", bi("Historický trend teď nelze načíst.", "Historical trend is unavailable right now.")],
  ["fx.trend.loading", bi("Načítám tříměsíční trend…", "Loading the three-month trend…")],
  ["gdpr.submitFailed", bi("Nepodařilo se odeslat. ", "Couldn't submit. ")],
  ["health.failed", bi("Přehled se teď nepodařilo načíst.", "We could not load this just now.")],
  ["home.acctLoadFailed", bi("Účty se nepodařilo načíst. Registrace nebyla dokončena.", "Couldn't load your accounts. Registration wasn't completed.")],
  ["home.txEmpty", bi("Zatím žádné pohyby", "No activity yet")],
  ["home.txEmptyHint", bi("Tvoje platby se zobrazí tady.", "Your payments will show up here.")],
  ["loan.empty", bi("Žádné půjčky", "No loans")],
  ["loan.emptyBody", bi("Aktuálně nemáte žádné aktivní půjčky.", "You have no active loans.")],
  ["loanApply.failed", bi("Žádost se nepodařilo odeslat: ", "Could not submit the application: ")],
  ["loanApply.status", bi("Stav: ", "Status: ")],
  ["msig.detail.expiredNote", bi("Lhůta vypršela. Nic se neprovedlo — pokud je to pořád potřeba, zadej to znovu.", "The time ran out. Nothing was carried out — enter it again if it's still needed.")],
  ["msig.detail.rejected", bi("zamítl(a)", "rejected")],
  ["msig.empty.done", bi("Zatím nic hotového", "Nothing finished yet")],
  ["msig.empty.doneBody", bi("Podepsané, zamítnuté a vypršelé položky zůstanou tady.", "Signed, rejected and expired items stay here.")],
  ["msig.empty.toSign", bi("Nic nečeká na tvůj podpis", "Nothing is waiting for your signature")],
  ["msig.empty.waiting", bi("Nic nečeká na ostatní", "Nothing is waiting on others")],
  ["msig.empty.waitingBody", bi("Platby, které zadáš a které potřebují další podpis, uvidíš tady.", "Payments you enter that need another signature show up here.")],
  ["msig.err.conflict", bi("Mezitím se to změnilo — načetl jsem aktuální stav.", "This changed in the meantime — I've loaded the current state.")],
  ["msig.err.enroll", bi("Tenhle telefon není připravený k podpisu. Zkus to za chvíli znovu.", "This phone isn't ready to sign yet. Try again in a moment.")],
  ["msig.err.forbidden", bi("Za tuhle firmu teď podepisovat nemůžeš", "You can't sign for this company right now")],
  ["msig.err.forbiddenBody", bi("Podle rejstříku tu nemáš aktivní oprávnění. Kdyby to nesedělo, ozvi se nám.", "The register shows no active authority for you here. If that's wrong, get in touch.")],
  ["msig.err.forbiddenSign", bi("Tuhle položku podepisovat nemůžeš.", "You can't sign this item.")],
  ["msig.err.load", bi("Seznam se nepodařilo načíst", "Couldn't load the list")],
  ["msig.err.loadBody", bi("Zkontroluj připojení a zkus to znovu. Nic se mezitím neodeslalo.", "Check your connection and try again. Nothing was sent in the meantime.")],
  ["msig.err.notFound", bi("Tahle položka už neexistuje, nebo patří jiné firmě.", "This item no longer exists, or it belongs to another company.")],
  ["msig.err.scaDeclined", bi("Ověření jsi zrušil(a). Nic se nepodepsalo.", "You cancelled the check. Nothing was signed.")],
  ["msig.err.sign", bi("Podpis se nepodařil", "Signing didn't work")],
  ["msig.expired", bi("vypršelo", "expired")],
  ["msig.payees.empty", bi("Zatím žádné důvěryhodné účty", "No trusted accounts yet")],
  ["msig.payees.err.conflict", bi("Tenhle účet už mezi důvěryhodnými je, nebo na podpis čeká.", "This account is already trusted, or waiting for signatures.")],
  ["msig.payees.err.iban", bi("Tohle IBAN nesedí — zkontroluj číslice.", "That IBAN doesn't check out — look at the digits.")],
  ["msig.payees.err.name", bi("Doplň název, ať ostatní vědí, komu podepisují.", "Add a name so the others know who they're signing for.")],
  ["msig.payees.err.save", bi("Nepodařilo se to odeslat. Nic se nezměnilo.", "Couldn't send it. Nothing changed.")],
  ["msig.payees.pendingAdd", bi("Čeká na podpis", "Waiting for signatures")],
  ["msig.payees.pendingRemove", bi("Odebrání čeká na podpis", "Removal waiting for signatures")],
  ["msig.policy.err.conflict", bi("Jedna změna pravidel už čeká na podpis. Nejdřív ji dokončete, nebo zamítněte.", "A rules change is already waiting for signatures. Finish or reject it first.")],
  ["msig.policy.err.invalid", bi("Tahle pravidla nedávají smysl — zkontroluj pásma a počty podpisů.", "These rules don't add up — check the bands and signature counts.")],
  ["msig.policy.err.threshold", bi("Zadej hranici větší než nula.", "Enter a threshold above zero.")],
  ["msig.policy.pending", bi("Změna čeká na podpis", "A change is waiting for signatures")],
  ["msig.policy.pendingOpen", bi("Zobrazit", "Show")],
  ["msig.status.APPROVED", bi("Podepsáno", "Signed")],
  ["msig.status.AWAITING_INITIATOR", bi("Nedokončeno — potvrď", "Unfinished — confirm")],
  ["msig.status.EXPIRED", bi("Vypršelo — nic se neodeslalo", "Expired — nothing was sent")],
  ["msig.status.PENDING", bi("Čeká na podpis", "Waiting for signatures")],
  ["msig.status.REJECTED", bi("Zamítnuto", "Rejected")],
  ["msig.status.RELEASED", bi("Podepsáno a odesláno", "Signed and sent")],
  ["msig.status.RELEASE_FAILED", bi("Podepsáno, ale banka platbu neprovedla", "Signed, but the bank didn't carry it out")],
  ["msig.status.UNKNOWN", bi("Stav neznámý", "Status unknown")],
  ["pay.accepted", bi("Příkaz přijat ke zpracování", "Order accepted for processing")],
  ["pay.noOwnTarget", bi("Nemáte jiný účet, na který převést.", "You have no other account to transfer to.")],
  ["pay.processing", bi("Zpracovávám…", "Processing…")],
  ["pay.scheduled", bi("Naplánováno", "Scheduled")],
  ["pay.standingFail", bi("Trvalý příkaz se nepodařilo založit — nastavte jej v Platbách.", "Could not create the standing order — set it up in Payments.")],
  ["pay.unknown.title", bi("Výsledek platby zatím neznám.", "I can’t confirm the payment yet.")],
  ["prod.empty", bi("Teď pro tebe nemáme žádný produkt k založení.", "There is nothing for you to open right now.")],
  ["rcl.empty", bi("Žádné okamžité platby", "No instant payments")],
  ["rcl.emptyBody", bi("Odeslané okamžité platby se objeví tady.", "Your sent instant payments appear here.")],
  ["rcl.failed", bi("Odvolání se nepodařilo odeslat — zkus to prosím hned znovu.", "We couldn't send the recall — please try again right away.")],
  ["sdd.empty", bi("Zatím žádná inkasa. Nové povolíte tlačítkem výše.", "No direct debits yet. Authorise one above.")],
  ["sdd.statusActive", bi("Aktivní", "Active")],
  ["sdd.statusCancelled", bi("Zrušeno", "Cancelled")],
  ["sdd.statusExpired", bi("Vypršelo", "Expired")],
  ["sdd.statusPending", bi("Čeká na potvrzení", "Pending")],
  ["sdd.statusSuspended", bi("Pozastaveno", "Suspended")],
  ["send.accepted", bi("Příkaz přijat ke zpracování", "Order accepted for processing")],
  ["send.error", bi("Platba se nezdařila", "Payment failed")],
  ["send.profileChanged", bi("Změnili jste profil. Zkontrolujte platbu a potvrďte ji znovu.", "Your profile changed. Review and confirm the payment again.")],
  ["send.rejected", bi("Schválení bylo zamítnuto", "Approval was declined")],
  ["so.cancelFailed", bi("Zrušení příkazu se nepodařilo — zkuste to prosím znovu.", "Cancelling the order failed — please try again.")],
  ["so.err.create", bi("Příkaz se nepodařilo uložit — zkus to znovu.", "We couldn't save the order — try again.")],
  ["so.err.profileChanged", bi("Změnili jste profil. Zkontrolujte příkaz a potvrďte ho znovu.", "Your profile changed. Review and confirm the order again.")],
  ["status.unknown", bi("Aktuální stav neznáme", "Current status is unknown")],
  ["stmt.empty", bi("Zatím žádné uzavřené výpisy", "No closed statements yet")],
  ["stmt.emptyHint", bi("Výpis vznikne po uzavření účetního období.", "A statement is minted when an accounting period closes.")],
  ["stmt.error", bi("Výpisy se nepodařilo načíst", "Couldn't load statements")],
  ["tx.pending", bi("čeká na zaúčtování", "awaiting settlement")],
  ["tx.rejected", bi("zamítnuto", "rejected")],
  ["txs.empty", bi("Zatím žádné transakce.", "No transactions yet.")],
  ["txs.loadingMore", bi("Načítám starší…", "Loading older…")],
 ] as const

function groupOf(key: string): string {
  if (/^(app\.session|bot\.failAuth|status|err\.session)/.test(key)) return 'session'
  if (/^(home|prod|err\.(loadAccounts|staleAccounts|addCurrency))/.test(key)) return 'accounts'
  if (/^(send|pay|so|rcl|err\.(exchange|move|loadStanding|loadSchedule|loadRecall))/.test(key)) return 'payments'
  if (/^(cards|cardtx|err\.loadCards)/.test(key)) return 'cards'
  if (/^(loan|sdd|deleg|err\.(loadLoans|loadSdd))/.test(key)) return 'sharing'
  if (/^(fx|msig|err\.loadApprovals)/.test(key)) return 'approvals'
  return 'other'
}

const GROUP_LABELS: Record<string, Bilingual> = {
  session: bi('Přihlášení a stav aplikace', 'Sign in and app status'),
  accounts: bi('Účty a produkty', 'Accounts and products'),
  payments: bi('Platby a převody', 'Payments and transfers'),
  cards: bi('Karty', 'Cards'),
  sharing: bi('Úvěry, inkasa a sdílení', 'Loans, direct debits and sharing'),
  approvals: bi('Kurzy a schvalování', 'Rates and approvals'),
  other: bi('Další zprávy', 'Other messages'),
}

export function UiMessageEditor({ value, onChange, disabled }: {
  value: Record<string, string>
  onChange: (value: Record<string, string>) => void
  disabled: boolean
}) {
  const { t } = useLanguage()
  const [locale, setLocale] = useState('cs')
  const [query, setQuery] = useState('')
  const [selectedGroup, setSelectedGroup] = useState('session')
  const visible = UI_MESSAGE_KEYS.filter(([key, text]) =>
    `${key} ${text.cs} ${text.en}`.toLocaleLowerCase().includes(query.toLocaleLowerCase()))
  const groups = [...new Set(visible.map(([key]) => groupOf(key)))].filter(group => query || group === selectedGroup)
  return <fieldset disabled={disabled} style={{ border: '1px solid var(--border)', borderRadius: 8, padding: 16 }}>
    <legend>{t('Hlášky lva a lvice v aplikaci', 'Lion and lioness app messages')}</legend>
    <p style={{ color: 'var(--text-secondary)', fontSize: 13 }}>
      {t('Krátce, srozumitelně a empaticky. Při výpadku se omluvíme; při čekání na platbu aktivně hledáme výsledek. Prázdné pole použije výchozí text aplikace. Změny projdou schválením.',
        'Keep it short, clear and empathetic. Apologise during outages; actively check pending payments. Empty fields use the bundled app text. Changes require approval.')}
    </p>
    <label>{t('Jazyk hlášek', 'Message language')}
      <select className="input" value={locale} onChange={e => setLocale(e.target.value)}>
        <option value="cs">{t('Čeština', 'Czech')}</option><option value="en">{t('Angličtina', 'English')}</option>
      </select>
    </label>
    <label style={{ display: 'block', marginTop: 12 }}>
      {t('Hledat hlášku', 'Search messages')}
      <input className="input" type="search" value={query} onChange={e => setQuery(e.target.value)} />
    </label>
    {!query && <nav aria-label={t('Skupiny hlášek', 'Message groups')} style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginTop: 12 }}>
      {Object.entries(GROUP_LABELS).map(([group, labels]) => <button key={group} type="button"
        className={group === selectedGroup ? 'btn btn-primary' : 'btn btn-secondary'}
        aria-pressed={group === selectedGroup} onClick={() => setSelectedGroup(group)}>{t(labels.cs, labels.en)}</button>)}
    </nav>}
    {groups.map(group => <section key={group}>
      <h3 style={{ marginTop: 20 }}>{t(GROUP_LABELS[group].cs, GROUP_LABELS[group].en)}</h3>
      {visible.filter(([key]) => groupOf(key) === group).map(([key, text]) => {
        const fullKey = `${locale}.${key}`
        return <label key={fullKey} style={{ display: 'block', marginTop: 12, fontSize: 13 }}>
          {t(text.cs, text.en)} <small style={{ color: 'var(--text-muted)' }}>({key})</small>
          <textarea className="input" rows={2} maxLength={240} value={value[fullKey] ?? ''}
            placeholder={t('Výchozí text aplikace', 'Bundled app text')}
            onChange={e => {
              const next = { ...value }
              if (e.target.value.trim()) next[fullKey] = e.target.value
              else delete next[fullKey]
              onChange(next)
            }} />
          <small style={{ color: 'var(--text-muted)' }}>{(value[fullKey] ?? '').length}/240</small>
          {value[fullKey] && <p aria-label={t('Náhled hlášky', 'Message preview')} style={{ color: 'var(--text-primary)' }}>{value[fullKey]}</p>}
        </label>
      })}
    </section>)}
  </fieldset>
}
