# Architektura

## C4 — System Context

```mermaid
graph LR
  pay[platební služby<br/>sepa / domestic / fx]
  acc[account-service]
  kyc[kyc-service]
  admin[admin-ui]
  audit[audit-service]
  aml[aml-service]

  san[(sanctions-service)]:::svc
  db[(PostgreSQL<br/>schema: openbank_sanctions)]
  kafka[(Kafka<br/>sanctions.screening.event)]
  redis[(Valkey<br/>idempotence)]

  pay -- "POST /screen" --> san
  acc -- "POST /screen" --> san
  kyc -- "POST /screen" --> san
  admin -- "GET /hits, /pending<br/>POST /review" --> san

  san --> db
  san -- "outbox → publish" --> kafka
  san --> redis

  kafka --> audit
  kafka --> aml

  classDef svc fill:#dbeafe,stroke:#2563eb
```

## C4 — Container (interní struktura)

```mermaid
graph TB
  subgraph "openbank-sanctions-service (Quarkus)"
    direction TB
    rest[REST<br/>SanctionsResource<br/>SanctionsListResource]
    uc[Application<br/>SanctionsService<br/>SanctionsListService]
    dom[Domain<br/>SanctionsCheck / SanctionsList<br/>SanctionsMatch + enum typy]
    persist[Persistence<br/>SanctionsRepositoryImpl<br/>SanctionsListRepositoryImpl<br/>JPA / Panache]
    outbox[Outbox<br/>SanctionsOutboxDispatcher<br/>poll každých 500ms]
    idem[Idempotence<br/>Redis / dedup idempotency_key]
  end

  rest --> uc
  uc --> dom
  uc --> persist
  uc --> outbox
  rest --> idem

  persist -.-> db[(PostgreSQL)]
  outbox -.-> kafka[(Kafka)]
  idem -.-> redis[(Valkey)]
```

## Hexagonální vrstvy

```
com.openbank.sanctions/
├── domain/                        ◄── core — bez závislostí na frameworku
│   └── model/                     SanctionsCheck, SanctionsList, SanctionsMatch
│                                  SanctionsCheckStatus, SanctionsListType, MatchType, EntityType
│
├── application/                   ◄── orchestrace use-case
│   ├── port/in/                   SanctionsPorts (příchozí příkazy)
│   ├── port/out/                  SanctionsOutboxPort + SanctionsPorts (odchozí)
│   └── usecase/                   SanctionsService, SanctionsListService
│
└── infrastructure/                ◄── adaptéry
    ├── rest/                      SanctionsResource, SanctionsListResource (JAX-RS)
    ├── persistence/
    │   ├── entity/                SanctionsCheckEntity, SanctionsListEntity, SanctionsOutboxEntity
    │   ├── mapper/                SanctionsMapper (entita ↔ doména)
    │   └── repository/            SanctionsRepositoryImpl, SanctionsListRepositoryImpl,
    │                              SanctionsOutboxRepositoryImpl
    ├── outbox/                    SanctionsOutboxDispatcher (scheduled)
    └── kafka/                     KafkaSanctionsOutboxEventPublisher
```

**Pravidlo závislostí:** `domain` ← `application` ← `infrastructure`. Doménový kód nikdy nevidí JPA, Kafka ani REST DTO.

REST mapper v Quarkus 4 aplikuje screening-profile mix-iny přes builder API Jackson 3. Ručně vytvořené Jackson 2 mappery v izolovaných kompatibilních cestách zachovávají stejné chování: chybějící volitelná screening pole zůstávají vynechaná, nikoli explicitně null.

## Screeningový algoritmus

Při zavolání `POST /api/v1/sanctions/screen` spouští `SanctionsService` tento pipeline:

```mermaid
sequenceDiagram
  participant C as Volající (payment-svc)
  participant R as SanctionsResource
  participant S as SanctionsService
  participant DB as PostgreSQL
  participant D as SanctionsOutboxDispatcher
  participant K as Kafka

  C->>R: POST /screen {idempotencyKey, entityType, name, ...}
  R->>R: Ověř idempotency_key v Redis
  alt Klíč již existuje
    R-->>C: 201 (cached výsledek)
  else Nový požadavek
    R->>S: screenEntity(cmd)
    S->>S: Fuzzy-match jméno + aliasy<br/>oproti každé povolené SanctionsList
    S->>S: Výpočet overallScore (max z individuálních skóre shody)
    S->>S: Určení stavu: CLEAR / POTENTIAL_HIT / HIT
    S->>DB: INSERT sanctions_checks + INSERT sanctions_outbox (PENDING)
    R-->>C: 201 {id, status, overallScore, matches}
    loop každých 500ms
      D->>DB: SELECT FROM sanctions_outbox WHERE status=PENDING
      D->>K: publikuj do openbank.sanctions.screening.event
      D->>DB: UPDATE status=PUBLISHED
    end
  end
```

### Skórování shod

| Typ shody | Rozsah skóre | Spuštění |
|---|---|---|
| `EXACT` | 1,0 | Jméno nebo alias je identické (case-insensitive, normalizace diakritiky) |
| `FUZZY` | 0,7–0,99 | Levenshteinova vzdálenost ≤ 2 u jmen s ≥ 5 znaky |
| `PHONETIC` | 0,6–0,89 | Shoda Soundex / double-metaphone |
| `ALIAS` | 0,5–0,95 | Shoda známého aliasu v záznamu listiny |

`overallScore` = maximum ze všech individuálních skóre shody přes všechny listiny.

Přiřazení stavu:
- `overallScore == 1,0` → `HIT`
- `overallScore > 0,85` → `POTENTIAL_HIT`
- `overallScore ≤ 0,85` → `CLEAR`
- Po ručním přezkumu: `WHITELISTED` nebo `ESCALATED`

Doménová metoda `SanctionsCheck.isHighRisk()` vrací `true` pro `HIT` nebo `POTENTIAL_HIT` se skóre > 0,85.

## Outbox flow

**Proč outbox:** transakční konzistence mezi zápisem do DB a publikováním do Kafky. At-least-once delivery, idempotentní konzumenti.

```
SanctionsService zapisuje do sanctions_checks A sanctions_outbox v jedné TX
    ↓ (do 500ms)
SanctionsOutboxDispatcher polluje PENDING záznamy
    ↓
KafkaSanctionsOutboxEventPublisher odesílá do openbank.sanctions.screening.event
    ↓
audit-service + aml-service konzumují event
```

Událost `SanctionChecked`, která odpovídá `SanctionsCheck.isHighRisk()`, se ze stejného trvalého outbox řádku publikuje také do `openbank.oversight-triggers` (ADR-0031 D9). Tělo triggeru obsahuje pouze `sourceService` a `occurredAt`; původní hlavičky `ce-id`/`ce-type` slouží ke korelaci. Screenovaná jména, identifikátory, detaily shod ani data listin se do oversight topicu nekopírují. Výsledky CLEAR, potenciální shody s nižším skóre, přezkumy a události změn listin zůstávají pouze v doménovém topicu.

## Komponenty z `openbank-libs`

| Modul | Použití zde |
|---|---|
| `libs.idempotency.IdempotencyStore` | Redis-backed deduplikace podle `idempotencyKey` |
| `libs.persistence.outbox` | OutboxEntity základ, OutboxRepository, OutboxDispatcherBase |
| `libs.security.BootstrapVerifier` — ⬜ **nekonzumuje se, neexistuje** | **Nic.** Tato třída v `openbank-libs` není a nikdy nebyla (`git grep BootstrapVerifier -- '*.kt'` vrací 0); ADR-0017 ji předepisuje a její delivery note uvádí, že dodána nebyla. Dev hesla drží mimo prod injektáž přes ESO/OpenBao `secretKeyRef` (ADR-0007), ne kód z libs (#8426) |
| `libs.web.ServiceInfoResource` | `/api/v1/info` (build metadata) |
| `libs.docs.DocsResource` | **tato dokumentace** (`/q/openbank/docs`) |
| `libs.util.BuildInfo` | runtime snapshot tech stacku |

## Principy

1. **Screening je synchronní, publikování je asynchronní** — volající dostane výsledek okamžitě; Kafka notifikace jde přes outbox.
2. **Idempotence na okraji** — povinný `idempotencyKey` v těle požadavku; stejný klíč vrátí cached výsledek.
3. **Human-in-the-loop pro fuzzy shody** — `POTENTIAL_HIT` nikdy automaticky neblokuje; vyžaduje compliance přezkum.
4. **Data listin se neukládají** — pouze metadata shody; záznamy listiny zůstávají na autoritativních zdrojových URL.
5. **Minimalizace PII** — `name` a `dateOfBirth` jsou PII; maskují se v logu.

## Heartbeat naplánované úlohy

Úloha (60sekundový tick obnovy sankčních seznamů) registruje celoflotilový heartbeat `sanctions-list-refresh` (`DomainMetrics.registerWorkflowLiveness`, nasazený při startu) a úspěch zapisuje jen na cestě úspěchu: tick se počítá jako úspěšný, jen pokud v něm žádný seznam neselhal; feed, který selhává každou minutu, tak zestárne místo aby vypadal zdravě. `WorkflowLivenessStale` upozorní, když stáří překročí dvojnásobek očekávaného intervalu.

## Sdílený stav kontroly a práh blokace (ADR-0353)

`SanctionsCheckStatus` je typealias `ScreeningMatchStatus` z `openbank-libs-fincrime`, typu, který platební kanály čtou z drátu. `isHighRisk` čte sdílený práh `ScreeningPolicy.POTENTIAL_HIT_BLOCK_THRESHOLD` (0,85), stejný, podle kterého kanály blokují. Ukládané hodnoty (`@Enumerated(STRING)`) ani zápis v API se nemění.

## Průběžný monitoring (ADR-0376)

Ve výchozím stavu vypnuto (`openbank.sanctions.monitoring.enabled=false`). Kontrola odpovídá za okamžik, kdy proběhla; průběžný monitoring pokrývá to, co se se seznamy stane potom.

- **Registr.** Služba zaregistruje subjekt, který přijala (`sanctions_monitored_subjects`), s atributy, které čte profil `CUSTOMER`, pod stejnou referencí, jakou posílá jako `subjectId` při kontrole. Vlastníkem registrace je volající služba, přečtená z jejího service-account tokenu (`MonitoringCallerIdentity`), nikdy z požadavku: služba dosáhne jen na své vlastní subjekty.
- **Delta.** Žurnál změn, který už zaznamenává každou potvrzenou změnu položky seznamu, plní také `sanctions_monitoring_pending` (trigger; dokud je registr prázdný, nic nezapisuje). `SanctionsMonitoringService.runDelta` vezme omezenou dávku změněných položek a každou porovná s registrem stejnou funkcí `word_similarity(jméno subjektu, text položky)` a stejným prahem profilu `CUSTOMER` jako živá kontrola. Je to kontrola obráceně: jedna položka, všechny subjekty. Tento směr pg_trgm přímo indexovat neumí, proto je každé jméno pro hledání uloženo také jako řádek `sanctions_monitored_subject_names` ve velikostní třídě podle počtu trigramů a delta každou třídu prohledá přes její částečný trigramový index výrazem `search_name % položka` s prahem odvozeným pro tuto třídu (`MonitoringNameIndex`). Index kandidáty jen zužuje; rozhoduje přesné skóre, takže výsledek je stejný jako při úplném průchodu.
- **Sweep.** `runSweep` znovu vyhodnotí omezenou dávku celých subjektů přes `SanctionsService.uncoveredMatches`, tedy funkci, na které stojí samotný `screen`. Nejdřív subjekty, které ještě vyhodnoceny nebyly, potom ty nejdéle nevyhodnocené; každý subjekt je znovu na řadě po `sweep.interval` (výchozí hodnota 30 dní). Je to pojistka pro zmeškanou deltu a jediná cesta, která vidí referenční data jurisdikcí.
- **Záložní cesta.** Fronta delší než `delta.max-pending` nebo položka odpovídající více než `delta.max-candidates-per-entry` subjektům se neporovnává po položkách: fronta se zahodí a všechny subjekty se v jedné transakci označí k novému vyhodnocení.
- **Nálezy.** Jeden řádek na subjekt, položku seznamu a verzi jmen položky, zapsaný v jedné transakci s outbox událostí `MONITORED_SUBJECT_MATCHED`. Verze nezávisí na pořadí jmen, takže zdroj, který jen přeskládá aliasy, nic nevyvolá. Analytikovo vyjasnění se uplatní stejným pravidlem jako v živé kontrole; shodu PEP ani shodu jurisdikce nekryje nikdy.

Obě plánované metody jsou `suspend` funkce a heartbeaty `sanctions-monitoring-delta` a `sanctions-monitoring-sweep` registrují jen při zapnutém monitoringu; vypnutá úloha s registrovaným heartbeatem by vyvolala `WorkflowLivenessStale` v každém prostředí, které funkci nezapnulo.
