# Data

## Schéma

Dedikovaná PostgreSQL databáze `openbank_domestic_payments` (reaktivní PG klient + JDBC pro Flyway). Governance manifest ([`governance.yaml`](../../../../governance.yaml)) deklaruje logické jméno schématu `domestic_schema`, klasifikaci dat `confidential`, retenci `7 let`, lineage roli `both`.

```mermaid
erDiagram
  DOMESTIC_PAYMENTS ||--o{ DOMESTIC_PAYMENT_OUTBOX : "emituje (přes payment_id)"

  DOMESTIC_PAYMENTS {
    bigint id PK "BIGSERIAL"
    uuid payment_id UK "id agregátu"
    text idempotency_key UK
    text status "RECEIVED|VALIDATED|SENT_TO_CLEARING|SETTLED|REJECTED|RETURNED|CANCELLED"
    uuid debtor_account_id
    text debtor_account_number
    text debtor_bank_code
    text debtor_name
    text creditor_account_number
    text creditor_bank_code
    text creditor_name
    numeric amount "NUMERIC(20,6)"
    text currency "ISO 4217"
    text variable_symbol
    text specific_symbol
    text constant_symbol "CHECK ^[0-9]{1,4}$"
    text message_for_payee
    text priority "STANDARD|URGENT"
    text transfer_scope "OWN_ACCOUNTS|INTERNAL_CLIENT|TECHNICAL_ACCOUNT"
    text technical_account_code
    text statement_label
    text end_to_end_id
    text reject_reason
    text reject_detail
    text purpose_code "ČNB"
    text cnb_reporting_code "ČNB přeshraniční"
    text sca_reference "PSD2 RTS čl. 97"
    text actor_id
    text channel
    text ip_address
    boolean aml_screened
    timestamptz aml_screened_at
    date value_date
    timestamptz submitted_at
    timestamptz settled_at
    timestamptz created_at
    timestamptz updated_at
  }

  DOMESTIC_PAYMENT_OUTBOX {
    bigint id PK "BIGSERIAL"
    uuid event_id UK
    uuid aggregate_id "= payment_id"
    text event_type
    text payload "serializovaný JSON události"
    text status "PENDING|SENT|FAILED"
    integer attempt_count
    timestamptz sent_at
    text last_error
    timestamptz created_at
    timestamptz updated_at
  }
```

> Hibernate Reactive + Panache alokují id ze sekvence `<table>_seq` (allocationSize 50); sloupce `BIGSERIAL` vytvořily jen `<table>_id_seq`, proto `V5` přidává `domestic_payments_seq` a `domestic_payment_outbox_seq` (`INCREMENT BY 50`) — bez nich by každý INSERT za běhu selhal.

## Migrace

Flyway, immutable forward-only skripty (`migrate-at-start: true`):

| Skript | Co dělá |
|---|---|
| `V1__create_domestic_payments.sql` | tabulka `domestic_payments` + indexy (status, debtor_account_id, created_at) |
| `V2__compliance_fields.sql` | ČNB / české platební compliance sloupce (purpose_code, cnb_reporting_code, sca_reference, actor_id, channel, ip_address, aml_screened/_at, value_date) + CHECK na `constant_symbol` + parciální indexy |
| `V3__create_domestic_payment_outbox.sql` | tabulka `domestic_payment_outbox` + indexy (status+created_at, aggregate_id) |
| `V4__transfer_scope_and_technical_account_code.sql` | `transfer_scope` (NOT NULL default `INTERNAL_CLIENT`) + `technical_account_code` |
| `V5__hibernate_sequences.sql` | `domestic_payments_seq`, `domestic_payment_outbox_seq` (`INCREMENT BY 50`). **Rollback:** `DROP SEQUENCE domestic_payments_seq, domestic_payment_outbox_seq;` |
| `V27__domestic_payment_initiator.sql` | `initiated_by_account`, `initiator_person_id`: účet, který platbu vytvořil, a osoba za ním, z ověřeného tokenu; událost `PAYMENT_HELD` je nese jako `initiatedBy` a `initiatorPersonId`. Nullable, bez zpětného doplnění. **Rollback:** sloupce mohou zůstat, nebo je smaž až po návratu kódu |
| `V29__domestic_payment_admission_required.sql` | `admission_required`, `admitted_at`: zda platbu smí přijmout jen řetězec přijetí a kdy ji přijal (ADR-0374). Nullable, bez doplňování starých řádků. Návrat: vypnout řetězec, počkat, až žádná platba s `admission_required` není `RECEIVED` ani `HELD`, potom vrátit aplikaci; sloupce mohou zůstat |
| `V30__approval_maker_person.sql` | Ukládá identifikátor osoby navrhovatele do `domestic_operator_approvals.maker_person_id` pro kontrolu dvou různých lidí při opakování. Původní žádosti bez vazby na osobu zůstanou zablokované. Při návratu nejprve dokončete nebo nechte vypršet všechny čekající žádosti. Sloupec ponechte. |

> Nikdy nepřepisuj aplikovanou migraci (checksum mismatch → pád startu); `QUARKUS_FLYWAY_REPAIR_AT_START=true` použij jen jako dočasnou nápravu.

## Indexy

- `domestic_payments(payment_id)` UNIQUE — lookup podle id agregátu
- `domestic_payments(idempotency_key)` UNIQUE — deduplikace při založení
- `domestic_payments(status)` — výpis podle stavu
- `domestic_payments(debtor_account_id)` — výpis podle plátce
- `domestic_payments(created_at DESC)` — výpis nejnovějších první
- `domestic_payments(actor_id) WHERE actor_id IS NOT NULL` — parciální
- `domestic_payments(aml_screened) WHERE aml_screened = FALSE` — parciální, fronta screeningu
- `domestic_payments(cnb_reporting_code) WHERE cnb_reporting_code IS NOT NULL` — parciální, ČNB reporting
- `domestic_payment_outbox(status, created_at ASC)` — poll dispatcheru (PENDING nejstarší první)
- `domestic_payment_outbox(aggregate_id)` — trace událostí na platbu

## Retence

| Tabulka | Retence | Důvod |
|---|---|---|
| `domestic_payments` | 7 let (governance manifest) — pozn. AMLD-6 vyžaduje 10 let pro AML-relevantní záznamy; sladit v compliance review | bankovní právo, AML, audit |
| `domestic_payment_outbox` | krátkodobě po `SENT` (okno pro troubleshooting / replay) | transakční outbox je provozní, ne zdroj pravdy |

## PII pole (GDPR)

| Pole | Klasifikace | Poznámky |
|---|---|---|
| `debtor_name`, `creditor_name` | PII (přímý identifikátor) — zároveň screenované subjekty | screenováno proti sankčním seznamům; maskovat v logu |
| `debtor_account_number`, `creditor_account_number`, `*_bank_code` | PII (finanční identifikátor) | maskovat v logu |
| `ip_address` | PII (online identifikátor) | zachyceno pro fraud/audit (kontext kanálu) |
| `actor_id`, `sca_reference` | pseudonymizované reference | nezobrazovat v plaintextu |
| `amount`, `currency`, symboly, `purpose_code`, `cnb_reporting_code` | non-PII transakční data | — |

GDPR **právo na výmaz** se nevztahuje na zúčtované platební záznamy — AML record-keeping má přednost; viz [06 — Compliance](./06-compliance.md).

## Retence outboxu (řádky SENT)

`domestic_payment_outbox` je doručovací buffer, ne záznam. Řádky, které už dorazily do brokeru (`status = 'SENT'`), se mažou, jakmile je jejich `sent_at` starší než `openbank.outbox.retention.sent-days` (výchozí **7**), sdíleným jobem `OutboxSentRetentionJob` z libs-runtime (ADR-0329, ADR-0327 D8). Repozitář se zapojuje delegací `SentOutboxRetention` na `PanacheOutboxRetention`.

- Běží každou noc (`openbank.outbox.retention.cron`, výchozí `0 17 3 * * ?`) na každé replice; každé mazání je omezené (`batch-size` 5 000, nejvýš `max-batches` 200 za běh), takže dlouho nečištěná tabulka se vyprázdní během několika nocí.
- Řádků PENDING, FAILED, DISPATCHING a DEAD se nikdy nedotkne — DEAD řádky jsou DLQ na straně producenta.
- Replay události starší než okno jde z Kafka topicu nebo z audit-service, ne z této tabulky.
- Signály: `openbank_outbox_purged_total{service,status="SENT"}`, `openbank_outbox_purge_failed_total` a workflow liveness `outbox-sent-retention`.
- Vypnutí: `openbank.outbox.retention.enabled=false` (při startu zaloguje WARN). Nesnižujte `sent-days` pod potřebu kteréhokoli čtenáře SENT řádků.
