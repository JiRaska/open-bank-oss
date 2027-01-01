# Data

## Datový postoj

`openbank-psd2-service` nevlastní **žádná byznysová data**. Účty a zůstatky čte na požádání z `account-service`, transakce z `transaction-service` a souhlasy z `consent-service`. Její databáze `openbank_psd2` (PostgreSQL, `dataClassification: confidential`) drží jen to, co potřebuje pro limit AIS přístupů a pro nalezení schválení souhlasu; Redis drží idempotency store.

## Schéma

```mermaid
erDiagram
  AIS_ACCESS {
    uuid id PK
    uuid consent_id
    varchar tpp_id
    varchar resource "accounts, balances:id, transactions:id"
    boolean psu_present
    timestamptz accessed_at "hodiny databáze"
  }
  AIS_TRANSACTION_PAGE {
    uuid cursor PK
    uuid consent_id
    varchar tpp_id
    uuid account_id
    date date_from
    date date_to
    varchar booking_status
    integer page_size
    integer next_offset
    timestamptz not_after
    timestamptz expires_at "15 minut"
  }
  CONSENT_AUTHORISATION {
    uuid id PK
    varchar tpp_id
    varchar party_id
    uuid consent_id
    uuid challenge_id
    timestamptz created_at
  }
```

- `ais_access`: jeden řádek na jeden AIS přístup. Bez přítomnosti klienta smí do libovolných 24 hodin spadnout nejvýš čtyři řádky pro jeden souhlas a jeden zdroj, s klientem nejvýš 100. Spočítání i zápis proběhnou v jedné transakci pod advisory zámkem, takže souběžné požadavky limit nepřekročí. Neúspěšné čtení svůj řádek smaže.
- `ais_transaction_page`: kde seznam transakcí pokračuje. Kurzor platí jednou a jen pro souhlas, TPP a účet, pro které vznikl. Expirace se nastaví při otevření seznamu a kopíruje se na další stránky. `not_after` drží mimo seznam položky, které přibyly později. Pokračování není nový přístup.
- `consent_authorisation`: jeden řádek za každou žádost třetí strany o schválení klientem, s výzvou založenou v `sca-service`. Do libovolných 24 hodin smí spadnout nejvýš tři řádky na souhlas a deset na dvojici TPP a klient; řádek se spočítá a zapíše v jedné transakci dřív, než je klient osloven, a smaže se jen tehdy, když se o schválení vůbec nepožádalo. Ztracená odpověď se počítá na dvojici TPP a klient, ne na souhlas, protože řádek pak žádný souhlas neuvádí. Samotné rozhodnutí zůstává v `sca-service`.
- `payment_initiation`: platba, o kterou požádala TPP, uložená neměnně dřív, než je klient požádán, se stavem a s id z platební služby. Jedinečná pro TPP, produkt a id požadavku. Do libovolných 24 hodin smí spadnout nejvýš deset plateb jedné TPP, které jeden plátce neschválil.
- `funds_check_window`: jeden řádek na souhlas pro 24 hodin od jeho prvního dotazu na prostředky: začátek, počet dotazů, počet odpovědí „ne“ na nižší částku než dřív a nejnižší odmítnutá částka. Kontrola i započtení proběhnou v jedné transakci pod advisory zámkem. Dotazy, odpovědi ani zůstatek se neukládají. Po uplynutí 24 hodin řádek smaže hodinová úloha. Kdo a kdy se ptal, je řádek v `ais_access` se zdrojem `funds`.
- `payment_event_outbox`: kroky těchto plateb na cestě do audit-service. Bez plátce, příjemce a částky.

## Migrace

Flyway, neměnné skripty jen dopředu. `V1` až `V4` vytvořily transakční outbox, který `V5` zase odstranila (#8510); `V6__ais_access_ledger.sql` vytváří obě tabulky AIS, `V7__ais_transaction_page_expiry_index.sql` index pro mazání prošlých kurzorů místo indexu podle souhlasu a `V8__consent_authorisation.sql` třetí tabulku a `V9__payment_initiation.sql` tabulky plateb s auditní stopou a outboxem. `V10__funds_check_window.sql` přidává limity dotazů na prostředky. Rollback je v hlavičce skriptu.

## Retence

- **Governance retenční politika:** 5 let (`retentionPolicy: 5 years`), odráží PSD2/AML důkazní horizont pro události, které tato fasáda emituje.
- **Žádosti o schválení** (`consent_authorisation`): rozhoduje jen posledních 24 hodin; starší řádky jsou doklad o tom, kdo koho žádal, a platí pro ně 5 let uvedených výše; maže je [úloha retence](./05-operations.md#úloha-retence), která je ve výchozím stavu vypnutá.
- **Limity dotazů na prostředky** (`funds_check_window`): po 24 hodinách, které pokrývají, je smaže hodinová úloha, částka se tedy uchovává nejdéle asi 25 hodin.
- **Řádky přístupů:** rozhoduje jen posledních 24 hodin; starší řádky jsou doklad o přístupu a platí pro ně 5 let uvedených výše; maže je [úloha retence](./05-operations.md#úloha-retence), která je ve výchozím stavu vypnutá. Prošlé kurzory se mažou po malých dávkách, kdykoli seznam transakcí pokračuje, pro všechny souhlasy.

## Zpracování PII

`payment_initiation` ukládá jméno a účet plátce, jméno a účet příjemce, částku a zprávu každé platby třetí strany: je to doklad o tom, co klient schválil. Ostatní PII jen prochází službou za letu při obsluze AIS čtení a PIS iniciací:

| Data za letu | Klasifikace | Zacházení |
|---|---|---|
| IBAN (plátce / příjemce) | PII (přímý identifikátor) | nikdy se neloguje |
| `creditorName`, adresa | PII | neloguje se na úrovni INFO |
| `Consent-ID`, `tppId` | identifikátory | logováno pro trasovatelnost |
| payloady účtů/zůstatků/transakcí | confidential | předávány, neukládají se |

## Poznámka ke GDPR

Žádosti subjektů údajů k účtům a souhlasům obsluhují **vlastnící** služby (`account-service`, `consent-service`, `party-service`). Příkaz k platbě třetí strany uložený zde se řídí pětiletou retencí počítanou od jeho posledního kroku; maže ho [úloha retence](./05-operations.md#úloha-retence), která je ve výchozím stavu vypnutá. Dokud úloha nemaže, zůstává iniciace plateb vypnutá. Mažou se jen příkazy v konečném stavu. Auditní stopa (`payment_initiation_audit`) zůstává: obsahuje identifikátory, ne jména, účty ani částky. Viz [06 — Compliance](./06-compliance.md).
