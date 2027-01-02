# API

REST kontrakt je formalizován v [`openapi.yaml`](../openapi.yaml) (OpenAPI 3.1.0, `info.version 1.48.0`). Swagger UI je dostupné na `/api/docs`. Všechny cesty jsou verzované pod `/api/v1` (ADR-0048: OpenAPI `major` == `openbank.api.version` == URL `/api/v{N}`).

Základní cesta: `/api/v1/lending`. Všechny endpointy vyžadují Keycloak bearer JWT (`bearerAuth`).

V produkci používá `/api/*` na běžném HTTP i na mTLS portu 8443 autentizační mechanismus bearer.
Port 8443 nadále vyžaduje důvěryhodný klientský certifikát při TLS handshake, ale samotný
certifikát volajícího k API nepřihlásí: požadavek s certifikátem a bez bearer tokenu vrací 401.
Platný bearer token poskytuje identitu pro API. Kontrola rolí na trasách zůstává povinná;
zamítavé rozhodnutí OPA blokuje požadavek jen při `AUTHZ_ENFORCE=true` (`authz.enforce` má
výchozí hodnotu `false`). Autentizace přenosu tak zůstává oddělená od identity v API, aniž by
se změnilo stávající nastavení autorizace.

## Autorizace

Třída resource je role-gated; **jednající principal je vždy ověřený JWT subjekt** (`SecurityIdentity.principal.name`), nikdy pole z requestu. Role na úrovni třídy: `ROLE_LENDING_OFFICER`, `ROLE_CREDIT_RISK`, `ROLE_COMPLIANCE`, `ROLE_ADMIN`. Per-endpoint override toto zužuje:

| Endpoint | Metoda | Role | Poznámky |
|---|---|---|---|
| `/applications` | `POST` | (role třídy) | Podání žádosti (maker). 201 / 400 |
| `/applications` | `GET` | (role třídy) | Seznam žádostí dle `partyId` (povinný query) |
| `/applications/{id}` | `GET` | (role třídy) | 200 / 404 |
| `/applications/{id}/advance` | `POST` | (role třídy) | Posun o jeden krok; nelze opustit `FOUR_EYES` ani pokračovat po rozhodnutí bez zaznamenaného schvalovatele. 200 / 409 / 422 |
| `/applications/{id}/decision` | `POST` | `ROLE_CREDIT_RISK`, `ROLE_ADMIN` | Rozhodnutí ve `FOUR_EYES` (checker). Musí se lišit od navrhovatele. 200 / 409 |
| `/applications/{id}/disburse` | `POST` | `ROLE_LENDING_OFFICER`, `ROLE_ADMIN` | Čerpání ve `READY_TO_DISBURSE` se zaznamenaným rozhodnutím. Čerpající se musí lišit od navrhovatele i schvalovatele. 201 / 409 |
| `/loans` | `GET` | (role třídy) | Seznam úvěrů dle `partyId` (povinný query). Každý řádek nese `outstandingPrincipal`, dosud dluženou jistinu; null znamená, že ji lending neumí uvést (odepsaný úvěr nebo chybějící splátkový kalendář), nikdy nulu |
| `/parties/{partyId}/arrears` | `GET` | `ROLE_API` | Zda je některý otevřený úvěr strany po splatnosti v účetním dni banky. Tělo je `{"overdue": boolean}`. Uzavřené, vypořádané, zrušené, stažené a odepsané úvěry se nepočítají. Engagement smaže `ARREARS` jen když toto čtení uspěje a `overdue` je false. |
| `/parties/{partyId}/open-credit` | `GET` | servisní účet party-service | Zda má strana úvěr, žádost nebo přezkum zamítnuté žádosti, který není ukončený. Tělo je `{"open": boolean}`. Uzavřený a zrušený úvěr je ukončený, odepsaný ne. Party-service odmítne GDPR výmaz, když je odpověď `true` nebo chybí. |
| `/loan-book` | `GET` | `ROLE_API`, `ROLE_CREDIT_RISK`, `ROLE_ADMIN` | Úvěry v knize k `asOf` (volitelný, výchozí je dnešek v UTC) s úrokovými podmínkami a zbývajícími splátkami. `ifrs9Stage` je poslední zaznamenaný stupeň bez ohledu na datum. `assessmentAtAsOf` je stupeň a dny po splatnosti, které zaznamenal provisioningový cyklus přímo pro den `asOf`; null znamená, že cyklus toho dne úvěr nezahrnul. Čte ho AnaCredit ke konci měsíce (#9890). Vždy celá kniha, nebo chyba, nikdy část. 200 / 400 / 403 |
| `/reporting/exposure-quality` | `GET` | servisní účet finrep-service, `ROLE_CREDIT_RISK`, `ROLE_ADMIN` | Zaznamenaný stupeň, dny po splatnosti, úleva a úvěrová ztráta knihy k `asOf` (povinný), sečtené. Bez identifikátorů úvěrů a stran. Úvěry bez hodnocení k danému dni se jen počítají. 200 / 400 / 403 |
| `/reporting/allowance-movements` | `GET` | servisní účet finrep-service, `ROLE_CREDIT_RISK`, `ROLE_ADMIN` | Zaznamenané pohyby opravné položky po stupních od `from` do `to` (oba povinné, včetně) a přesuny mezi stupni, sečtené. Bez identifikátorů úvěrů a stran. Co záznamy nerozliší, se jen počítá. 200 / 400 / 403 |
| `/loans/{id}` | `GET` | (role třídy) | 200 / 404 |
| `/loans/{id}/schedule` | `GET` | (role třídy) | Splátkový kalendář |
| `/loans/{id}/installments/{installmentId}/repay` | `POST` | (role třídy) | Uhradit vše, co ze splátky zbývá, i před splatností. 200 / 409 |
| `/loans/{id}/repayments` | `POST` | (role třídy) | Uhradit částku ze splatného dluhu (viz níže). Vyžaduje `Idempotency-Key`. 201 / 400 / 404 / 409 / 503 |
| `/loans/{id}/writeoff` | `POST` | `ROLE_CREDIT_RISK`, `ROLE_COMPLIANCE`, `ROLE_ADMIN` | Odepsat zbývající expozici. 200 / 409 |
| `/loans/{id}/collateral` | `POST` | (role třídy) | Evidovat zajištění. 201 / 400 |
| `/loans/{id}/collateral` | `GET` | (role třídy) | Seznam zajištění |
| `/loans/{id}/provisioning` | `GET` | `ROLE_CREDIT_RISK`, `ROLE_COMPLIANCE`, `ROLE_ADMIN` | IFRS 9 stage + ECL. Volitelný `asOf` (datum). 200 / 404 |

Naplánovaný měsíční cyklus IFRS 9 provisioningu (ADR-0028 Fáze 3, `ProvisioningCycleScheduler`) **není** v tomto přírůstku spouštěn přes REST — běží pouze podle `lending.provisioning.cycle.every`. `GET /loans/{id}/provisioning` zůstává on-demand, nepersistovaným čtením; persistovaná historie po období, kterou zatím nevystavuje, žije v `loan_provisioning` (zatím bez read endpointu — přirozený malý follow-up).

## Čtyřoč princip / segregace odpovědností

Vznik úvěru je řetězec maker-checker-disburser vynucený na serveru (ADR-0028 D5, EBA/GL/2020/06):

```
maker (POST /applications)           → žádost SUBMITTED, proposed_by = JWT subjekt
advance                              → FOUR_EYES, potom čeká na výslovné rozhodnutí
checker (POST .../decision)          → OFFERED nebo DECLINED, decided_by = JWT subjekt
                                        409 pokud decided_by == proposed_by
advance po rozhodnutí                → READY_TO_DISBURSE jen se zaznamenaným schvalovatelem
disburser (POST .../disburse)        → DISBURSED + úvěr zaúčtován
                                        409 pokud disburser == proposed_by nebo decided_by
```

Rozhodnutí lze přijmout pouze ve stavu `FOUR_EYES`; čerpání pouze ve stavu
`READY_TO_DISBURSE`. Obecný `advance` ve `FOUR_EYES` vrací
`409 FOUR_EYES_DECISION_REQUIRED`. Žádost za tímto bodem bez zaznamenaného schvalovatele
vrací při posunu nebo čerpání `409 FOUR_EYES_DECISION_MISSING`. Zamítnutý příkaz nemění stav a
zapisuje samostatnou outbox událost `credit.application.transition.refused`, aby jej čtenář
historie nepovažoval za provedený přechod.

## Request schémata (vybrané)

- **LoanApplicationRequest** — `partyId` (uuid), `requestedAmount` (Money), `nominalAnnualRate` (number), `termPeriods` (int), `periodsPerYear` (int, výchozí 12), `method` (`ANNUITY`|`EQUAL_PRINCIPAL`|`BULLET`, výchozí ANNUITY), `firstDueDate` (date). **Žádné `proposedBy`** — maker je JWT subjekt.
- **DecisionRequest** — `approve` (bool, povinné), `reason` (string, nullable). **Žádné `decidedBy`** — checker je JWT subjekt.
- **CollateralRequest** — `type` (string), `description` (nullable), `marketValue` (Money), `haircut` (number, výchozí 0, validováno na `[0,1]`).
- **WriteOffRequest** — `reason` (string, nullable). Jednající principal je JWT subjekt.
- **Money v požadavku** — publikované schéma zůstává `{ amount: number, currency: ISO-4217 }`. Čtečka zachovává také kompatibilitu s desetinným řetězcem a starším vnořeným tvarem měny.
- **Money v odpovědi** — dosavadní tvar je `{ amount: number, currency: { code: "EUR", defaultFractionDigits: 2 }, isNonNegative: boolean, isZero: boolean, isNegative: boolean, isPositive: boolean }`. Schéma OpenAPI `MoneyResponse` jej popisuje samostatně, aby generovaný klient nepovažoval vstupní řetězec měny za zaručený tvar odpovědi.
- **Splátkový kalendář a výsledek splátky** — `LoanInstallment` používá stejný tvar `MoneyResponse` pro počáteční zůstatek, jistinu, úrok, splátku a konečný zůstatek.
- **Kompenzace po další úhradě** — jistina splacená až po vystavení vyčíslení sníží kompenzaci, kterou vypořádání zaúčtuje, a to poměrně a se zaokrouhlením na celé centy dolů. Uložené vyčíslení se nemění a nikdy se nezaúčtuje víc, než kolik v něm bylo. Skutečně účtovanou kompenzaci ukazuje zápis v hlavní knize `settle-<id vyčíslení>-compensation`; když klesne na nulu, zápis nevznikne.
- **Další peněžní odpovědi** — nabídka předčasného splacení obsahuje pět polí `MoneyResponse`; zajištění takto vrací `marketValue`. Přechody stavu úvěru vracejí `Loan` s jistinou `MoneyResponse` a postup či rozhodnutí o žádosti vrací `LoanApplicationResponse` s požadovanou částkou.

Validace (aplikační služba): požadovaná částka musí být kladná, term ≥ 1 období, nominální sazba ≥ 0, identita navrhovatele neprázdná, haircut v `[0,1]`.

## Idempotence

CORS povoluje hlavičku `Idempotency-Key` a služba má nakonfigurovaný Redis klient pro idempotenční plumbing (přes libs). Na **hranici ledgeru** je idempotence vnitřní: reference ekonomické události každého zápisu (např. `loan:<id>:disbursement`, `loan:<id>:inst:<n>:accrual`) se použije jako `idempotencyKey` ledgeru, takže opakování kolabuje do jediného zápisu. Akruální průchod je idempotentní přes řádkový příznak `interest_accrued`.

## Chybový model

Starší chyby vrací `application/json` ve tvaru `{ "error": "<zpráva>" }`.
Kódovaná zamítnutí čtyřoč vrací `{ "error": "<kód>", "message": "<popis>" }`;
tělo neobsahuje identitu navrhovatele, schvalovatele ani čerpajícího. Mapování stavů v `LendingResource`:

- `400 Bad Request` — selhání validace při vytvoření (`applyForLoan`, `registerCollateral`).
- `404 Not Found` — neznámá žádost / úvěr (a při selhání lookup v `provisioning`).
- `409 Conflict` — nelegální přechod stavu nebo porušení čtyřoč / segregace odpovědností.
  Kódovaná zamítnutí používají `FOUR_EYES_DECISION_REQUIRED`, `FOUR_EYES_DECISION_MISSING`
  nebo `SEGREGATION_OF_DUTIES` (advance, decision, disburse).
- `201 Created` — žádost přijata, úvěr načerpán, zajištění evidováno.
- `200 OK` — čtení, rozhodnutí aplikováno, splátka zaznamenána, odpis, snímek opravných položek.

## Verzování

URL cesta `/api/v1/...`; hlavičky `X-API-Version` / `X-Service-Version` a `/api/v1/info` poskytuje `openbank-libs`. Verze OpenAPI kontraktu (`info.version`) je osa API kontraktu (ADR-0048), nezávislá na release verzi `version.txt`.

## Lidské přezkoumání zamítnutí enginem

Zákazník, jehož žádost rozhodovací engine zamítl, může požádat o posouzení člověkem a rozhodne o něm člověk. Zatím není podporováno: vyjádřit vlastní názor, napadnout zamítnutí vlastním vyjádřením a dostat důvod výsledku. Zamítnutá žádost zůstává `DECLINED` (koncový stav, ADR-0211 D1); přezkum je samostatný záznam.

| Endpoint | Metoda | Volající | Poznámky |
|---|---|---|---|
| `/intake/applications/{id}/decline-review` | `POST` | pouze principál customer-edge (`lending.intake`) | Žadatel (z `X-Customer-Party-Id`) žádá; povinný `Idempotency-Key`. 201 první žádost, 200 opakování (tentýž přezkum), 404 cizí žádost, 409 `NOT_ENGINE_DECLINE` / `REVIEW_WINDOW_ELAPSED` |
| `/decline-reviews` | `GET` | `ROLE_CREDIT_RISK`, `ROLE_ADMIN` (lidé) | Čekající přezkumy od nejstaršího, s důvody a verzemi politik zaznamenanými enginem |
| `/decline-reviews/{id}/decision` | `POST` | `ROLE_CREDIT_RISK`, `ROLE_ADMIN` (lidé) | `{outcome: CONFIRMED\|OVERTURNED, reason}`. Důvod povinný (10-512 znaků). Povinný `Idempotency-Key` (opakování vrátí 409 `REVIEW_ALREADY_DECIDED`). 409 `REVIEW_ALREADY_DECIDED` / `SELF_REVIEW` (jen když se jméno principála rovná party id; mapování zaměstnance na party neexistuje) / `SUCCESSOR_NOT_ORIGINABLE` (převrácení, které by příjem žádostí dnes odmítl; revize zůstává otevřená). Nástupce dostane přepočtené datum první splátky a dnešní compliance balíček, ale ponechá původní sazbu a nemá vlastní vyhodnocení enginem |

- **Přezkoumat lze jen zamítnutí enginem**: `DECLINED` s uloženým výsledkem enginu `DECLINE` a bez zaznamenaného lidského rozhodovatele. Zamítnutí učiněné nebo potvrzené člověkem se nevrací.
- Záznam opakování je vázán na stranu zákazníka. Stejný klíč téže strany vrátí původní odpověď, nový klíč vrátí existující přezkum.
- **Nejvýše jednou na žádost** (unikátní ve schématu); opakování vrátí existující přezkum. Lhůta je `lending.decline-review.window-days` (env `LENDING_DECLINE_REVIEW_WINDOW_DAYS`, **výchozí 30**) od času vyhodnocení enginem.
- **Posuzovatel není vázán výsledkem enginu**, ale vidí ho: důvody a verze politik se uloží do přezkumu při podání. Posuzovatel se zaznamenává jménem principála z JWT. Jediná kontrola střetu zájmů je, že se toto jméno musí lišit od party id žadatele. Zaměstnance s party nic nespojuje, takže posuzovatel, který je zároveň žadatelem, se nepozná.
- **CONFIRMED** zaznamená lidské rozhodnutí, nic jiného se nemění. **OVERTURNED** zamítnutou žádost neoživí: otevře *nástupnickou* žádost ve `FOUR_EYES` (přenesená fakta, bez důkazů enginu), propojenou oběma směry (`loan_decline_review.successor_application_id`, `loan_application.predecessor_application_id`), posuzovatel je zapsán jako navrhovatel. Úvěrové rozhodnutí pak činí stávající čtyři oči, jejichž schvalovatel se musí lišit od navrhovatele, takže posuzovatel schvalovat nemůže.
- **Události** (outbox, `schemaVersion` 1, jen identifikátory a strojové kódy, nikdy volný text posuzovatele): `credit.decline_review.requested`, `.confirmed`, `.overturned`; přehodnocení navíc vydá `credit.application.transition` pro nástupce.
- **Co vidí zákazník**: jen stav přezkumu. Opakovaná žádost s novým klíčem vrátí aktuální stav.
- **Než to nabídne aplikace**: zákaznická aplikace nesmí přezkum nabízet, dokud zákazník nemůže připojit vyjádření, které posuzovatel uvidí.
- **Klienti**: tyto endpointy slouží customer-edge a nástrojům pro zaměstnance. Zda jsou v daném prostředí dostupné zákazníkům nebo posuzovatelům, záleží na tam nasazených verzích customer-edge a admin-ui.

## Identita volajícího customer-edge

`POST /api/v1/lending/intake/quotes` bere stranu zákazníka z `CustomerContext.scope` nad hlavičkou `X-Customer-Party-Id`. Volající jednající za zákazníka, který hlavičku vynechá nebo pošle hodnotu, jež není UUID, dostane 400 a cenu nedostane. Kontrola pojmenovaného principála customer-edge se nemění.

## Úhrada částky (ADR-0264 fáze D)

`POST /loans/{id}/repayments` přijímá `{"amount": Money}`. Splatná je neuhrazená část každé splátky,
jejíž datum splatnosti není po účetním dni banky. Částka se dělí v pořadí úhrad úvěru, které se při
vzniku úvěru zkopírovalo z revize katalogu: jedna složka přes všechny splatné splátky od nejstarší, pak
další. Složka, kterou pořadí neuvádí, se nikdy nehradí. Úvěr bez připnutého pořadí používá
`FEES, PENALTY, INTEREST, PRINCIPAL`. Lending dnes neúčtuje k úvěrům poplatky ani sankce, takže u těchto
dvou složek není nikdy nic splatné.

| Stav | `error` | Význam |
|---|---|---|
| 201 | | Dokončeno. Opakování stejného klíče vrátí stejný doklad s `X-Idempotency-Replayed: true` |
| 409 | `REPAYMENT_EXCEEDS_DUE` | Více, než je splatné; nic se nestrhlo. Pro předčasné splacení je vyčíslení |
| 409 | `REPAYMENT_IN_PROGRESS` | Jiná úhrada úvěru není dokončená; nejdřív zopakujte tu |
| 409 | `SETTLEMENT_IN_PROGRESS`, `WITHDRAWAL_IN_PROGRESS` | Vypořádání nebo odstoupení úvěru není dokončené; nejdřív ho dokončete |
| 409 | `LOAN_NOT_REPAYABLE` | Úvěr je uzavřený, vypořádaný, odstoupený, zrušený, odepsaný nebo se právě stornuje |
| 409 | `NO_DEBIT_ACCOUNT`, `DEBIT_REFUSED` | Dlužníkovi se nic nestrhlo. Pro daný klíč konečné; použijte nový |
| 409 | `IDEMPOTENCY_KEY_REUSED` | Klíč patří úhradě jiné částky |
| 503 | `REPAYMENT_INCOMPLETE` | Zapsáno, ale nedokončeno; peníze se mohly pohnout. Opakujte se stejným klíčem, nebo ponechte úloze obnovy |

`POST /loans/{id}/installments/{installmentId}/repay` odpoví na nedokončenou úhradu stejným tělem se stavem 503.
Jakmile ji dokončí úloha obnovy, zopakované volání vrátí 409, protože splátka už je uhrazená.

Chybějící krytí obvykle nejdřív vrátí 503, ne 409. Platba se o blokaci pokouší déle než šest sekund, než to
vzdá, a lending čeká tři. Zopakujte požadavek se stejným klíčem asi po deseti sekundách: vrátí 409
`DEBIT_REFUSED`. Když ho nikdo nezopakuje, odmítnutí zapíše úloha obnovy.

## Opakování vypořádání nebo odstoupení

`POST /loans/{id}/settle` a `POST /loans/{id}/withdrawal` určí částky jednou a uloží je před prvním zápisem
do hlavní knihy. Stav 503 znamená, že jsou uložené a možná zčásti zaúčtované. Zopakujte stejný požadavek,
nebo ho ponechte úloze obnovy: zaúčtuje přesně uložené částky, i když mezitím vypršelo vyčíslení nebo lhůta
pro odstoupení.

| Stav | `error` | Význam |
|---|---|---|
| 503 | `SETTLEMENT_INCOMPLETE`, `WITHDRAWAL_INCOMPLETE` | Uloženo, ale nedokončeno; požadavek zopakujte |
| 409 | `SETTLEMENT_IN_PROGRESS`, `WITHDRAWAL_IN_PROGRESS` | Mezitím přišel jiný krok ukončení; nic se nezměnilo |

Do té doby vracejí 409 také oba endpointy pro úhradu, odpis a změna splátkového kalendáře. Každé jiné
odmítnutí kroku ukončení zůstává 422. Jakmile vypořádání dokončí úloha obnovy, zopakovaný požadavek vrátí
422, protože úvěr už je uzavřený; ověřte to čtením úvěru.
