# API & kontrakty

## Base path

- **In-cluster base:** `http://openbank-product-catalog:8104/api/v1` a `/api/v2`
- **Lokální dev:** `http://localhost:8104/api/v1` a `/api/v2`
- **OpenAPI spec:** [`/q/openapi`](http://localhost:8085/q/openapi) na management portu (zdroj pravdy: `openapi.yaml`, `info.version` 2.0.0, OpenAPI 3.1.0)
- **Swagger UI:** `http://localhost:8085/api/docs` (nastaveno přes `quarkus.swagger-ui.path`, `always-include: true`)

Major nejnovějšího kontraktu z `openapi.yaml:info.version` se rovná `openbank.api.version` a URL `/api/v2` ([ADR 0048](../../../../docs/adr/0048-decouple-api-contract-version-from-service-release-version.md)). Stejný dokument zachovává kompatibilní `/api/v1`; response filtr odvozuje `X-API-Version` ze skutečné cesty. Release verze (`version.txt`) je samostatná osa.

OpenAPI Generator 7.24.0 při kompilaci vytváří coroutine JAX-RS resource rozhraní pro v2 a runtime
resources je přímo implementují. Product Studio před buildem, type-checkem a kontraktačními testy
generuje operation-typed TypeScript klienta ze stejného kontraktu.

## Spořicí produkty ze souboru

Definici spořicího produktu s pevnou sazbou přidejte do
`catalog-seeds/banking/deposits.json`. Soubor určuje kód, název, datum účinnosti
od půlnoci UTC, atributy schématu depozit v3 a cenové položky. Bankovní balíček
vytváří pouze koncept. Revizi publikuje schvalovatel běžným postupem katalogu.
Odstranění ani úprava položky v souboru existující revizi nezmění.

Položka může nést `behaviour`, dokument produktového IR (ADR-0352). Kód produktu, měna,
úroková sazba a počítání dnů se musí shodovat s položkou, jinak služba nenastartuje. Koncept pak lze
publikovat jen přes `publish-ir` se simulací a podpisem. Poplatky v IR se musí shodovat s cenovými
položkami s rolí `FEE` v kódu, částce i periodě. Soubor vybírá
`openbank.catalog.deposit-definitions`. `deposits-sandbox.json` obsahuje dva syntetické
produkty pro sandbox, jeden s úrokem a jeden s měsíčním poplatkem, a ve výchozím nastavení
se nenačítá.

Jako ID produktu účtu použijte UUID specifikace. Platí to i pro vklad založený v Product
Studiu, pokud používá schéma vkladu v3 a je typu `SAVINGS` s pevnou sazbou (`FIXED`). Jiný
vklad založený ve Studiu na obou čteních vrátí 404, takže na něj nelze otevřít účet.

Publikace vkladu pod specifikací v3 skončí odpovědí 422, pokud má nabídka jiný kód než
specifikace, nebo pokud revize nezačíná o půlnoci UTC (`effectiveFrom` musí
být vyplněno) či končí v jiný čas než o půlnoci UTC. Úrok se počítá za celé dny jednou
sazbou na specifikaci a jinak by se nepočítal vůbec. Odmítne se také roční sazba 100
a vyšší nebo s více než 18 desetinnými místy, cena typu `AMOUNT` bez `role`, poplatek
(`FEE`) v jiné měně než vklad a produktové IR, které uvádí jinou sazbu, konvenci počítání
dnů nebo poplatek než atributy a ceny. Čtení produktu podle ID ve v1
zpřístupní pouze účinnou revizi a neumožňuje zápis. Billing načte publikovanou
revizi pod stejným ID ve v2. Interest získá UUID specifikace nabídky z události
o publikaci.

## Autentizace

Služba je OIDC resource server. Čtení vyžaduje autentizovaný bearer token. OpenBank deployment může
používat `ROLE_OPERATOR` / `ROLE_ADMIN`; provider-neutral instalace mapuje konfigurovatelné OAuth
scopes (výchozí `catalog:read`, `catalog:author`, `catalog:publish`) na stejné core oprávnění.
Maker != checker vždy vynucuje samotná služba, OPA je defense in depth. Prohlížeč stále používá
autentizovaný BFF (ADR-0056).

CORS omezuje origins na nakonfigurované admin UI, zpřístupňuje `ETag` a povoluje `If-Match` pro optimistické zápisy.

## Idempotence

Mechanismus `Idempotency-Key` není implementován. Create chrání unikátní `code`. Čtení jednoho produktu a mutace vracejí číselný `ETag`; jeho odeslání přes `If-Match` (nebo `revision` v legacy body) odmítne zastaralého zapisujícího pomocí `409 Conflict`. Ve v1 je precondition kvůli kompatibilitě volitelná, takže neversionovaný legacy read-modify-write chráněn není; v2 ji vyžaduje.

## Endpointy

### Produkty

| Metoda | Cesta | Účel | Úspěch | Chyby |
|---|---|---|---|---|
| GET | `/api/v1/products` | Výpis produktů; volitelné `?type=&status=&currency=` | 200 pole | — |
| GET | `/api/v1/products/{id}` | Detail produktu | 200 | 404 |
| POST | `/api/v1/products` | Vytvoření produktu (`ProductRequest`) | 201 + ETag | 400 validace, 409 duplicitní code |
| PUT | `/api/v1/products/{id}` | Úprava produktu (`ProductRequest`, volitelné `If-Match`) | 200 + ETag | 400, 404, 409 stará revize |
| POST | `/api/v1/products/{id}/activate` | Legální přechod do ACTIVE | 200 + ETag | 404, 409, 422 |
| POST | `/api/v1/products/{id}/deactivate` | Legální přechod do INACTIVE | 200 + ETag | 404, 409, 422 |
| GET | `/api/v1/products/{id}/fees` | Poplatky jednoho produktu; u vkladu založeného jen ve v2 jeho ceny s rolí `FEE` | 200 pole | 404 |

### Poplatky

| Metoda | Cesta | Účel | Úspěch |
|---|---|---|---|
| GET | `/api/v1/fees` | Celobankovní zploštělý sazebník; volitelné `?type=&currency=&productCode=` | 200 pole |

### Generický katalog v2

V2 odděluje důvěryhodné typy/schémata, kanonické specifikace, tržní nabídky, autorské revize a publikované čtení. Základní povrch tvoří `/api/v2/product-types`, `/api/v2/specifications`, `/api/v2/offerings`, `/api/v2/offerings/{id}/revisions`, `/api/v2/products/{offeringId}` a trvalý kurzor `/api/v2/events`. Kolekce specifikací, nabídek a revizí lze vypsat pro Product Studio. Čtení je záměrně deterministické pro jednu nabídku; výběr podle trhu vyžaduje explicitní pravidla specificity. Oborová data jsou pouze v `attributes` a vždy odkazují přesnou dvojici typu a verze schématu.

Mutace existující revize a publikace vyžadují silný `If-Match`: chybějící podmínka vrací `428 Precondition Required`, zastaralá `412 Precondition Failed`. Publikovat musí jiný člověk než autor draftu; identita autora i schvalovatele pochází z ověřeného JWT, nikdy z request body.

### Příklad — vytvoření produktu

```http
POST /api/v1/products
Content-Type: application/json

{
  "code": "SAVINGS_FLEX",
  "name": "Flexible Savings",
  "type": "SAVINGS",
  "currency": "EUR",
  "status": "DRAFT",
  "baseRate": 0.03,
  "fees": [
    { "name": "Account Maintenance", "type": "MONTHLY", "amount": 0.0,
      "currency": "EUR", "frequency": "MONTHLY", "waivable": false }
  ]
}
```

```http
201 Created
Content-Type: application/json
ETag: "0"

{
  "id": "5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b",
  "code": "SAVINGS_FLEX",
  "name": "Flexible Savings",
  "type": "SAVINGS",
  "currency": "EUR",
  "status": "DRAFT",
  "revision": 0,
  "fees": [ … ],
  "updatedAt": "2026-06-09T10:00:00Z"
}
```

Na `ProductRequest` jsou povinné jen `code`, `name`, `type`, `currency`; bohaté konfigurační bloky (`cardConfig`, `multiCurrencyConfig`, `overdraftConfig`, `termDepositConfig`, `savingsConfig`) jsou volitelné. Při create neuvedený `status` defaultuje na `DRAFT` a `isPublic` na `true`.

### Příklad — položka sazebníku

```http
GET /api/v1/fees?productCode=CURRENT_PERSONAL
```

```json
[
  {
    "id": "<canonical-product-uuid>:<feeId>",
    "code": "CURRENT_PERSONAL_FX_CONVERSION",
    "name": "FX Conversion",
    "type": "TRANSACTION",
    "amount": 1.5,
    "currency": "EUR",
    "frequency": "PERCENTAGE",
    "productId": "<canonical-product-uuid>",
    "productCode": "CURRENT_PERSONAL",
    "productName": "Personal Current Account",
    "status": "ACTIVE",
    "updatedAt": "2024-11-01T09:00:00Z"
  }
]
```

## Chybový model

Chyby nenalezeného produktu a duplicitního kódu produktu mapuje sdílený `DomainExceptionMapper`.
Odpovědi 404 a 409 zachovávají povinný legacy člen `error` se stávající zprávou a doplňují typované
členy `ProblemDetail`/`ApiError`. Stabilní kódy jsou `PRODUCT_NOT_FOUND` a
`PRODUCT_CODE_ALREADY_EXISTS`; klienti proto mohou přejít na `code`, aniž by během kompatibilního
okna ztratili legacy člen. Ostatní validační, lifecycle, precondition a konfliktní chyby katalogu
zachovávají stávající sdílené mapování. Validační chyby schématu ve v2 používají 422 se seřazenými
`{instancePath,schemaPath,keyword,message}` violations.

## Verzování

- Verzování v URL: kompatibilní `/api/v1`, nejnovější `/api/v2`.
- Verze OpenAPI kontraktu (`openapi.yaml:info.version`) je osa API kontraktu; jakákoli breaking změna ji musí zvednout dle klasifikace `oasdiff` a aktualizovat kontrakt + kontraktní test ([ADR 0048](../../../../docs/adr/0048-decouple-api-contract-version-from-service-release-version.md)).

## Publikovaná revize původního produktu (ADR-0341)

`GET /api/v2/legacy-products/{productId}/published-revision` určí publikovanou revizi katalogu pro bankovní produkt v1 podle jeho v1 identifikátoru, pro volající, kteří produkt znají jen podle `productId` účtu. Volitelný parametr `effectiveAt` určuje okamžik; bez něj se vrátí revize platná nyní. Volající si připne vrácené `id` revize a pozdější čtení používají připnutí, ne toto vyhledání. Pokud produkt neexistuje nebo žádná jeho revize ještě není publikovaná, vrací 404. Vyžaduje roli pro čtení katalogu. Verze kontraktu API je 2.5.0; změna je aditivní.

## Produktový IR a podepsaná publikace (ADR-0352)

Obsah revize může nést `behaviour`: spustitelné chování produktu jako dokument Product IR v1
(úrok, bonusový predikát nad historií událostí účtu, poplatky s výjimkami, splatnost termínovaného
vkladu a sankce za předčasný výběr). IR validuje při každém zápisu draftu sdílený parser z
`openbank-libs-domain`; neplatný dokument se nikdy nestane draftem (400) a `behaviour` je pokryto
`contentHash` i `approvalDigest` stejně jako zbytek obsahu.

Publikace revize s IR je samostatná akce čtyř očí, `catalog.publish-ir`:
`POST /api/v2/offerings/{offeringId}/revisions/{revisionId}/publish-ir` IR zvaliduje, spočítá
jeho kanonický `revisionHash`, získá podpis publikační cesty nad obálkou identity revize a uloží
oddělený podpis k revizi ve stejné transakci. Obálka je kanonický JSON polí `productCode`,
`revisionId`, `revisionNumber`, `irVersion` a `revisionHash` s doménovým štítkem
`openbank.product-revision-signature.v1`, takže podpis jednoho produktu nebo jedné revize nikdy
neprojde pod připnutím jiné, ani když dvě revize nesou shodné IR. Čtení jedné revize (`GET /api/v2/revisions/{id}`,
`GET /api/v2/products/{offeringId}`) ho vrací jako `irSignature` (`revisionHash`, `keyId`,
`algorithm`, `signature`, `signedAt`), stejně jako každý seznam revizí; `null` znamená nepodepsáno. Běžný `publish` revizi s `behaviour`
odmítne (409) a `publish-ir` odmítne revizi bez něj, takže revize s IR nikdy není publikována bez
podpisu. Autor a schvalovatel se musí lišit jako u každé publikace.

Zpětný test přecenění (ADR-0352 §11.4):
`POST /api/v2/offerings/{offeringId}/revisions/{revisionId}/backtest` přehraje volajícím dodané
zaznamenané portfolio (gramatika fixture `obp simulate`; každý krok je přesně
`{at, hook: "prePosting", posting: {kind, direction, amount}}` uvnitř rozsahu `from`..`to`, částka
je kladná a druh je pohyb klienta `DEPOSIT`, `WITHDRAWAL`, `CARD_PAYMENT`, `TRANSFER_OUT` nebo
`TRANSFER_IN`; `INTEREST`, `FEE` a `PENALTY` účtuje sama přehrávaná revize, takže jsou odmítnuty;
jakýkoli jiný člen kroku, posting nebo těla požadavku je odmítnut) pod výchozí revizí (standardně
publikovanou revizí s nejvyšším číslem, jejíž interval účinnosti zahrnuje současnost, nebo
`baselineRevisionId`) a pod touto revizí a vrátí kanonický dokument
`openbank.product-behaviour-diff.v1`, bajtově shodný s `obp diff --behavioural`. Je to akce
`catalog.author`, ne `catalog.read`, protože diff odhaluje chování nepublikovaného draftu; volat smí jen
ověřený člověk z řad zaměstnanců a strojovou identitu odmítne s 403 sama služba. Nic neukládá, nepodepisuje ani
nepublikuje. Rozpočet: portfolio do 262 144 znaků, 1 až 1 000 účtů, rozsah do 3 660 dní, účty × dny
do 200 000, do 1 000 kroků na účet; překročení je 400. Revize bez IR je 409, revize jiné nabídky nebo
nabídka bez publikované revize 404. Současně běží nejvýše dva zpětné testy na repliku (limit je v procesu, ne v celém clusteru), třetí na téže replice dostane 429 s `Retry-After`. Uložená revize, jejíž IR
už nejde načíst, je 409. Diff s `valid` = `false` je chyba interpretu a musí se zobrazit
jako chyba.

`POST /api/v2/offerings/{offeringId}/revisions/{revisionId}/explain` vysvětlí, proč revize vydala pro jeden účet dané instrukce. Tělo je `{"portfolio": {...}, "accountId", "from", "to"}` se stejnou gramatikou a limity jako backtest. Služba přehraje jeden účet stejným čistým interpretem a vrátí kanonický dokument `openbank.product-explain.v1`: pro každý den s výstupem každou instrukci s jejím `ruleId` a `irPath` (JSON pointer pravidla v kanonickém IR) a `rules`, mapu všech použitých pravidel. Studio dokument jen zobrazuje, IR samo nevyhodnocuje. Oprávnění, kódy chyb a limit dvou souběžných běhů jsou stejné jako u backtestu; `accountId`, které v portfoliu není, je `400`.

**Simulační brána na `publish-ir` (ADR-0352 §11.4).** Před podpisem publish-ir přehraje syntetické portfolio pod platnou publikovanou revizí (baseline) a pod kandidátem. Portfolio generuje katalog sám a volající ho nemůže zvolit ani zmenšit: má 250 účtů na jeden rok od dneška (UTC) a seed je odvozený z offeringu a obou hashů, takže stejné vstupy dají vždy stejný verdikt. Pokud kandidát nebo baseline rozděluje splátky, jsou účty úvěry s dlužnými poplatky, sankcí, úrokem a jistinou, splácené částečně, úplně i nad dlužnou částku; některé zůstanou nedoplacené, aby se změna pořadí splácení projevila. Mezi dvěma takovými revizemi je `thresholdCrossed` vždy 0, protože materialita počítá jen vkladové zůstatky; sledujte `changedAccounts`. Vkladová revize porovnávaná s úvěrovou se přehrává také na úvěrech, což ji prověří jen slabě. Druhy verdiktu:

- `FIRST_PUBLISH` (bez IR baseline): simulace musí být jen platná.
- `NEW_CONTRACTS`: potvrzení je nutné, když se výsledky liší nebo některý účet překročí materialitu.
- `REPRICE` (kandidát má hook `onParameterChange`): potvrzení je nutné, kdykoli se změní jakýkoli účet.

Pošlete `simulationAcknowledgement: {"reason"}` a přeneste hodnotu `reviewSha256` z náhledu do `simulationReviewSha256`. Potvrzující osobou je přihlášený checker. Katalog před podpisem ověří hash proti nově spočítanému verdiktu.

- 422 `PRODUCT_SIMULATION_INVALID`: nezachovaly se peníze. Odmítá se i s potvrzením.
- 422 `PRODUCT_SIMULATION_ACKNOWLEDGEMENT_REQUIRED`: verdikt vyžadoval potvrzení a chyběl jeho důvod nebo hash náhledu.
- 409 `PRODUCT_SIMULATION_STALE`: potvrzený verdikt už nesouhlasí nebo se před publikační transakcí změnila platná publikovaná revize. Před publikací zkontrolujte nový náhled.

Při odmítnutí se neuloží publikace ani její verdikt. Při úspěchu se verdikt a potvrzení ukládají s publikací (V26). `POST .../publish-simulation` verdikt ukáže bez uložení a `GET .../simulation-evidence` vrátí uložený záznam.

Podepisovatel se volí přes `openbank.catalog.ir-signing.mode`: `disabled` (výchozí; `publish-ir`
vrací 409 a nic se nepodepisuje), `openbao` (OpenBao Transit `sign` na vyhrazeném klíči; jediná
nasazovaná podoba) nebo `hmac` (adaptér se sdíleným tajemstvím přijímaný jen v režimech dev a
test; produkční start s ním odmítne nastartovat). `publish-ir` smí volat jen ověřený člověk;
služba to kontroluje sama, nezávisle na rozhodnutí OPA. Požadavek autora návrhu odmítne ještě
před simulací nebo podpisem. Konzument podpis ověřuje vlastním loaderem připnuté revize před vyhodnocením: připíná všech pět polí obálky a jakýkoli nesoulad, chybějící
kopie nebo neplatný podpis selže uzavřeně (žádné vyhodnocení, žádné účtování), každý jako vlastní
`outcome` metriky `openbank_product_revision_load_total` (`identity_mismatch` pro podvrženou
revizi); katalog je publikační autorita, nikdy závislost na účtovací
cestě. Verze kontraktu API je 2.9.0; změna je aditivní.

V režimu `openbao` se katalog přihlašuje přes Kubernetes auth roli `product-catalog-ir-signing`
jako vlastní ServiceAccount `product-catalog` a k OpenBao se připojuje jen přes TLS
(`https://openbao.vault.svc:8203`). `openbank.catalog.ir-signing.openbao.ca-file` určuje PEM CA,
které pro toto spojení důvěřuje (nasazení ukazuje na privátní CA z `internal-tls`); bez nastavení
platí výchozí trust store JVM. Transit klíč, politiku a roli zakládá runbook 0027, sekce
"Product IR signing".

**Polovina ML-DSA-87 (ADR-0403 D5, kontrakt 2.22.0).** `openbank.catalog.ir-signing.format` volí
`classical` (výchozí, beze změny chování) nebo `dual`. V režimu `dual` podepíše `publish-ir` tutéž
obálku identity revize ještě Transit klíčem OpenBao typu `mldsa-87`
(`openbank.catalog.ir-signing.ml-dsa.key-id`, OpenBao 2.7.0+). `irSignature` v odpovědi pak nese
`mlDsaKeyId` a `mlDsaSignature`: base64 surového čistého podpisu ML-DSA-87 o délce přesně 4627
bajtů. Katalog polovinu před uložením ověří veřejným klíčem z
`openbank.catalog.ir-signing.ml-dsa.public-key` (base64, surový klíč z Transit nebo SubjectPublicKeyInfo, jen z konfigurace).
Selže-li kterákoli polovina, publikace je odmítnuta.
Start služby `dual` odmítne v těchto případech:
- podepisování je `disabled`;
- `key-id` není uveden v `dual-required-key-ids` (značka klíče pro nový klasický klíč);
- `key-id` je uveden v `legacy-key-ids`;
- v režimu `openbao` chybí veřejný klíč nebo není ML-DSA-87.

V režimu `openbao` start navíc podepíše doménově oddělenou sondu a ověří ji, čímž prokáže typ
Transit klíče. Knihovní ověřovatel (`DualIrSignatureVerifier`) považuje za rozbitý klasický podpis
bez poloviny ML-DSA pod klíčem se značkou. Za rozbitou považuje i každou pouze klasickou revizi,
která následuje po první duální revizi produktu. Katalog duální podpis vydává; žádný konzument jej
zatím nevynucuje, protože billing, interest a simulace ověřují jen klasickou polovinu (#18533).

Těla požadavků katalogu se dekódují přísně: tělo s opakovaným klíčem JSON objektu je odmítnuto s `400`, poslední hodnota se tiše neprosadí. Limity 1 MiB a hloubky vnoření u těla IR lintu zůstávají beze změny.

### Řízené manifesty country-packů (ADR-0394 D7)

`POST /api/v2/country-pack-manifests` navrhne neměnný kanonický manifest pro přesnou kombinaci banky,
zřízení, hostitelské země, režimu, nabídky, kanálu a segmentu klienta. Odpověď vrátí ID manifestu a
`envelopeHash` podle RFC 8785; tento digest grant pasportu připíná jako `packSetDigest`.
`POST /api/v2/country-pack-manifests/{manifestId}/approve` vyžaduje očekávaný digest a nezávislého
schvalovatele. `GET /api/v2/country-pack-manifests/{manifestId}` vrátí kanonický snapshot a stav
schválení. Návrh vyžaduje oprávnění autora katalogu, schválení oprávnění publikace a oba zápisy silně
ověřenou identitu zaměstnance Admin UI. Návrh nese oddělený podpis Ed25519 nad malým hexadecimálním
`envelopeHash`; návrh i schválení jej ověří proti `openbank.catalog.country-pack-signing.public-key` a
každou přesnou trojici id/verze/hash balíčku proti `openbank.catalog.country-pack-registry`. Chybějící
důvěra, chybný podpis nebo neznámá reference se odmítnou; samotný požadavek nemůže určit důvěryhodný klíč.

Samotné schválení balíček neaktivuje. Návrh a schválení grantu, vydání permitu, první spotřebování
permitu i simulace přijetí vyžadují schválený snapshot přesného rozsahu grantu v příslušném okamžiku.
`effectiveFrom` obálky je inkluzivní a `effectiveUntil` exkluzivní. Schválený důkaz i jeho platnost jsou
neměnné. Prvek pole s hodnotou null je chyba validace požadavku (`400`). Žádný ACTIVE country-pack ani
právní důkaz VERIFIED se nezakládá.

Aditivní API country-packů a kontrolní/kódy odmítnutí pasportu publikuje kontrakt OpenAPI 2.29.0.

### Návrh pasportového grantu (ADR-0394)

`POST /api/v2/passport-grants` uloží na grant nakonfigurovanou domovskou zemi a zaznamená
distribuci `DIRECT`. Návrh, jehož `hostCountry` se rovná domovské zemi, je odmítnut 400 ještě
před zápisem; stejné pravidlo vynucuje CHECK z V23 v databázi. `CZ` je nově přípustný hostitel,
takže nasazení pro jinou domovskou zemi do něj může pasportovat. Služba nemá čtecí route pro
granty; granty se čtou přes event feed `passport-grant.changed` na `GET /api/v2/events`.

### Zákonné podmínky produktu (ADR-0405)

Schéma balíčku může v `pack.json` deklarovat `legalBinding`. Bankovní schéma
`org.openbank.banking.statutory-protection` v1 (chráněný účet, o.s.ř. §304c) to dělá: každá země trhu
musí mít jurisdikční balíček s požadavkem `protected-account-link` a dokud balíček obsahuje
`protected-account-fees`, nenulová cenová složka `FEE` (nebo neklasifikovaná `AMOUNT`) mimo
frekvenci `USAGE` je odmítnuta s `422` při založení, úpravě i publikaci revize. Dokud seznam
balíčku `protected-account-credit-facilities` obsahuje `forbidden`, je stejně odmítnuto
`features.overdraft` nastavené na true; debetní karta je povolena. Publikace je odmítnuta, dokud
je balíček kterékoli země trhu ve stavu `design`. Jurisdikční
balíčky se při sestavení přibalí z `openbank-libs/governance/legal-process`.

`GET /api/v2/offerings/{id}/legal-terms` (`catalog.read`) vrací podmínky jen pro čtení pro
produktové studio: `bound`, vazbu a pro každou zemi trhu revizi, stav a SHA-256 balíčku, vybrané
požadavky a parametry balíčku. Nevázaná nabídka vrací `bound: false`. Referenční seeder zakládá
`CZ_PROTECTED_ACCOUNT` (CZK, bez poplatků) pouze jako návrh.

`GET /api/v2/qualifying-offerings?capability=&country=[&effectiveAt=]` (`catalog.read`) vrací každou
nabídku na daném trhu, jejíž revize publikovaná a účinná v daném okamžiku (výchozí je teď) deklaruje
požadovanou schopnost, vždy i s touto revizí. `capability` a `country` jsou povinné; chybějící nebo
chybná hodnota vrací `400`. Když nic nevyhovuje, vrací se prázdný seznam. Endpoint nikdy nevybírá:
co znamená nula nebo více nabídek, rozhoduje volající, a account-service v obou případech účet
neotevře. Nabídka, která schopnost nedeklaruje, odpověď neovlivní. Uložená nabídka, která ji
deklaruje, ale nejde načíst, shodí celý požadavek, takže seznam nikdy není potichu kratší.
