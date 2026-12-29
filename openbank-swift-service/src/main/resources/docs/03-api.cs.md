# API

REST kontrakt z `src/main/resources/openapi.yaml` (`OpenAPI 3.1.0`, `info.version 1.0.0`). URL major odpovídá `openbank.api.version = 1` → všechny cesty jsou pod `/api/v1` (osa API kontraktu je nezávislá na release `version.txt`, dle [ADR 0048](../../../../docs/adr/0048-decouple-api-contract-version-from-service-release-version.md)).

Base URL (lokální dev): `http://localhost:8122`. JSON in/out (`application/json`).

## Endpointy

| Metoda | Cesta | Operace | Účel |
|---|---|---|---|
| `POST` | `/api/v1/swift` | `sendSwiftMessage` | Odeslat SWIFT zprávu k dispatchi (idempotentní) |
| `GET` | `/api/v1/swift/{id}` | `getSwiftMessage` | Získat zprávu podle UUID |
| `GET` | `/api/v1/swift/status/{status}` | `listSwiftByStatus` | Vypsat zprávy podle stavu životního cyklu |
| `POST` | `/api/v1/swift/{id}/ack` | `acknowledgeSwiftMessage` | Zaznamenat ACK od přijímající banky → `ACKNOWLEDGED` |
| `POST` | `/api/v1/swift/{id}/reject` | `rejectSwiftMessage` | Zaznamenat zamítnutí → `REJECTED` |
| `POST` | `/api/v1/swift/{id}/dispatch-resolutions` | `proposeDispatchResolution` | Zaznamenat odpověď schématu o zadržené MT103 |
| `GET` | `/api/v1/swift/{id}/dispatch-resolutions` | `listDispatchResolutions` | Vypsat zaznamenané odpovědi |
| `PATCH` | `/api/v1/swift/{id}/dispatch-resolutions/{resolutionId}` | `decideDispatchResolution` | Schválit nebo zamítnout jako druhá osoba |
| `GET` | `/api/v1/swift/messages` | (jen v resource) | Vypsat všechny zprávy — **přítomno v `SwiftResource`, ale ne v `openapi.yaml`** (drift kontraktu, viz poznámka) |

> **Drift kontraktu k narovnání:** `SwiftResource.listAll()` vystavuje `GET /api/v1/swift/messages`, který není popsán v `openapi.yaml`. OpenAPI soubor by měl být aktualizován o tento endpoint (nebo endpoint odstraněn), aby kontraktní test zůstal zelený. Označeno jako TBD.

Odpověď zprávy obsahuje `schemeDispatchedAt`. Když je nastavené a stav je stále `VALIDATED`, MT103 už mohla být odeslána do schématu a je zadržená, místo aby se odeslala znovu.

## Submit — `POST /api/v1/swift`

Tělo požadavku `SendSwiftCommand` (povinná pole): `idempotencyKey`, `messageType`, `senderBic`, `receiverBic`, `transactionReference`, `valueDate`, `currency`, `amountMinorUnits`, `beneficiaryAccount`, `beneficiaryName`. Volitelná: `relatedReference`, `orderingCustomerAccount`, `orderingCustomerName`, `remittanceInfo`, `chargeCode` (výchozí `SHA`), `priority` (výchozí `NORMAL`).

Omezení polí (ze schématu): BIC odpovídá `^[A-Z]{4}[A-Z]{2}[A-Z0-9]{2}([A-Z0-9]{3})?$` (8 nebo 11 znaků); `transactionReference` ≤ 16 (SWIFT pole 20); `relatedReference` ≤ 16 (pole 21); `valueDate` je `^\d{8}$` (YYYYMMDD); `currency` je ISO 4217 `^[A-Z]{3}$`; `amountMinorUnits` ≥ 1; `remittanceInfo` ≤ 140 (pole 70); `chargeCode` ∈ {OUR, SHA, BEN} (pole 71A).

Příklad (MT103 zákaznický úhradový převod):

```json
{
  "idempotencyKey": "pay-2024-001",
  "messageType": "MT103",
  "senderBic": "KOMBCZPP",
  "receiverBic": "DEUTDEDB",
  "transactionReference": "TXN20240101001",
  "valueDate": "20240101",
  "currency": "EUR",
  "amountMinorUnits": 150000,
  "orderingCustomerAccount": "CZ6508000000192000145399",
  "orderingCustomerName": "Jan Novák",
  "beneficiaryAccount": "DE89370400440532013000",
  "beneficiaryName": "Hans Müller",
  "remittanceInfo": "Invoice INV-2024-001",
  "chargeCode": "SHA",
  "priority": "NORMAL"
}
```

Odpovědi:

| Kód | Význam |
|---|---|
| `201` | Přijato a zařazeno; vrací `SwiftMessage` (stav `VALIDATED`) |
| `400` | Neplatné tělo požadavku; pro částku a měnu viz [Částka a měna](#částka-a-měna) |
| `409` | Duplicitní idempotency key s konfliktním payloadem (`ProblemDetail`) |
| `422` | Selhání validace BIC nebo porušení business pravidla (`ProblemDetail`) |

## Částka a měna

`amountMinorUnits` + `currency` se v `SwiftResource` sestaví do kernelového `Money`
(`Money.parseInbound`, #11604) **před** vyhledáním idempotenčního klíče. SWIFT je přeshraniční, takže
žádný seznam povolených měn neexistuje: přijímá se každá měna ISO 4217 s definovanou minoritní
jednotkou a `amountMinorUnits` se čte v minoritní jednotce **dané měny** — JPY má 0 desetinných míst
(`1000` = 1000 jenů), EUR 2 (`150000` = 1500.00), KWD/BHD 3 (`1500` = 1.500). Totéž `Money` určuje
`IntrBkSttlmAmt` v pacs.008, částku vypořádání v transaction-service, `amount` v události
`swift.message.status-changed` i `amount` ve výpisu `/messages`; před #11604 všechny čtyři posouvaly
každou měnu pevně o dvě místa.

**Zaúčtování vypořádání a datum valuty.** Po potvrzení ACSC schématem se vypořádací debet MT103 zaúčtuje
v transaction-service přes jeho generovaného, typovaného klienta. `valueDate` se zde drží a vystavuje
v základním ISO tvaru MT103 (`YYYYMMDD`), zatímco transaction-service parsuje ISO-8601 (`YYYY-MM-DD`),
proto adaptér hodnotu před odesláním převede; dříve odcházelo surové `YYYYMMDD` a zaúčtování nemohlo být
přijato. Uložená hodnota, která už nejde parsovat, nic neodešle a zpráva zůstane `SENT`. Zaúčtování prokazuje
jen HTTP 200/201/202 s čitelnou transakcí ve stavu `COMPLETED`. Chybějící, nečitelná, `FAILED` nebo
rozpracovaná odpověď zůstává neurčitá, včetně `204`. `409` ani `400`/`422` zprávu nedokončí.
Volající po nedostupném či neurčitém výsledku zachová `SENT`; re-drive zaúčtování (#13686, viz provoz)
ji zkouší znovu se stejným idempotency key `swift-settlement-<messageId>` a stejný klíč musí použít
i každé ruční dorovnání.
API kontrakt této služby (`valueDate` `^\d{8}$`) se nemění.

| Vstup | Odpověď |
|---|---|
| `amountMinorUnits` není celé číslo (`150.5`) | `400` `AMOUNT_SCALE_EXCEEDED`, pole `amountMinorUnits` |
| `currency` není ISO 4217 s minoritní jednotkou (`XYZ`, `EURO`, `XAU`, prázdná) | `400` `CURRENCY_UNSUPPORTED`, pole `currency` |
| `amountMinorUnits` mimo rozsah 64bitového celého čísla se znaménkem | `400` `VALIDATION_ERROR`, pole `amountMinorUnits` |
| měna malými písmeny (`eur`) | přijata, uložena jako `EUR` |

Odmítnutí vrací problem dokument z libs-runtime (`type`, `title`, `status`, `detail`, `code`,
`violations[]`); odmítnutá hodnota se nikdy nevrací. Nic se neuloží ani nepublikuje a `idempotencyKey`
se nespotřebuje — opravený požadavek se stejným klíčem zprávu vytvoří.

## Idempotence

Idempotence je na **úrovni payloadu**, ne hlavičky: klient dodává `idempotencyKey` v `SendSwiftCommand`. `SwiftService.send` nejprve volá `findByIdempotencyKey` a vrátí stávající zprávu beze změny, pokud existuje; DB navíc vynucuje `UNIQUE` constraint na `idempotency_key`. Opakovaný submit se stejným klíčem vrátí původní zprávu bez znovuodeslání.

> Poznámka: platformní HTTP hlavička `Idempotency-Key` (povolená v CORS konfiguraci) a Redis klient jsou do služby zapojeny, ale send cesta se řídí polem z těla.

## Acknowledge / Reject

- `POST /api/v1/swift/{id}/ack` — tělo `{ "ackRef": "ACKREF…" }`. Přepne zprávu ve stavu `SENT` na `ACKNOWLEDGED` a nastaví `ackReceivedAt`; jiný stav odpoví 409. Do `SENT` se dostane jen MT103, kterou schéma přijalo, takže jiné typy zpráv ani žádnou zprávu při vypnutém odesílání do schématu potvrdit nelze. Chráněno `@Authorize(action = "swift.acknowledge", resource = "#id")` (OPA, ADR-0034).
- `POST /api/v1/swift/{id}/reject` — tělo `{ "reason": "…" }`. Přepne na `REJECTED` a zaznamená `rejectionReason`.

Oba vracejí aktualizovanou `SwiftMessage`; `404` při neznámém id; `409`, pokud zpráva už má svůj výsledek (rozhodnout lze jen `VALIDATED` a `SENT`), od přečtení se změnila, mohla už odejít do schématu (`VALIDATED` s vyplněným `schemeDispatchedAt`), nebo se právě znovu zkouší její zaúčtování. Nic se pak nezapíše; zprávu načtěte znovu.

### Odpověď schématu — `/api/v1/swift/{id}/dispatch-resolutions`

MT103 ve stavu `VALIDATED` s vyplněným `schemeDispatchedAt` už mohla být odeslána. Po 15 minutách operátor zapíše odpověď schématu přes `POST` (`answer` = `SENT`, `NOT_SENT` nebo `REFUSED`, `evidenceReference`, hlavička `Idempotency-Key`). Rozhodne jiná osoba přes `PATCH …/{resolutionId}` (`approve`, `note`). Kdo odpověď zapsal, dostane 403, stejně jako ten, kdo zprávu vytvořil, a to i pod svým jiným účtem. Osoby se porovnávají podle claimu `person_id` v tokenu: účet bez něj nesmí navrhnout ani rozhodnout, rozhodující potřebuje druhý faktor a nikdo nerozhodne, dokud není známa osoba, která zprávu vytvořila (vždy 409). Stroj je odmítnut.

`SENT` i `NOT_SENT` končí zaúčtováním, proto obě vyžadují `noManualBooking` = `true`. Služba nejdřív prohledá účet příkazce a odpoví 409 `ALREADY_DEBITED`, když odepsání od vytvoření zprávy má stejnou částku nebo platbu jmenuje, a 409 `DEBIT_CHECK_UNAVAILABLE`, když to nelze zjistit. Odpověď `ALREADY_DEBITED` transakce vypíše. Je-li některá z nich jiná platba, rozhodující ji uvede v `unrelatedDebits` (`transactionId` a `reason`, nejvýš 20) a schválí znovu; obojí se uloží s rozhodnutím. Odepsání, které nese id zprávy, nesouvisející být nemůže a uvedení nenalezené transakce odpoví 409. Zaúčtování, které je prokázané, prominuté nebo řešené ručně, odpoví také 409.

- `SENT`: zpráva přejde do `SENT` a opakování zaúčtování ji jednou zaúčtuje.
- `NOT_SENT`: zpráva projde znovu screeningem i kontrolou účtu a odešle se, nebo se neodeslaná odmítne, když je její datum valuty starší než jeden pracovní den podle kalendáře měny.
- `REFUSED`: zpráva je `REJECTED`.

## Dotaz na stav — `GET /api/v1/swift/status/{status}`

`{status}` ∈ `PENDING | VALIDATED | SENT | ACKNOWLEDGED | REJECTED | FAILED`. Vrací pole `SwiftMessage`.

## Model chyb

Každá chybová odpověď je `ProblemDetail` — tělo, které vykresluje libs-runtime. Pět členů je přítomno vždy:

```json
{ "traceId": "…", "status": 404, "code": "NOT_FOUND", "message": "HTTP 404 Not Found", "timestamp": "2026-10-04T10:00:09Z" }
```

Typované odmítnutí (ADR-0326, např. kódy pro částku a měnu výše) přidává členy RFC 9457 `type`, `title`, `detail`, `instance` a dále `correlationId`, `retryable`, `violations[]` (`field`, `message`, `code`) a `details[]`. Rozhodujte podle `code`, nikdy podle textu. Odmítnutá hodnota se nikdy nevrací zpět. Odpověď 403 z kontroly rolí má prázdné tělo; tělo nese jen zamítnutí politikou OPA.

Člen `error` neexistuje: dřívější verze specifikace popisovaly `ErrorResponse { error, message }` a `ValidationError`, které služba nikdy neposílala (#11972). `SwiftErrorBodySpecConformanceIT` ověřuje skutečné odpovědi proti publikovanému schématu.

## Verzování

- **URL major** `/api/v1` ← `openbank.api.version`.
- **Verze API kontraktu** `openapi.yaml: info.version = 1.0.0` — bumpováno z OpenAPI diffu (`oasdiff`), nezávisle na release `version.txt` ([ADR 0048](../../../../docs/adr/0048-decouple-api-contract-version-from-service-release-version.md)).
- Hlavičky `X-API-Version` / `X-Service-Version` a `/api/v1/info` poskytuje `openbank-libs`.

## Management / podpůrné endpointy

| Cesta | Port | Účel |
|---|---|---|
| `/api/docs` (Swagger UI) | 8122 | `always-include: true` |
| `/q/openapi` | 8085 | OpenAPI dokument |
| `/q/openbank/docs` | 8085 | Docs-as-Service (tato dokumentace) |
| `/q/health` | 8085 | SmallRye Health (liveness/readiness) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |
