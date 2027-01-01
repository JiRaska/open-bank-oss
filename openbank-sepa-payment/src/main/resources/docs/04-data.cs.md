# Data

## Schéma

Vyhrazená PostgreSQL databáze `openbank_sepa_payments` (reactive PG client + Flyway). Deklarované vlastněné schéma služby je `sepa_schema` (`governance.yaml`); migrace vytvářejí tabulky a sekvence pro Hibernate Reactive.

```mermaid
erDiagram
  SEPA_PAYMENTS ||--o{ SEPA_PAYMENT_OUTBOX : "emituje (dle aggregate_id)"

  SEPA_PAYMENTS {
    bigint id PK "BIGSERIAL"
    uuid payment_id UK
    varchar idempotency_key UK
    varchar payment_type "SCT|SCT_INST"
    varchar status "RECEIVED|HELD|VALIDATED|PROCESSING|COMPLETED|REJECTED|RETURNED|CANCELLED"
    uuid debtor_account_id
    varchar debtor_iban
    varchar debtor_name
    varchar creditor_iban
    varchar creditor_name
    varchar creditor_bic
    numeric amount "NUMERIC(20,6)"
    varchar currency "ISO 4217"
    varchar remittance_info
    varchar end_to_end_id
    varchar reject_reason
    text reject_detail
    timestamptz submitted_at
    timestamptz completed_at
    timestamptz created_at
    timestamptz updated_at
    varchar purpose_code "V2: ISO 20022"
    varchar charge_bearer "V2: DEBT|CRED|SHAR|SLEV (def SLEV)"
    varchar instructed_agent_bic "V2"
    varchar category_purpose "V2"
    text regulatory_reporting "V2"
    varchar actor_id "V2"
    varchar channel "V2: def API"
    varchar ip_address "V2"
    varchar sca_reference "V2: PSD2 RTS čl.97"
    uuid consent_id "V2: TPP consent"
    boolean aml_screened "V2"
    timestamptz aml_screened_at "V2"
    date value_date "V2"
    timestamptz scheme_dispatched_at "V17: zapsáno před voláním schématu"
    varchar scheme_verdict "V17: ACCEPTED|REJECTED"
    varchar scheme_reason_code "V17"
    boolean scheme_dispatch_tracked "V17: null = možná odesláno"
    varchar initiated_by_account "V20: účet, který platbu vytvořil"
    varchar initiator_person_id "V20: osoba, které účet patří"
    timestamptz held_at "V21: začátek zadržení"
  }

  SEPA_PAYMENT_OUTBOX {
    bigint id PK "BIGSERIAL"
    uuid event_id UK
    uuid aggregate_id
    varchar event_type
    text payload
    varchar status "PENDING|SENT|FAILED"
    integer attempt_count
    timestamptz sent_at
    text last_error
    timestamptz created_at
    timestamptz updated_at
  }
```

## Migrace

Flyway, neměnné historické skripty, forward-only (`migrate-at-start: true`):

| Skript | Co dělá | Rollback |
|---|---|---|
| `V1__create_sepa_payments.sql` | Tabulka `sepa_payments` + indexy na status, debtor_account_id, created_at | `DROP TABLE sepa_payments` |
| `V2__compliance_fields.sql` | Sloupce PSD2 RTS + SEPA CT Rulebook (purpose_code, charge_bearer, sca_reference, consent_id, aml_screened…), `chk_sepa_charge_bearer`, partial indexy | `ALTER TABLE … DROP COLUMN …` |
| `V3__create_sepa_payment_outbox.sql` | Tabulka `sepa_payment_outbox` (transakční outbox) + indexy | `DROP TABLE sepa_payment_outbox` |
| `V4__hibernate_sequences.sql` | `sepa_payments_seq`, `sepa_payment_outbox_seq` (INCREMENT BY 50) — vyžadováno Hibernate Reactive + Panache (generování schématu `none`) | `DROP SEQUENCE sepa_payments_seq, sepa_payment_outbox_seq` |
| `V17__sepa_scheme_dispatch_marker.sql`, `V18__validate_sepa_scheme_dispatch_checks.sql`, `V19__index_sepa_scheme_dispatch.sql` | Značka odeslání do schématu (#19423): `scheme_dispatched_at`, `scheme_verdict`, `scheme_reason_code`, `scheme_dispatch_tracked`, dva CHECK a částečný index | Při rollbacku aplikace sloupce ponechat; nejdřív vyřešit čekající platby (viz hlavička V17) |
| `V20__sepa_payment_initiator.sql` | `initiated_by_account`, `initiator_person_id`: účet, který platbu vytvořil, a osoba, které patří, z ověřeného tokenu (ADR-0374). Trigger brání změně. Null, když tvůrce není uložený; API platby je nevrací | Vrátit aplikaci; sloupce i trigger mohou zůstat |
| `V21__sepa_payment_held_at.sql` | `held_at`: kdy byla platba zadržena před odesláním (ADR-0374). Zatím ho nic nezapisuje | Nejdřív ověřit, že žádná platba není `HELD`, potom vrátit aplikaci; sloupec může zůstat |
| `V22__sepa_payment_held_index.sql` | Částečný index zadržených plateb. Sestavení projde celou tabulku: čtení pokračuje, zápisy čekají na jeho konec | `DROP INDEX idx_sepa_payments_held;` |

> V4 opravuje runtime defekt: BIGSERIAL vytvoří jen `<table>_id_seq`, ale Hibernate alokuje id ze `<table>_seq`. Hlídáno CI gate `hibernate-sequence-guard`. Nikdy nepřepisuj již aplikovanou migraci (checksum mismatch → pád při startu; použij `QUARKUS_FLYWAY_REPAIR_AT_START`, pokud je zasažena živá DB).

## Indexy

- `sepa_payments(payment_id)` / `(idempotency_key)` — UNIQUE (idempotentní create)
- `sepa_payments(status)`, `(debtor_account_id)`, `(created_at DESC)` — filtry výpisu
- `sepa_payments(actor_id|consent_id|value_date) WHERE … IS NOT NULL` — partial (compliance dotazy)
- `sepa_payments(aml_screened) WHERE aml_screened = FALSE` — partial (neprověřený backlog)
- `sepa_payment_outbox(status, created_at ASC)` — poll dispatcheru
- `sepa_payment_outbox(aggregate_id)` — vyhledání událostí per platba

## Retence

Deklarovaná retenční politika: **7 let** (`governance.yaml: retentionPolicy`).

| Tabulka | Retence | Důvod |
|---|---|---|
| `sepa_payments` | 7 let (AML / platební záznamy) | regulatorní; přebíjí GDPR výmaz u záznamů o transakcích |
| `sepa_payment_outbox` | krátké provozní okno po `SENT` | troubleshooting / replay (viz provoz) |

## PII pole (GDPR)

| Pole | Klasifikace | Poznámky |
|---|---|---|
| `debtor_iban` / `creditor_iban` | PII (přímý identifikátor) | maskovat v logu; aktivum SEPA instrukce |
| `debtor_name` / `creditor_name` | PII (osobní údaj) | prověřováno proti sankčním seznamům při create |
| `debtor_account_id` | pseudonymizované id | FK na account-service, bez DB FK |
| `ip_address` / `actor_id` | PII / metadata aktéra | PSD2 audit/regulatorní pole |
| `consent_id`, `sca_reference` | reference | ukazatele na PSD2 consent / SCA evidenci |

Klasifikace dat: **confidential** (`governance.yaml`). GDPR právo na výmaz se u settlovaných platebních záznamů **neuplatňuje** — record-keeping plateb/AML jej přebíjí (viz [06 — Compliance](./06-compliance.md)).

## Lineage

`dataLineageRole: both` (`governance.yaml`). Vlastněné schéma: `sepa_schema`. Závislá schémata: `transactions_schema`, `aml_schema`. Downstream lineage: vytváří v `transaction-service` (api), prověřuje přes `aml-service` (api), emituje události do `audit-service` (topic).

## Retence outboxu (řádky SENT)

`sepa_payment_outbox` je doručovací buffer, ne záznam. Řádky, které už dorazily do brokeru (`status = 'SENT'`), se mažou, jakmile je jejich `sent_at` starší než `openbank.outbox.retention.sent-days` (výchozí **7**), sdíleným jobem `OutboxSentRetentionJob` z libs-runtime (ADR-0329, ADR-0327 D8). Repozitář se zapojuje delegací `SentOutboxRetention` na `PanacheOutboxRetention`.

- Běží každou noc (`openbank.outbox.retention.cron`, výchozí `0 17 3 * * ?`) na každé replice; každé mazání je omezené (`batch-size` 5 000, nejvýš `max-batches` 200 za běh), takže dlouho nečištěná tabulka se vyprázdní během několika nocí.
- Řádků PENDING, FAILED, DISPATCHING a DEAD se nikdy nedotkne — DEAD řádky jsou DLQ na straně producenta.
- Replay události starší než okno jde z Kafka topicu nebo z audit-service, ne z této tabulky.
- Signály: `openbank_outbox_purged_total{service,status="SENT"}`, `openbank_outbox_purge_failed_total` a workflow liveness `outbox-sent-retention`.
- Vypnutí: `openbank.outbox.retention.enabled=false` (při startu zaloguje WARN). Nesnižujte `sent-days` pod potřebu kteréhokoli čtenáře SENT řádků.
