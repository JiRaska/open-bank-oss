# API a kontrakty

REST kontrakt je publikován jako OpenAPI ([`src/main/resources/openapi.yaml`](../openapi.yaml), `info.version: 1.1.0`) a servírován za běhu. URL major (`/api/v1`) je svázán s `openbank.api.version = 1` (ADR-0048). Tvary endpointů níže vycházejí z `SepaPaymentResource` a DTO.

> **Poznámka ke kontraktu:** přiložený `openapi.yaml` je na pár místech mírně pozadu za kódem (uvádí hodnoty stavového enumu `PENDING/RECALLED` a tělo chyby `code/message` a zastaralý lokální server port `8102`). Autoritativní chování je to, co implementují `SepaPaymentResource`, `SepaPaymentDtos` a `ExceptionMappers`, popsané zde. Sladění specifikace je vedeno jako follow-up.

## Základní cesta

- **Port aplikace:** `8115`; **management port:** `8085` (root-path `/q`)
- **Základní cesta:** `/api/v1/sepa-payments`
- **OpenAPI spec:** `/q/openapi` · **Swagger UI:** `/api/docs` (konfig `quarkus.swagger-ui.path`)

## Autentizace a autorizace

Všechny endpointy vyžadují **Keycloak Bearer token** (realm `openbank`). Role jsou gateovány per endpoint:

| Endpoint | Povolené role |
|---|---|
| `POST /sepa-payments` | `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS` |
| `GET /sepa-payments/{id}` | `ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS` |
| `GET /sepa-payments` | `ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`, `ROLE_API` |
| `PATCH /sepa-payments/{id}/status` | `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS` |

Stavový přechod je navíc střežen OPA přes `@Authorize(action = "sepaPayment.transitionStatus", resource = "#paymentId")` — defaultně advisory, vynucováno při `AUTHZ_ENFORCE=true` (ADR-0034).

## Idempotence

`POST /sepa-payments` **vyžaduje** hlavičku:

```
Idempotency-Key: <klientem-generované-uuid>
```

Pravidla:
- Prázdný klíč je odmítnut (`400`).
- Při zásahu v cache je dříve uložená odpověď přehrána s hlavičkou `X-Idempotency-Replayed: true` (Redis `IdempotencyStore`).
- Use-case navíc deduplikuje podle `idempotency_key` (UNIQUE v DB) a vrací existující platbu, takže retry nikdy nevytvoří duplicitní převod.

## Endpointy

### Vytvoření SEPA platby

```http
POST /api/v1/sepa-payments
Content-Type: application/json
Authorization: Bearer <token>
Idempotency-Key: 5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b

{
  "type": "SCT",
  "debtorAccountId": "11111111-1111-1111-1111-111111111111",
  "debtorIban": "CZ6508000000192000145399",
  "debtorName": "Alice Debtor",
  "creditorIban": "DE89370400440532013000",
  "creditorName": "Bob Creditor",
  "creditorBic": "COBADEFFXXX",
  "amount": 1250.00,
  "currency": "EUR",
  "remittanceInfo": "Faktura 2026-0042",
  "endToEndId": "E2E-2026-0042"
}
```

```http
201 Created
Location: /api/v1/sepa-payments/<paymentId>

{
  "id": "…",
  "type": "SCT",
  "status": "VALIDATED",            // nebo RECEIVED (drženo) / REJECTED (sankční zásah)
  "debtorAccountId": "…",
  "creditorIban": "DE89370400440532013000",
  "amount": 1250.00,
  "currency": "EUR",
  "endToEndId": "E2E-2026-0042",
  "rejectReason": null,
  "createdAt": "2026-06-09T10:42:13Z",
  "updatedAt": "2026-06-09T10:42:13Z"
}
```

**Finální stav odráží synchronní verdikt screeningu** (ADR-0032): `VALIDATED` (čistý), `RECEIVED` (drženo k přezkoumání nebo při výpadku screeningu) nebo `REJECTED` s `rejectReason=SANCTIONS_HIT`. `endToEndId` se generuje, pokud je vynecháno.

**Side-effecty:** řádek `sepa_payment_outbox` s `sepa.payment.created` (a `sepa.payment.status-changed`, když verdikt změní stav); AML případ otevřený v `aml-service` při zásahu/zadržení.

### Získání platby

```http
GET /api/v1/sepa-payments/{paymentId}
→ 200 OK SepaPaymentResponse  |  404 pokud nenalezeno
```

### Výpis plateb

```http
GET /api/v1/sepa-payments?status=VALIDATED&debtorAccountId=…&limit=50&offset=0
→ 200 OK [SepaPaymentResponse]
```

`limit` je ořezán na 1..200, `offset` na ≥ 0. `status` přijímá doménové hodnoty níže.

### Přechod stavu

```http
PATCH /api/v1/sepa-payments/{paymentId}/status
{ "targetStatus": "PROCESSING", "rejectReason": null, "rejectDetail": null }
→ 200 OK SepaPaymentResponse  |  409 při neplatném přechodu
```

`REJECTED` vyžaduje `rejectReason`.

Platbu, která už mohla odejít do schématu, nelze zrušit a do stavu `REJECTED` ji převede jen zamítnutí schématem (#19423). Oba požadavky vrátí 409 ve stavu `VALIDATED`, jakmile byla platba odeslána, a také u platby, kterou ověřila starší verze. Přechod `PROCESSING` → `REJECTED` vrátí také 409: schéma tuto platbu přijalo, takže skončí ve stavu `COMPLETED`, nebo po pacs.004 ve stavu `RETURNED`.

## Stavový model

```
RECEIVED ──► VALIDATED ──► PROCESSING ──► COMPLETED
   │             │              │
   ├─► REJECTED  ├─► REJECTED   ├─► REJECTED
   ├─► CANCELLED ├─► CANCELLED  └─► RETURNED
   │
(COMPLETED / REJECTED / RETURNED / CANCELLED jsou terminální)
```

`HELD` je platba zadržená před odesláním (ADR-0374). Může následovat jen po `RECEIVED` a skončí jako `VALIDATED`, nebo `REJECTED`. Endpoint pro změnu stavu zadržení nenastaví ani neukončí: oba požadavky vrátí 409. Zákaznické rozhraní (customer-edge) a psd2-service vidí místo `HELD` stav `RECEIVED`. Zatím se žádná platba nezadržuje: kontroly, které ji zadrží, přijdou s pozdější verzí.

`SepaRejectReason` ∈ `INSUFFICIENT_FUNDS · INVALID_IBAN · ACCOUNT_CLOSED · BENEFICIARY_ACCOUNT_CLOSED · ACCOUNT_FROZEN · INVALID_BIC · AMOUNT_LIMIT_EXCEEDED · AML_HOLD · SANCTIONS_HIT · DEBTOR_ACCOUNT_BLOCKED · TECHNICAL_ERROR · DECLINED`.

`BENEFICIARY_ACCOUNT_CLOSED` znamená, že schéma odpovědělo AC04. Nastaví ho jen tato odpověď; změna stavu s tímto důvodem dostane 400. `ACCOUNT_CLOSED` neříká, čí účet je zrušený, a mohou ho zapsat zaměstnanci. `DEBTOR_ACCOUNT_BLOCKED` znamená, že account-service před odesláním nepovolil odepsání z účtu plátce. Zákaznické rozhraní (customer-edge) vidí jen `INSUFFICIENT_FUNDS`, `INVALID_IBAN`, `INVALID_BIC`, `BENEFICIARY_ACCOUNT_CLOSED`, `AMOUNT_LIMIT_EXCEEDED` a `TECHNICAL_ERROR`; místo jiného důvodu vidí `DECLINED` a `rejectDetail` má vždy null; `DECLINED` se k platbě nikdy neukládá. Ostatní volající vidí uložený důvod.

## Model chyb

Sjednoceno přes `openbank-libs` `ApiError` (`correlationId`, `status`, `code`, `message`):

| HTTP | code | Kdy |
|---|---|---|
| 400 | (bad request) | prázdný `Idempotency-Key`, neplatná hodnota enumu |
| 400 | `CURRENCY_NOT_ALLOWED` | jen při vytvoření (#11931): `currency` je platný kód ISO 4217, ale není to `EUR`. SCT je čistě eurové schéma (ekvivalentní důvod ISO 20022: `AM03` NotAllowedCurrency), takže `USD`, `CZK`, `GBP` a každá jiná měna než EUR se odmítne po kontrole `Money` a před rezervací Idempotency-Key — nic se neuloží, nescreenuje ani neemituje a klíč zůstává volný. Položka `violations[]` jmenuje pole `currency`; odmítnutá hodnota se nevrací. `eur` se převede na `EUR`. |
| 401 | unauthorized | chybějící / neplatný token |
| 403 | forbidden | chybí role, nebo OPA deny (enforce mód) |
| 404 | `NOT_FOUND` | id platby neexistuje (`SepaPaymentNotFoundMapper`) |
| 409 | `CONFLICT` | neplatný stavový přechod (`InvalidSepaPaymentStateTransitionMapper`), souběžná změna, nebo zrušení či zamítnutí platby, která už mohla odejít do schématu (#19423) |

## Události

Topic: `openbank.sepa.payment.events` (JSON, vyprazdňováno z outboxu).

| Typ události | Spouštěč | Payload (klíčová pole) |
|---|---|---|
| `sepa.payment.created` | `POST /sepa-payments` | paymentId, idempotencyKey, type, status, debtorAccountId, debtorIban, creditorIban, amount, currency, endToEndId, occurredAt |
| `sepa.payment.status-changed` | verdikt screeningu nebo `PATCH …/status` | paymentId, previousStatus, newStatus, rejectReason, rejectDetail, occurredAt |

Události jsou append-only; korekce se provádějí kompenzačním stavovým přechodem, ne přepisem.

## Zpětná kompatibilita

- **Verze API v URL** (`/api/v1/...`); breaking změna ⇒ `/api/v2/...` (ADR-0048, klasifikováno z `oasdiff`).
- **Evoluce událostí** je aditivní (jen volitelná pole); breaking změna ⇒ nový topic.

## Platby třetích stran (#15016)

psd2-service (`service-account-openbank-psd2`, `ROLE_API`) zakládá platby za klienta, který je schválil u třetí
strany, a čte je zpět. Žádný jiný volající s `ROLE_API` tato práva nezískává.

- Jeho `Idempotency-Key` má vždy tvar `psd2-payment:<uuid>`. Každý jiný volající s touto předponou dostane 403.
- `GET /api/v1/sepa-payments/{paymentId}` vrátí 404 pro platbu založenou pod jiným klíčem. Důvod zamítnutí platby se nedozví.
- `GET /api/v1/sepa-payments/third-party/{initiationId}` vrátí `FOUND` a id platby, nebo `UNKNOWN`. `UNKNOWN` není konečná
  odpověď: běžící podání se může ještě uložit, volající proto opakuje se stejným klíčem, nebo čeká.

Vlastnictví a stav účtu a schválení klientem ověřuje psd2-service před voláním; účty, které nevlastní fyzická osoba, odmítá. Před povolením klienta je nutné na tyto platby uplatnit zákaznické platební limity.

## Pokyny připravené pracovníkem

Pracovník vloží jeden návrh přes `POST /api/v1/sepa-payments/operator-proposals`. Služba vrátí číslo návrhu a otisk pokynu.
Další pracovník s odlišnou ověřenou identitou načte kontrolní údaje přes `GET /api/v1/sepa-payments/operator-proposals/{id}`.
Při rozhodnutí přes `POST /api/v1/sepa-payments/operator-proposals/{id}/decision` zadá stejné údaje ze zdrojového dokladu.
Oba lidé potřebují ověřený identifikátor osoby a vícefaktorové přihlášení. Schválený pokyn čeká na samostatný podpis
konkrétní transakce. Služba na těchto cestách peníze neodešle. Při ztrátě odpovědi nejprve ověřte stav ve frontě.

Přes `/approvals/{id}/review` kontrolor načte pozastavenou změnu stavu a potvrdí její otisk, akci a čas vzniku.
Schválení změny stavu původního příkazu a rozhodnutí o nepodepsaném návrhu používají samostatné postupy.
Pokud se odpověď ztratí, porovnejte stav ve službě a v záznamu schválení. Neposílejte pokyn znovu naslepo.
