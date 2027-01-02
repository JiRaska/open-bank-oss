# API & kontrakty

REST kontrakt je formalizován v [`openapi.yaml`](../openapi.yaml) (OpenAPI 3.1.0, `info.version: 1.1.0`). Hlavní verze v URL (`/api/v1`) je osa API kontraktu (ADR-0048) a je nezávislá na release verzi služby (`version.txt`).

## Základní cesta

- **Báze v clusteru:** `http://openbank-domestic-payment:8116/api/v1`
- **OpenAPI spec:** `/q/openapi`
- **Swagger UI:** `/api/docs` (`quarkus.swagger-ui.path`, always-included)

## Autentizace

Všechny endpointy vyžadují **Keycloak Bearer token** (realm `openbank`, RS256 JWT). Role podle endpointu:

| Endpoint | Povolené role |
|---|---|
| `POST /domestic-payments` | `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS` |
| `GET /domestic-payments/{paymentId}` | `ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS` |
| `GET /domestic-payments` | `ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`, `ROLE_API` |
| `PATCH /domestic-payments/{paymentId}/status` | `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS` + `@Authorize(action="domesticPayment.transitionStatus")` (OPA, ADR-0034) |

Při vytvoření platby následuje po kontrole role a OPA kontrola rozsahu iniciátora (ADR-0335 D5). Účet služby penzijního klienta se rozpozná pouze z ověřeného JWT s neprázdným subjektem, `azp` odpovídajícím tomuto klientovi a `preferred_username` odpovídajícím `service-account-<azp>`; smí odepisovat jen z nakonfigurovaného penzijního účtu. Účet služby edge klienta potřebuje pro obecný rozsah také `ROLE_OPERATOR`. Zaměstnanecký token získá obecný rozsah jen s povolenou rolí a ověřenými údaji interaktivního uživatele. Samotná role, uživatelské jméno podobné účtu služby ani neznámý strojový klient obecné vytvoření platby nepovolují.

OIDC je vypnuté pouze v profilech `%dev` a `%test`.

## Idempotence

`POST /domestic-payments` **vyžaduje** hlavičku:

```
Idempotency-Key: <klientem-generovaný-unikátní-klíč>
```

Pravidla:
- Prázdný klíč nebo klíč delší než 128 znaků je odmítnut (`400`).
- Postgres atomicky sváže klíč s SHA-256 normalizovaného příkazu a identity aktéra, spolu s platbou a outbox událostí.
- Přesný replay vrátí trvalou platbu s `X-Idempotency-Replayed: true`; změněný požadavek nebo starší řádek bez ověřitelného otisku vrátí `409 IDEMPOTENCY_KEY_REUSED` (`application/problem+json`). Redis není autoritou pro založení platby. U neověřitelného staršího řádku neopakujte požadavek s novým klíčem: první pokus mohl být uložen, takže výsledek musí určit lookup stavu platby / operátorská rekonciliace.

## Klíčové endpointy

### Založit tuzemskou platbu

```http
POST /api/v1/domestic-payments
Content-Type: application/json
Authorization: Bearer <token>
Idempotency-Key: 5e9f8b6a-7c3d-4e1f-9a2b-1c8f7e6d5a4b

{
  "debtorAccountId": "f0c1...-uuid",
  "debtorAccountNumber": "19-2000145399",
  "debtorBankCode": "0800",
  "debtorName": "Jan Novák",
  "creditorAccountNumber": "123456788",
  "creditorBankCode": "0100",
  "creditorName": "ČEZ a.s.",
  "amount": 1500.00,
  "currency": "CZK",
  "variableSymbol": "1234567890",
  "specificSymbol": null,
  "constantSymbol": "0308",
  "messageForPayee": "Faktura 2026-01",
  "priority": "STANDARD",
  "transferScope": "INTERNAL_CLIENT",
  "technicalAccountCode": null,
  "statementLabel": null,
  "endToEndId": null
}
```

```http
201 Created
Location: /api/v1/domestic-payments/{paymentId}
Content-Type: application/json

{
  "id": "…uuid…",
  "status": "VALIDATED",      // nebo RECEIVED (drženo k revizi / screening nedostupný) / REJECTED (sankční zásah)
  "debtorAccountId": "…",
  "creditorAccountNumber": "123456788",
  "creditorBankCode": "0100",
  "amount": 1500.00,
  "currency": "CZK",
  "endToEndId": "DOMS1716...",
  "rejectReason": null,
  "createdAt": "2026-06-09T10:42:13Z"
}
```

**Poznámky:**
- Vrácený `status` odráží výsledek synchronního screeningu (viz [02 — Architektura](./02-architecture.md)): `VALIDATED` (čisté), `RECEIVED` (drženo k revizi nebo screening nedostupný), nebo `REJECTED` s `rejectReason=SANCTIONS_HIT`.
- `endToEndId` se vygeneruje, pokud není dodán (`DOM<iniciála-priority><epoch-millis><rand>`).
- `transferScope=TECHNICAL_ACCOUNT` vyžaduje `technicalAccountCode`.
- Účet plátce i příjemce (`předčíslí-číslo` + 4místný kód banky) musí být vydatelný český účet: nejvýše 6 číslic předčíslí a 10 číslic čísla, obě části musí splnit kontrolu modulo 11 dle vyhlášky ČNB 169/2011. Jinak požadavek skončí 400 `VALIDATION_ERROR` s názvem pole, ještě před svázáním `Idempotency-Key`. Totéž platí pro položky konceptů hromadných plateb a pro delegovanou platbu (#16748). Adaptér schématu skládá IBAN jako `CZ` + kontrolní číslice + `kódBanky(4)` + `předčíslí(6)` + `číslo(10)`. Uložená platba s účtem, který pravidlo nesplní, se neodešle a skončí `REJECTED` s `INVALID_ACCOUNT_NUMBER` (ISO důvod `AC01`). Interní příjemce, jehož zveřejněný standing říká `mayCredit: false`, se také neodešle: skončí `REJECTED` s `BENEFICIARY_ACCOUNT_CLOSED` (ISO důvod `AC04`). Platí to pro `CLOSED`, `FROZEN` a `PENDING_ACTIVATION`. Chybějící standing není odmítnutí; settlement a transaction-service se zeptají znovu (#19363).
- Ve stejné transakci se zapíše outbox událost `domestic.payment.created`; pokud screening platbu přepne, následuje událost `domestic.payment.status-changed`.

### Získat platbu

```http
GET /api/v1/domestic-payments/{paymentId}
→ 200 (DomesticPaymentResponse) | 404 (ApiError NOT_FOUND)
```

### Vypsat platby

```http
GET /api/v1/domestic-payments?status=VALIDATED&debtorAccountId={uuid}&limit=50&offset=0
→ 200 [DomesticPaymentResponse]
```

`limit` je omezen do `1..200`; `offset` na `>= 0`.

### Přechod stavu

```http
PATCH /api/v1/domestic-payments/{paymentId}/status
{
  "targetStatus": "SENT_TO_CLEARING",
  "rejectReason": null,          // povinné, když targetStatus = REJECTED
  "rejectDetail": null
}
→ 200 (aktualizovaný DomesticPaymentResponse) | 404 | 409 (nelegální přechod)
```

Stavový automat (`DomesticPayment.canTransitionTo`):

```
RECEIVED         → VALIDATED | REJECTED | CANCELLED
VALIDATED        → SENT_TO_CLEARING | REJECTED | CANCELLED
SENT_TO_CLEARING → SETTLED | RETURNED | REJECTED
SETTLED / REJECTED / RETURNED / CANCELLED → (terminální)
```

`REJECTED` vyžaduje `rejectReason` (např. `SANCTIONS_HIT`, `AML_HOLD`, `INSUFFICIENT_FUNDS`, `AMOUNT_LIMIT_EXCEEDED`, …). `submittedAt` se razítkuje při prvním přechodu mimo `RECEIVED`; `settledAt` při `SETTLED`/`RETURNED`/`CANCELLED`.

Operátorské `REJECTED` nebo `CANCELLED` skončí 409, dokud je nastavené `scheme_dispatched_at` a platba ještě není `SENT_TO_CLEARING`. Platba už mohla odejít do schématu, takže stav zůstane. Kontrola běží pod stejným zámkem řádku jako nárok na odeslání. Po přijetí schématem zůstává přechod ze `SENT_TO_CLEARING` na `REJECTED` postupem pro nevyřešeného příjemce v runbooku 0032.

### Koncepty firemních hromadných plateb

`/api/v1/business-payment-batches` uchovává koncepty jedné firmy. Důvěryhodná
customer-edge služba volá endpoint se služebním tokenem a `X-Customer-Party-Id`;
zápisy navíc nesou identitu člověka v `X-Actor-Party-Id`. Ostatní volající jsou
odmítnuti. Koncept obsahuje 1–100 položek v CZK, serverem vypočtený počet a součet
v nejmenších jednotkách, revizi a časová razítka. Nemá endpoint pro odeslání a
neprovádí převod peněz.

Založení vyžaduje `Idempotency-Key` a ukládá hash kanonického těla. Přesné opakování
vrací 200 s původním konceptem, jiné tělo pod stejným klíčem 409. Seznam má nejvýše
20 konceptů na stránku a detail nejvýše 20 položek. Nahrazení všech položek vyžaduje
`If-Match` s aktuální revizí; zastaralá revize vrací 409. Struktury úspěšných odpovědí
jsou v `openapi.yaml`.

## Chybový model

Chyby používají `ApiError` z `openbank-libs` (`{ correlationId, status, code, message }`):

| HTTP | code | Kdy |
|---|---|---|
| 400 | (validace) | chybějící `Idempotency-Key`, vadné tělo / enum |
| 400 | `AMOUNT_SCALE_EXCEEDED` / `CURRENCY_UNSUPPORTED` / `VALIDATION_ERROR` | `amount` + `currency` nelze sestavit jako kernel `Money` (více desetinných míst, než měna dovoluje, např. `100.005 CZK`; není kód ISO 4217 s dílčí jednotkou; chybí nebo je mimo rozsah), nebo je částka nulová či záporná (#11604). Odmítnuto před vyhledáním `Idempotency-Key`: nic se neuloží a opravený požadavek se stejným klíčem projde |
| 400 | `CURRENCY_NOT_ALLOWED` | Platná měna jiná než CZK je na tuzemské platební cestě odmítnuta (#12059), včetně převodů na technický účet. Kontrola proběhne před navázáním `Idempotency-Key`; nic se neuloží a opravený požadavek v CZK se stejným klíčem projde. `violations[]` uvádí `currency` bez opakování hodnoty. |
| 401 | unauthorized | chybějící / neplatný token |
| 403 | forbidden | chybí role pro endpoint (nebo OPA deny v enforce módu) |
| 404 | `NOT_FOUND` | id platby neexistuje (`DomesticPaymentNotFoundException`) |
| 409 | `CONFLICT` | nelegální přechod stavu (`InvalidDomesticPaymentStateTransitionException`) |


### Škála částky při čtení (#11604)

Sloupec `amount` zůstává `NUMERIC(20,6)`; služba jej načítá do kernel `Money` ve škále dílčí jednotky
měny. Odpovědi, události `domestic.payment.*` i potvrzení platby proto nesou `100.50` tam, kde dříve
ukazovaly škálu sloupce (`100.500000`) nebo zápis z požadavku (`100.5`). Hodnoty jsou číselně shodné;
mění se jen textová podoba.

## Ověření identity penzijního iniciátora platby (#12448)

Penzijní volající získá oprávnění k vymezenému účtu plátce jen tehdy, když ověřený JWT patří
servisnímu účtu klienta `openbank-pension`: obsahuje `sub`, jeho `azp` označuje tohoto klienta
a `preferred_username` odpovídá `service-account-openbank-pension`. JWT předtím ověřuje
Quarkus OIDC. Samotná shoda jména principalu toto oprávnění nezakládá. Chybějící nebo neplatná
konfigurace účtu nepovolí žádnou platbu v tomto vymezeném rozsahu. Dosavadní rozhodování podle
rolí personálu zůstává oddělené; běžný volající s `ROLE_API` tento rozsah nezíská.

## Události

Topic: `openbank.domestic.payment.events` (Kafka, JSON, kanál `events-out`).

| Typ události | Spouštěč | Payload (klíčová pole) |
|---|---|---|
| `domestic.payment.created` | `POST /domestic-payments` | paymentId, idempotencyKey, status, debtorAccountId, účet+banka plátce/příjemce, amount, currency, priority, endToEndId, occurredAt |
| `domestic.payment.status-changed` | jakýkoliv perzistovaný přechod | paymentId, previousStatus, newStatus, rejectReason, rejectDetail, occurredAt, settledAt (perzistovaný čas přechodu do SETTLED, do zúčtování null; není to čas vzniku události) |

Události jsou **append-only**; opravy se dělají novou status-changed událostí, ne přepsáním.

## Zpětná kompatibilita

- **Verze API v URL** (`/api/v1/...`). Breaking změna jde do `/api/v2/...`; bump klasifikuj z OpenAPI diffu (`oasdiff`), ne z typu commitu (ADR-0048).
- **Evoluce událostí:** aditivní (nová volitelná pole) na existujícím topicu; breaking změna znamená nový topic.
- **OpenAPI diff** je v CI hlídán proti `main`.

## Dohledání zákaznického platebního příkazu

`POST /api/v1/domestic-payments/submissions/lookup` smí volat pouze ověřený servisní
účet customer-edge. Původní klíč předá v hlavičce `Idempotency-Key`. Tělo JSON obsahuje
`debtorAccountId` a `customerSubmissionScope` vytvořený službou customer-edge.
Postgres uloží tuto vazbu spolu s původní platbou.

Odpověď se neukládá do mezipaměti. `FOUND` vrátí `paymentId` a aktuální `status`.
Při chybějícím záznamu, rozdílném účtu nebo chybějící vazbě na zákazníka vrátí
`UNKNOWN`. Nejdříve nasaďte tuto službu, potom customer-edge.

## Delegovaná platba vázaná na rezervaci (#16000)

`POST /api/v1/domestic-payments/delegated` smí volat jen ověřený servisní účet customer-edge (ostatní
dostanou 403). Tělo nese `reservationId`, `delegationId`, `actingPartyId` a údaje platby. Platební
kanál je ověří proti své projekci rezervací z delegation-service: rezervace musí být RESERVED a
delegace, zmocněnec, účet plátce, částka, měna i `Idempotency-Key` musí odpovídat. Odmítnutí je
`409` s `code`: `RESERVATION_PROJECTION_PENDING` (lze opakovat, `Retry-After`),
`RESERVATION_NOT_RESERVED`, `RESERVATION_MISMATCH` (neutrální) nebo `IDEMPOTENCY_KEY_REUSED`;
`503 ACCOUNT_AUTHORITY_UNAVAILABLE` lze opakovat. Opakování se stejným klíčem vrátí tutéž platbu.
Události platby nesou `delegationId` a `reservationId`.

Kontrola oprávnění při vytvoření (ADR-0375 D1) odpoví `409 DELEGATION_AUTHORITY_WITHDRAWN`, když
byla delegace odvolána nebo už účet nepokrývá. Odmítá jen NOVOU platbu: opakování s klíčem platby,
která je k rezervaci už navázaná, vrátí tuto platbu, protože peníze odešly ještě za platné delegace.
Nový klíč proti navázané rezervaci se dál odmítne.

## Pokyny připravené pracovníkem

Pracovník vloží jeden návrh přes `POST /api/v1/domestic-payments/operator-proposals`. Služba vrátí číslo návrhu a otisk pokynu.
Další pracovník s odlišnou ověřenou identitou načte kontrolní údaje přes `GET /api/v1/domestic-payments/operator-proposals/{id}`.
Při rozhodnutí přes `POST /api/v1/domestic-payments/operator-proposals/{id}/decision` zadá stejné údaje ze zdrojového dokladu.
Oba lidé potřebují ověřený identifikátor osoby a vícefaktorové přihlášení. Schválený pokyn čeká na samostatný podpis
konkrétní transakce. Služba na těchto cestách peníze neodešle. Při ztrátě odpovědi nejprve ověřte stav ve frontě.

Přes `/approvals/{id}/review` kontrolor načte pozastavenou změnu stavu a potvrdí její otisk, akci a čas vzniku.
Schválení změny stavu původního příkazu a rozhodnutí o nepodepsaném návrhu používají samostatné postupy.
Pokud se odpověď ztratí, porovnejte stav ve službě a v záznamu schválení. Neposílejte pokyn znovu naslepo.
