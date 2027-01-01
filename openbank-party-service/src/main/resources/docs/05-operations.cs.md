# Provoz

## Build & spuštění

```bash
# Build (fast-jar — nikdy uber-jar)
./gradlew :openbank-party-service:quarkusBuild

# Dev režim (live reload; OIDC vypnuto v %dev)
./gradlew :openbank-party-service:quarkusDev

# Lokální gate před PR
./gradlew :openbank-party-service:detekt :openbank-party-service:ktlintCheck \
          :openbank-party-service:koverVerify :openbank-party-service:build
```

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

Integrační testy (`PartyApiIT`) běží proti per-JVM PostgreSQL + Redpanda (Kafka API) přes Testcontainers (CI infra pilot) místo sdíleného compose stacku — viz `build.gradle.kts`. Dědí `DOCKER_HOST` runneru s fallbackem na unix socket.

## Porty & endpointy

| Cesta | Port | Účel |
|---|---|---|
| `/api/v1/parties/...` | 8111 | business REST API |
| `/api/v1/info` | 8111 | ServiceInfoResource (build metadata) |
| `/api/docs` | 8111 | Swagger UI |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (tato dokumentace) |
| `/q/openapi` | 8085 | OpenAPI spec |
| `/q/health` | 8085 | liveness + readiness (SmallRye Health) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management rozhraní je zapnuté na portu **8085** (`quarkus.management`, root-path `/q`). V `%test` jsou management rozhraní i OIDC vypnuté.

## Konfigurace

| Env var | Default | Účel |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | heslo DB — **MUSÍ být přepsáno v prod (Vault)** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — přepsat v prod |
| (datasource URL) | `postgresql://localhost:5432/openbank_parties` | reactive + JDBC |
| (kafka) | `localhost:29092` | bootstrap servers |
| (oidc) | `http://localhost:8080/realms/openbank` | issuer |
| `OPENBANK_FLAGS_URL` | `http://localhost:8016` | flagd OFREP endpoint (fail-static) |
| `OPENBANK_FLAGS_TIMEOUT_MS` | `100` | timeout vyhodnocení flagu |
| `OPA_URL` | `http://localhost:8181` | OPA sidecar |
| `AUTHZ_ENFORCE` | `false` | OPA advisory vs enforce (ADR-0034) |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata v `/api/v1/info` |

Logy jsou JSON v non-dev profilech; OpenTelemetry OTLP export na `http://localhost:4317`. Bezpečnostní response hlavičky (CSP, HSTS, X-Frame-Options atd.) jsou nastaveny globálně.

## Serverless tier (ADR-0057)

Tiering workloadů / scale-to-zero je řízen [ADR 0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md). party-service je stavová, event-konzumující identity služba (musí být nahoře pro konzumaci KYC/AML eventů a pro dotazy během zakládání účtu), takže patří do always-on tier, nikoli scale-to-zero. Přesný štítek tier ověř proti FinOps klasifikátoru (TBD — není připnuto v service konfiguraci tohoto repa).

## Health checks

- **Liveness** `/q/health/live` — JVM + ArC.
- **Readiness** `/q/health/ready` — DB spojení + Kafka producer/consumer.

Flyway `connect-retries: 10` / interval `2S` pokrývá DB-not-ready-at-boot.

## SLO (cíle)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._

| Metrika | Cíl | Měření |
|---|---|---|
| Dostupnost | 99,9 % | `up{service="openbank-party-service"}` |
| Latence p95 GET | < 100 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latence p95 POST create | < 300 ms | DB zápis + outbox insert |
| Outbox lag | < ~10 s (dispatcher pollne každých 5 s) | stáří pending řádku |
| Lag KYC/AML eventů | nízké jednotky sekund | lag consumer group |
| Chybovost | < 0,1 % 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooky

### Outbox se nevyprazdňuje
1. `SELECT count(*) FROM party_outbox WHERE status='PENDING'`.
2. Zkontroluj dostupnost Kafky pro `openbank.party.events`.
3. Zkontroluj logy dispatcheru: `kubectl logs -l app=party-service | grep PartyOutboxDispatcher`. Circuit breaker může být otevřený — hledej opakované `markFailed` + `last_error`.
4. Vyřeš downstream/broker problém; dispatcher automaticky retryuje na dalším 5s ticku.

### Party zaseknutá v PENDING_KYC
Party přejde na ACTIVE jen když platí **oba** KYC=APPROVED a AML=CLEARED. Zkontroluj `kyc_status` a `aml_status` na řádku. Pokud jeden koncový event nikdy nedorazil, ověř, že ho kyc-/aml-service emitovala (jsou zdrojem pravdy a mohou přehrát — consumer je poison-pill safe a vadné eventy ackne).

### Party zaseknutá PENDING i po obou signálech
Ověř, že konzumované eventy použily přesně rozpoznávané typy (`KYC_CASE_APPROVED`/`KYC_CASE_REJECTED`; AML `newStatus/status` = `CLEARED`/`BLOCKED`). Nerozpoznané hodnoty jsou záměrně ignorovány.

### Duplicitní party 409 při create
E-mail je unikátní. 409 znamená, že e-mail už existuje — dohledej ho přes `GET /parties/search` nebo podle e-mailu; neretryuj naslepo.

### Flyway checksum mismatch při startu
Způsobeno přepsanou aplikovanou migrací. Nastav `QUARKUS_FLYWAY_REPAIR_AT_START=true` v gitops env, nech usadit, pak odstraň. Nikdy needituj aplikovanou migraci — oprav dopředu (srov. V5→V6).

### Doplňování šifrovaných daňových identifikátorů se zastaví před prvním zápisem

Před zápisem služba ověří, že původní straně zkušební hodnotu otevře a u jiné strany ji výslovně
odmítne kvůli neplatnému ověření. Když chybí klíč nebo služba vrátí nejednoznačnou odpověď HTTP 400,
běh skončí před prvním zápisem. Před opakováním zkontrolujte dostupnost služby, nastavení klíče a
oprávnění. Řádky nikdy ručně neoznačujte jako ověřené. Pět selhání služby za sebou během zpracování
zastaví dávku a čas posledního úspěchu se nezmění. Před změnou režimu ukládání ověřte zbývající
řádky podle provozního postupu 0038.

### Daňové ID nejde zašifrovat nebo dešifrovat

`openbank_party_tax_id_request_failed_total` počítá neúspěšná volání služby klíčů, která pocítil volající, podle
`operation` (`seal`, `open`) a `reason`: `rejected` znamená, že uložený šifrovaný text byl odmítnut pro svou vlastní
party, `unavailable`, že služba nedala použitelnou odpověď. Alerty jsou `PartyTaxIdMismatch` a
`PartyTaxIdEncryptionFailed`; postup je v runbooku 0038. Čítače neobsahují id party.

## Deploy / release

- Per-service path-scoped CI (buildne jen při změnách v `openbank-party-service/**`).
- fast-jar Docker image (nikdy uber-jar) přes `openbank-infra/scripts/build-push-service.sh party`.
- Verzování je per-service SemVer; `version.txt` vlastní release-please (neměň ručně). `openapi.yaml:info.version` je nezávislá osa API kontraktu (ADR-0048).

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Výjimky pro stáří nativní passkey MCP v sandboxu

Správa výjimek je ve výchozím nastavení vypnutá. Pravidlo 72 hodin platí, dokud služba Party
nepotvrdí současně aktivní syntetickou fyzickou osobu a platnou výjimku. Přihlášený
administrátor ji může zapsat nebo odvolat v administraci. Nejkratší nastavitelná lhůta je jedna
minuta a výjimka vyprší nejpozději za 24 hodin. Party ukládá aktéra, čas, důvod a změnu v jednom
záznamu. Ověření stáří na základě existujícího záznamu passkey, vlastnictví, podpis a samostatná
kontrola stáří zařízení pro SCA zůstávají povinné.

### Platnost passkey pro MCP ve sdíleném sandboxu

Party spravuje pravidlo i jeho neměnnou historii. Administrátor zadává důvod a platnost nejvýše 24 hodin. Odvolání přidá záznam a platí okamžitě. Výchozí doba je 72 hodin a minimální nastavitelná doba je jedna minuta. Ověření podpisu WebAuthn a samostatná pravidla SCA zůstávají v platnosti.

`PARTY_SANDBOX_MCP_NATIVE_AGE_POLICY` zapínejte pouze ve sdíleném sandboxu. Výchozí hodnota je false.

Oba endpointy pro platnou dobu stáří passkey vyžadují ověřený účet služby Customer Edge s rolí operátora. Samotná role operátora k těmto endpointům přístup nedává.
