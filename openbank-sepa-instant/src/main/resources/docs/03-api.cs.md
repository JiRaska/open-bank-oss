# API

REST kontrakt služby `openbank-sepa-instant`. Formální kontrakt žije v [`openapi.yaml`](../openapi.yaml) (`info.version 1.1.0`, OpenAPI 3.1.0). Major verze v URL je `/api/v{N}` s `openbank.api.version = "1"` (ADR-0048). Swagger UI je na `/api/docs`.

> Poznámka: zdrojový `openapi.yaml` a nasazený `SctInstResource` mírně driftují (viz poznámka "Drift" na konci). Endpointy níže jsou dokumentovány z **reálného kódu resource**, který je autoritativní pro chování.

## Základní cesta

`/api/v1/sepa-instant`

## Endpointy

### `POST /api/v1/sepa-instant` — Submit platby

Odešle SCT Inst platbu. Před uvolněním synchronně prověří jména plátce a příjemce (ADR-0032).

- **Hlavičky:** `Idempotency-Key` (volitelná; fallback na pole `idempotencyKey` v těle).
- **Tělo požadavku** (`SubmitSctInstRequest`):

  | Pole | Typ | Poznámka |
  |---|---|---|
  | `idempotencyKey` | string | povinné (hlavička nebo tělo) |
  | `debtorAccountId` | uuid | povinné |
  | `debtorIban` | string | povinné |
  | `debtorName` | string | povinné — prověřováno |
  | `creditorIban` | string | povinné |
  | `creditorName` | string | povinné — prověřováno |
  | `creditorBic` | string? | volitelné |
  | `amount` | number | povinné |
  | `currency` | string | výchozí `EUR` |
  | `remittanceInfo` | string? | volitelné |
  | `endToEndId` | string | povinné |

- **Odpověď:** `201 Created` s `SctInstPaymentResponse`. `status` odráží výsledek prověrky: `PROCESSING` (CLEAR), `PENDING` (REVIEW / výpadek prověrky / zadržení schématem) nebo `REJECTED` (BLOCK / sankční zásah). Je-li odeslání do schématu zapnuté, platba se uloží a nárokuje dřív, než odejde pacs.008. Čekající pacs.002 (`RCVD`/`ACSP`) zůstává `PENDING`.

### `GET /api/v1/sepa-instant` — Seznam všech plateb

Vrací všechny platby jako `SctInstPaymentResponse[]`. `200 OK`.

### `GET /api/v1/sepa-instant/{paymentId}` — Detail podle id

`paymentId` je UUID. `200 OK` s `SctInstPaymentResponse`, nebo `404` při nenalezení.

### `GET /api/v1/sepa-instant/debtor/{debtorAccountId}` — Seznam podle plátce

Query parametry: `page` (výchozí `0`), `size` (výchozí `20`). Vrací `SctInstPaymentResponse[]`. `200 OK`.

### `POST /api/v1/sepa-instant/{paymentId}/recall` — Recall

Vrátí **SETTLED** platbu. Chráněno `@Authorize(action = "sctInstPayment.recall", resource = "#paymentId")` (ADR-0034 OPA).

- **Tělo požadavku** (`RecallRequest`): `{ "reason": "FRAUD" | "DUPLICATE" | "WRONG_AMOUNT" | "WRONG_BENEFICIARY" }`.
- **Odpověď:** `200 OK` s aktualizovaným `SctInstPaymentResponse` (`status = RECALLED`), vydá `SctInstPaymentRecalled`.
- **Chyby:** `400`, není-li platba ve stavu `SETTLED`; `404` při nenalezení.

## Tvar odpovědi — `SctInstPaymentResponse`

| Pole | Typ |
|---|---|
| `paymentId` | uuid |
| `status` | string (`PENDING`/`PROCESSING`/`SETTLED`/`REJECTED`/`TIMEOUT`/`RECALLED`) |
| `debtorIban` | string |
| `creditorIban` | string |
| `amount` | number |
| `currency` | string |
| `endToEndId` | string |
| `executionTimeoutAt` | date-time? |
| `settledAt` | date-time? |
| `createdAt` | date-time |
| `schemeDispatchedAt` | date-time? |

## Idempotence

`Idempotency-Key` (hlavička, nebo `idempotencyKey` v těle) je vynucen **unique constraintem** na `sct_inst_payments.idempotency_key`. Řádek se vloží před voláním schématu, takže dva souběžné submitty nemohou odeslat oba. Při opakovaném submitu se stejným klíčem služba vrátí již uloženou platbu — žádná druhá prověrka, žádná duplicitní událost — pokud předchozí pokus neprokázal, že nic neodešlo, nárok nebyl uvolněn a nevypršel instantní limit. Pak se znovu odešle stejné `paymentId`. Platba s nastaveným `schemeDispatchedAt` se znovu neodesílá.

## Model chyb

Chyby se vrací jako malý JSON objekt přes exception mappery:

```json
{ "error": "Only SETTLED payments can be recalled" }
```

- `404 Not Found` — neznámé `paymentId` (`NotFoundMapper`).
- `400 Bad Request` — neplatný přechod stavu, např. recall nezúčtované platby (`BadRequestMapper`).
- `400 Bad Request` při odeslání — dvojici `amount` + `currency` nelze vyjádřit jako kernel `Money` (#11912).
  Odmítne se hned na vstupu, dřív než proběhne screening, vznikne řádek, event nebo volání dál, a Idempotency-Key
  zůstane volný. Tělo je platformní RFC 9457 `ProblemDetail` s položkou `violations[]`, která jmenuje pole:
  - `AMOUNT_SCALE_EXCEEDED` — částka má víc desetinných míst, než měna dovoluje (např. `1.005 EUR`);
  - `CURRENCY_UNSUPPORTED` — nejde o kód ISO 4217 s dílčí jednotkou (např. `XYZ`, `XAU`, prázdná hodnota);
  - `VALIDATION_ERROR` — částka je mimo rozsah (víc než 19 celých číslic).
- `400 Bad Request` při odeslání, kód `CURRENCY_NOT_ALLOWED` (#11913) — měna je platný kód ISO 4217, ale není
  to `EUR`. SCT Inst je čistě eurové schéma (ekvivalentní důvod ISO 20022: `AM03` NotAllowedCurrency), takže
  `USD`, `CZK`, `GBP` a každá jiná měna než EUR se odmítne na stejném vstupu, po kontrole `Money` a před
  screeningem, uložením, idempotencí, eventy i pacs.008. Položka `violations[]` jmenuje pole `currency`;
  odmítnutá hodnota se nevrací.
  Měna malými písmeny nebo s mezerami (`eur`, `" EUR "`) se převede na `EUR`. Částky se vrací a posílají
  v přesnosti měny (`10.50`, ne `10.500000`).

(`openapi.yaml` deklaruje schéma `ApiError { code, message }`; nasazené mappery vydávají `{ error }`. Za autoritativní berte chování resource.)

## Verzování

- **Verze URL/API kontraktu:** `/api/v1`, `openapi.yaml info.version = 1.1.0` (osa API kontraktu, ADR-0048).
- **Release verze:** `version.txt = 0.2.0` (nezávislá release osa, vlastní release-please).
- Hlavičky `X-API-Version` / `X-Service-Version` a `/api/v1/info` obsluhuje `openbank-libs`.

## Poznámka k driftu

Zacommitovaný `openapi.yaml` uvádí tělo submitu bez `idempotencyKey`/`debtorIban`/`debtorName`, používá jiný enum stavů (`SUBMITTED/ACCEPTED/SETTLED/REJECTED/RECALLED`), deklaruje stránkování seznamu plátce jako `limit`/`offset` a lokální server na portu `8111`. Běžící služba používá `page`/`size`, enum `PENDING/PROCESSING/SETTLED/REJECTED/TIMEOUT/RECALLED` a port `8127`. Sjednocení kontraktu s implementací je TBD follow-up.

## Platby třetích stran (#15016)

psd2-service (`service-account-openbank-psd2`, `ROLE_API`) zakládá platby za klienta, který je schválil u třetí
strany, a čte je zpět. Žádný jiný volající s `ROLE_API` tato práva nezískává.

- Jeho `Idempotency-Key` má vždy tvar `psd2-payment:<uuid>`. Každý jiný volající s touto předponou dostane 403.
- `GET /api/v1/sepa-instant/{paymentId}` vrátí 404 pro platbu založenou pod jiným klíčem.
- `GET /api/v1/sepa-instant/third-party/{initiationId}` vrátí `FOUND` a id platby, nebo `UNKNOWN`. `UNKNOWN` není konečná
  odpověď: běžící podání se může ještě uložit, volající proto opakuje se stejným klíčem, nebo čeká.

Vlastnictví a stav účtu a schválení klientem ověřuje psd2-service před voláním; účty, které nevlastní fyzická osoba, odmítá. Před povolením klienta je nutné na tyto platby uplatnit zákaznické platební limity.
