# API a kontrakty

## Základní cesta

- **In-cluster base:** `http://openbank-aml-service:8117/api/v1` (aplikační port 8117)
- **OpenAPI spec:** [`/q/openapi`](http://localhost:8117/q/openapi)
- **Swagger UI:** [`/api/docs`](http://localhost:8117/api/docs) (`quarkus.swagger-ui.always-include=true`)
- **Verze API:** `v1` (`openbank.api.version=1`, prefix URL `/api/v1`)

> **Poznámka ke kontraktu:** zaregistrovaný `openapi.yaml` je vůči implementovanému `AmlCaseResource` částečně zastaralý — dokumentuje jiné názvy polí (např. `triggerType`/`riskScore`/`decision`) a jiný status enum (`SAR_FILED`, `NO_ACTION`, …). **Tato stránka dokumentuje kontrakt, který kód skutečně poskytuje.** OpenAPI dokument je třeba znovu sesynchronizovat s resourcem (sledováno jako follow-up).

## Autentizace a autorizace

Všechny endpointy vyžadují **Keycloak Bearer token** (realm `openbank`, OIDC). Mutující operace jsou role-gated přes `@RolesAllowed`:

| Endpoint | Vyžadovaná role |
|---|---|
| `POST /api/v1/aml/cases` | `ROLE_OPERATOR`, `ROLE_ADMIN` nebo `ROLE_COMPLIANCE` |
| `GET /api/v1/aml/cases` / `GET .../{caseId}` | autentizovaný (bez extra role) |
| `PUT /api/v1/aml/cases/{caseId}/decision` | `ROLE_OPERATOR`, `ROLE_ADMIN` nebo `ROLE_COMPLIANCE` |

Decision endpoint navíc nese `@Authorize(action = "amlCase.updateDecision", resource = "#caseId")` — kontrola OPA politiky přes sidecar PDP (ADR-0034). Autorizace je ve výchozím stavu **advisory** (`authz.enforce=false`): zamítnutí se logují na WARN a požadavek přesto projde; přepne se přes `AUTHZ_ENFORCE=true`.

### Produkční mTLS listener

API AML případů a jeho podcesty vyžadují OIDC bearer autentizaci na běžném HTTP
listeneru i na mTLS listeneru, i kdyby nová cesta postrádala anotaci role.
Důvěryhodný klientský certifikát ověřuje pouze TLS spojení; volající musí poslat
i bearer token. Požadavek s certifikátem bez bearer tokenu vrací 401, zatímco bez
důvěryhodného certifikátu selže TLS handshake ještě před HTTP. Veřejné informační
a konfigurační endpointy a zdravotní sondy zůstávají dostupné bez bearer tokenu.
Požadavky na role endpointů a autorizační kontroly OPA platí i nadále.

## Idempotence

`POST /api/v1/aml/cases` **vyžaduje** hlavičku:

```
Idempotency-Key: <klíč generovaný klientem>
```

Pravidla:
- Hlavička musí být neprázdná (jinak je požadavek odmítnut).
- Klíč je cachován v Redis. Replay se stejným klíčem vrátí cachovanou odpověď s hlavičkou `X-Idempotency-Replayed: true`.
- Klíč je rovněž perzistován jako unikátní sloupec `idempotency_key` na řádku případu — opakovaný create znovu použije existující případ místo vytvoření duplikátu. (Onboarding konzument používá jako klíč `"<partyId>:CUSTOMER_ONBOARDING"`.)

Klíče začínající `aml-` a končící `-FRAUD_REVIEW` jsou vyhrazené vlastní ověřené
strojové identitě služby domestic-payment. Ostatní volající dostanou 403, i když jinak
smějí zakládat AML případy nebo opakovat uloženou odpověď. Kontrola identity proběhne
před rezervací či přehráním odpovědi v Redis; běžné klíče případů se chovají stejně jako dosud.

## Endpointy

### Založení AML případu

```http
POST /api/v1/aml/cases
Content-Type: application/json
Authorization: Bearer <token>
Idempotency-Key: 5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b

{
  "partyId": "f0a1...uuid",
  "accountId": null,
  "transactionId": null,
  "customerReference": "CUST-00042",
  "screeningType": "TRANSACTION_MONITORING",
  "riskLevel": "HIGH",
  "alertCode": "TXN_THRESHOLD",
  "alertDetail": "Souhrn > 15k EUR / 24h",
  "matchedEntity": null
}
```

```http
201 Created
Location: /api/v1/aml/cases/{caseId}
Content-Type: application/json

{
  "id": "...uuid",
  "idempotencyKey": "5e9f8b6a-...",
  "partyId": "f0a1...uuid",
  "accountId": null,
  "transactionId": null,
  "customerReference": "CUST-00042",
  "screeningType": "TRANSACTION_MONITORING",
  "riskLevel": "HIGH",
  "status": "UNDER_REVIEW",
  "alertCode": "TXN_THRESHOLD",
  "alertDetail": "Souhrn > 15k EUR / 24h",
  "matchedEntity": null,
  "decisionReason": null,
  "assignedAnalyst": null,
  "decidedBy": null,
  "screenedAt": "2026-06-09T10:42:13Z",
  "decidedAt": null,
  "createdAt": "2026-06-09T10:42:13Z",
  "updatedAt": "2026-06-09T10:42:13Z"
}
```

- `screeningType` ∈ `CUSTOMER_ONBOARDING | TRANSACTION_MONITORING | PERIODIC_REVIEW | MANUAL_INVESTIGATION`
- `riskLevel` ∈ `LOW | MEDIUM | HIGH | CRITICAL` — `HIGH`/`CRITICAL` zakládají `UNDER_REVIEW`, `LOW`/`MEDIUM` zakládají `OPEN`.
- **Vedlejší efekty:** řádek `aml_outbox` s `aml.case.created.v1`; dispatcher publikuje do Kafky během vteřin.

### Získání AML případu

```http
GET /api/v1/aml/cases/{caseId}
```
`200 OK` s tělem případu, nebo `404` pokud id neexistuje.

### Výpis AML případů

```http
GET /api/v1/aml/cases?status=UNDER_REVIEW&partyId=...&screeningType=TRANSACTION_MONITORING&limit=50&offset=0
```
Všechny query parametry volitelné. `limit` výchozí 50 (server clampuje na 1..200); `offset` výchozí 0. Vrací JSON pole těl případů.

### Aktualizace rozhodnutí

```http
PUT /api/v1/aml/cases/{caseId}/decision
Content-Type: application/json

{
  "targetStatus": "CLEARED",
  "decisionReason": "Po přezkumu žádná nepříznivá shoda",
  "assignedAnalyst": "analyst-7",
  "decidedBy": "analyst-7"
}
```

- `targetStatus` musí být platný přechod z aktuálního stavu (viz stavový automat v [02 — Architektura](./02-architecture.md)).
- `decidedBy` v těle se **ignoruje** (zastaralé): rozhodujícím je přihlášený volající (ADR-0371). `decisionReason` je povinné při `targetStatus = BLOCKED`.
- Případ otevřený vyhodnocením balíčku (nikoli případ `TRANSACTION_MONITORING` otevřený platebním kanálem) lze zde pouze převést do `UNDER_REVIEW`; uzavření nebo eskalace vrací 409 a jde přes návrh dispozice (níže). Volajícímu bez `ROLE_COMPLIANCE` takový případ vrací 404 a v seznamu chybí. Každá odpověď případu nese `requiresFourEyesDisposition` (true právě u takového případu), aby klient věděl, jaký postup nabídnout, dřív než officer napíše zdůvodnění.
- Každá odpověď případu nese `movementService`: službu, která případ otevřela, převzatou z její ověřené strojové identity, nikdy z požadavku (`openbank-domestic-payment`, `openbank-sepa-payment`, `openbank-sepa-instant`, `openbank-fx-service`). `transactionId` je identifikátor v TÉTO službě (platba nebo konverze), klient jej tedy dohledává tam. `null` znamená případ založený personálem, samotnou aml-service, nebo před zavedením tohoto pole (starší řádky nelze doplnit).
- **Vedlejší efekty:** přechod + událost `aml.case.status_changed.v1` se commitují atomicky přes outbox.

### Rozhodnutí o případu pozdržené platby (čtyři oči, ADR-0374 bod 3)

Případ, který otevřel příjem pozdržených plateb (`origin = PAYMENT_HOLD_INTAKE`), svým rozhodnutím pozdrženou platbu uvolní nebo zamítne, proto o něm rozhodují dva analytici. Když platební cesta uvede, kdo platbu vytvořil, tato osoba nesmí navrhnout ani potvrdit (409). Dokud tato osoba není známa, protože platební cesta neuvedla nikoho nebo jen účet bez osoby za ním, nelze případ uvolnit (409). Zamítnout ho lze. Tvůrce `service-account-` se považuje za známého. `PUT /decision` u takového případu odmítne `CLEARED` a `BLOCKED` kódem 409 a odkáže na cesty níže; `UNDER_REVIEW` a `ESCALATED` zůstávají jednokrokové.

| Metoda | Cesta | Akce | Výsledek |
|---|---|---|---|
| `POST` | `/api/v1/aml/cases/{caseId}/hold-decision/proposal` | `amlCase.holdDecision.propose` | 201. Tělo `{"outcome":"CLEAR"\|"BLOCK","reason":"..."}`. Zaznamená, kdo co navrhl, vázáno na osobu navrhovatele (claim `person_id`), platí 24 h; stav se nemění, žádná událost. Nový návrh je odmítnut (409), dokud jiný čeká; může následovat po stažení nebo vypršení. |
| `GET` | `/api/v1/aml/cases/{caseId}/hold-decision/proposal` | `amlCase.read` | Čekající návrh; 404, pokud žádný není. |
| `POST` | `/api/v1/aml/cases/{caseId}/hold-decision/withdrawal` | `amlCase.holdDecision.withdraw` | 200 s návrhem. Stáhnout jej může jen osoba navrhovatele (z kteréhokoli jejího účtu), jinak 409. Žádná událost. |
| `POST` | `/api/v1/aml/cases/{caseId}/hold-decision/confirmation` | `amlCase.holdDecision.confirm` | 200 s případem. Volající musí být jiná OSOBA než navrhovatel (`person_id`, takže druhý účet navrhovatele je odmítnut), mít druhý faktor (`amr` obsahuje `otp`) a zopakovat čekající, nevypršený výsledek i důvod, jinak 409. Převede případ do `CLEARED` (CLEAR) nebo `BLOCKED` (BLOCK) a zapíše `aml.case.status_changed.v1` s `origin`. |

Oba zápisy vyžadují `ROLE_COMPLIANCE` a token člověka z řad zaměstnanců: servisní účet s touto rolí dostane 403. Navrhovatel i potvrzovatel jsou autentizovaní volající, nikdy pole těla požadavku. Pravidlo je v agregátu `AmlCase`, takže žádná cesta nerozhodne takový případ jedním analytikem. Všechny ostatní případy si zachovávají své cesty, odpovědi i události beze změny.

## Model chyb

Jednotně přes `openbank-libs` `ApiError` (`{ correlationId, status, code, message }`):

| HTTP | code | Kdy |
|---|---|---|
| 400 | validation | chybějící `Idempotency-Key`, špatná hodnota enumu, vadné tělo |
| 401 | unauthorized | chybějící / neplatný token |
| 403 | forbidden | chybějící role nebo OPA deny (při enforce) |
| 404 | `not-found` | `AmlCaseNotFoundException` — id případu neexistuje |
| 409 | `conflict` | `InvalidAmlCaseStateTransitionException` — neplatný přechod stavu |
| 500 | internal-error | neočekávaná chyba (s correlationId pro podporu) |

## Události

Odchozí topic: `openbank.aml.events` (JSON; partition key = aggregate id případu; hlavičky `ce-id` / `idempotency-key` / `ce-type`).

| Typ události | Spouštěč | Payload (klíčová pole) |
|---|---|---|
| `aml.case.created.v1` | `POST /aml/cases` nebo onboarding konzument | caseId, idempotencyKey, partyId, accountId, transactionId, customerReference, screeningType, riskLevel, status, alertCode, matchedEntity, occurredAt, origin (jen příjem pozdržených plateb) |
| `aml.case.status_changed.v1` | `PUT .../decision` | caseId, partyId, previousStatus, newStatus, decisionReason, assignedAnalyst, decidedBy, occurredAt, transactionId, alertCode, idempotencyKey |

Příchozí topic: `openbank.party.events` — konzumace `PARTY_CREATED` (skupina `openbank-aml-service`, `auto.offset.reset=earliest`).

Události jsou **append-only**; opravy se dělají následným přechodovým eventem, ne přepsáním.

## Zpětná kompatibilita

- **Verze API v URL** (`/api/v1/...`). Breaking změny ⇒ `/api/v2/...`. Dvě verzovací osy (release `version.txt` vs `openapi.yaml:info.version`) jsou nezávislé (ADR-0048).
- **Verze události v příponě typu** (`...v1`). Evoluce schématu je aditivní (volitelná pole); breaking změny dostanou novou příponu verze.
- **OpenAPI diff** v CI proti `main` — ale pozor, výše popsaný drift specifikace je nutné nejprve smířit.


## Dispozice monitoringu a oznámení podezřelého obchodu (ADR-0371)

Pouze `ROLE_COMPLIANCE`, pouze lidé. Každý aktér je přihlášený volající. Úplná schémata jsou v `openapi.yaml`.

| Metoda a cesta | Akce | Poznámky |
|---|---|---|
| `POST /api/v1/aml/monitoring/cases/{caseId}/disposition-proposals` | `amlMonitoring.propose` | `disposition` `CLEAR` nebo `REPORT`, `outcomeCode` ze slovníku výsledků; jeden otevřený návrh na případ |
| `POST /api/v1/aml/monitoring/disposition-proposals/{proposalId}/decision` | `amlMonitoring.decide` | druhá, jiná osoba; navrhovatel dostane 422 |
| `GET /api/v1/aml/monitoring/disposition-proposals` | `amlMonitoring.inspect` | návrhy čekající na rozhodnutí |
| `GET /api/v1/aml/monitoring/outcomes` | `amlMonitoring.inspect` | slovník výsledků, proti kterému se ověřuje `outcomeCode` (id, revize, hash, kód/popis/význam); klienti nabízejí tyto kódy, místo aby drželi vlastní kopii |
| `POST /api/v1/aml/reports` | `amlReport.draft` | odkazuje na vlastní monitorovací případy a zaúčtované pohyby strany |
| `GET /api/v1/aml/reports`, `GET /api/v1/aml/reports/{reportId}` | `amlReport.inspect` | |
| `POST /api/v1/aml/reports/{reportId}/approval` | `amlReport.approve` | druhá, jiná osoba; autor dostane 422 |
| `POST /api/v1/aml/reports/{reportId}/filing` | `amlReport.file` | zaznamená podání provedené **mimo** tento systém: reference, okamžik, kód výsledku |
| `POST /api/v1/aml/reports/{reportId}/withdrawal` | `amlReport.withdraw` | pouze před podáním; vyžaduje kód výsledku |

- Neznámý `outcomeCode` vrací 400. Kódy jsou data (`aml/decision-outcomes.provisional.json`), ne výčet v API.
- Služba nic žádnému úřadu neodesílá. `FILED` znamená, že jmenovaný pracovník zaznamenal podání.
- Záznam o podání je doklad od FAÚ: `filingReference` je registrační číslo FAÚ, `filedAt` čas podání u FAÚ (ne v budoucnu, ne před schválením) a volitelný `receiptSha256` je hexadecimální SHA-256 potvrzenky FAÚ (64 hex znaků, ukládá se malými písmeny, čte se jako `filingReceiptSha256`; jinak 400).
- `aml.report.state_changed.v1` na `openbank.aml.events` nese pouze `reportId`, `state` a `occurredAt`.
