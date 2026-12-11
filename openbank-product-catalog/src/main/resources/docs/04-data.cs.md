# Data

## Stav perzistence — čtěte nejdřív

Katalog je **postavený nad PostgreSQL** (ADR-0105 P1; dřív šlo o in-memory `ConcurrentHashMap`). Existují:

- **Flyway migrace** v `db/migration` — `V1__init_products.sql` zakládá dokumentově tvarovanou tabulku `products`,
- **reaktivní Panache** klient pro aplikaci plus JDBC driver, přes který migruje Flyway,
- **perzistovaný stav** — **15 kanonických produktů** se idempotentně naseeduje při prvním startu z kotlinského `ProductSeed` a dál žije v databázi.

Per-service governance manifest (`governance.yaml`, [ADR 0071](../../../../docs/adr/0071-governance-manifest-as-derived-data.md)) deklaruje:

| Pole | Deklarovaná hodnota |
|---|---|
| `primaryDatastore` | `PostgreSQL` |
| `databaseName` | `openbank_products` |
| `dataDomain` | `core` |
| `dataLineageRole` | `producer` |
| `dataClassification` | `internal` |
| `retentionPolicy` | `indefinite` |
| `evidenceExported` | `false` |

Tabulky žijí ve schématu `public` vlastní databáze služby `openbank_products`.

## Logický datový model

```mermaid
erDiagram
  PRODUCT ||--o{ FEE : "má mnoho"
  PRODUCT ||--o{ TERMS_AND_CONDITIONS : "verzované"
  PRODUCT ||--o{ PRODUCT_VERSION : "historie"
  PRODUCT ||--o| CARD_CONFIG : "volitelné"
  PRODUCT ||--o| MULTI_CURRENCY_CONFIG : "volitelné"
  PRODUCT ||--o| OVERDRAFT_CONFIG : "volitelné"
  PRODUCT ||--o| TERM_DEPOSIT_CONFIG : "volitelné"
  PRODUCT ||--o| SAVINGS_CONFIG : "volitelné"

  PRODUCT {
    string id PK "kanonické UUID; prod-xxx je legacy alias"
    string code UK "např. SAVINGS_STANDARD"
    string name
    string type "SAVINGS|CURRENT|LOAN|MORTGAGE|CREDIT_CARD|TERM_DEPOSIT|OVERDRAFT|INVESTMENT"
    string currency "ISO 4217"
    string status "DRAFT|ACTIVE|INACTIVE|DEPRECATED|ARCHIVED"
    boolean isPublic
    string version "semver, např. 2.1.0"
    date validFrom
    date validTo
    double baseRate "roční, např. 0.025"
    double fee "hlavní poplatek"
    double minBalance
    double maxBalance
    timestamptz createdAt
    timestamptz updatedAt
    long rowVersion "token optimistického souběhu"
  }

  FEE {
    string id PK
    string name
    string type "MONTHLY|TRANSACTION|PENALTY|ANNUAL|ONE_TIME|DAILY"
    double amount
    string currency
    string frequency
    boolean waivable
    string waiveCondition
  }
```

Model je kotlinová doména v `domain/Product.kt`. PostgreSQL ukládá úplnou reprezentaci v JSONB; kanonická identita, vyhledávací/filtrovací pole a optimistická verze řádku zůstávají relační a indexované.

Generické v2 ukládá schémata, specifikace, nabídky, neměnné revize, přesné ceny s PostgreSQL `NUMERIC(38,18)`, vztahy, schválení, audit a outbox v samostatných relačních tabulkách. Doména i OpenAPI odmítnou více než 20 celočíselných nebo 18 desetinných míst před zápisem do DB. JSONB obsahuje jen payload řízený schématem. Model záměrně nemá `tenant_id`: samostatná instalace patří jedné regulované organizaci dle ADR-0152.

## Naseedovaný katalog (aktuální fixture)

16 produktů pokrývajících každý `ProductType`: např. `SAVINGS_STANDARD`, `SAVINGS_PREMIUM`, `CURRENT_PERSONAL`, `CURRENT_BUSINESS`, `CURRENT_STUDENT`, `CURRENT_CZK`, `CURRENT_MULTICURRENCY_UMBRELLA`, `LOAN_PERSONAL_5Y`, `MORTGAGE_FIXED_20Y`, `CREDIT_CARD_CLASSIC`, `TERM_DEPOSIT_12M`, `TERM_DEPOSIT_6M_CZK`, `TERM_DEPOSIT_3M_CZK`, `OVERDRAFT_PERSONAL`, `SAVINGS_CZK`, `INVESTMENT_BASIC` (DRAFT, neveřejný).

## PII

Produktový katalog drží **pouze referenční data — žádná osobní data**. Není zde žádná identita zákazníka, žádné party id, žádné číslo účtu, žádný zůstatek. `dataClassification: internal` to odráží: definice produktů a ceny jsou komerční/interní data, nikoli PII. Sazebník a výpis produktů jsou nejvíce zákaznicky orientované artefakty, ale neobsahují žádná osobní data.

## Retence

`retentionPolicy: indefinite` — aktuální definice produktů se uchovávají neomezeně. Vnořená legacy `versionHistory` je informativní a sama není dostatečný důkaz při sporu, protože v1 mění aktuální dokument. V2 proto uchovává neměnné publikované revize, schválení, audit a outbox důkaz. GDPR dimenze výmazu zde není, protože nejsou žádná osobní data (viz [06 — Compliance](./06-compliance.md)).

## Migrace

| Migrace | Stav |
|---|---|
| `V1__init_products.sql` | Vytváří tabulku kanonických produktů a indexy. |
| `V2__add_product_row_version.sql` | Přidává expand-only token optimistického souběhu; starší binárky jej ignorují. |
| `V3__add_generic_catalog_platform.sql` | Additivně přidává generické typy, specifikace, nabídky, revize, ceny, vztahy, schválení, audit a outbox; v1 tabulku nemění. |
| `V4__map_legacy_bank_products.sql` | Přidává mapování kanonické identity v1 na v2 bez změny legacy řádků. |
| `V5__complete_catalog_evidence_contract.sql` | Doplňuje effective ceny, mixed-version-safe outbox důkaz a neměnnost potomků publikované revize. |
| `V6__preserve_mixed_version_outbox_and_published_children.sql` | Nejprve obnoví defaulty pro starý outbox writer a uzavře INSERT/přesun potomků publikované revize. |
| `V7__track_bank_v1_projection_revision.sql` | Ukládá watermarky v1 i draftu; jednostrannou rollback změnu reconciliuje a oboustranný rozpor odmítne. |
| `V8__order_catalog_outbox_for_cursor.sql` | Přiděluje immutable commit-safe pořadí, takže opačný commit ani změna času nevytvoří mezeru v cursoru. |
| `V14__generic_revision_role_approvals.sql` | Přejmenuje důkazy pension schválení na `catalog_revision_role_approvals` a sloupce na `approval_digest` / `approved_effective_to`, beze ztráty dat. Přidá append-only tabulku `catalog_schema_approval_policies`. (ADR-0345) |
| `V15__price_component_role.sql` | Přidává do `catalog_price_components` nullable sloupec `role` uzavřený CHECKem (FEE, RATE, LIMIT, THRESHOLD); FEE musí být AMOUNT. Stávající řádky mají NULL a hash obsahu jejich revizí se nemění, protože složka bez role se serializuje přesně jako dřív (#13230). Rollback: drop sloupce. |
| `V16__revision_ir_signatures.sql` | Přidá `catalog_revision_ir_signatures`: jeden neměnný řádek na revizi s IR publikovanou přes `publish-ir` — kanonický `revision_hash`, `key_id`, `algorithm`, oddělený `signature` a `signed_at`. Rollback: odstranit trigger, funkci a tabulku; bezpečné jen dokud žádný konzument nemá připnutou podepsanou revizi. (ADR-0352) |
| `V24__revision_ir_signature_ml_dsa.sql` | Přidá do `catalog_revision_ir_signatures` nullovatelné `ml_dsa_key_id` a `ml_dsa_signature`: aditivní ML-DSA-87 polovinu duálně podepsané revize IR (ADR-0403 D5). U řádku jen s klasickým podpisem jsou obě NULL a CHECK vyžaduje obě, nebo žádnou. Trigger z V16 dál zakazuje UPDATE a DELETE, takže polovinu nelze dodatečně přidat ani odebrat. Rollback: odstranit constraint a oba sloupce. Bezpečné jen dokud žádný řádek polovinu nenese. |


## Převod objektů katalogu

Vnořené objekty katalogu zachovávají dosavadní serializovanou podobu polí. Specializovaný převod zachovává výstupní kontrakt; nevyžaduje migraci dat katalogu ani změnu verze API.

## Referenční nabídky a klasifikační schémata (ADR-0341)

Bankovní balíček získává schémata `deposit-v3`, `loan-v3` a `treasury-instrument-v1` a balíček penzí schéma `pension-savings-v3`, která nesou účetní a regulatorní klasifikaci nabídky. Plánovaný seeder `CatalogReferenceOfferingSeeder` vytváří nabídku nástrojů vlastních obchodů treasury (bankovní balíček) a české penzijní nabídky DPS a DIP (ze souboru `catalog-seeds/retirement/cz-illustrative-offerings.json`, balíček penzí), vždy jen když je příslušný balíček povolen. Každá nabídka vzniká s otevřenou revizí ve stavu DRAFT pod systémovým tvůrcem. Publikovat ji musí jiný lidský schvalovatel, takže seedování samo nikdy neučiní revizi připnutelnou a penzijní hodnoty zůstávají ilustrativní do právního a obchodního posouzení. Seeder je idempotentní: existující nabídka zůstane beze změny bez ohledu na stav jejích revizí. Řídí ho `openbank.catalog.reference-offerings-enabled`, ve výchozím stavu zapnuté a v profilu standalone vypnuté.

### Osy nabídky pasportu (V23, ADR-0394)

V23 nahrazuje doslovné CHECKy v `passport_grants` referenčními daty. `operating_models`
(`HOME`, `FOS`, `BRANCH`, každý s příznakem `cross_border`) a `distribution_arrangements`
(`DIRECT`, `TIED_AGENT`, `CREDIT_INTERMEDIARY`, `EMBEDDED_PARTNER`, `WHITE_LABEL`) jsou tabulky,
ne výčty. Grant odkazuje na režim složeným cizím klíčem na `(code, cross_border)` s vlastním
`cross_border` pevně true, takže pasportový grant nikdy nemůže použít `HOME`.

Každý grant nově ukládá `home_country`, domovskou zemi licencované entity z
`openbank.catalog.home-country`. CHECKy vyžadují u obou zemí dvě velká písmena a odmítají
`host_country = home_country`, což nahrazuje jediný vyloučený literál z V17. Existující řádky
byly doplněny předchozí domovskou zemí a `DIRECT`. Při souběhu staré a nové verze
zapisovač bez nových polí vytvoří grant `CZ`/`DIRECT`. Před nastavením jiné domovské země
ověřte, že všechny zapisovače předávají nová pole.

Granty i povolení získávají nepovinné `distribution_arrangement` a `programme_id`; prázdný program
znamená přímou distribuci, nikdy neznámou. Trigger BEFORE INSERT je zkopíruje z grantu do nového
povolení a trigger BEFORE UPDATE odmítne jejich pozdější změnu (SQLSTATE 23514,
`passport permit distribution is immutable`). Trigger neměnnosti grantu nově hlídá i
`home_country`, `distribution_arrangement` a `programme_id`. Poznámka k rollbacku je v hlavičce migrace.
