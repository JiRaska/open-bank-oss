# openbank-wealth-service — Dokumentace

> **Co to je:** vlastník aktiv a závazků mimo banku, které deklaruje sám zákazník. Patří sem nemovitosti, sbírky, cenné papíry jinde, podíly ve firmách, soukromé půjčky a podobně ([ADR 0301](../../../../docs/adr/0301-wealth-service-declared-holdings-and-net-worth-composition.md)). **Co to NENÍ:** zdroj bankovních pozic. Nehýbe penězi a deklarovaná částka nikdy není zůstatek.

Dokumentaci publikuje služba na management endpointu `/q/openbank/docs` (Docs-as-Service, [ADR 0019](../../../../docs/adr/0019-docs-as-service.md)).

## TL;DR

- **Stack:** Kotlin / Quarkus 3.x / Hibernate Reactive Panache / PostgreSQL (`wealth-db`, CNPG)
- **Porty:** 8154 (aplikace), 8090 (management)
- **Události:** transakční outbox (ADR-0003) do `openbank.wealth.events`; syntetický provoz je v outboxu označený (ADR-0252)
- **Autentizace:** jen M2M, `ROLE_API`, `ROLE_OPERATOR` nebo `ROLE_ADMIN`. Vlastník přichází v hlavičce `X-Customer-Party-Id`.
- **Syntetická značka (ADR-0252):** aktivum deklarované důvěryhodným kanárkovým principálem se uloží se `synthetic = true` a každá událost o něm nese Kafka hlavičku `x-openbank-synthetic`, včetně přecenění a stažení. Značka patří aktivu, ne requestu, který na něj sáhl.
- **Hranice důvěry:** vlastníka určuje `CustomerContext` z ověřeného `azp` a hlavičky `X-Customer-Party-Id` (#17843). Volající jednající za zákazníka (customer-edge) bez této hlavičky nemůže aktiva vypsat, deklarovat ani na ně sáhnout. Čtení, přecenění, historie ani stažení podle id, jehož scope aktivum nevlastní, odpoví 404. Personál bez hlavičky si ponechá dosah, který už dovoluje jeho grant OPA. Customer-edge vlastnictví před předáním dál stále ověřuje.

## API

| Metoda a cesta | Co dělá |
|---|---|
| `POST /api/v1/holdings` | Deklaruje aktivum pro party z `X-Customer-Party-Id` |
| `GET /api/v1/holdings` | Vypíše aktivní a zastavená aktiva této party |
| `GET /api/v1/holdings/{id}` | Načte jedno aktivum |
| `PUT /api/v1/holdings/{id}/valuation` | Přecení ho; předchozí hodnota zůstává |
| `GET /api/v1/holdings/{id}/valuations` | Všechny kdy uvedené hodnoty, nejnovější první |
| `DELETE /api/v1/holdings/{id}` | Stáhne ho; 409, dokud je zastavené jako zajištění úvěru |

Každé aktivum nese `valuationSource` (`CUSTOMER_DECLARED`, `EXPERT_APPRAISAL`, `MARKET_REFERENCE`) a `valuationAgeDays`. Částku zadanou zákazníkem nesmí nikdo zaměnit za ověřenou a roky staré ocenění nesmí vypadat čerstvě.

Historie ocenění je jen pro přidávání (`declared_holding_valuations`). Je to jediný záznam v této službě, který po ztrátě nejde obnovit.

## Volající a kontrakty

Jediným volajícím je **customer-edge**. Výpis používá pro složení `GET /customer/v1/net-worth` a volá všech šest rout za `/customer/v1/holdings`.

Tento vztah je Pact kontrakt (`pacts/openbank-customer-edge-openbank-wealth-service.json`), který přehrávají tři providerské třídy:

- `WealthPactFolderProviderVerificationTest` ho přehrává na každém PR proti skutečnému Postgresu.
- `WealthNegativeAuthProviderVerificationTest` dokazuje, že volající bez identity dostane 401.
- `WealthPactBrokerProviderVerificationTest` publikuje ověření při pushi do main, aby `can-i-deploy` uměl odpovědět o customer-edge.

## Zapojení při buildu

- **Bod rozhodování politik OPA.** `openbank.authz.opa-pdp-producer.enabled: true` zapne v libs-runtime `OpaPolicyDecisionPointProducer`, který dodá klienta OPA sidecaru podle `opa.url`, `opa.path` a `opa.timeout-ms` (výchozí 500 ms). Čte se při buildu.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.
