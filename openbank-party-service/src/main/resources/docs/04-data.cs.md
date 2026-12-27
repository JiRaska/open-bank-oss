# Data

## Úložiště

Dedikovaná PostgreSQL databáze `openbank_parties` (reaktivní PostgreSQL klient + JDBC pro Flyway). Generování schématu Hibernate ORM je **vypnuté** (`generation: none`) — schéma vlastní Flyway a spouští `migrate-at-start`.

```mermaid
erDiagram
  PARTIES ||--o{ PARTY_DOCUMENTS : "má více"
  PARTIES ||--o{ PARTY_OUTBOX : "emituje (přes party_id = aggregate_id)"

  PARTIES {
    bigint id PK "BIGSERIAL"
    uuid party_id UK "doménová identita"
    varchar party_type "INDIVIDUAL|SOLE_TRADER|COMPANY|TRUST"
    varchar status "PENDING_KYC|ACTIVE|SUSPENDED|CLOSED"
    varchar legal_name
    varchar trading_name
    varchar date_of_birth
    varchar nationality "ISO-3"
    varchar tax_id
    varchar registration_number
    varchar email UK
    varchar phone
    varchar address_line1
    varchar address_line2
    varchar address_city
    varchar address_postal_code
    char address_country_code
    varchar kyc_status "NOT_STARTED|IN_PROGRESS|APPROVED|REJECTED|EXPIRED"
    varchar aml_status "NOT_SCREENED|CLEARED|BLOCKED"
    boolean pep_flag
    varchar risk_rating "LOW|MEDIUM|HIGH"
    varchar fatca_status
    varchar crs_status
    timestamptz gdpr_consent_at
    timestamptz data_retention_until
    timestamptz next_review_due
    timestamptz deleted_at
    timestamptz created_at
    timestamptz updated_at
  }

  PARTY_DOCUMENTS {
    bigint id PK
    uuid document_id UK
    uuid party_id FK "REFERENCES parties(party_id)"
    varchar document_type
    varchar document_number
    char issuing_country
    varchar expiry_date
    timestamptz verified_at
    timestamptz created_at
  }

  PARTY_OUTBOX {
    bigint id PK
    uuid event_id UK
    uuid aggregate_id "= party_id"
    varchar event_type
    text payload "JSON"
    varchar status "PENDING|SENT|FAILED-styl"
    integer attempt_count
    timestamptz sent_at
    text last_error
    timestamptz created_at
    timestamptz updated_at
  }
```

## Migrace

Flyway, neměnné forward-only skripty (`db/migration/`):

| Skript | Co dělá |
|---|---|
| `V1__create_parties.sql` | tabulky `parties` + `party_documents`, základní indexy (email, status, party_id FK), schema granty |
| `V2__compliance_fields.sql` | AML/GDPR/CNB sloupce: PEP příznak & kategorie, metadata sanctions kontroly, GDPR souhlas, marketingový souhlas, data-retention-until, onboarding kanál/agent, rizikové hodnocení + termíny revizí, FATCA/CRS status, soft-delete (`deleted_at`/`deletion_reason`) na obou tabulkách; indexy PEP/risk/review/sanctions/deleted; COMMENTy sloupců citující regulaci |
| `V3__create_party_outbox.sql` | tabulka `party_outbox` + indexy `(status, created_at)` a `(aggregate_id)` |
| `V4__gdpr_erasure_index.sql` | indexy na `status` a `updated_at` (podpora erasure sweep) |
| `V5__hibernate_sequences.sql` | Hibernate `*_SEQ` sekvence (INCREMENT BY 50) — nahrazeno |
| `V6__fix_hibernate_sequences.sql` | dropne uvozovkované uppercase sekvence, znovu vytvoří lowercase `*_seq` |
| `V7__party_name_search_trgm.sql` | rozšíření `pg_trgm` + GIN trigramové indexy na `lower(legal_name)` a `lower(trading_name)` (ADR-0055 omezené vyhledávání podle jména) |
| `V8__party_aml_status.sql` | přidá `aml_status` (default `NOT_SCREENED`) — druhý klíč aktivační brány |

> Dle projektového pravidla: **nikdy nepřepisuj migraci, která už byla aplikována na živou DB** (checksum mismatch → selhání startu). V5→V6 je příklad opravy-dopředu místo editace V5.

## Indexy

- `parties(email)` — UNIQUE + sekundární `idx_parties_email` (kontrola duplicit, lookup)
- `parties(status)` — list-by-status / funnel
- `parties(updated_at)` — erasure / review sweepy
- `idx_parties_legal_name_trgm`, `idx_parties_trading_name_trgm` — GIN trigram, vyhledávání podle jména
- `idx_parties_pep` (partial WHERE pep_flag), `idx_parties_risk`, `idx_parties_review` (partial), `idx_parties_sanctions`, `idx_parties_deleted` (partial) — AML/compliance dotazy
- `party_documents(party_id)` — výpis dokumentů
- `party_outbox(status, created_at)` — poll dispatcheru; `party_outbox(aggregate_id)` — lookup eventů per party

## PII pole (GDPR)

| Pole | Klasifikace |
|---|---|
| `legal_name`, `trading_name` | PII (přímý identifikátor) |
| `email`, `phone` | PII (kontakt) |
| `address_*` | PII (lokace) |
| `date_of_birth`, `nationality`, `tax_id`, `registration_number` | PII (identita) |
| `party_id` | pseudonymní identifikátor |
| `pep_flag`, `risk_rating`, `fatca_status`, `crs_status` | zvláštní compliance metadata |

Klasifikace dat služby je **restricted** (`governance.yaml`). `tax_id` může obsahovat **rodné číslo** a je uložené čitelně, dokud neskončí zavedení šifrování; viz `06-compliance.md`, Minimalizace dat.

| Sloupec (V32) | Obsah |
|---|---|
| `tax_id_ciphertext` | obálka Transit, při šifrování svázaná s id party |
| `tax_id_blind_index`, `tax_id_index_key_version` | klíčovaný HMAC normalizované hodnoty pro přesné hledání |
| `tax_id_verified_at` | kdy se šifrovaný text otevřel a shodoval se s `tax_id` |

## Výmaz (GDPR čl. 17)

`PartyRepositoryImpl.anonymize(id)` v transakci:
- `legal_name = "ANONYMIZED"`
- `email = "erased-<random-uuid>@erased.invalid"` (zachová splnitelnost UNIQUE omezení, nekorelovatelné)
- `phone, phone_hash, trading_name, date_of_birth, nationality, tax_id*, rc_*, registration_number, legal_form, registration_country, address_*` → null
- `consent_marketing_updated_at, onboarding_agent_id` → null; `consent_marketing`, `discoverable` a `marketing_consent` → false
- `status = CLOSED`, `updated_at = now()`

Řádek potom **není anonymní**. Zůstává v něm id a `kyc_status, aml_status, risk_rating, risk_rated_at, last_review_at, next_review_due, sanctions_*, pep_*, fatca_status, crs_status, consent_gdpr, consent_captured_at, gdpr_consent_*`,
protože pro ně není rozhodnuta doba uchování, a výmaz ho hlásí jako `RETAINED_PENDING_DECISION`. Úplný seznam po sloupcích je
`columns` v `openbank-libs/governance/erasure-handling.yaml`; `PartyErasureIT` ho porovnává s tabulkou.

Výmaz neodstraní přihlašovací účet u poskytovatele identity. Vazba na něj, `keycloak_sub`, zůstává, dokud se účet
neodstraní, protože to může být jediný způsob, jak ho najít.

Stejná transakce smaže nahrané soubory, uložené příjemce a projekci marketingového souhlasu, zapíše, které služby
musí odpovědět, a vloží `PARTY_ERASED` do outboxu. Výmaz se odmítne, dokud má party otevřený účet, otevřený úvěr,
nedokončenou žádost o chráněný účet nebo právní blokaci.

`party_documents`, `party_aml_profiles`, `party_mandates`, `party_statutory_representation_rules` a
`mcp_native_passkey_age_exception_audit` **zůstávají**, protože pro ně není rozhodnuta doba uchování. Výmaz je
hlásí jako `RETAINED_PENDING_DECISION`.

| Tabulka | Obsah |
|---|---|
| `party_erasure_holds` | Právní blokace s kódem důvodu a číslem případu |
| `party_erasure_requests` | Poslední výmaz party a služby, které musí odpovědět |
| `party_erasure_outcomes` | Všechny odpovědi každé služby, jedna za každý výmaz: datové sady, akce a počty, bez osobních údajů |

### Jak číst výsledek výmazu

U každé nové žádosti party-service uloží seznam služeb, které mají odpovědět. Započítá vlastní hlášení a čeká
na odpovědi níže uvedených služeb na tématu `openbank.party.erasure-outcomes`. Ve výsledku volání
`GET /api/v1/parties/{id}/erasure` znamená `allExpectedAnswered`, že dorazily všechny očekávané odpovědi.
Služba může v odpovědi uvést i záznamy, které ponechala. Služby v `notCovered` se do počtu nezapočítávají.

| Služba | Co její odpověď znamená |
|---|---|
| `openbank-consent-service` | Uchovává souhlas a vazby na účty pět let od skončení souhlasu. O době uchování IP adres, údajů o prohlížeči a zákazů kontaktování se zatím nerozhodlo. |
| `openbank-campaign-service` | Ukončí aktivní kampaně dané osoby a smaže čekající úlohy, které by ji mohly znovu zařadit. Historii kontaktů uchovává do rozhodnutí o době uchování. |
| `openbank-loyalty-service` | Nahradí identifikátor osoby v evidenci bodů a přidělených výhod. Záznamy zůstanou uložené. |
| `openbank-referral-service` | Anonymizuje údaje vymazané osoby v obou rolích. Údaje druhého účastníka doporučení zůstanou zachované. |
| `openbank-document-service` | Dokumenty s dokončeným podpisem uchovává deset let. U ostatních dokumentů a průběhu podpisu hlásí, že se o době uchování ještě nerozhodlo. |
| `openbank-pension-service` | Penzijní záznamy uchovává do rozhodnutí o době uchování. Shoda se zaměstnavatelem sama o sobě nezahrnuje smlouvu zaměstnance. |
| `openbank-lending-service` | Úvěry a žádosti, ze kterých vznikly, uchovává sedm let po uzavření nebo odpisu. U ostatních žádostí a přezkumů zamítnutí se o době uchování ještě nerozhodlo. |
| `openbank-dispute-service` | Reklamace plateb, důkazy, časové osy a související stížnosti uchovává do vyřešení rozporu v dobách uchování. |

## Retence

| Data | Retence | Důvod |
|---|---|---|
| `parties` (aktivní vztah) | trvale | systém záznamů |
| `parties` (uzavřené/vymazané) | dle AML retence (`data_retention_until`; `governance.yaml` deklaruje 10 let; GDPR `retention-days=2555` ≈ 7 let konfigurováno) | AMLD record-keeping přebíjí GDPR výmaz faktu vztahu |
| `party_documents` | s party (podpora soft-delete přes `deleted_at`) | KYC důkaz |
| `party_outbox` | do SENT + okno pro troubleshooting | replay / audit |

> Hodnoty 10 let (`governance.yaml`) vs 2555 dní (`openbank.gdpr.retention-days`) jsou dva různé knoby — deklarovaná politika vs default konfigurační property. Narovnat před go-live (TBD).
