# Provoz

## Build a spuštění

```bash
# Build (lokálně) — fast-jar (nikdy uber-jar)
./gradlew :openbank-psd2-service:quarkusBuild -Dquarkus.package.jar.type=fast-jar

# Dev režim (live reload; OIDC vypnuté v %dev)
./gradlew :openbank-psd2-service:quarkusDev

# Lokální brána před PR
./gradlew detekt ktlintCheck koverVerify build
```

Image skládá `.github/workflows/Dockerfile.deploy` z fast-jaru sestaveného na hostu: kopíruje layout `quarkus-app/` do runtime base `openbank-golden-runtime` (Temurin 25 jlink + CDS na distroless/cc, glibc; ADR-0410), běží jako non-root uživatel `openbank` (uid 100 / gid 101) a startuje s `-XX:+UseZGC`. `EXPOSE`uje `8107`.

## Endpointy

| Cesta | Port | Účel |
|---|---|---|
| `/open-banking/v2/...` | 8107 | Open Banking AIS / PIS / souhlasy (směrem k TPP) |
| `/open-banking/v2/...` | 8443 | totéž přes TLS 1.3 s klientským certifikátem TPP, je-li nastaven certifikát serveru |
| `/open-banking/sandbox/v2/...` | 8107 | sandbox fixtures (bez autentizace) |
| `/open-banking/docs` | 8107 | Swagger UI |
| `/api/v1/info` | 8107 | service / build metadata |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (tato dokumentace) |
| `/q/health` | 8085 | liveness + readiness (`smallrye-health`, root-path `/q`) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management rozhraní je zapnuté na samostatném portu (`quarkus.management.port=8085`, `host=0.0.0.0`, `root-path=/q`). OpenTelemetry OTLP trasy exportují na `:4317`.

## Konfigurace

| Nastavení / env | Výchozí | Účel |
|---|---|---|
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | OIDC client secret služby — **přepsat v prod** |
| `TPP_REGISTRY_SERVICE_URL` | `http://localhost:8108` | base URL REST klienta tpp-registry |
| `quarkus.smallrye-reactive-messaging.kafka.bootstrap-servers` | `localhost:29092` | Kafka brokeři |
| `quarkus.redis.hosts` | `redis://localhost:6379` | idempotenční cache |
| `quarkus.oidc.auth-server-url` | `http://localhost:8080/realms/openbank` | Keycloak realm |
| `openbank.psd2.idempotency-ttl-seconds` | `86400` | TTL idempotenční cache |
| `OPENBANK_PSD2_SANDBOX_TPP_CA_ENABLED` | `false` | dovolí start s CA syntetických TPP v úložišti důvěry; **pouze sandbox** |
| `OPENBANK_PSD2_PAYMENT_INITIATION_ENABLED` | `false` | iniciace plateb třetími stranami; zapne ji jen hodnota `true`. Ve vypnutém stavu nová platba vrací `503`, platební službě se nic neposílá a informace o účtu i souhlasy fungují. Podmínky zapnutí: na tyto platby se vztahují zákaznické platební limity, uložené platební příkazy se po uplynutí doby uchování automaticky mažou a žádosti o přístup a výmaz, které se jich týkají, lze vyřídit |
| `OPENBANK_PSD2_SEPA_INITIATION_ENABLED` | `false` | vedle přepínače výše je nutný pro `sepa-credit-transfers` a `instant-sepa-credit-transfers`; zapne ho jen hodnota `true`. Podmínky zapnutí: platební služby SEPA umějí směrovat platbu bez BIC banky příjemce, nebo ho psd2 dodá; obě služby mají TLS listener a nasazení na něj nastaví `SEPA_PAYMENT_SERVICE_URL` a `SEPA_INSTANT_SERVICE_URL` |
| `OPENBANK_PSD2_FUNDS_CONFIRMATION_ENABLED` | `false` | potvrzení dostupnosti prostředků pro vydavatele karet; zapne ho jen hodnota `true`. Ve vypnutém stavu dotaz i nový souhlas vrací `503`. Podmínka zapnutí: aplikace klientovi tento druh souhlasu vysvětlí |
| `OPENBANK_PSD2_FUNDS_MAX_QUESTIONS` | `30` | na souhlas za 24 hodin: dotazy na prostředky (1 až 100); jiná hodnota zastaví start |
| `OPENBANK_PSD2_FUNDS_MAX_NARROWING_REFUSALS` | `3` | na souhlas za 24 hodin: odpovědi „ne“ na nižší částku než dřív (1 až 10); jiná hodnota zastaví start |
| `openbank.rate-limit.max-concurrent-requests` | `100` | strop souběhu |
| `openbank.outbox.poll-interval` / `initial-delay` | `5s` / `5s` | kadence dispatcheru outboxu |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build provenance vystavená na `/api/v1/info` |

**Úložiště důvěry pro TPP:** Vydavatel přidaný do úložiště důvěry nebo z něj odebraný platí až po restartu; certifikát serveru se načítá znovu každou hodinu.

Parametry odolnosti žijí pod `openbank.resilience.{circuit-breaker,retry,timeout}` a mapování topicu pod `mp.messaging.outgoing.psd2-payment-events-out` (topic `openbank.psd2.payment.events`, String serializery).

Bezpečnostní response hlavičky jsou nastaveny globálně (`X-Content-Type-Options`, `X-Frame-Options: DENY`, CSP `default-src 'self'`, HSTS, `Referrer-Policy`, `Permissions-Policy`). CORS je omezen na `http://localhost:3000` s allowlistem Open Banking hlaviček (`Consent-ID`, `Idempotency-Key`, `TPP-*`, …).

## Health checky

- **Liveness:** `/q/health/live` — JVM + ArC běží.
- **Readiness:** `/q/health/ready` — Kafka producer + konektivita Redis (kromě outboxu žádná byznysová DB k hlídání).

## Serverless tier (ADR-0057)

PSD2 je **externě vystavený, TPP řízený** povrch s nárazovým, na latenci citlivým provozem a fail-closed závislostí na souhlasu. V rámci scale-to-zero workload tierů (viz [ADR 0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md)) by měl být klasifikován tak, aby během pracovní doby udržoval teplou minimální repliku a vyhnul se cold-start latenci u volání TPP; přesné přiřazení tieru řídí FinOps klasifikátor (TBD — ověřte proti živému výstupu klasifikátoru, ne natvrdo zde).

## SLO (cíle)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Měření |
|---|---|---|
| Dostupnost | 99,9 % | `up{service="openbank-psd2-service"}` |
| Latence p95 AIS GET | < 150 ms | `http_server_requests_seconds{quantile=0.95}` (vč. ověření souhlasu + downstream čtení) |
| Latence p95 PIS POST | < 400 ms | zahrnuje dohledání účtu a plátce a žádost klientovi |
| Zpoždění outboxu | < 10 s | stáří nejstaršího `PENDING` řádku (poll interval 5 s) |
| Chybovost | < 0,1 % 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooky

### TPP dostává 503 SERVICE_UNAVAILABLE

Příčina: circuit breaker `tpp-registry` otevřen nebo registr nedostupný.
1. Zkontrolujte zdraví a dostupnost tpp-registry z podu (`TPP_REGISTRY_SERVICE_URL`).
2. Prozkoumejte logy na `TPP registry circuit open` / `authorization failed`.
3. Breaker se po nakonfigurovaném delay (5 s) automaticky zotaví, jakmile je registr zdravý; manuální reset není potřeba.

### TPP nečekaně dostává 401 CONSENT_INVALID

Příčina: `consent-service` vrátil neplatné, souhlas patří jinému TPP, nebo je účet mimo souhlas. Výpadek vrací `503`, ne `401`.
1. Porovnejte příjemce souhlasu s identitou TPP v požadavku.
2. Ověřte, že scope souhlasu odpovídá operaci (`ACCOUNTS_READ` / `BALANCES_READ` / `TRANSACTIONS_READ` / `*_INITIATE`).
3. Potvrďte, že souhlas neexpiroval (při vytvoření omezeno na 90 dní).

### Vypnutí a zapnutí iniciace plateb

Přepínač platí až po restartu. Když je iniciace plateb vypnutá, schválení se nespotřebují a nic se neodesílá, ani opakovaně. Platba, kterou plátce neschválil, zůstává `RCVD`. Schválená platba bez známého výsledku zůstává `PDNG`; dřívější pokus se dál dohledává. Už odeslaná platba dál vrací svůj skutečný stav. Po opětovném zapnutí skončí platba, jejíž schválení mezitím vypršelo, jako `RJCT`.

Produkty SEPA: psd2 neposílá BIC a platební služby SEPA takovou platbu odmítnou s `RC01` až po schválení plátcem. Dokud je v nich vypnuté odesílání do schématu (`SEPA_SCHEME_SUBMISSION_ENABLED`, `SCT_INST_SCHEME_SUBMISSION_ENABLED`), schválená platba zůstává neodeslaná a vrací `ACTC` nebo `PDNG`, nikdy `ACSC`.

### Platba třetí strany zůstává PDNG

Její výsledek není známý. Služba ji každých 30 s dohledává v platební službě a znovu ji odesílá jen pod stejným klíčem.
1. Pokud se nevyřeší, najděte platbu v platební službě podle klíče `psd2-payment:<id>` dřív, než cokoli uděláte ručně. Nikdy nezakládejte druhou.
2. Schválení platí jednu hodinu, i přes půlnoc. Potom se platba jen dohledává. Pokud ji platební služba má, vrací se její skutečný stav. Pokud ji nemá a poslední pokus je starší než deset minut, platba skončí jako `RJCT`. Když dohledání selže, výsledek zůstává neznámý, dokud dohledání zase nefunguje.
3. Opakovaný záznam `Payment service answered 401/403/409` (ERROR) u jedné platby další volání nevyřeší. `401`/`403`: zkontrolujte klienta `openbank-psd2` a politiku platební služby. `409`: porovnejte příkaz v platební službě s příkazem v `payment_initiation`.

### Psd2FundsConfirmationLimitReached

Některý souhlas za poslední hodinu vyčerpal jeden ze svých limitů. Může jít o klienta, kterému byla karta třikrát odmítnuta pro stále menší částky, nebo o vydavatele, který se ptá, aby zjistil zůstatek.

Na jeden souhlas služba za 24 hodin odpoví nejvýš na `OPENBANK_PSD2_FUNDS_MAX_QUESTIONS` (30) dotazů a nejvýš `OPENBANK_PSD2_FUNDS_MAX_NARROWING_REFUSALS` (3) odpověďmi „ne“ na menší částku než dřív. Potom každý dotaz dostane `429`, dokud neuplyne 24 hodin od prvního.

1. Souhlas je uvedený v logu na řádku `Funds confirmation: the limit of ... is reached`.
2. Časy dotazů za poslední dny přečtěte z `ais_access` (resource `funds`), počty za aktuálních 24 hodin z `funds_check_window`. Částky a odpovědi se záměrně neukládají. Jeden den na limitu je běžný. Limit ve více dnech nebo u více souhlasů jednoho TPP ani mnoho dotazů během sekund běžné nejsou.
3. U takového vzorce kontaktujte TPP přes compliance; souhlas klienta lze mezitím odvolat.
4. Pokud na limit opakovaně naráží běžný provoz, navrhněte nové hodnoty podle naměřených čísel.

**Obě výchozí hodnoty jsou odhady.** Ověřte je na skutečném karetním provozu: před zapnutím potvrzení prostředků i po něm porovnejte s limity počet řádků na souhlas a den v `ais_access` (resource `funds`) a počty v `funds_check_window`.

### Úloha retence

Jednou denně (03:40 UTC) hledá v `payment_initiation`, `ais_access` a `consent_authorisation` záznamy po uplynutí doby uchování.

| Nastavení | Výchozí | Význam |
|---|---|---|
| `OPENBANK_PSD2_RETENTION_ENABLED` | `false` | úlohu zapne jen hodnota `true`; pak počítá |
| `OPENBANK_PSD2_RETENTION_DRY_RUN` | `true` | jen hodnota `false` dovolí zapnuté úloze mazat |
| `OPENBANK_PSD2_RETENTION_YEARS` | `5` | 5 až 30; jiná hodnota zastaví start |

1. Úlohu zapněte a ponechte zkušební běh. Po dalším běhu udává `openbank_psd2_retention_due{table}`, kolik záznamů by mazání odstranilo. Chybějící číslo znamená, že se od startu žádné počítání nepodařilo.
2. Číslo porovnejte s dotazem do tabulky. Smazání lze vrátit jen ze zálohy, proto vyžaduje souhlas vlastníka dat. Souhlas se týká i samotné doby: ADR-0118 ji pro platební příkazy třetích stran neurčuje a pět let pochází z `governance.yaml`.
3. Zkušební běh nastavte na `false`. Jeden běh smaže nejvýše 100 dávek po 500 záznamech na tabulku, od nejstarších; počítá je `openbank_psd2_retention_deleted_total{table}`. Teprve pak úloha hlásí heartbeat `psd2-retention`.

`openbank_psd2_retention_unfinished{table="payment_initiation"}` udává příkazy, které přišly dříve než před touto dobou a stále nejsou v konečném stavu. Ty se nikdy nemažou. Nejdřív zjistěte, proč je každý z nich stále otevřený. Příkaz ve stavu `AWAITING_PSU` bez `challenge_id` byl přerušen dřív, než byl klient požádán o schválení; nic se pro něj neodeslalo a dál ho posune jen stejný požadavek stejné třetí strany. Krok, který takové příkazy ukončí, zatím chybí a je podmínkou zapnutí iniciace plateb.

Po smazání dostane třetí strana na dotaz na stav příkazu `404`. Stav `SUBMITTED` je zde konečný, protože tato služba už s příkazem nic nedělá; samotná platba zůstává v platební službě.

### Roste zpoždění outboxu

1. Spočítejte čekající řádky: `SELECT count(*) FROM payment_event_outbox WHERE status='PENDING'`.
2. Zkontrolujte dostupnost Kafky a topic `openbank.psd2.payment.events`.
3. Prozkoumejte logy `PaymentEventOutboxDispatcher`; publikační cesta je omezena bulkheadem (1) a circuit breakerem — výpadek Kafky parkuje řádky jako `PENDING`/`FAILED` a ty se opakují při dalším pollu.

### Idempotenční replay

Opakované PIS volání se stejným `Idempotency-Key` (stejný `tppId`+produkt) vrátí cachovaný `201` s `X-Idempotency-Replayed: true`. To je očekávané a bezpečné.

## Flyway operace

Migrace jsou po aplikaci neměnné. Pokud checksum mismatch blokuje start na živé DB, dočasně nastavte `QUARKUS_FLYWAY_REPAIR_AT_START=true` a po ustálení jej odstraňte (nikdy nepřepisujte aplikovanou migraci).

## Deploy / release

- Per-service path-scoped CI buildy jen změněné služby. Release je automatický přes **release-please** z Conventional Commits — nikdy ručně needitujte `version.txt` ani `CHANGELOG.md`. Aktuální release verze: `version.txt = 0.3.0`.
- Build/push image přes `openbank-infra/scripts/build-push-service.sh openbank-psd2-service` (host-side `quarkusBuild`, fast-jar). GitOps image tagy: při merge konfliktech berte `--ours` pro image řádky.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.
