# Data

## Přehled persistence

- **Primární úložiště:** PostgreSQL 16, dedikovaná databáze `openbank_sca` (reactive PG klient; Flyway běží přes JDBC URL).
- **Generování schématu:** `none` — Flyway je jediným zdrojem pravdy (`migrate-at-start: true`).
- **Podepsaná rozhodnutí zařízení:** trvalá, v PostgreSQL tabulce `sca_device_decisions` (V13). Redis jejich kopii nemá.
- **Přechodný stav:** Redis (Valkey) drží OTP a idempotenční klíče. Ani jedno není trvalé; každý záznam vyprší podle vlastního TTL (OTP: TTL výzvy; idempotenční klíč: `openbank.sca.idempotency-ttl-seconds`, výchozí 300 s a nikdy déle než TTL výzvy).

> Pozn.: `governance.yaml` deklaruje logický název schématu `sca_schema` (kurátorská metadata ADR-0071); živé migrace vytvářejí tabulky ve výchozím schématu `public` databáze `openbank_sca`.

## Flyway migrace

| Verze | Soubor | Účel |
|---|---|---|
| V1 | `V1__init_sca.sql` | tabulka `sca_challenges` + indexy na `party_id`, `status`, `expires_at` |
| V2 | `V2__create_sca_outbox.sql` | tabulka `sca_outbox` + indexy na `(status, created_at)` a `aggregate_id` |
| V3 | `V3__hibernate_sequences.sql` | sekvence `sca_outbox_seq` (INCREMENT BY 50) — vyžadována alokací id v Panache při `generation:none`. Rollback: `DROP SEQUENCE sca_outbox_seq;` |
| V4 | `V4__enrolled_devices.sql` | tabulka `sca_enrolled_devices` + index na `party_id` (ADR-0021). Rollback: `DROP TABLE IF EXISTS sca_enrolled_devices;` (credentialy jsou znovu zapsatelné ze zařízení) |
| V13 | `V13__durable_device_decisions.sql` | tabulka `sca_device_decisions` + index na `decided_at`; `challenge_id` je její primární klíč a cizí klíč do `sca_challenges`. Rollback: tabulku i důkazy ponechat |
| V18 | `V18__device_revocation_binding.sql` | `sca_challenges.dynamic_device_id`, zařízení, které výzva `DEVICE_REVOCATION` odebírá. Aditivní; binárku vrať dřív, než sloupec odstraníš |
| V19 | `V19__operator_approval_persons.sql` | `sca_operator_approvals.maker_person_id` a `decided_by_person_id`, osoby za zadavatelem a schvalovatelem operátorského schválení, s kontrolou, že se liší. Nullable, bez zpětného doplnění. Rollback: přerušení během canary vrací předchozí obraz; po úplném nasazení pokračovat novější verzí. Ponechat `QUARKUS_FLYWAY_IGNORE_FUTURE_MIGRATIONS=true`, sloupce i kontrolu |

**Nikdy nepřepisuj aplikovanou migraci** (CLAUDE.md / Flyway gotcha) — přidej novou verzovanou migraci.

## Tabulky

### `sca_challenges`
| Sloupec | Typ | Pozn. |
|---|---|---|
| `id` | UUID PK | `gen_random_uuid()` |
| `party_id` | UUID | indexováno; PII odkaz (pseudonymní identifikátor) |
| `purpose`, `method`, `status` | VARCHAR(50) | enum; `status` výchozí `PENDING` |
| `expires_at`, `completed_at`, `failed_at` | TIMESTAMPTZ | časová razítka životního cyklu |
| `failure_reason` | TEXT | nastaveno jen při terminálním FAILED |
| `attempt_count`, `max_attempts` | INT | výchozí 0 / 3 |
| `dynamic_amount` | VARCHAR(30) | dynamické provázání (RTS čl. 5) |
| `dynamic_currency` | VARCHAR(3) | |
| `dynamic_creditor_iban` | VARCHAR(34) | **PII** — IBAN příjemce |
| `dynamic_creditor_name` | VARCHAR(255) | **PII** — jméno příjemce |
| `dynamic_reference` | VARCHAR(255) | reference platby |
| `dynamic_device_id` | UUID | odebírané zařízení (jen `DEVICE_REVOCATION`), V18; PII odkaz (pseudonymní identifikátor) |
| `redirect_url` | TEXT | |
| `created_at` | TIMESTAMPTZ | `NOW()` |

### `sca_enrolled_devices`
| Sloupec | Typ | Pozn. |
|---|---|---|
| `id` | UUID PK | |
| `party_id` | UUID | indexováno; PII odkaz |
| `credential_id` | TEXT UNIQUE | stabilní per-credential id, které zařízení předkládá |
| `public_key_spki` | TEXT | Base64 X.509 SubjectPublicKeyInfo (pouze veřejný klíč — **privátní klíč nikdy neopustí hardwarové úložiště zařízení**) |
| `algorithm` | VARCHAR(16) | ES256 / ED25519 |
| `created_at` | TIMESTAMPTZ | |

### `sca_outbox`
Standardní outbox tabulka: `id BIGSERIAL`, `event_id UUID UNIQUE`, `aggregate_id UUID` (= partyId), `event_type` (např. `DEVICE_ENROLLED`), `payload TEXT`, `status`, `attempt_count`, `sent_at`, `last_error`, `created_at`, `updated_at`. Vyprazdňuje `ScaOutboxDispatcher` do Kafka topicu `openbank.sca.events`.

## Inventář PII

| Pole | Umístění | Klasifikace | Zacházení |
|---|---|---|---|
| `party_id` | challenges, devices, outbox aggregate | pseudonymní identifikátor | není přímý identifikátor; rozlišuje se přes `party-service` |
| `dynamic_device_id` | challenges | pseudonymní identifikátor | není přímý identifikátor; id zařízení v `sca_enrolled_devices`, s osobou spojené přes `party_id` |
| `dynamic_creditor_iban` / `dynamic_creditor_name` | challenges | PII (platební kontext) | uchováno pro důkaz dynamického provázání; nikdy nelogováno v plain textu |
| `public_key_spki` | devices | netajné (veřejný klíč) | bezpečné persistovat; odpovídající privátní klíč zůstává na zařízení |
| `maker_person_id` / `decided_by_person_id` | `sca_operator_approvals` | pseudonymní identifikátor zaměstnance | neloguje se, není v API ani v události schválení; uchovává se a maže s řádkem schválení |
| OTP | pouze Redis | tajné, přechodné | TTL 300 s, invalidováno při úspěchu, nikdy nepersistováno do Postgresu |
| podepsané rozhodnutí zařízení: `signature_b64`, `signed_payload_b64`, `credential_id`, `deciding_party_id` | `sca_device_decisions` (Postgres); kopíruje se do outbox události `SCA_DEVICE_DECIDED` bez `deciding_party_id`, ale s `partyId` výzvy | PII (autentizační důkaz) | obsahuje podpis a přesné bajty, které zařízení podepsalo (Base64, nešifrováno). U platby je v nich částka a IBAN příjemce, u odebrání zařízení id odebíraného zařízení |
| událost `SCA_DEVICE_DECIDED`: obě pole výše, `credentialId`, `partyId` | Kafka topic `openbank.sca.events`; kopíruje se do audit-service; analytics-sink ji ukládá bez podpisu a podepsaných bajtů | PII (autentizační důkaz) | u odebrání zařízení událost nese id odebraného zařízení, stejně jako událost `DEVICE_REVOKED` (`aggregateId`). Retence je níže |

Celková klasifikace dat (`governance.yaml`): **restricted**.

## Retence

| Data | Retence |
|---|---|
| `sca_device_decisions` | `openbank.sca.decision-retention-days` od `decided_at` (výchozí **1826** dní, 5 let), pak je denně maže `DecisionEvidencePurgeScheduler` (`openbank.sca.decision-purge.enabled`, výchozí `true`) |
| `sca_operator_approvals` | `openbank.sca.approval-retention-days` od `expires_at` (výchozí **1826** dní, 5 let), pak je denně maže `OperatorApprovalPurgeScheduler`; včetně identifikátorů osob zadavatele a schvalovatele |
| `sca_challenges`, `sca_enrolled_devices` | zamýšleno **5 let** (`governance.yaml: retentionPolicy`), v souladu s uchováváním autentizačních důkazů dle PSD2/AMLD. **Zatím se nevynucuje:** tyto řádky žádný job nemaže (#19286) |
| `sca_outbox` | řádky `SENT` se ve výchozím nastavení mažou po **7 dnech**; ostatní řádky se automaticky nemažou nikdy (viz níže) |
| Publikované události | Kafka topic `openbank.sca.events`: **7 dní**; uložené v audit-service: **10 let**; uložené v analytics-sink: **10 let** |
| OTP, idempotenční klíče (Redis) | sekundy–minuty (TTL, výchozí 300 s) |

`evidenceExported: true` — záznamy autentizačních důkazů jsou exportovány do audit/evidence pipeline.

## Retence outboxu (řádky SENT)

`sca_outbox` je doručovací buffer, ne záznam. Řádky, které už dorazily do brokeru (`status = 'SENT'`), se mažou, jakmile je jejich `sent_at` starší než `openbank.outbox.retention.sent-days` (výchozí **7**), sdíleným jobem `OutboxSentRetentionJob` z libs-runtime (ADR-0329, ADR-0327 D8). Repozitář se zapojuje delegací `SentOutboxRetention` na `PanacheOutboxRetention`.

- Běží každou noc (`openbank.outbox.retention.cron`, výchozí `0 17 3 * * ?`) na každé replice; každé mazání je omezené (`batch-size` 5 000, nejvýš `max-batches` 200 za běh), takže dlouho nečištěná tabulka se vyprázdní během několika nocí.
- Řádků PENDING, FAILED, DISPATCHING a DEAD se nikdy nedotkne — DEAD řádky jsou DLQ na straně producenta.
- Replay události starší než okno jde z Kafka topicu nebo z audit-service, ne z této tabulky.
- Signály: `openbank_outbox_purged_total{service,status="SENT"}`, `openbank_outbox_purge_failed_total` a workflow liveness `outbox-sent-retention`.
- Vypnutí: `openbank.outbox.retention.enabled=false` (při startu zaloguje WARN). Nesnižujte `sent-days` pod potřebu kteréhokoli čtenáře SENT řádků.
