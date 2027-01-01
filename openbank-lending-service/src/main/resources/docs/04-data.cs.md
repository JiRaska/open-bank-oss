# Data

## Úložiště

- **Engine:** PostgreSQL 16, reaktivní Postgres klient + Hibernate Reactive (Panache).
- **Databáze:** `openbank_lending` (reaktivní URL `postgresql://…/openbank_lending`). Governance název schématu: `lending_schema` (`governance.yaml`).
- **Generování schématu:** `none` — schéma vlastní Flyway (`migrate-at-start: true`, `validate-on-migrate: false`).
- **Klasifikace dat:** confidential. Role v lineáži dat: both (producent + konzument).

## Tabulky

| Tabulka | Účel | Klíčové sloupce |
|---|---|---|
| `loan_application` | Origination — žádost ve čtyřoč toku | `id`, `party_id`, `requested_amount`+`currency`, `nominal_annual_rate`, `term_periods`, `method`, `status`, `proposed_by` (maker), `decided_by` (checker), `decision_reason`, `created_at`, `decided_at` |
| `loan` | Servicing — živý úvěr zaúčtovaný z načerpané žádosti | `id`, `application_id` → `loan_application`, `party_id`, `principal`+`currency`, `nominal_annual_rate`, `term_periods`, `method`, `status`, `disbursed_at`, `version` (optimistický zámek) |
| `installment` | Smluvní splátkový kalendář, jeden řádek na splátku | `id`, `loan_id` → `loan`, `number`, `due_date`, `currency`, `opening_balance`, `principal`, `interest`, `payment`, `closing_balance`, `paid`+`paid_at`, `interest_accrued`+`accrued_at`, `settled_principal`+`settled_interest` (V43; `paid` platí právě tehdy, když se obě rovnají předepsaným částkám); `UNIQUE(loan_id, number)` |
| `loan_repayment` | Jedna úhrada: záměr potvrzený před pohybem peněz, potom její doklad (V43). Trigger brání přepsání | `id`, `loan_id` → `loan`, `source` (`AMOUNT`/`INSTALLMENT`), `idempotency_key`, `amount`, `currency`, `allocation_order`, `debit_reference`, `debit_account_id`, `debit_attempts`, `debit_confirmed_at`, `next_recovery_at`, `synthetic`, `business_date`, `status` (`PENDING`/`COMPLETED`/`REFUSED`); `UNIQUE(loan_id, source, idempotency_key)`; nejvýše jedna `PENDING` na úvěr |
| `loan_repayment_allocation` | Rozdělení úhrady, jeden řádek na zápis do hlavní knihy (V43). Trigger brání přepsání | `repayment_id` → `loan_repayment`, `line_number`, `installment_id`, `installment_number`, `component`, `amount`, `posting_reference` |
| `lending_product_shadow_input` | Jedno rozhodnutí o úhradě pro stínové porovnání s produktovou IR (ADR-0352, V44). Úhrada ji nikdy nečte | `id`, `loan_id`, `repayment_id` → `loan_repayment` (null u odmítnutí), `source`, připnutá identita IR úvěru, `business_date`, `currency`, `amount`, `due_*` (před úhradou) a `paid_*` podle složek, `legacy_refused`, `status` (`PENDING`/`CLAIMED`/`DONE`), `attempts`, `claim_token` (kdo si řádek zabral, zapisuje jen dokud na něm je jeho token), `outcome`, `rule_id`, `diverged_components` |
| `lending_product_revision_ir` | Neměnná kopie podepsané produktové IR revize katalogu, uložená až po ověření podpisu (V44) | `revision_id` PK, `product_code`, `revision_number`, `ir_version`, `revision_hash`, `ir_json`, `key_id`, `algorithm`, `signature`, `ml_dsa_key_id`+`ml_dsa_signature` |
| `loan_ledger_void` | Označuje úvěr, jehož zpětně zaúčtované zápisy se právě ruší, aby nezačal jiný zápis (V43) | `loan_id` PK → `loan`, `void_request_id`, `started_at` |
| `loan_exit` | Jediné vypořádání nebo odstoupení úvěru: částky uložené před prvním zápisem, potom dokončení (V45). Trigger brání přepsání; dokud není dokončené, triggery odmítají i úhrady a změny úvěru a jeho splátek | `loan_id` PK → `loan`, `kind` (`SETTLEMENT`/`WITHDRAWAL`), `settlement_quote_id`, `currency`, `principal_amount`+`principal_reference`, `charge_amount`+`charge_reference`, `business_date`, `requested_by`, `requested_at`, `synthetic`, `next_recovery_at`, `completed_at` |
| `collateral` | Zajištění evidované k úvěru (kategorie AnaCredit) | `id`, `loan_id` → `loan`, `type`, `description`, `market_value`+`currency`, `haircut` (`[0,1]`), `valued_at` |
| `lending_outbox` | Transakční outbox (ADR-0003) | `id` (BIGSERIAL), `event_id` (unikát), `aggregate_id`, `event_type`, `payload`, `status`, `attempt_count`, `sent_at`, `last_error`, `created_at`, `updated_at` |
| `loan_provisioning` | Historie IFRS 9 stage/ECL, jeden řádek na úvěr a reportovací období (ADR-0028 Fáze 3) | `id`, `loan_id` → `loan`, `period` (`yyyy-MM`), `as_of`, `outstanding_balance`+`currency`, `days_past_due`, `bucket`, `stage`, `expected_credit_loss`, `created_at`; `UNIQUE(loan_id, period)` |
| `loan_allowance_release` | Opravná položka rozpuštěná, když úvěr opustil knihu, jeden řádek na úvěr (V46). Zapisuje ji trigger při vložení účetního příkazu do outboxu, takže se potvrdí společně; důvod odchodu je konečný stav úvěru | `provisioning_id` PK → `loan_provisioning`, `loan_id` UNIQUE → `loan`, `amount`+`currency`, `released_on` (účetní den), `recorded_at` |
| `loan_decline_review` | Zákazníkem vyžádané lidské přezkoumání zamítnutí enginem; nejvýše jedno na žádost (V32) | `id`, `application_id` (unikátní) → `loan_application`, `party_id`, `requested_at`, `engine_outcome`/`engine_reasons`/`policy_versions`/`engine_decided_at` (snímek), `status` (`REQUESTED`/`CONFIRMED`/`OVERTURNED`), `reviewed_by`, `reviewed_at`, `review_reason` (povinný po rozhodnutí), `successor_application_id` (jen při přehodnocení). `loan_application.predecessor_application_id` odkazuje z nástupce zpět |

### PostgreSQL enum typy (V1)

`amortization_method` (`ANNUITY`, `EQUAL_PRINCIPAL`, `BULLET`); `application_status` (`PROPOSED`, `APPROVED`, `REJECTED`, `DISBURSED`); `loan_status` (`ACTIVE`, `CLOSED`, `WRITTEN_OFF`); `collateral_type` (`REAL_ESTATE`, `VEHICLE`, `SECURITIES`, `CASH_DEPOSIT`, `GUARANTEE`, `OTHER`).

`loan_provisioning.bucket` / `.stage` jsou obyčejný `VARCHAR`, nikoli Postgres enum (jména enumů `DelinquencyBucket` / `Ifrs9Stage` z `openbank-libs-domain`) — konzistentní s tím, jak jsou tytéž libs enumy uloženy jinde, a nevyžaduje to migraci enum typu, pokud libs někdy přidá další stage.

### Reprezentace peněz

Peněžní částky jsou `NUMERIC(20,2)` se samostatnou `CHAR(3)` ISO-4217 `currency`; sazby `NUMERIC(10,6)`, haircut `NUMERIC(5,4)`. Úvěry jsou jednoměnové.

### Indexy

`idx_loan_application_party`, `idx_loan_application_status`, `idx_loan_party`, `idx_loan_status`, `idx_installment_loan`, parciální `idx_installment_due (due_date) WHERE paid = FALSE`, parciální `idx_installment_accruable (due_date) WHERE paid = FALSE AND interest_accrued = FALSE` (řídí akruální průchod), `idx_collateral_loan`, `idx_lending_outbox_status (status, created_at)`, `idx_lending_outbox_aggregate`, `idx_loan_provisioning_loan_period (loan_id, period DESC)` (řídí čtení předchozího období pro delta a idempotenční kontrolu).

## Flyway migrace

| Verze | Soubor | Co dělá |
|---|---|---|
| **V1** | `V1__init_lending.sql` | Enum typy; `loan_application`, `loan`, `installment`, `collateral`, `lending_outbox`; všechny indexy |
| **V2** | `V2__installment_interest_accrual.sql` | Přidá `installment.interest_accrued` + `accrued_at`; parciální `idx_installment_accruable` (servicing smyčka, ADR-0028 Fáze 2) |
| **V3** | `V3__hibernate_sequences.sql` | `CREATE SEQUENCE lending_outbox_seq INCREMENT BY 50` — Panache alokace id potřebuje `<table>_seq`; CREATE TABLE vytvořilo jen `<table>_id_seq` a generování je `none`. Rollback: `DROP SEQUENCE lending_outbox_seq;` |
| **V4** | `V4__loan_provisioning.sql` | Přidá `loan_provisioning` (historie IFRS 9 stage/ECL) + `idx_loan_provisioning_loan_period` (ADR-0028 Fáze 3). Rollback: `DROP TABLE loan_provisioning;` |
| **V29** | `V29__lending_outbox_id_sequence_alignment.sql` | Přesměruje default `lending_outbox.id` na `lending_outbox_seq` — nativní inserty (`loan.interest_accrued`) braly id z BIGSERIAL sekvence od 1 a kolidovaly s poolovanými id z Panache entity cesty (23505). Rollback: `ALTER TABLE lending_outbox ALTER COLUMN id SET DEFAULT nextval('lending_outbox_id_seq');` |
| **V32** | `V32__loan_decline_review.sql` | Přidá `loan_decline_review` (CHECK: rozhodnuto ⇒ posuzovatel + důvod ≥ 10 znaků; nástupce ⇔ `OVERTURNED`). Rollback: `DROP TABLE loan_decline_review;` — jen před prvním zapsaným přezkumem |
| **V34** | `V34__loan_application_predecessor.sql` | Přidá `loan_application.predecessor_application_id` (zpětný odkaz z nástupce přezkumu). Rollback: `ALTER TABLE loan_application DROP COLUMN predecessor_application_id;` |
| **V43** | `V43__loan_repayment_allocation.sql` | Rozdělení úhrad (ADR-0264 fáze D): `settled_principal`/`settled_interest` na `installment`, doplněné pro uhrazené řádky; `allocation_order` na `loan` a `catalog_allocation_order` na `loan_application`; `loan_repayment`, `loan_repayment_allocation` a `loan_ledger_void`; `first_requested_date` na `lending_accrual_progress`; `unapplied_credit_interest` na `settlement_quote`. Postup nasazení i návratu je v souboru: nový endpoint nepoužívat, dokud běží předchozí verze; při návratu schéma ponechat a nejdřív dokončit úhrady `PENDING` |
| **V44** | `V44__product_ir_shadow.sql` | Stín produktové IR (ADR-0352 fáze 3): identita podepsané IR na `loan_application` (`catalog_ir_*`) a `loan` (`product_ir_*`); `lending_product_shadow_input` a `lending_product_revision_ir`. Stavový sloupec je `SIGNED`, `NONE` (revize vydaná bez IR), `INCOMPLETE` (revize měla IR bez úplné podepsané identity) nebo null = neznámo, což zůstává všem dřívějším úvěrům. Postup návratu je v souboru: předchozí verze to celé ignoruje |
| **V45** | `V45__loan_exit_intent.sql` | Záměr vypořádání a odstoupení (#20399): `loan_exit` a triggery, které úvěr zmrazí, dokud je řádek otevřený. Postup nasazení a návratu je v souboru: nevypořádávejte ani neodstupujte, dokud běží předchozí verze, dřívější neúspěšné pokusy porovnejte s hlavní knihou a před návratem nejdřív dokončete otevřené řádky a schéma ponechte. Navíc úvěry ani neodepisujte a neměňte jejich splátkový kalendář a počkejte, až bude nová verze plně nasazená. |
| **V46** | `V46__loan_allowance_release.sql` | Rozpuštěné opravné položky (#9889): `loan_allowance_release`, trigger nad outboxem, doplnění z událostí o rozpuštění, které v outboxu zůstaly, a `idx_loan_provisioning_loan_as_of`. Rozpuštění se smazanou událostí se neobnoví; přehled pohybů takové úvěry spočítá. Postup návratu je v souboru |
| **V47** | `V47__loan_withdrawal_cash_collection.sql` | Inkaso při odstoupení: `loan_disbursement_receipt` (plněno z `loan.disbursed`) a účet a náhodná část reference strhnutí na `loan_exit`. Neodstupujte, dokud běží předchozí verze: uzavře úvěr bez strhnutí. |

**Pravidlo (CLAUDE.md):** nikdy needituj migraci po jejím nasazení do živé DB — přidej novou verzovanou migraci. `validate-on-migrate` je vypnuto; `QUARKUS_FLYWAY_REPAIR_AT_START` použij jen jako dočasné zotavovací opatření.

## PII & citlivá pole

| Pole | Klasifikace | Poznámky |
|---|---|---|
| `party_id` (všechny tabulky) | Pseudonymní identifikátor | UUID reference na `party-service`; jméno/kontakt zde nejsou uloženy |
| `requested_amount` / `principal` / `interest` / `market_value` | Confidential finanční | Ekonomika úvěru |
| `proposed_by` / `decided_by` | Identita operátora | JWT subjekt jednajícího bankovního pracovníka (maker/checker) — interní identifikátor zaměstnance |
| `decision_reason` | Confidential | Volný text; může nést odůvodnění úvěrového rozhodnutí |
| `lending_outbox.payload` | Confidential | JSON události obsahující `loanId`, `partyId`, částky |
| `loan_provisioning.*` | Confidential finanční | Historie IFRS 9 stage/ECL napájí AnaCredit/FINREP; žádné přímé PII, ale agregovaná znehodnocení na úrovni úvěru jsou citlivá z pohledu dohledu |
| částky v `lending_product_shadow_input` | Confidential finanční | Co bylo při jedné úhradě splatné a zaplacené. Mažou se hned, když se porovnání shoduje nebo je nelze nikdy provést, jinak po `fact-retention` (výchozí 30 dnů) |

V této službě se neukládá žádné jméno klienta, adresa, IBAN ani rodné číslo — pouze pseudonymní `party_id`.

## Retence

- **Politika:** 7 let (`governance.yaml: retentionPolicy`), v souladu s povinnostmi uchovávat úvěrové smlouvy / účetní záznamy. AML hold může toto u označených případů prodloužit.
- Uzavřené (`CLOSED`) a odepsané (`WRITTEN_OFF`) úvěry se uchovávají po zákonnou dobu, nikoli mažou; GDPR výmaz je překryt zákonnými povinnostmi uchovávání záznamů (viz [06 — Compliance](./06-compliance.md)).
- `lending_product_shadow_input` je důkaz o produktové IR, ne úvěrový záznam: dokončený řádek se smaže 180 dnů po svém výsledku (`openbank.lending.product-shadow.evidence-retention`, nikdy méně než 90), po omezených dávkách. Nedokončený řádek se nemaže nikdy; jeho částky se po `fact-retention` smažou i tak. Samotná úhrada zůstává v `loan_repayment`.
- `evidenceExported: false` — služba ještě není zapojena do centrální evidence-export pipeline.
