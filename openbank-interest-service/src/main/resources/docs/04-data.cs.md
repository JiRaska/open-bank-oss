# Data

## Schéma

Služba vlastní dedikovanou PostgreSQL databázi `openbank_interest`. Migrace vytváří tabulky ve výchozím schématu (DDL nemá explicitní prefix schématu).

> Pozn. k pojmenování: per-service governance manifest (`governance.yaml`) deklaruje vlastněné schéma jako `interest_schema` a závislé schéma `accounts_schema` pro účely lineage; skutečné Flyway DDL používá výchozí schéma databáze `openbank_interest`. `governance.yaml` berte jako lineage/katalogovou deklaraci a níže uvedené migrace jako fyzickou pravdu.

```mermaid
erDiagram
  INTEREST_RATE_CONFIGS ||--o{ INTEREST_ACCRUALS : "config_id"
  INTEREST_CAPITALIZATIONS ||--o| WITHHOLDING_TAX : "capitalization_id"
  WITHHOLDING_REMITTANCE ||--o{ WITHHOLDING_TAX : "remittance_id (po REMITTED)"

  INTEREST_RATE_CONFIGS {
    uuid id PK
    varchar product_id
    enum rate_type "FIXED|VARIABLE|TIERED"
    numeric annual_rate "10,6"
    numeric min_balance "20,4"
    numeric max_balance "20,4 nullable"
    enum day_count "ACT_365|ACT_360|ACT_ACT|30_360"
    date effective_from
    date effective_to
    boolean active
  }

  INTEREST_ACCRUALS {
    uuid id PK
    uuid account_id
    varchar product_id
    uuid config_id FK
    date accrual_date
    numeric balance "20,4"
    numeric daily_rate "14,10"
    numeric accrued_amount "20,6"
    char currency "3"
    enum status "ACCRUING|CAPITALIZED|REVERSED|SUSPENDED"
    timestamptz capitalized_at
  }

  INTEREST_CAPITALIZATIONS {
    uuid id PK
    uuid account_id
    varchar product_id
    date period_from
    date period_to
    numeric total_accrued "20,6"
    numeric capitalized_amount "20,4"
    numeric gross_amount "20,4"
    numeric tax_amount "20,4"
    numeric net_amount "20,4"
    char currency "3"
    uuid ledger_entry_id "nullable"
  }

  WITHHOLDING_TAX {
    uuid id PK
    uuid capitalization_id FK
    uuid account_id
    varchar party_ref "nullable — fast-follow"
    date period_from
    date period_to
    numeric taxable_base "20,4"
    numeric rate "6,4"
    numeric tax_amount "20,4"
    char currency "3 (CZK)"
    enum treatment "WITHHELD|NOT_WITHHELD|EXEMPT|DEFERRED_FX"
    varchar exempt_code
    enum status "RECORDED|REMITTED|RECONCILED|REVERSED"
    uuid remittance_id FK "nullable do REMITTED"
  }

  WITHHOLDING_REMITTANCE {
    uuid id PK
    int period_year
    int period_month
    varchar authority "CZ-FU"
    char currency "3 (CZK)"
    numeric total_tax_amount "20,4"
    int item_count
    date due_date
    enum status "PENDING|SETTLED"
  }

  INTEREST_OUTBOX {
    bigserial id PK
    uuid event_id UK
    uuid aggregate_id
    varchar event_type
    text payload
    varchar status
    int attempt_count
    timestamptz sent_at
    text last_error
  }
```

## Migrace

Flyway, neměnné historické skripty, forward-only (`migrate-at-start: true`):

| Skript | Co dělá | Poznámka k rollbacku |
|---|---|---|
| `V1__init_interest.sql` | Enumy (`interest_rate_type`, `accrual_status`, `day_count`), tabulky `interest_rate_configs`, `interest_accruals` (unique `(account_id, accrual_date, product_id)`), `interest_capitalizations`, indexy | drop tabulek + enumů |
| `V2__create_interest_outbox.sql` | Tabulka `interest_outbox` + indexy status/aggregate (transakční outbox) | drop tabulky |
| `V3__withholding_tax.sql` | ADR-0033: enumy `withholding_treatment` / `withholding_tax_status`; přidá `gross/tax/net_amount` ke kapitalizacím (backfill net = gross = předchozí částka, tax = 0); tabulka `withholding_tax` | rollback poznámka přímo ve skriptu (drop tabulky, drop sloupců, drop typů) |
| `V4__withholding_remittance.sql` | ADR-0038: enum `withholding_remittance_status`; tabulka `withholding_remittance` (unique `(period_year, period_month, authority)`); přidá `withholding_tax.remittance_id` FK | reverzibilní — drop sloupce / tabulky / typu; stavy lze resetovat `REMITTED → RECORDED` |
| `V5__hibernate_sequences.sql` | Vytvoří `interest_outbox_seq INCREMENT BY 50` (alokace id Hibernate Reactive PanacheEntity; `generation: none`) | `DROP SEQUENCE interest_outbox_seq` |

## Indexy

- `interest_accruals(account_id)`, `(accrual_date)`, `(status)` — dotazy účet/období/stav.
- `interest_capitalizations(account_id)` — historie kapitalizací.
- `interest_rate_configs(product_id)` — vyhledání aktivní sazby.
- `withholding_tax(account_id)`, `(capitalization_id)`, `(status)`, `(remittance_id)` — sestavení odvodu a lineage.
- `interest_outbox(status, created_at ASC)`, `(aggregate_id)` — poll dispatcheru + pořadí.

## Retence

Deklarovaná retenční politika služby: **5 let** (`governance.yaml: retentionPolicy`).

| Tabulka | Retence | Důvod |
|---|---|---|
| `interest_rate_configs` | drženo (logická deaktivace přes `active=false`) | audit, reprodukovatelnost minulých accrualů |
| `interest_accruals` | drženo dle politiky | rekonstrukce připsaného úroku |
| `interest_capitalizations` | drženo dle politiky | důkaz o daňovém základu; vazba na ledger kredit |
| `withholding_tax` | drženo dle politiky | **daňový důkaz** — záznam povinnosti srážky u zdroje |
| `withholding_remittance` | drženo dle politiky | daňový důkaz — měsíční *Vyúčtování daně vybírané srážkou* |
| `interest_outbox` | krátkodobé po SENT | troubleshooting / replay |

> Retence daňových důkazů je ohraničena lhůtami daňové správy (daňový řád); 5letá politika služby je deklarovaný základ. Před go-live ověřte proti firemnímu plánu uchovávání daňových záznamů (TBD — není zakódováno ve službě).

## PII / citlivá pole

`interest-service` neukládá **žádné přímé identifikátory fyzické osoby** (žádné jméno, rodné číslo, IBAN). Nejbližší vazby jsou pseudonymní:

| Pole | Klasifikace | Poznámky |
|---|---|---|
| `account_id` | pseudonymní reference | FK-by-value na account-service; žádný DB FK |
| `withholding_tax.party_ref` | pseudonymní reference (daňový subjekt) | ve v1 nullable, dokud nepřijde resoluce účet→party |
| částky / sazby | finanční data (důvěrná) | nejsou osobní identifikátory, ale obchodně citlivé |

Datová klasifikace: `internal` (`governance.yaml: dataClassification`). Záznamy srážky jsou daňová data o identifikovatelném příjemci, jakmile je `party_ref` vyplněn, takže spadají pod zpracování dle GDPR pro zákonnou daňovou povinnost — viz [06 — Compliance](./06-compliance.md).

## Lineage

- **Upstream (deklarováno):** `accounts_schema` (kontext účet → party; `balance` použitý v accrualu je dodán v požadavku, nečte se z DB FK).
- **Downstream (deklarováno):** `account-service` (relace `api`, „accrues").
- **Lineage událostí:** outbox → Kafka → daňový/reporting konzument, ledger-service, audit-service.

## Retence outboxu (řádky SENT)

`interest_outbox` je doručovací buffer, ne záznam. Řádky, které už dorazily do brokeru (`status = 'SENT'`), se mažou, jakmile je jejich `sent_at` starší než `openbank.outbox.retention.sent-days` (výchozí **7**), sdíleným jobem `OutboxSentRetentionJob` z libs-runtime (ADR-0329, ADR-0327 D8). Repozitář se zapojuje delegací `SentOutboxRetention` na `PanacheOutboxRetention`.

- Běží každou noc (`openbank.outbox.retention.cron`, výchozí `0 17 3 * * ?`) na každé replice; každé mazání je omezené (`batch-size` 5 000, nejvýš `max-batches` 200 za běh), takže dlouho nečištěná tabulka se vyprázdní během několika nocí.
- Řádků PENDING, FAILED, DISPATCHING a DEAD se nikdy nedotkne — DEAD řádky jsou DLQ na straně producenta.
- Replay události starší než okno jde z Kafka topicu nebo z audit-service, ne z této tabulky.
- Signály: `openbank_outbox_purged_total{service,status="SENT"}`, `openbank_outbox_purge_failed_total` a workflow liveness `outbox-sent-retention`.
- Vypnutí: `openbank.outbox.retention.enabled=false` (při startu zaloguje WARN). Nesnižujte `sent-days` pod potřebu kteréhokoli čtenáře SENT řádků.

## Potvrzení účetního zápisu kapitalizace

Nenulová kapitalizace ukládá skutečné UUID potvrzeného účetního zápisu do existujícího pole `ledgerEntryId`, ve stejné lokální transakci jako kapitalizaci, srážku, outbox událost a změnu stavu naběhlých úroků. REST adaptér přijme potvrzení jen se stavem `POSTED` a identitou transakce odpovídající deterministickému požadavku kapitalizace. Původní obchodní idempotentní klíč zůstává zachován; získání potvrzení nevytváří druhý zápis. Nulová kapitalizace žádný zápis nemá a odkaz zůstává prázdný. Adaptér bez potvrzení ponechá odkaz výslovně neznámý.

Odkaz dokládá potvrzenou odpověď na zaúčtování, nikoli úplnost historie účtu ani ověřené ekonomické zařazení libovolného původu zápisů. Historické prázdné odkazy se nedoplňují podle popisu nebo odhadnutého ID. Platí dosavadní pravidla retence a výmazu zdroje; odkaz nezavádí novou retenční lhůtu.

## Stínové porovnání s produktovým IR (ADR-0352, fáze 3)

Migrace V21 přidává dvě tabulky. Nic na cestě účtování je nečte ani do nich nezapisuje. `interest_product_shadow_input` je fronta stínového porovnání. Má jeden řádek na každý potvrzený řádek `interest_accruals` nebo `interest_capitalizations` (`source_kind`, `source_id`, dohromady unikátní). Komparátor řádky zařazuje až po potvrzení původní transakce, takže `InterestService` sám nic nového nezapisuje. Řádek skončí ve stavu `DONE` s výsledkem: `AGREED`, `DIVERGED`, `RULE_UNMAPPED`, `NO_PIN`, `NO_IR`, `VERIFICATION_DISABLED`, `VERIFICATION_FAILED`, `IR_EVALUATION_FAILED`, `SOURCE_MISSING`, `CLAIM_EXHAUSTED` nebo důvod opakování s příponou `_EXHAUSTED`. Pokud k porovnání došlo, řádek uchová i `rule_id` z IR a obě částky (`legacy_amount`, `ir_amount`, scale 6), takže rozdíl lze přečíst bez opakovaného běhu. `interest_product_revision_ir` je neměnná lokální kopie produktového IR připnuté revize a jeho podpisu z publikační cesty. Zapisuje se jednou za revizi a chrání ji trigger; zaznamená se i revize bez IR. Rollback odstraní obě tabulky a funkci triggeru. Předchozí release je nečte ani do nich nezapisuje.
