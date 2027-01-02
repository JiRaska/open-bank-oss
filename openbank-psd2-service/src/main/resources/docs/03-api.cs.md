# API a kontrakty

## Základní cesta

- **Port aplikace:** `8107` (v clusteru `http://openbank-psd2-service:8107`), management port `8085` (root-path `/q`).
- **Open Banking základní cesta:** `/open-banking/v2`
- **Sandbox základní cesta:** `/open-banking/sandbox/v2`
- **OpenAPI specifikace:** [`src/main/resources/openapi.yaml`](../openapi.yaml) (`info.version: 2.0.0`)
- **Swagger UI:** `/open-banking/docs`

> **Drift kontraktu k sladění (zatím neformalizováno):** zaverzovaný `openapi.yaml` popisuje názvy hlaviček `X-Consent-Id` / `X-Idempotency-Key` a lokální server na portu `8122`, zatímco JAX-RS zdroje ve skutečnosti čtou `Consent-ID` / `Idempotency-Key` a aplikace běží na `8107`. Pro runtime chování je autoritativní kód zdrojů; OpenAPI dokument a zdroje je třeba sladit (sledováno jako follow-up). Popisy níže odrážejí **kód**.

## Autentizace a autorizace

PSD2 endpointy **nejsou** hlídány Keycloakem. Identitu a roli TPP vynucuje `EidasMtlsFilter`:

| Krok | Mechanismus |
|---|---|
| Identita TPP | PSD2 `organizationIdentifier` (OID 2.5.4.97, `PSDCZ-CNB-…`) z klientského certifikátu eIDAS QWAC ověřeného při TLS handshaku; žádná hlavička se nečte |
| Kontrola role | `tpp-registry-service` `GET /api/v1/tpp-registry/check?tppId&role`; role = `PISP` pro `/payments`, `PIISP` pro potvrzení prostředků, jinak `AISP` |
| Přístup ke zdroji | `consent-service` `validateConsent(consentId, tppId, scope, iban)` u každého AIS čtení a PIS iniciace |

Výsledky z filtru:

| HTTP | `tppMessages.code` | Kdy |
|---|---|---|
| 401 | `CERTIFICATE_MISSING` | žádný ověřený klientský certifikát s identifikátorem PSD2 |
| 401 | `CERTIFICATE_INVALID` | TPP neautorizován pro požadovanou roli |
| 503 | `SERVICE_UNAVAILABLE` | některá služba (tpp-registry, consent, account, transaction) nedala jednoznačnou odpověď |

Sandbox cesty filtr zcela přeskakují.

## Idempotence

| Povrch | Zdroj klíče | Cache klíč | Úložiště |
|---|---|---|---|
| PIS — iniciace platby | hlavička `Idempotency-Key` (povinná, nesmí být prázdná) | `psd2:payment:{tppId}:{product}:{key}` | Redis, TTL 24 h |
| Vytvoření souhlasu | hlavička `X-Request-ID` (povinná) | `psd2:consent:{tppId}:{requestId}` | Redis, TTL 24 h |

Při zásahu cache se původní status kód a tělo přehrají s hlavičkou odpovědi `X-Idempotency-Replayed: true`. TTL nastavuje `openbank.psd2.idempotency-ttl-seconds` (výchozí `86400`).

## Account Information Service (AIS)

```http
GET /open-banking/v2/accounts
Consent-ID: <consentId>
# Identita TPP: klientský certifikát QWAC daného TLS spojení
```

```http
GET /open-banking/v2/accounts/{accountId}/balances
Consent-ID: <consentId>
```

```http
GET /open-banking/v2/accounts/{accountId}/transactions
  ?dateFrom=2026-01-01&dateTo=2026-06-30
  &bookingStatus=BOOKED|PENDING|BOTH
  &limit=50&afterCursor=<cursor>
Consent-ID: <consentId>
```

`PSU-IP-Address` musí být doslovná adresa IPv4 nebo IPv6, cokoli jiného je `400`. Kurzor platí jednou a celý seznam je nutné přečíst do 15 minut od první stránky; položky, které mezitím přibudou, do něj nepatří.

Transakce jsou stránkované; pokud existují další výsledky, odpověď nese `_links.next.href = "?afterCursor=…"`. Booking status má výchozí hodnotu `BOOKED` a `limit` výchozí `50`. Každé AIS volání nejprve ověří souhlas pro odpovídající scope (`ACCOUNTS_READ` / `BALANCES_READ` / `TRANSACTIONS_READ`); selhání ⇒ `ConsentUnauthorizedException` → `401 CONSENT_INVALID`.

## Životní cyklus souhlasu

```http
POST /open-banking/v2/consents
X-Request-ID: <uuid>            # povinné
TPP-Redirect-URI: <uri>         # volitelné

{ "access": { "accounts": [...], "balances": [...], "transactions": [...] },
  "recurringIndicator": true, "validUntil": "2026-09-01",
  "frequencyPerDay": 4, "combinedServiceIndicator": false }
```

```http
201 Created
Location: /open-banking/v2/consents/{consentId}
{ "consentId": "...", "consentStatus": "RECEIVED", "access": {...},
  "links": { "self": "...", "status": ".../status",
             "scaStatus": ".../authorisations/{authorisationId}" } }
```

Klientovi se ukazuje název organizace z certifikátu TPP; hlavička `TPP-Name` se ignoruje. `scaStatus` vede na autorizaci, o které klient rozhoduje na svém zařízení.

- TPP smí jednoho klienta požádat o schválení nejvýš třikrát pro jeden souhlas a desetkrát pro všechny souhlasy za 24 hodin (`429 ACCESS_EXCEEDED`). Uvést lze nejvýš 20 účtů a uděluje se jen opakovaný přístup (`recurringIndicator: true`).
- Požadované `validUntil` je omezeno na **90 dní** od teď.
- `access` se překládá na interní scopes (`ACCOUNTS_READ`, `BALANCES_READ`, `TRANSACTIONS_READ`, plus ČOBS rozšíření `STANDING_ORDERS_READ`, `DIRECT_DEBITS_READ`).
- `GET /open-banking/v2/consents/{id}` a `GET .../{id}/status` vracejí souhlas / jeho stav; `DELETE .../{id}` jej ruší (`204 No Content`).
- Stav souhlasu je mapován z interních stavů: `ACTIVE→VALID`, `PENDING_SCA→RECEIVED`, `REVOKED→REVOKED_BY_PSU`, `EXPIRED→EXPIRED`, `REJECTED→REJECTED`.

## Payment Initiation Service (PIS)

```http
POST /open-banking/v2/payments/sepa-credit-transfers
POST /open-banking/v2/payments/instant-sepa-credit-transfers
POST /open-banking/v2/payments/domestic-cz
POST /open-banking/v2/payments/sipo
Consent-ID: <consentId>
Idempotency-Key: <uuid>         # povinné
```

Tělo požadavku se liší dle produktu:

| Produkt | Model těla | Pozoruhodná pole |
|---|---|---|
| SEPA / instant SEPA | `PaymentInitiation` | `debtorAccount.iban`, `creditorAccount.iban`, `creditorName`, `instructedAmount {currency, amount}`, `endToEndIdentification`, `remittanceInformationUnstructured` |
| Tuzemská CZ | `DomesticCzPayment` | přidává `variableSymbol` / `specificSymbol` / `constantSymbol` (spojeny jako remittance) |
| SIPO | `SipoPayment` | odmítá se: nemá platební kanál |

```http
201 Created
{ "paymentId": "...", "transactionStatus": "RCVD", "scaStatus": "received",
  "links": { "self": "...", "status": ".../status" } }
```

1. psd2 zkontroluje požadavek, účet plátce a plátce, uloží neměnnou platbu do `payment_initiation`, přes `sca-service` požádá klienta a odpoví `RCVD`. `Consent-ID` je nepovinné; uvedený souhlas musí platbu dovolit. Jedno id požadavku je jedna platba, i po ztrátě cache.
2. Klient v aplikaci banky schválí přesnou částku a příjemce. Schválení se spotřebuje jednou.
3. Čtení stavu nebo úloha každých 30 sekund odešle schválenou platbu do platební služby pod jedním idempotentním klíčem. `transactionStatus` pak pochází z této služby. Dokud výsledek není znám, odpověď je `503`, nikdy `ACSC`.

Schválená platba se odesílá jednu hodinu od schválení. Potom se už jen dohledává: platba, kterou platební služba má, hlásí svůj skutečný stav, a ta, kterou nemá, skončí jako `RJCT`. `creditorAgent` se odmítá s `400 FORMAT_ERROR`. Produkty SEPA mají vlastní přepínač a ve vypnutém stavu vracejí `503`.

Odmítnuté nebo prošlé schválení skončí jako `RJCT`. SIPO nemá platební kanál a vrací `400 PRODUCT_INVALID`.

Pro `domestic-cz` přijímají obě PIS rozhraní (bespoke i Berlin) pouze CZK. Jiná měna vrátí `400 FORMAT_ERROR` ještě před rezervací `Idempotency-Key` / `X-Request-ID` a kontrolou souhlasu, takže opravený požadavek může použít stejný klíč. Chybějící identita TPP vrátí `401` před iniciací platby.

```http
GET /open-banking/v2/payments/{product}/{paymentId}/status
# product ∈ sepa-credit-transfers | instant-sepa-credit-transfers | domestic-cz | sipo
→ 200 { "transactionStatus": "RCVD|PDNG|ACTC|ACSC|RJCT|CANC" }
```

Neznámá hodnota `product` ⇒ `404`.

Hodnoty `transactionStatus` (ISO 20022): `RCVD` (přijato), `PDNG` (čeká), `ACTC` (přijata technická validace), `ACSC` (přijato, zúčtování dokončeno), `RJCT` (zamítnuto), `CANC` (zrušeno).

## Potvrzení dostupnosti prostředků

`POST /v1/funds-confirmations` s `Consent-ID` odpoví `{ "fundsAvailable": true|false }` pro jeden účet a částku. Vyžaduje roli `PIISP` a vlastní souhlas, který vznikne přes `POST /v2/consents/confirmation-of-funds` a klient ho schválí v aplikaci banky. Tento souhlas neotevírá informace o účtu. Nic se nerezervuje. Dotazy jednoho souhlasu jsou za 24 hodin omezené: ve výchozím nastavení 30 a třikrát „ne“ na nižší částku než dřív. Potom je odpověď `429` pro každou částku. Odpověď vychází z disponibilního zůstatku a nepočítá sjednané přečerpání.

## Sandbox

`/open-banking/sandbox/v2/{accounts,…/balances,…/transactions,consents,payments/{product}}` a `…/health` vracejí deterministické fixtures (např. účet `CZ6508000000192000145399`, zůstatek `50000.00 CZK`) a obcházejí autentizaci TPP. Používáno vývojáři TPP během onboardingu.

## Chybový model

Chyby používají Open Banking / Berlin-Group obálku `tppMessages` (nikoli generický `ApiError` z `openbank-libs`):

```json
{ "tppMessages": [ { "category": "ERROR", "code": "CONSENT_INVALID", "text": "..." } ] }
```

| HTTP | code | Kdy (výjimka) |
|---|---|---|
| 400 | `FORMAT_ERROR` | `IllegalArgumentException` (např. prázdná povinná hlavička) |
| 400 | `PRODUCT_INVALID` | `InvalidPaymentProductException` |
| 401 | `CERTIFICATE_MISSING` | žádná identita TPP (filtr) |
| 401 | `CERTIFICATE_INVALID` | `TppNotAuthorizedException` / role odmítnuta |
| 401 | `CONSENT_INVALID` | `ConsentUnauthorizedException` |
| 401 | `CONSENT_EXPIRED` | `ConsentExpiredException` |
| 429 | `ACCESS_EXCEEDED` | víc než čtyři AIS čtení jednoho zdroje za 24 hodin bez `PSU-IP-Address`, nebo víc než 100 s ní |
| 404 | `CONSENT_UNKNOWN` | `ConsentNotFoundException` |
| 404 | — | neznámý platební produkt při dotazu na stav |
| 503 | `SERVICE_UNAVAILABLE` | tpp-registry circuit open / nedostupný |

## Verzování

- **Verze API v cestě** — `/open-banking/v2/...`. OpenAPI `info.version` je `2.0.0`.
- **Verze události v topicu** — `openbank.psd2.payment.events` (aditivní evoluce; breaking změna ⇒ nový topic).
- Obě verzovací osy (release `version.txt` vs API `openapi.yaml:info.version`) jsou nezávislé (ADR-0048).

## Platební symboly (#16748)

`variableSymbol` a `specificSymbol` musí mít 1-10 číslic ASCII a `constantSymbol` 1-4 (`CzechPaymentSymbol` z libs-domain; KS odpovídá sloupci v domestic-payment); prázdná hodnota znamená, že symbol chybí. Cokoli jiného je odmítnuto s 400 dřív, než požadavek pokračuje.
U `DOMESTIC_CZ` a `SIPO` proběhne kontrola před ověřením souhlasu.
