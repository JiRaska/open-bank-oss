# API & contracts

## Base

- **Production base:** `http://openbank-balance-service:8103/api/v1`
- **OpenAPI:** [`/q/openapi`](http://localhost:8103/q/openapi)

## Autentizace

Bearer token (Keycloak realm `openbank`):

| Role | Práva |
|---|---|
| `ROLE_VIEWER` | GET only |
| `ROLE_OPERATOR` | GET + holds + capture + release |
| `ROLE_COMPLIANCE` | + nastavení arranged overdraft |
| `ROLE_SERVICE_*` | servisní volání (transaction-service, card-issuance-service) |

## Endpointy

### Read balance

```http
GET /api/v1/balances/{accountId}
```

```http
200 OK
{
  "balances": [
    {
      "id": "5f0c2f0e-6a0e-4b52-9c1c-0d7f3e2a1b00",
      "accountId": "7f3e2a1b-1111-4222-8333-444455556666",
      "currency": "EUR",
      "bookedAmount": 1234.56,
      "availableAmount": 1184.56,
      "reservedAmount": 50.00,
      "pendingAmount": 0.00,
      "updatedAt": "2026-05-30T14:23:01Z",
      "version": 47,
      "arrangedOverdraftLimit": 1000.00,
      "notYetEffectiveCredit": 0.00,
      "effectiveAvailableAmount": 1184.56,
      "isOverdrawn": false
    }
  ]
}
```

### Účetní zápisy za kapsou (diagnostika)

```http
GET /api/v1/balances/{accountId}/{currency}/movements?from=2026-11-01&to=2026-11-30&limit=1000&offset=0
```

Vrací datované účetní zápisy jedné kapsy (znaménkový `delta`, `entryDate`, `journalEntryId`, `transactionId`). Není to zdroj položek výpisu: ty zůstávají v transaction-service (ADR-0035). Jediným strojovým konzumentem je kontrola statement-service na zápisy bez transakce (#17802).
- OPA akci `balance.movements.read` má jen `service-account-openbank-statement` a lidský operátor/admin. Všechny ostatní strojové identity jsou zamítnuty.
- Požadavek s `X-Customer-Party-Id` dostane 404.
- `to` musí být před aktuálním účetním dnem. Jinak odpověď 400, protože stránkování přes offset nad dnem, do kterého ještě přibývají zápisy, může řádek přeskočit nebo zopakovat.

Kapsa, která ještě nemá řádek zůstatku, odpoví na čtení zůstatku `404` s `code: BALANCE_ROW_ABSENT`; ten kód je stabilní kontrakt. Jiná 404 tento kód nenese.

### Inicializace kapsy

```http
POST /api/v1/balances/{accountId}/initialize
{ "currency": "EUR" }
```

Otevírá jen prázdnou kapsu. `initialAmount` a `arrangedOverdraftLimit` musí být nula nebo chybět, a to pro každého volajícího; jinak je odpověď 400. Zaúčtované prostředky přicházejí přes pohyby a sjednaný limit přečerpání má vlastní operaci.

### Vytvoř hold

```http
POST /api/v1/balances/{accountId}/holds
Idempotency-Key: <uuid>

{
  "currency": "EUR",
  "amount": "50.00",
  "reason": "CARD_AUTHORIZATION",
  "referenceId": "auth-2026-05-30-1234",
  "expiresAt": "2026-05-30T20:00:00Z"
}
```

```http
201 Created
{
  "holdId": "hold-…",
  "balance": { …snapshot po holdu… }
}
```

**Reasons:** `CARD_AUTHORIZATION`, `PAYMENT_RESERVE`, `MANUAL_HOLD`, `COMPLIANCE_HOLD`.

### Capture hold

```http
POST /api/v1/balances/holds/{holdId}/capture
Idempotency-Key: <uuid>

{ "actualAmount": "47.30" }   // může být ≤ původní hold
```

### Release hold

```http
DELETE /api/v1/balances/holds/{holdId}
```

### Set arranged overdraft

```http
PATCH /api/v1/balances/{accountId}/overdraft
{ "currency": "EUR", "arrangedOverdraftLimit": "2000.00" }
```

## Částka a měna na vstupu (#11604)

Každý vstup nesoucí peníze se nejdřív postaví jako kernel `Money` (`Money.parseInbound`) — dřív než
replay lookup holdu `(accountId, currency, referenceId)` (ADR-0287), dřív než `referenceId` marker
pohybu pro credit/debit (V8), dřív než jakýkoli zápis a outbox event. Platí pro `POST /holds`,
`/credit`, `/debit` (`amount` + `currency`), `/initialize` (`initialAmount`,
`arrangedOverdraftLimit` + `currency`) a `PUT /{currency}/overdraft-limit` (`arrangedOverdraftLimit`).

| Vstup | Odpověď |
|---|---|
| víc desetinných míst, než měna dovoluje (`10.005 EUR`, `1000.5 JPY`, `1.2345 KWD`) | 400 `AMOUNT_SCALE_EXCEEDED` |
| není ISO 4217 kód s minor unit (`XYZ`, `EURO`, `XAU`, prázdný) | 400 `CURRENCY_UNSUPPORTED` |
| chybějící částka/měna, víc než 19 celých číslic | 400 `VALIDATION_ERROR` |
| `amount` holdu/creditu/debitu nula nebo méně; záporný overdraft limit | 400 `VALIDATION_ERROR` |
| nenulový `initialAmount` nebo `arrangedOverdraftLimit` na `/initialize` | 400 `VALIDATION_ERROR` |
| první aplikace creditu, když standing účtu publikuje `mayCredit: false` | 422 `ACCOUNT_NOT_CREDITABLE` |
| první aplikace creditu, když standing účtu nejde přečíst | 503 `ACCOUNT_STANDING_UNAVAILABLE` |

Přímý credit čte standing, který publikuje account-service. `ACTIVE` a `DORMANT` lze kreditovat.
`CLOSED`, `FROZEN` a `PENDING_ACTIVATION` se odmítnou, protože standing už publikuje
`mayCredit: false`. Replay `referenceId`, který už dopadl, vrátí uložený zůstatek i tehdy, když
účet už kreditovat nelze. Settlement debit reversal `settlement-debit-reversal-<id>` ve stejné
částce a měně vrací `settlement-debit-<id>` poté, co ten debit dopadl, takže pozdější odmítnutí
standingu nenechá plátce odepsaného. Reversal, jehož debit nedopadl, nebo jehož částka se liší,
stále prochází kontrolou standingu. Sdílený error mapper vrací tato odmítnutí se stabilními
hodnotami `code` uvedenými výše.

Tělo je platformní RFC 9457 `ProblemDetail`; `violations[].field` jmenuje pole a odmítnutá hodnota se
nikdy nevrací. Nic se nerezervuje, nezaúčtuje ani neohlásí a `referenceId` zůstává volné, takže
opravený retry projde. Nikdy se nezaokrouhluje: koncové nuly nevadí (`10.5000 EUR` je `10.50`),
velikost písmen a mezery v měně se ignorují (`eur` je `EUR`).

Validní vstup uloží stejnou hodnotu `NUMERIC(19,4)` jako dřív. Odpověď holdu a `amount` v eventech
`HOLD_PLACED` / `BALANCE_UPDATED` nově nesou scale měny (`10.50` pro požadavek `10.5`, `250.00` pro
`250`); čtení zůstatků jde dál beze změny ze sloupců `NUMERIC(19,4)` a žádná čtecí cesta `Money`
nestaví, takže uložené řádky nemůžou selhat při načtení.

**Kafka konzumenti.** `ledger-events-in` staví `delta` z `AccountBookedChanged` jako `Money`;
`balance-init-in` staví měnu z `AccountCreated` jako kernel `CurrencyCode`. Odmítnutí se znovu
vyhodí, takže `failure-strategy: dead-letter-queue` kanálu odloží záznam do
`openbank.dlq.balance.ledger-events-in` / `openbank.dlq.balance.balance-init-in` (s původním String
payloadem) a kanál pokračuje — nezapíše se dedup marker, pocket, změna zůstatku ani event. Nulová a
záporná delta zůstává validní (jde o zaúčtovaná fakta z ledgeru).

## Error model (jednotný `openbank-libs.api.ApiError`)

| HTTP | code | Kdy |
|---|---|---|
| 400 | `AMOUNT_SCALE_EXCEEDED` / `CURRENCY_UNSUPPORTED` / `VALIDATION_ERROR` | částka + měna nejsou kernel `Money`, nebo nekladný pohyb (viz výše) |
| 404 | `balance-not-found` | `(accountId,currency)` neexistuje |
| 404 | `hold-not-found` | holdId neexistuje |
| 409 | `idempotency-key-mismatch` | replay s jiným body |
| 409 | `optimistic-lock-conflict` | paralelní update, klient má retry |
| 422 | `insufficient-funds` | debit překročil `available + arranged_overdraft` |
| 422 | `hold-already-captured` | nemůžeš capture dvakrát |
| 500 | `internal-error` | s correlationId |

## Eventy (`openbank.balance.events`)

| Event | Trigger | Klíčové fieldy |
|---|---|---|
| `BALANCE_UPDATED` | kredit/debet, projekce ledgeru nebo value-date roll | eventId, accountId, currency, bookedAmount, availableAmount, reservedAmount, occurredAt |
| `HOLD_PLACED` | vytvoření blokace | eventId, accountId, currency, amount, availableAmount, occurredAt |
| `HOLD_RELEASED` | uvolnění blokace nebo spotřeba krytí v ledgeru | eventId, accountId, currency, amount, availableAmount, occurredAt |

`balance.low.v1` je plánované v ADR-0333 a dnes se neemituje. Před vznikem zákaznického záměru
musí být nastavení pro účet, sestup přes práh, cooldown a ověření vlastnictví.

## Backward compatibility

- API `/api/v1/...`. v2 = paralelní 6 měsíců.
- Event verze v topic name + per-event `v1` suffix v type.
- OpenAPI diff v CI bránící breaking změnám bez bumpu.

## Čtení aktivních rezervací

`GET /api/v1/balances/{accountId}/holds` vrací `{ "holds": [...] }`, případně prázdné pole.
Řádek obsahuje id, accountId, amount, currency, reason, referenceId a časové údaje životního cyklu.
Vrací se pouze neuvolněné rezervace bez expirace nebo s expirací striktně po čase hodin služby.
Čtení neuvolňuje prostředky, nemění zůstatek ani nevytváří událost; vynechání expirovaného řádku
není důkazem uvolnění rezervace. Běžné holdy po `expires_at` uvolní `balance-ordinary-hold-expiry`
a vrátí dostupnou částku. `POST .../holds` odpoví 503, pokud zámek pocketu není získán do 2 sekund;
nic se nerezervuje a volající může požadavek zopakovat.

Stejně jako ostatní čtení endpoint vyžaduje roli `ROLE_API`, `ROLE_VIEWER`, `ROLE_OPERATOR` nebo
`ROLE_ADMIN` a rozhodnutí OPA `balance.read`. Pokud důvěryhodný customer-edge předá
`X-Customer-Party-Id`, vlastník účtu musí odpovídat; neexistující účet i neshoda vrací 404.
Bez hlavičky zůstává dosavadní cesta pro službu, nikoli důkaz vlastnictví zákazníkem — kromě
ověřeného servisního účtu customer-edge, který čte jen za zákazníka: bez hlavičky dostane na všech
třech čteních zůstatku 404 (#17816).
Bez identity se vrací 401, s nesouvisející rolí 403. Důvod a reference rezervace jsou citlivá finanční
metadata; nástroj asistenta `get_balance_holds` předává tuto odpověď beze změny.

## Nastavení upozornění na nízký zůstatek

`GET` a `PUT /api/v1/balances/{accountId}/{currency}/low-balance-alert` čtou a nastavují zákazníkův
limit pro upozornění u jedné kapsy. Jsou jen pro customer-edge: jeho servisní účet má roli
`ROLE_OPERATOR`, kterou mají i zaměstnanci, proto služba kontroluje ověřeného klienta z tokenu a
pravidlo `edge-owned-balance-alert` připouští stejný účet. Každý jiný volající dostane 403.

customer-edge předává zákazníka v hlavičce `X-Customer-Party-Id`. Účet, který tato osoba nevlastní,
vrací 404, stejně jako `GET` bez uloženého nastavení. Uložení nastavení nepřesouvá ani nerezervuje
peníze. Upozornění se posílají jen při zapnutém `openbank.balance.low-alerts-enabled`; výchozí stav je
vypnuto.
