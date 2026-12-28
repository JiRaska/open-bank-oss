# API

REST kontrakt obsluhovaný na `/api/v1/journals` a `/api/v1/ledger/fx-revaluation`. OpenAPI dokument je přibalen v `src/main/resources/openapi.yaml` (`info.version: 1.1.0`) a vystaven na `/q/openapi` (Swagger UI na `/q/swagger-ui` v dev).

> **Poznámka ke kontraktu:** přibalený `openapi.yaml` aktuálně dokumentuje jen čtecí endpointy (`GET /journals`, `GET /journals/{journalId}`, `GET /journals/sub-ledger-balances`, `GET /journals/transaction/{transactionId}`). Endpointy `GET /journals/trial-balance`, `POST /journals`, `POST /journals/{journalId}/reverse` a `POST /ledger/fx-revaluation` v `LedgerResource` / `FxRevaluationResource` existují, ale **zatím nejsou v OpenAPI souboru** — uzavření této mezery je evidovaný follow-up (zdrojem pravdy níže jsou resource třídy).

## Verzování (ADR-0048)

- URL prefix `/api/v1` — `v{major}` == `openbank.api.version` (`"1"`) == major z `openapi.yaml:info.version`.
- **Release** verze (`version.txt` = `1.2.0`) je nezávislá osa od **API kontraktové** verze (`openapi.yaml:info.version` = `1.1.0`). Nesmí se násilně srovnávat.
- Hlavičky `X-API-Version` / `X-Service-Version` a `/api/v1/info` obsluhuje `openbank-libs`.

## Autentizace a autorizace

Keycloak OIDC, RS256 bearer JWT. Žádný endpoint není `@PermitAll` — hlavní kniha je kniha záznamů (ADR-0018). Role z `libs.security.Roles`:

| Operace | Vyžadované role |
|---|---|
| Všechna čtení (list/get/trial-balance/sub-ledger/by-transaction) | `ROLE_API`, `ROLE_AUDITOR`, `ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN` |
| `POST /journals` (zaúčtování) | `ROLE_OPERATOR` |
| `POST /journals/{id}/reverse` | `ROLE_OPERATOR` |
| `POST /ledger/fx-revaluation` | `ROLE_OPERATOR` |

Matice rolí je zamčena testem `LedgerSecurityContractTest`.

## Endpointy

### `GET /api/v1/journals` — seznam zápisů (cursor stránkování)

Query parametry: `fromDate` (výchozí `2020-01-01`), `toDate` (výchozí dnes), `limit` (výchozí 20), `cursor`.
Vrací `CursorPage<JournalEntryResponse>`: `{ data: [...], pagination: { nextCursor, hasMore } }`.

### `GET /api/v1/journals/{journalId}` — jeden zápis

`404` (ApiError), pokud nenalezeno.

### `GET /api/v1/journals/transaction/{transactionId}` — zápisy pro transakci

Vrací pole `JournalEntryResponse` (transakce může mít více zápisů, např. originál + storno).

### `GET /api/v1/journals/trial-balance` — předvaha

Query parametr: `asOf` (výchozí dnes). Vrací debet/kredit součty po účtech HK plus celkový příznak `balanced` (musí dát nulu). Slouží jako důkaz pro SOX/DORA a koncodenní rekonciliaci.

### `GET /api/v1/journals/sub-ledger-balances` — analytická evidence (ADR-0039 fáze B)

Query parametry: `asOf` (výchozí dnes), `subAccountId` (volitelný filtr). Agreguje POSTED řádky nesoucí `sub_account_id`, seskupené dle `(subAccountId, currency)`, s `totalDebit`, `totalCredit` a `net` (kredit − debet; deposit-control je kredit-normal). Tie-outuje deposit-control účet HK proti read-modelu po účtech (ČNB 563/1991 + 501/2002).

### `POST /api/v1/journals` — zaúčtuj vyvážený zápis

Tělo (`PostJournalRequest`):

```json
{
  "idempotencyKey": "txn-9f2c-post",
  "transactionId": "…uuid…",
  "entryDate": "2026-06-09",
  "valueDate": "2026-06-09",
  "description": "Vypořádání zákaznického převodu",
  "createdBy": "…uuid operátora…",
  "lines": [
    { "glAccountId": "…", "side": "DEBIT",  "amount": 100.00, "currencyCode": "CZK",
      "baseAmount": 100.00, "baseCurrencyCode": "CZK", "subAccountId": "…", "fxRate": null },
    { "glAccountId": "…", "side": "CREDIT", "amount": 100.00, "currencyCode": "CZK",
      "baseAmount": 100.00, "baseCurrencyCode": "CZK" }
  ]
}
```

- **Musí obsahovat ≥ 2 řádky a vyvažovat se v rámci každé bázové měny** — jinak `init` agregátu zápis odmítne (mapováno na chybu třídy `400`).
- `201 Created` s `Location: /api/v1/journals/{id}` a tělem `JournalEntryResponse`.

### `POST /api/v1/journals/factoring` — rezervace a zaúčtování factoringového zápisu

Tento volitelný endpoint přijímá stejné tělo zápisu od ověřeného service-accountu `openbank-factoring`
s hlavičkou `x-openbank-synthetic: true` a odpovídající konfigurací účtů factoringu. Klíč musí začínat
`factoring:` a ID transakce musí být UUID odvozené z UTF-8 bajtů klíče (`UUID.nameUUIDFromBytes`). Klíč a
popis musí být platný Unicode v UTF-8. Účetní datum a datum valuty se musí shodovat. Kódy měn musí být kanonické ISO 4217 psané velkými písmeny,
kladné částky i kurz se musí vejít do desetinné přesnosti ledgeru bez zaokrouhlení a popis má limit
500 znaků. Ledger ověří
jednoznačně kontrolovatelné účetní údaje před rezervací klíče, ID transakce, údajů a účetního data. Historický zápis lze převzít pouze při shodě původní factoringové
identity a všech účetních údajů.

Přesné opakování vrací `201` a původní zápis, neshoda údajů nebo uzavřený účetní den vrací `409`.
Neshoda historického zápisu může znamenat, že původní zápis už byl zaúčtován. Nejprve proveďte
rekonciliaci transakce, nevytvářejte náhradní klíč. Rezervované účetní datum žádná operace neposouvá. Obecná a syntetická cesta zápisu si zachovávají
původní kontrakt včetně opakování požadavků.

### `POST /api/v1/journals/{journalId}/reverse` — storno zaúčtovaného zápisu

Tělo (`ReverseJournalRequest`): `{ "reason": "...", "reversedBy": "…uuid…" }`. Vytvoří nový vyvážený zápis s otočenými stranami, provázaný přes `reversal_of`. Stornovat lze jen `POSTED` zápisy. Vrací `200` se storno `JournalEntryResponse`.

### `POST /api/v1/ledger/fx-revaluation` — denní FX revalvace (ADR-0046)

Query parametr: `date` (výchozí dnes, Europe/Prague). Znovu spustí denní mark-to-ČNB revalvaci pro daný obchodní den. **Idempotentní** — právě jeden zápis na den (`idempotencyKey = fx-reval-{date}`); opakování ve stejný den je no-op. Vrací `FxRevaluationResult` (`posted`, `journalId`, per-měnové `movements`).

## Idempotence

Zaúčtování je idempotentní přes **pole `idempotencyKey` v těle požadavku** (ne přes HTTP hlavičku). Klíč mapuje na právě jeden zápis přes tabulku `ledger_idempotency`; opakování se stejným klíčem vrátí původní zápis místo dvojího zaúčtování. To je money-path pojistka proti at-least-once retry upstreamu.

## Chybový model

`ApiError`: `{ "code": "...", "message": "..." }`. Mapování je centralizováno v `ExceptionMappers` a generický fallback je delegován na `openbank-libs` (ADR-0049 D4 — služba neregistruje catch-all `Exception` mapper). Typické stavy: `400` (nevyvážené / neplatné zaúčtování), `401`/`403` (auth), `404` (neznámý zápis), `409` (konflikt idempotency klíče).

## Účastníci závěrky dne (ADR-0342)

`GET /api/v1/ledger/accounting-days/{date}/participants` vrací úplnost dne. Deklarovaný účastník (například `interest`) hlásí `RAN`, `SKIPPED` nebo `REFUSED` přes `PUT .../participants/{participant}`; hlásit smí jen service-account deklarovaný pro něj. Účastník, který nehlásil, je v `missing`; ten, jehož poslední hlášení je `REFUSED`, je v `refused` - jeho práce (například kapitalizace úroků) nebyla zaúčtována. Obojí drží den v `CUTOFF` (`complete=false`), dokud účastník nenahlásí `RAN` nebo ho operátor nepromině.

`PUT .../participants/{participant}/waiver` (operátor, povinný důvod) je povolen jen pro existující den v `CUTOFF` a jen pro účastníka bez hlášení `RAN`: `404` pro den, který nebyl otevřen (tedy i pro budoucí den), `409` pro den mimo `CUTOFF` nebo účastníka, který již proběhl. Prominutí se přidává jako nový záznam, nikdy nepřepisuje předchozí; může nahradit hlášení `REFUSED`.

`openbank.ledger.close.participants-mode` je `off`, `shadow` (výchozí, počítá by-hold rozhodnutí a den přesto uzavře) nebo `enforce`; jakákoli jiná hodnota zastaví start služby.

V režimu `enforce` aplikační služba účetního dne kontroluje účastníky při automatickém i ručním přechodu operátora `CUTOFF → TIED_OUT`, pod stávajícím transakčním zámkem dne. Chybějící účastník nebo REFUSED vrací 409 do přijetí platného hlášení či výslovné výjimky operátora s důvodem. Volající tuto kontrolu nemůže vynechat. Výchozí režim zůstává `shadow`; změna nepovoluje aktivaci vynucování.

Prominutí vyžaduje ověřený lidský JWT i v advisory režimu OPA; strojový token je odmítnut 403 i s rolí operátora. Audit používá pouze neprázdný JWT `sub`; chybějící, prázdný nebo nečitelný subject vrací 401 bez náhrady zobrazovaným jménem.

## Mapa účetních tříd (ADR-0341 D3)

Zdroje posílají na řádku žurnálu `accountingClass` a roli a ledger určí GL účet z vlastní tabulky `accounting_class_gl_map` (migrace V31). Čtecí strana je `GET /api/v1/accounting-classes` a `GET /api/v1/accounting-classes/resolve` pro regulatorní čtenáře a odsouhlasení. Zápisový endpoint záměrně neexistuje: mapa se mění revidovanou migrací stejně jako účtový rozvrh.

## Snímky nezpracované historie účetních zápisů

`POST /api/v1/journals/history-snapshots` přijímá účet, měnu a včetně krajních dnů vymezené období pod stávajícím oprávněním `ledger.list`. Vrací pevný pohled potvrzených databázových zápisů, počáteční součet připojených účetních řádků, pořadí, počet a SHA-256. Stránky `GET /.../{snapshotId}/entries?afterOrdinal=...` jsou stabilní; kontrolní součet používá přesné řetězce `canonicalJson` spojené LF. Výsledek bez zdrojových zápisů se vrací přímo (`persisted=false`), bez uloženého finančního snímku.

Volání vyžaduje hlavičku `Idempotency-Key` (1–128 znaků `[A-Za-z0-9._:-]`, vázanou na volajícího a operaci). Záznam pro opakování se v PostgreSQL potvrdí atomicky se snímkem a vyprší 86 400 sekund po vytvoření. Během této lhůty stejný klíč a tělo vrátí původní výsledek s `X-Idempotency-Replayed: true`; jiné tělo vrátí 409. Opakování lhůtu neprodlužuje. Pokud byly zdroje původního snímku smazány nebo již nejsou dostupné, opakování vrátí 410 a nevytvoří tiše nové pozorování. Po vypršení lze klíč použít pro nový snímek.

Záznam uchovává digest požadavku a rozsahu, druh výsledku a neprůhledný odkaz na zdroj, nikoli samostatnou finanční odpověď v Redis. U prázdného výsledku uchová pouze původní identifikátor, okamžik pozorování a metadata databázového pohledu. Vypršelé záznamy se mažou při přístupu a minutovou údržbou; fyzický úklid může při vypnuté službě zaostávat. Hashe ani neprůhledné identifikátory se nepovažují za anonymní data. Tyto mechanismy neprodlužují uchovávání zdrojových dat ani neobcházejí právní blokace mazání.

Pokrytí zahrnuje jen připojené účetní zápisy, nikoli úplnou historii účtu či ověřenou ekonomickou klasifikaci. Přímé změny zůstatku, odpojené partition a chybějící původ zůstávají omezením. Volitelné `origin` je neověřené tvrzení již oprávněného odesílatele; jeho identitu doplňuje ledger ze svého bezpečnostního kontextu. Nejde o EventKind ani nové oprávnění účtovat.

## Odmítnutí zápisu se strojovým kódem

Zápis nebo storno datované do uzamčeného období vrací `409`. Existují tři zámky a tělo každého nese stabilní pole `code` vedle nezměněného textu `error`, takže volající je rozliší od jiného 409 (konflikt idempotence, nesouhlasící opakování) bez parsování textu:

| Zámek | `code` | Náprava |
|---|---|---|
| Účetní den již není OPEN (ADR-0207 D3) | `ACCOUNTING_DAY_CLOSED` | Přeúčtovat do aktuálního otevřeného dne. |
| Zákonné období FROZEN (ADR-0096 D1; odmítá jen při `openbank.ledger.period-lock.mode=enforce`) | `ACCOUNTING_PERIOD_FROZEN` | Opravu zaúčtovat do aktuálního otevřeného období. |
| Fiskální rok ATTESTED (#869) | `ACCOUNTING_YEAR_CLOSED` | Zaúčtovat opravný zápis do aktuálního otevřeného období. |

Pole `code` je aditivní, `error` se nemění. Odmítnutí je pro stejné datum zápisu deterministické, proto volající nesmí opakovat stejný požadavek beze změny. Žádný volající zatím oba kódy období neobsluhuje zvlášť; dnes je bere jako běžné 409.


### Poplatky

`POST /api/v1/journals/billing-fees` přijímá ID kapsy, účetní třídu vkladu, částku a měnu.
`POST /api/v1/journals/billing-fees/{journalId}/reversal` stornuje potvrzený poplatek s
původními účty a částkou. V hlavičce `Idempotency-Key` je existující klíč billing služby.
Úspěšné přesné opakování vrací stejný žurnál.

## Uzávěrka po doložené opravě

V odděleném testovacím prostředí může operátor po dvou nezávislých schváleních
převést den z CUTOFF do koncového stavu ADJUSTED. Odpověď v1 zachová historický
stav CUTOFF a označí vypořádaný den příznakem `adjusted=true`. Původní rozdíl
zůstává viditelný a tiedOutAt zůstává prázdné. Další přechod už služba odmítne.
Událost obsahuje skutečný cílový stav ADJUSTED. [Postup pro testovací prostředí](../../../../sandbox/adjusted-close/README.md)
Operátor s oprávněním `ledger.approve` použije `POST /api/v1/ledger/accounting-days/{businessDate}/adjusted-close`.
Pošli `Idempotency-Key: adjusted-close:<datum ISO>`. Opakované volání vrátí uložený výsledek.
