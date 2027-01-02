# Compliance

> **Status money-path:** `openbank-psd2-service` **není** uveden v `rules.yaml: money_path_services`. Money path vede přes `consent-service`, `transaction-service` a exekutory plateb (`sepa-payment`, `sepa-instant`, `domestic-payment`), `clearing-service` a `ledger-service` — na které tato fasáda *deleguje*. PSD2 je regulovaný **přístupový kanál** před nimi; jeho útočný povrch je významný (je vystaven do internetu a iniciuje platby), proto je s ním zacházeno s rigorózností přiléhající k money-path, i když nenese label `money-path` a neperzistuje žádnou hodnotu.

## Regulatorní rámec

| Regulace | Vztah k této službě | Implementace |
|---|---|---|
| **PSD2** (Směr. (EU) 2015/2366) + RTS pro SCA/CSC | Toto **je** PSD2 povrch — AIS, PIS, životní cyklus souhlasů pro TPP | `/open-banking/v2` AIS/PIS/souhlasy; eIDAS QWAC autentizace TPP; kontrola role AISP/PISP přes tpp-registry; čtení/iniciace podmíněné souhlasem |
| **ČOBS** (Czech Open Banking Standard) | Lokální verze Open Bankingu | produkty `DOMESTIC_CZ` + `SIPO`; variabilní/specifický/konstantní symbol; rozšíření souhlasu standing-orders / direct-debits; TPP webhook události |
| **eIDAS** (Nař. (EU) 910/2014) | Identifikace TPP přes QWAC certifikáty | `EidasMtlsFilter` bere identitu z klientského certifikátu, který ověřil TLS listener |
| **GDPR** | IBANy a data PSU procházejí kanálem; příkazy k platbám třetích stran se ukládají | PII maskováno v logu (`****<last4>` pro IBANy); jména a IBANy v klidu jen v `payment_initiation`, uchovávají se 5 let, viz [Mapování GDPR](#mapování-gdpr); práva k údajům o účtech a souhlasech obsluhují vlastnící služby |
| **AMLD** | Iniciace plateb krmí AML/sankční screening downstream | screening běží v exekutor/clearing cestě, ne zde; události emitovány pro audit |
| **DORA** (Nař. (EU) 2022/2554) | Provozní odolnost kritického přístupového kanálu | circuit breakery / retry / fallbacky, health probes, metriky, audit události, SLO, runbooky |
| **NIS2** | Síťová a informační bezpečnost | mTLS v clusteru, striktní bezpečnostní response hlavičky, omezený CORS, audit log |

## PSD2 specifika

### Autorizace TPP (čl. 30, RTS čl. 34)

Identita TPP pochází z eIDAS QWAC certifikátu (`organizationIdentifier`) ověřeného TLS listenerem této služby, nikdy z hlavičky; role (`AISP` pro AIS/souhlasy, `PISP` pro platby) je ověřena proti `tpp-registry-service` před spuštěním jakékoli byznysové logiky. Žádná identita ⇒ `401 CERTIFICATE_MISSING`; neautorizováno ⇒ `401 CERTIFICATE_INVALID` (včetně HTTP 403 z registru s platným tělem `authorized:false` pro stejného TPP, což je byznysové zamítnutí, nikoli výpadek); registr nedostupný, vyprší časový limit, otevřený circuit breaker nebo jakákoli jiná odpověď (401, 404, chybně utvořené 403) ⇒ `503` (fail closed).

### Souhlas (čl. 64–67)

Každé AIS čtení a PIS iniciace volá `consent-service.validateConsent(consentId, tppId, scope, iban)`. **Fallback odpírá přístup** (`false`), když je consent-service nedostupná — kanál selhává uzavřeně. `validUntil` souhlasu je při vytvoření omezeno na 90 dní; `frequencyPerDay` a `recurringIndicator` se přenášejí dál. ČOBS rozšíření přístupu se mapují na scopes `STANDING_ORDERS_READ` / `DIRECT_DEBITS_READ`.

### SCA (RTS čl. 4, ADR-0021)

Silné ověření zákazníka se **zde neprovádí**. Fasáda vystavuje SCA odkazy (`startAuthorisation`, `scaStatus`); decoupled flow schvalování na zařízení (bez auto-approve) žije v `sca-service` — viz [ADR 0021](../../../../docs/adr/0021-sca-decoupled-device-approval-no-auto-approve.md).

### Iniciace platby (PIS, čl. 66)

Podporované produkty: SEPA úhrada, instant SEPA a tuzemská platba. Klient každou platbu (přesnou částku a příjemce) schválí v aplikaci banky dřív, než odejde. Neznámý výsledek je `503`, nikdy úspěch. Platba je uložená pod id požadavku TPP, takže opakování nezaplatí dvakrát.

## Mapování GDPR

### Správce / zpracovatel

Pro PSD2 přístupový kanál je OpenBank **správcem** podkladových dat; tato služba jedná jako **pass-through** — osobní data ukládá jen v platebních příkazech třetích stran. Ostatní osobní data jen procházejí za letu, pod explicitním souhlasem PSU.

### Právní základ (čl. 6)

- **Souhlas / smlouva** (čl. 6 odst. 1 písm. a)/b)) — PSD2 přístup je uplatňován pod explicitním souhlasem PSU a podkladovou smlouvou o účtu.
- **Právní povinnost** (čl. 6 odst. 1 písm. c)) — samotná PSD2 nařizuje přístupový kanál pro licencované TPP.

### Práva subjektu údajů

| Právo | Kde obsluhováno |
|---|---|
| Přístup (čl. 15) | vlastnící služby (`account-service`, `consent-service`, `party-service`) |
| Oprava (čl. 16) | vlastnící služby |
| Výmaz (čl. 17) | vlastnící služby; AMLD má kde aplikovatelné přednost |
| Omezení (čl. 18) | zrušení souhlasu (`DELETE /open-banking/v2/consents/{id}`) zastaví přístup TPP |
| Přenositelnost (čl. 20) | vlastnící služby; platební příkazy: viz níže |

### Uložené platební příkazy

`payment_initiation` uchovává 5 let jméno, identifikátor klienta a účet plátce, jméno a IBAN příjemce, částku a zprávu každé platby třetí strany jako doklad o tom, co klient schválil. Příkazy v konečném stavu po této době maže [úloha retence](./05-operations.md#úloha-retence); ve výchozím stavu je vypnutá. Služba zatím nemá rozhraní pro žádosti subjektů údajů, které se uložených příkazů týkají.

**Obojí je podmínkou zapnutí iniciace plateb: automatické mazání po uplynutí doby uchování i způsob, jak vyřídit žádosti o přístup a výmaz týkající se uložených příkazů** (`OPENBANK_PSD2_PAYMENT_INITIATION_ENABLED`, výchozí stav vypnuto). Dokud je přepínač vypnutý, žádný nový příkaz se neukládá.

### Datové toky

- → **tpp-registry-service** (REST): `tppId`, role — autorizace TPP.
- → **consent-service** (REST): `consentId`, `tppId`, scope, IBAN — ověření / životní cyklus souhlasu.
- → **account-service** (REST): `partyId`, `accountId` — AIS čtení (účty/zůstatky/transakce vráceny za letu).
- → **transaction-service** (REST): `accountId` — AIS čtení transakcí.
- → **party-service** (REST): `partyId` — jméno plátce pro platbu.
- → **sca-service** (REST): `partyId`, IBAN a jméno příjemce, částka — schválení klientem.
- → **domestic-payment, sepa-payment, sepa-instant** (REST): jméno a účet plátce a příjemce, částka, zpráva — schválená platba.
- → **Kafka** `openbank.psd2.payment.events` (outbox): kroky plateb zadaných třetí stranou (`PSD2_PAYMENT_*`) pro audit-service.

Žádná data neopouštějí region EU/EHP. Vnější hranicí je TPP, dosažený až po eIDAS autentizaci a ověření souhlasu.

## Mapování DORA (Nař. (EU) 2022/2554)

| Článek | Téma | Implementace |
|---|---|---|
| čl. 5/6 | Řízení ICT rizik | centralizovaná závislost na `openbank-libs`; v provozním registru |
| čl. 9 | Ochrana a prevence | striktní bezpečnostní hlavičky, omezený CORS, mTLS v clusteru, fail-closed souhlas |
| čl. 10 | Detekce | Prometheus metriky, OpenTelemetry trasy, alerting na chybovost / latenci / stav circuitu |
| čl. 11 | Odezva a obnova | circuit breakery + retry + fallbacky izolují downstream poruchy; runbooky v [05 — Provoz](./05-operations.md) |
| čl. 16/17 | Řízení a hlášení incidentů | outbox události do audit pipeline jako důkaz |
| čl. 28 | Riziko třetích stran | TPP prověřeni přes tpp-registry; žádný third-party SaaS v request cestě (vše self-hosted) |

## Bezpečnostní kontroly

- ✅ AuthN TPP: eIDAS QWAC (ověřený klientský certifikát), kontrola role přes tpp-registry (`EidasMtlsFilter`).
- ✅ AuthZ na zdroj: ověření souhlasu u každého AIS čtení / PIS iniciace; **fail closed** při výpadku consent-service.
- ✅ Idempotence: povinná u PIS a vytvoření souhlasu, Redis-backed, replay-safe.
- ✅ Odolnost: MicroProfile Fault Tolerance (timeout / retry / circuit breaker / bulkhead / fallback) u každého výstupního volání.
- ✅ Bezpečnostní response hlavičky: CSP, HSTS, `X-Frame-Options: DENY`, `X-Content-Type-Options`, `Referrer-Policy`, `Permissions-Policy`.
- ✅ Minimalizace PII: IBANy maskovány v logu; jména plátce a příjemce jen u platby třetí strany.
- ✅ Audit: notifikace emitovány přes outbox → Kafka do audit pipeline.
- ✅ TLS: mTLS v clusteru; QWAC terminované na bráně.
- ⚠️ Banka zatím nevynucuje omezení historie transakcí podle čl. 10 RTS (90 dní bez nového SCA).
- ⚠️ **Drift OpenAPI ↔ kód:** názvy hlaviček a port serveru se liší mezi `openapi.yaml` a zdroji (viz [03 — API](./03-api.md)); sladit před publikací kontraktu TPP.
