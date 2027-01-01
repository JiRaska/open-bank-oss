# Compliance

party-service drží identitu zákazníka (PII) a životní cyklus KYC/AML, takže spadá do rozsahu GDPR, AML a režimů provozní odolnosti — i když to **není** money-path služba (neproudí přes ni žádné prostředky).

## Regulatorní rámec

| Regulace | Vztah k této službě | Implementace |
|---|---|---|
| **GDPR** (Nař. (EU) 2016/679) | Drží kanonický PII záznam o každém zákazníkovi | Endpoint Práva na výmaz (`DELETE /parties/{id}` → anonymizace + tombstone), minimalizace dat (daňové ID přechází z čitelné podoby na šifrovanou, viz Minimalizace dat; identifikátory nikdy podle prefixu), pole explicitního souhlasu (`gdpr_consent_at/version`), retenční okna |
| **AMLD** (4./5./6. AML směrnice) | Zaznamenává výsledky KYC + AML, PEP, rizikové hodnocení; pohání aktivační bránu | `kyc_status`/`aml_status`, dvouklíčová aktivační brána (v kódu, bez ADR), `pep_flag`, `risk_rating`, `next_review_due`, metadata sanctions kontroly; COMMENTy sloupců citují články |
| **PSD2** (Nař. (EU) 2015/2366) | Identita pod účet/consent toky | party je read-only resolvována `account-service`; žádný přímý TPP přístup |
| **FATCA / CRS** | Reporting daňové rezidence | sloupce `fatca_status`, `crs_status` na party |
| **DORA** (Nař. (EU) 2022/2554) | Provozní odolnost | health probes, fault-tolerantní outbox (circuit breaker/retry/bulkhead/timeout), poison-pill-safe consumer, audit eventy, SLO, runbooky |
| **NIS2** | Bezpečnost sítí a informací | OIDC, bezpečnostní response hlavičky (CSP/HSTS/…), in-cluster mTLS, rate limiting |
| **ČNB customer due-diligence** | Vedení záznamů o zákazníkovi | zachycení onboarding kanálu/agenta, rizikové hodnocení, periodické termíny revizí |

## Mapování GDPR

### Právní základ (čl. 6)

- **Smlouva** (čl. 6(1)(b)) — vedení záznamu party je nezbytné pro plnění bankovní smlouvy.
- **Právní povinnost** (čl. 6(1)(c)) — AML CDD, FATCA/CRS, daňové záznamy.
- **Souhlas** (čl. 6(1)(a)) — pouze `marketing_consent`; zaznamenán s `gdpr_consent_at/version`.

### Práva subjektu údajů

| Právo | Aplikace |
|---|---|
| Přístup (čl. 15) | `GET /api/v1/parties/{id}/gdpr-export` vrací vlastní údaje subjektu, po oddílech podle výčtu povolených polí. Oprávnění pracovníci čtou úplný záznam na `/gdpr-export/full` s účelem, číslem případu a schválením druhého administrátora nebo DPO na `/full-record-approvals` (audit `PARTY_FULL_RECORD_EXPORTED`); oba pracovní účty musí mít v tokenu ověřenou osobu. Rozhodnutí ukládá osobu schvalovatele a roli, která k rozhodnutí opravňuje; čtení obojí vyžaduje, a to u jiné osoby, než je žadatel |
| Oprava (čl. 16) | `PATCH /api/v1/parties/{id}` (auditováno přes event) |
| Výmaz (čl. 17) | `DELETE /api/v1/parties/{id}` — odmítne se, dokud je otevřený účet, úvěr, žádost o chráněný účet nebo právní blokace. Smaže přímé identifikátory, údaje KYC a AML ponechá jako `RETAINED_PENDING_DECISION`, zachová nekorelovatelný tombstone e-mail, nastaví `status=CLOSED`, emituje `PARTY_ERASED`. Údaje, které pro vymazanou party přijdou později, se odmítnou s 409. Každá služba hlásí, co smazala nebo ponechala; `GET /api/v1/parties/{id}/erasure` ukazuje odpovědi a služby, které neodpověděly. Služby bez konzumenta jsou v `erasure-handling.yaml` jako `not-handled` (#15755) a odpověď je jmenuje v `notCovered` |
| Omezení (čl. 18) | `status=SUSPENDED` |
| Přenositelnost (čl. 20) | `GET /api/v1/parties/{id}/gdpr-portability-export` (ADR-0204); pole party a dokumentů vycházejí ze stejného výčtu; účty, transakce nebo karty, které se nepodařilo načíst, jsou null a uvedené v `missingSections`; `limitNotice` je vyplněn, když export obsahuje 50 účtů nebo 200 transakcí jednoho účtu, tedy nejvíc, kolik pojme |
| Námitka (čl. 21) | `marketing_consent=false` |

### Minimalizace dat

- **`parties.tax_id` obsahuje identifikátor, který zadal zákazník nebo operátor, a u české fyzické osoby je to rodné číslo.** Co se ukládá, určuje `openbank.party.tax-id.storage-mode` (#16898):
  - `plaintext` (výchozí): čitelná hodnota, tak jako dosud.
  - `dual`: čitelná hodnota a šifrovaný text (OpenBao Transit, vázaný na id party) a klíčovaný blind index. Používá se, než backfill zašifruje starší řádky.
  - `encrypted`: nové řádky mají jen šifrovaný text a index. Starší řádky si čitelnou hodnotu drží, dokud ji neodstraní pozdější migrace.
- Čitelnou hodnotu vrací jediné čtení, export podle čl. 15. Eventy, obrazovky pro zaměstnance, export podle čl. 20, logy ani analytika ji nenesou.
- Je-li nastaven pepper pro rodná čísla, party-service ukládá i blind index rodného čísla (`rc_blind_index`) pro deduplikaci. Bez pepperu index ani deduplikace nejsou.
- `pid-service` drží rodné číslo jen jako blind index. Sloupec `birth_number_encrypted` existuje, ale žádný kód ho neplní.
- `party_aml_profiles.tax_residencies` drží zahraniční daňová čísla, která zákazník uvede pro CRS/FATCA, **v čitelné podobě**. Tato změna se jich netýká.
- Vyhledávání podle jména (ADR-0055) indexuje jen právní/obchodní název; odmítá prázdné/`*`/sub-2-znakové termy proti full-table enumeraci a vrací **minimalizovaný** souhrn.

### Toky dat ven

- → **account-service** (Kafka `openbank.party.events` + read API): `partyId`, status, jméno, e-mail — stejný správce, intra-OpenBank.
- → **audit-service** (Kafka): plný payload eventu — stejný správce, důkazní stopa.
- → **pid-service**: vazba dokumentů (downstream), rodné číslo je tam jen jako blind index.

Data zůstávají v rámci EU/EHP (Česká republika primárně).

### Retence (čl. 5(1)(e))

| Stav | Retence |
|---|---|
| Aktivní vztah | trvale |
| Uzavřeno / vymazáno | AML record-keeping okno (`data_retention_until`; deklarováno 10 let v `governance.yaml`; konfigurováno `gdpr.retention-days=2555`) — narovnat před go-live |

## AML — KYC + AML aktivační brána

Životní cyklus party je hradlen dvěma nezávislými compliance signály; party-service je **jediná autorita**, která party aktivuje.

```mermaid
sequenceDiagram
  participant KYC as kyc-service
  participant AML as aml-service
  participant P as party-service
  participant Acc as account-service

  KYC->>P: openbank.kyc.events: KYC_CASE_APPROVED
  P->>P: kycStatus=APPROVED, přepočet status
  Note over P: stále PENDING_KYC (AML ještě není CLEARED)
  AML->>P: openbank.aml.events: status=CLEARED
  P->>P: amlStatus=CLEARED → status=ACTIVE
  P->>Acc: KYC_STATUS_CHANGED (status=ACTIVE)

  alt Tvrdý negativ
    KYC-->>P: KYC_CASE_REJECTED  (nebo AML BLOCKED)
    P->>P: status=SUSPENDED
  end
```

Logika brány (`deriveStatus`, fail-closed):
- `CLOSED` party se nikdy znovu neotevřou.
- KYC `REJECTED` **nebo** AML `BLOCKED` → `SUSPENDED`.
- KYC `APPROVED` **a** AML `CLEARED` → `ACTIVE`.
- jinak → `PENDING_KYC`.

## Mapování DORA (Nař. (EU) 2022/2554)

| Článek | Téma | Implementace |
|---|---|---|
| čl. 9 | Identifikace | `/api/v1/info` (gitCommit, buildTime, version) |
| čl. 10 | Detekce | Micrometer/Prometheus metriky, OTLP traces |
| čl. 11 | Reakce & obnova | runbooky v `05-operations.md`; fault-tolerantní outbox; poison-pill-safe consumer |
| čl. 16 | Řízení incidentů | doménové eventy do audit-service |
| čl. 28 | Riziko třetích stran | vše self-hosted (Postgres/Kafka/Keycloak/flagd/OPA), žádný third-party SaaS |

## Auditní stopa

Každá mutace emituje doménový event na `openbank.party.events`, konzumovaný `audit-service` po zákonnou dobu retence. Outbox garantuje at-least-once doručení; eventy jsou append-only (opravy novým eventem, nikdy přepisem).

## Bezpečnostní kontroly

- ✅ AuthN: Keycloak OIDC (RS256 JWT)
- ✅ AuthZ: `@RolesAllowed` per endpoint + OPA `@Authorize` (advisory, ADR-0034)
- ✅ Idempotence na create + deduplikace přes unikátnost e-mailu
- ✅ Rate limiting (`openbank.rate-limit`, 150 souběžných)
- ✅ Bezpečnostní hlavičky (CSP, HSTS, X-Frame-Options, X-Content-Type-Options, Referrer/Permissions-Policy)
- ✅ Tajemství musí být v prod přepsána (placeholdery `CHANGE_ME_LOCAL_DEV_ONLY` mají fail-fast záměr)
- ⚠️ Daňové ID (může to být rodné číslo) je uložené čitelně, dokud neskončí zavedení šifrování (`docs/runbooks/0038-party-tax-id-encryption.md`)
- ✅ Identifikátory jen přesnou shodou, fuzzy vyhledávání jen podle jména
- ✅ Rodné číslo s datem narození po dnešku (Europe/Prague, podle hodin služby) je neplatné: blind index se pro ně nepočítá a vyhledávání nejde cestou blind indexu. Přesná shoda identifikátoru nad uloženým `tax_id` se dál uplatní
- ✅ Poison-pill-safe Kafka consumer
- ⚠️ OPA je advisory (zatím nevynucuje) — překlopení je pozdější fáze ADR-0034
- ⚠️ Contract drift OpenAPI vs implementace — k narovnání (viz `03-api.md`)
- ⚠️ Hodnoty retence (10 let vs 2555 dní) je třeba narovnat před go-live
