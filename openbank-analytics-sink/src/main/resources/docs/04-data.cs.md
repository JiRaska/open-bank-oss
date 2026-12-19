# Data

## Model perzistence

Tato služba nevlastní **žádnou OLTP / PostgreSQL databázi** a nepoužívá **žádný Flyway** — záměrně (ADR-0022). Jejím store of record je **ClickHouse analytický sklad**, databáze `openbank_analytics`. DDL je verzováno v `src/main/resources/clickhouse/V1__analytics_bronze_silver.sql` a aplikuje ho **operátor** (nebo budoucí bootstrap `ClickHouseAnalyticsSink`), **ne** migrační runner.

Výchozí `LoggingAnalyticsSink` nepotřebuje žádný externí systém, takže služba startuje a je testovatelná s nulovou infrastrukturou; trvalý `ClickHouseAnalyticsSink` se aktivuje přes `openbank.analytics.sink.type=clickhouse`.

## Medailonové vrstvy

| Vrstva | Objekt | Engine | Účel |
|---|---|---|---|
| **bronze** | `bronze_events` (tabulka) | `ReplacingMergeTree(aggregate_version)` | Append-only **log of record** — jeden řádek na přijatý envelope, duplicity tolerovány (slučovány při merge/FINAL). |
| **silver** | `silver_current_state` (view) | view nad bronze (`argMax`) | Current-state-per-aggregate, last-writer-wins, zrcadlí `AnalyticsProjections.latestPerAggregate`. |
| **silver** | `silver_history` (view) | view (`leadInFrame`) | SCD2 valid-from/valid-to historie verzí per agregát. |
| **silver** | `silver_as_of` (parametrizovaný view) | view, `WHERE occurred_at <= {t}` | Point-in-time „report k datu" current state. |
| **gold** | `gold_daily_event_volume` (view) | view | Denní rollup objemu událostí per služba/typ — kam míří BI dashboardy. |

## Provozní / compliance tabulky

| Tabulka | Engine | Retence (TTL) | Účel |
|---|---|---|---|
| `bronze_events` | `ReplacingMergeTree(aggregate_version)`, `PARTITION BY toYYYYMM(occurred_at)` | **10 let** (podlaha, nikdy nesnižovat) | Log of record. |
| `dead_letter_events` | `ReplacingMergeTree(failed_at)` | 1 rok | Nezpracovatelné / neznámé-schéma zprávy, v karanténě (nezahozeny), idempotentní na `content_hash`, přehratelné. |
| `backfill_audit` | `MergeTree` | 10 let | Jeden řádek na recovery load (kdo/co/proč + počty) — evidence, že mezera byla záměrně zaplněna. |
| `integrity_anchors` | `MergeTree` | **bez TTL** (přežije každý záznam) | Merkle root per zapečetěná dávka, zřetězený na předchozí kotvu — tamper-evidence (ADR-0023). Autoritativní kopie žije ve WORM/S3 Object Lock; toto je dotazovatelné zrcadlo. |
| `reload_proposals` | `ReplacingMergeTree(updated_at)` | 10 let | Maker-checker stopa rozhodnutí (PROPOSED→APPROVED/REJECTED/WITHDRAWN→EXECUTED). |

## Sloupce `bronze_events` (výběr)

| Sloupec | Typ | Poznámky |
|---|---|---|
| `event_id` | `UUID` | Dedupe klíč; bloom-filter index `idx_event_id`. |
| `aggregate_type` / `aggregate_id` | `LowCardinality(String)` / `String` | např. `ACCOUNT`, `PARTY`, `TRANSACTION`, `CONSENT`, `KYC_CASE`. |
| `aggregate_version` | `Int64` | Verzní klíč `ReplacingMergeTree` (last-writer-wins). |
| `event_type`, `occurred_at`, `source_service`, `schema_version` | — | Identita / původ události. |
| `actor_id`, `actor_type`, `trace_id` | `Nullable` | Původ / tracing. |
| `ingest_source`, `batch_id`, `ingested_at` | — | Lineage: `STREAM` / `INITIAL_LOAD` / `BACKFILL` / `CORRECTION` + reload dávka. |
| `record_hash` | `String` | Deterministický SHA-256 nad identitou + obsahem řádku (tamper-evidence). |
| `payload` | `String` (JSON) | Tělo události po použití maskovacích pravidel níže. |

## Zacházení s PII

Maskovací pravidla níže používá `PayloadMasker` na události ukládané do **bronze**, ještě před zápisem řádku: tato vrstva se drží ≥10 let (GDPR Art. 25 data-protection-by-design). `dead_letter_events` obsahuje tělo události v karanténě bez podepsaných důkazů.

Podepsané důkazy (`signatureB64`, `signedPayloadB64`) se nemaskují, ale **vynechávají**, z bronze i z `dead_letter_events`; jejich systémem záznamu je audit-service. Platí pro události přijaté od této verze.

JSON uvnitř textové hodnoty se řídí stejnými pravidly, do 4 úrovní; nad tento limit, nebo když takovou hodnotu nelze zparsovat a jmenuje některé z těchto polí, je hodnota nahrazena značkou. Stejně tak každá textová hodnota delší než 262 144 znaků, ať už přijatá, nebo v podobě k uložení.

U zprávy, kterou nelze zpracovat, obsahuje `dead_letter_events` místo těla topic, partition, offset, velikost a třídu chyby s pozicí. `content_hash` se počítá z uložené hodnoty.

| Název pole (case-insensitive) | Strategie maskování |
|---|---|
| `email`, `emailaddress` | `EMAIL` |
| `iban`, `accountnumber` | `IBAN` |
| `pan`, `cardnumber` | `PAN` |
| `phone`, `phonenumber`, `msisdn` | `PHONE` |
| `name`, `fullname`, `firstname`, `lastname` | `NAME` |
| `nationalid`, `birthnumber`, `rodnecislo`, `ssn` | `NATIONAL_ID` |

Maskování je **konzervativní allow-by-default**: rozpoznaný klíč je nevratně maskován; nerozpoznané pole projde strukturálně (stále nese analytickou hodnotu). Uchovávané `aggregateId` je **pseudonym**, ne přímý identifikátor.

## Retence & výmaz

- **Bronze podlaha: 10 let** (`AnalyticsRetention.BRONZE_MINIMUM`; ClickHouse TTL nastaveno shodně). Je to podlaha (zvyšovat, nikdy nesnižovat) — smazání bronze je nevratné a vzdává se možnosti recompute/reconcile.
- **Výmaz** (GDPR Art. 17) řeší `ErasureService` aplikací per-kategorie `RetentionPolicies`: mazatelné kategorie jsou **crypto-shrednuté** (`VaultCryptoErasure` při `erasure.backend=vault`); kategorie pod AML/účetním zákonným hold jsou **odmítnuty** s doloženým právním základem (Art. 17(3)(b)). Maskování v sinku už data držená v bronze minimalizuje.

## Dead-letter topic kanálu `analytics-events-in`

| Topic | Obsah | Retence |
|---|---|---|
| `openbank.dlq.analytics-sink.analytics-events-in` | původní záznam při trvalém selhání zápisu sinku, zaparkovaný jako bajty producenta; může obsahovat identifikátory stran | 30 dní |

Přehrání viz Provoz. MCP kanál má vlastní dead-letter topic, popsaný níže.

## Zákaznický MCP kanál (ADR-0384)

`mcp-channel-in` je oddělený od `analytics-events-in` a ve výchozím stavu je vypnutý. Přijímá tři
explicitní topicy:

| Topic | Cíl ve warehouse | Retence |
|---|---|---|
| `openbank.mcp.customer.tool-calls` | `silver_mcp_tool_calls`; nikdy bronze | 90 dní od `occurred_at` |
| `openbank.delegation.mcp-client-events` | allowlistované `MCP_CONNECTION` / `MCP_CLIENT` bronze obálky | stávající bronze politika |
| `openbank.delegation.payment-proposal-events` | allowlistované `PAYMENTPROPOSAL` bronze obálky | stávající bronze politika |

`gold_mcp_abuse_indicators` obsahuje per-party měření a rovněž expiruje po 90 dnech. Ostatní MCP gold
views agregují přes strany a nezveřejňují `party_ref`. Syntetické řádky zůstávají viditelné a
filtrovatelné ve silver, zatímco gold baselines je vylučují. Počty používají identitu události, aby
at-least-once doručení nezdvojilo volání či návrh.

### Pseudonymizace a výmaz

Zdrojový záznam může nést surové party UUID na autentizovaném interním Kafka hopu. Před každým MCP
zápisem do warehouse projektne `McpChannelConsumer` záznam přes `McpChannelProjection` a výsledek po
serializaci prohledá na toto surové UUID. Jeho přežití zápis odmítne. Pole tool-call mimo přesný
13polý kontrakt `ToolCallFactV1` jsou odmítnuta; lifecycle/proposal těla používají explicitní allowlisty.

U nevymazané strany počítá `VaultPartyRefDeriver` Transit HMAC-SHA-256 pod klíčem
`<prefix>-mcp_party-<partyId>` (výchozí prefix `analytics`) a ukládá pouze výsledný `party_ref`.
Materiál klíče zůstává ve Vault/OpenBao. Reference v paměťové cache expiruje po 15 minutách. Fakt
`PARTY_ERASED` je uznán pouze na `openbank.party.events`; maže behaviorální subjekt `MCP_PARTY`,
nikoli subjekt `PARTY` pod KYC zákonným hold.

`ErasureService` zapíše `erased_subjects` a vyřadí cache před zničením Transit klíče. Derivace čte
tombstone před i po vytvoření klíče a prohrávající souběžný tvůrce klíč po výmazu opět zničí. Pozdější
události téže strany mají `party_ref = NULL`: lze je počítat, nikoli spojit s osobou. Tombstone
záměrně obsahuje surové subject UUID, nemá **žádné TTL** a je interní compliance výjimkou sinku.
Není vystaven přes reporting registry, gold mart ani per-party REST endpoint; přímý přístup ke
ClickHouse a zálohám je nadále nutné provozně omezit.

Malformed nebo nahrazené MCP záznamy se karanténují s redaktovaným tělem a otiskem obsahu a poté se
ACKnou. To se liší od trvalého výpadku Vault/ClickHouse: ten vyvolá NACK do konfigurovaného SmallRye
DLQ, jehož původní záznam může obsahovat surové party UUID a jehož retence je 30 dní. Viz Provoz.

### Governované reporty

Admin-ui registry přidává denní aktivitu kanálu, skladbu zamítnutí, scorecard klientů, kohorty
propojení, trychtýř návrhů, indikátory zneužití, reuse klíče a nárazová propojení. `party_ref` opouští
registry pouze u abuse řádků vybraných prahem. Prahy jsou měření, nikoli fraud verdikty. Read-sweep
report neexistuje, protože `ToolCallFactV1` nenese počet stránek ani požadovanou délku okna.
Per-party REST activity lookup z dřívějšího návrhu ADR není součástí této consumer změny.
