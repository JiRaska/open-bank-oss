# Data

## Datastore

- **Engine:** PostgreSQL (reactive `pg-client` pro aplikační cestu, JDBC pro Flyway).
- **Databáze:** `openbank_audit`.
- **Schema:** tabulky žijí ve schématu `public` (granty jsou vydány `IN SCHEMA public`).
- **Hibernate:** `database.generation = none` — schema vlastní Flyway, nikdy se auto-negeneruje.

> Poznámka: kurátorský `governance.yaml` deklaruje `primaryDatastore: PostgreSQL` / `databaseName: openbank_audit`, což odpovídá běžícímu kódu.

## Flyway migrace

| Migrace | Účel |
|---|---|
| `V1__create_audit.sql` | Vytvoří `audit_entries` (BIGSERIAL `id` PK, unikátní `entry_id` UUID, sloupce event/aggregate/actor/payload) a lookup indexy na `aggregate_id`, `event_type`, `occurred_at DESC`, partial index na `actor_id`. Granty na `public`. |
| `V2__compliance_fields.sql` | EBA ICT + GDPR obohacení: přidává `session_id`, `user_agent`, `ip_address`, `data_sensitivity` (default `INTERNAL`), `retention_until`, `is_security_event` (default `FALSE`), `risk_score`. Přidává security/session/retention indexy. **Instaluje neměnnost:** `RULE no_update_audit DO INSTEAD NOTHING` a `RULE no_delete_audit DO INSTEAD NOTHING`. Doplní `retention_until` a instaluje trigger `trg_audit_retention` BEFORE INSERT (`occurred_at + 10 let`). |
| `V3__create_audit_outbox.sql` | Vytvoří `audit_outbox` (BIGSERIAL `id` PK, unikátní `event_id` UUID, `aggregate_id`, `event_type`, `payload`, `status`, `attempt_count`, `sent_at`, `last_error`, timestamps) plus indexy `(status, created_at)` a `aggregate_id`. **Odstraněno V16** — viz níže. |
| `V4__hibernate_sequences.sql` | Vytvoří `audit_entries_seq` a `audit_outbox_seq` (`INCREMENT BY 50`) vyžadované alokací id PanacheEntity. Rollback: `DROP SEQUENCE audit_entries_seq, audit_outbox_seq;`. |
| `V16__drop_audit_outbox.sql` | Odstraní `audit_outbox` a `audit_outbox_seq` — transakční-outbox aparatura nad ní postavená neměla nikde ve službě žádného writera (#5126). Rollback obnoví tabulku/indexy/sekvenci ve stavu V8 (viz komentář v migraci). |
| `V17__widen_audit_identity_columns.sql` | Rozšíří `event_type`, `aggregate_id`, `actor_id`, `source_service`, `correlation_id` a `session_id` v `audit_entries` z `VARCHAR(100)` na `VARCHAR(512)`, takže dlouhá hodnota producenta se uloží doslovně, místo aby INSERT selhal a záznam skončil v dead-letter frontě. Mění jen metadata: tabulka se nepřepisuje a žádný uložený `record_hash` se nemění. Rollback: jen dopředu, jakmile některý řádek přesáhne 100 znaků. |
| `V18__audit_anchor_ml_dsa.sql` | ADR-0403 D5: přidá do `audit_anchor` nullable sloupce `ml_dsa_signature` a `ml_dsa_key_id` (ML-DSA-87 polovina dvojitě podepsané kotvy), spárované CHECK omezením `audit_anchor_ml_dsa_pair`. Stávající kotvy se nemění a ověřují se beze změny. Rollback: odstranit oba sloupce, bezpečné jen dokud nebyla zachycena žádná dvojitě podepsaná kotva. |

## Tabulky

### `audit_entries` (append-only, neměnná)

| Sloupec | Typ | Poznámky |
|---|---|---|
| `id` | BIGSERIAL PK | Surrogate; id alokována z `audit_entries_seq` |
| `entry_id` | UUID, unique, not null | Logické id záznamu (vystaveno v API) |
| `event_type` | VARCHAR(512) | Název události producenta |
| `aggregate_type` | VARCHAR(50) | ACCOUNT / PARTY / TRANSACTION / CONSENT / KYC_CASE / UNKNOWN |
| `aggregate_id` | VARCHAR(512) | Indexováno; primární dotazovací klíč |
| `actor_id` | VARCHAR(512), null | Kdo událost spustil |
| `actor_type` | VARCHAR(50), null | Klasifikace aktéra |
| `payload` | TEXT, not null | Původní JSON události, doslovně |
| `source_service` | VARCHAR(512) | Zdrojová služba |
| `correlation_id` | VARCHAR(512), null | Trace correlation |
| `occurred_at` | TIMESTAMPTZ | Business čas — skutečný jen když `occurred_at_source = 'EVENT'` |
| `recorded_at` | TIMESTAMPTZ, default NOW() | Čas ingestu |
| `occurred_at_source` | VARCHAR(8), null | (V11) `EVENT` = producent poslal `occurredAt`; `INGEST` = neposlal, takže `occurred_at` je čas příjmu (horní mez); NULL = řádek před V11, ber jako `INGEST` |
| `session_id` | VARCHAR(512), null | (V2) |
| `user_agent` | VARCHAR(500), null | (V2) |
| `ip_address` | VARCHAR(45), null | (V2) — IPv4/IPv6 |
| `data_sensitivity` | VARCHAR(20), default INTERNAL | (V2) PUBLIC/INTERNAL/CONFIDENTIAL/RESTRICTED |
| `retention_until` | TIMESTAMPTZ | (V2) triggerem nastaveno na occurred_at + 10let |
| `is_security_event` | BOOLEAN, default FALSE | (V2) SIEM hint |
| `risk_score` | SMALLINT, null | (V2) |

**Neměnnost:** PostgreSQL pravidla `DO INSTEAD NOTHING` tiše zahodí jakýkoli `UPDATE`/`DELETE`. Stopa je fyzicky append-only; oprava se dělá připojením nového kompenzačního záznamu, nikdy editací.

U událostí ze SEPA Instant outboxu používá auditní záznam hlavičku Kafka `ce-id` jako
stabilní identitu, pokud payload nemá vlastní ID události. Opakování na jiném Kafka
offsetu proto použije stejné `entry_id`. Konzument přijme shodné opakování, při porovnání
ignoruje pouze nový čas ingestu, a odmítne stejné ID s jinými uloženými údaji.

## PII & klasifikace dat

Auditní stopa ukládá **doslovný payload** každé upstream události, takže tranzitivně obsahuje jakékoli PII, které producenti emitují (id účtů, IBANy, id klientů, případně detail transakce). Další přímo osobní pole zachytávaná na této vrstvě:

| Pole | Klasifikace | Zacházení |
|---|---|---|
| `ip_address` | osobní údaj (GDPR) | uchováno pod audit retention režimem |
| `user_agent` | osobní údaj (GDPR) | uchováno pod audit retention režimem |
| `actor_id` / `session_id` | identifikující | spojuje akci s osobou |
| `payload` | smíšené, až RESTRICTED | klasifikováno dle `data_sensitivity`; zacházej jako s nejcitlivějším přítomným polem |

Viz [06 — Compliance](./06-compliance.md) pro analýzu právního základu a výmazu (výmaz je překryt AML/EBA retenční povinností).

## Retence

- **10 let**, vynucováno dvěma způsoby: per-row `retention_until = occurred_at + INTERVAL '10 years'` nastavené triggerem `trg_audit_retention`, a property služby `openbank.gdpr.audit-retention-days: 3650`.
- Smazání před `retention_until` není jen politika — delete pravidlo na úrovni DB ho zcela blokuje. Purge po expiraci je provozní záležitost (samostatný auditovaný maintenance job), ne ad-hoc `DELETE`.


## Stav vlastních převodů banky (ADR-0344, fáze 1b)

audit-service čte také `openbank.swift.institution-transfers`, stav každého vlastního převodu banky ze swift-service. Je to money-path: každý stav popisuje převod, který kanál provedl. Záznamy se přiřazují `swift-service` přes sdílenou tabulku `TopicProducers` a KafkaUser auditu má na topik oprávnění Read (`kafka-audit-mtls.yaml`).

audit-service odebírá také `openbank.accounts.account.status-changed` a `openbank.accounts.savings-withdrawal.approved` (#9073); `TopicProducers` je přiřazuje službě `account-service`. Odběr vzniká dřív, než account-service tyto události přesune z `openbank.accounts.account.created`, takže při přepnutí se žádná neztratí; KafkaUser auditu má na obou topicích Read.

audit-service odebírá také `openbank.transactions.dispute-refund.outcome` (#15759): zda bylo vrácení neautorizované platby zaúčtováno, odmítnuto nebo předáno pracovníkům. `TopicProducers` je přiřazuje službě `transaction-service` a KafkaUser auditu má na topicu Read.

audit-service odebírá také `openbank.delegation.payment-proposal-events` (ADR-0383 D6, #16590), životní cyklus platebních návrhů, které zákazníkův MCP klient podává přes delegation-service. `TopicProducers` je přiřazuje službě `delegation-service` a KafkaUser auditu má na topicu Read. Odběr vzniká dřív, než producent začne publikovat, takže do té doby je konzument nečinný; tuto výjimku consumer-first eviduje `rules.yaml` a PR producenta ji odstraní.

audit-service odebírá také `openbank.delegation.mcp-client-events` (ADR-0384 D2, #16605): fakta o životním cyklu MCP_CLIENT připojení a nouzové pozastavení klienta. `TopicProducers` je přiřazuje službě `delegation-service` a KafkaUser auditu má na topicu Read. Kterého operátora banky se akce týkala, zaznamenává vlastní auditní událost delegation-service; tento topic nese samotné fakty.

Centrální audit zařazuje nové záznamy MCP z tématu `openbank.agent.audit.events` do kanálu `ingress:mcp`. Vydávající službu určuje obálka události. Při dohledávání starších záznamů zahrňte i kanál `unscoped:mcp` a porovnejte identifikátor události od vydávající služby.

## Auditní řetězec delegation-service

`delegation-audit-chain-in` ukládá hašovaně provázané auditní obálky delegation-service z
`openbank.delegation.audit-chain` (ADR-0323, ADR-0401 D5). Na každou změnu stavu návrhu platby
připadá jedna obálka. Používá stejnou přísnou cestu jako `agent-audit-events-in`:

- Záznam se potvrdí až po uložení do tabulky, do které se jen přidává.
- Přechodná selhání se opakují přes `openbank.retry.audit.delegation-audit-chain-in_retry_*`.
- Nezpracovatelné záznamy jdou do `openbank.dlq.audit.delegation-audit-chain-in`.

Každá obálka uvádí svého producenta v `sourceService`, takže přiřazení nezávisí na tématu.
