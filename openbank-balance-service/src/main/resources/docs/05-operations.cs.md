# Operations

## Build & run

```bash
./gradlew :openbank-balance-service:quarkusBuild
./gradlew :openbank-balance-service:quarkusDev

docker compose -f openbank-infra/docker-compose.yml build balance-service
docker compose -f openbank-infra/docker-compose.yml up -d balance-service
```

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Endpointy

| Path | Port | Účel |
|---|---|---|
| `/api/v1/balances/...` | 8103 | business REST |
| `/api/v1/info` | 8103 | ServiceInfo |
| `/q/openbank/docs` | 8103 | **Docs-as-Service** (tato dokumentace) |
| `/q/openapi`, `/q/swagger-ui` | 8103 | API kontrakt + browser UI |
| `/q/health/{live,ready}` | 8085 | probes (separátní mgmt port) |
| `/q/metrics` | 8085 | Prometheus |

## Konfigurace

| Env var | Default | Účel |
|---|---|---|
| `QUARKUS_DATASOURCE_REACTIVE_URL` | `postgresql://localhost:5432/openbank_balance` | DB |
| `QUARKUS_DATASOURCE_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB heslo — prod přes Vault (ADR 0017) |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka |
| `QUARKUS_REDIS_HOSTS` | `redis://localhost:6379` | idempotency |
| `OPENBANK_BALANCE_LOW_THRESHOLD_EUR` | `100.00` | trigger `balance.low.v1` |
| `OPENBANK_HOLDS_EXPIRY_INTERVAL` | `5m` | sken expirovaných holdů |
| `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM` | nenastaveno (jakýkoli algoritmus, který JWKS realmu podporuje) | Pevně určuje algoritmus podpisu tokenů Keycloaku pro výchozí tenant i tenant `mcp-customer`. GitOps nastaví `ES256`, jakmile realmy podepisují přes ES256; token RS256 je pak odmítnut, i když realm ještě publikuje RSA klíč (#17700). |

⬜ **Toto se nekoná.** Žádný `BootstrapVerifier` neexistuje (`git grep BootstrapVerifier -- '*.kt'` vrací 0; ADR-0017 ho předepisuje a jeho delivery note uvádí, že dodán nebyl), takže `CHANGE_ME_LOCAL_DEV_ONLY` výše start v prod nepřeruší. V nasazení bere `balance-service.yaml` credentials přes `secretKeyRef` z ESO/OpenBao (ADR-0007) a placeholder v něm není — vlastnost drží konfigurace, ne boot-time kontrola (#8426).

## SLO

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl |
|---|---|
| Availability | 99.95% |
| `GET /balances/{id}` p95 | < 50 ms |
| `POST /holds` p95 | < 100 ms |
| Lag Kafka consumer | < 1 s p99 |
| Outbox lag | < 2 s p99 |

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC
- **Readiness:** `/q/health/ready` — DB pool + Kafka consumer + producer + Redis

## Runbooks

### `optimistic-lock-conflict` rate roste

1. Check Prometheus: `rate(http_server_requests_seconds_count{status="409", code="optimistic-lock-conflict"}[5m])`
2. Pokud > 5 req/s → autorizace karty hammeruje stejný účet. Možné scénáře:
   - dva karty terminals zároveň → expected, klient retry
   - bot fraud testing → kontaktuj fraud-detection
3. Mitigace: rozšiř retry s exponential backoff v transaction-service consumeru

### Souběžné zakládání rezervací

Nové rezervace pro stejný účet a měnu čekají na zámek stejného řádku zůstatku
v PostgreSQL. Po získání zámku služba znovu ověří referenci rezervace a posoudí
krytí podle aktuálního zůstatku k datu valuty. Opakování požadavku se stejným
účtem, měnou a referencí vrátí původní ID rezervace bez další blokace prostředků.
Nová rezervace a událost `HOLD_PLACED` v outboxu se zapisují v jedné transakci.
Požadavky s různými referencemi nadále vyžadují dostatečné krytí.

Při nárůstu latence zakládání rezervací porovnejte čekání na zámky v PostgreSQL
s latencí rezervací za stejné období. Pokud klientovi vyprší čas před doručením
ID rezervace, zopakujte požadavek s původní referencí. Návrat k předchozímu
obrazu služby nevyžaduje migraci schématu. Stávající rezervace a záznamy
v outboxu zůstávají uložené.

### Booked vs ledger divergence

Denní recon job (viz `04-data.md`) emituje `balance.reconciliation.diverged.v1` event. Akce:

1. Identifikuj postižené účty
2. Replay od minulé známé konzistentní checkpoint časové značky
3. Pokud replay neopraví → manuální adjustment přes audit-trail (vyžaduje schválení 2 compliance officerů)

### Hold expiry worker zaspal

Symptom: běžné nesyntetické holdy (`reason` není `LEGAL_PROTECTED_WITHDRAWAL` ani `LEGAL_REMITTANCE`) s `expires_at < now()` a `released_at IS NULL` zůstávají déle než 5 minut po expiraci. Právní holdy a syntetické holdy mají zůstat: právní holdy, dokud se nezaúčtují nebo je neuvolní právní maker-checker, syntetické holdy do vlastní cesty uvolnění.

1. Zkontroluj liveness gauge `balance-ordinary-hold-expiry` a logy scheduleru
2. Restartuj pod
3. Admin endpoint expire-holds neexistuje. Job je `OrdinaryHoldExpiryScheduler`.

### Plánovaná úloha selhala

Úlohy pod cluster lockem neúspěšný běh vrátí zpět (rollback) a workflow liveness zapíšou až po commitu. Co další běh dožene, závisí na úloze:

| Úloha | Po neúspěšném běhu |
|---|---|
| Expirace běžných holdů, expirace právních výplat | Další běh (výchozí interval 5 minut) vybere stejnou práci znovu. |
| Rekonciliace zůstatků | Další denní běh kontroluje jen svůj den. Vynechaný den spusť přes `POST /api/v1/balances/reconciliation?asOf=YYYY-MM-DD`. |
| Rekonciliace pobočkových knih | Reporty se zapisují mimo transakci locku, takže už zapsané zůstanou. Další běh zapíše nové. |
| Value-date roll | Neúspěšný den se neopakuje (#20412). Chybí jen jeho oznámení `BALANCE_UPDATED`; efektivní zůstatky se odvozují při čtení a zůstávají správné. Jeden vynechaný den nevyvolá `WorkflowLivenessStale`. |

## Tech-stack matrix

Auto z `BuildInfo`:

| Komponenta | Verze |
|---|---|
| Kotlin | 2.3.20 |
| Quarkus | 3.33.2 LTS |
| JDK | 25 LTS |
| PostgreSQL JDBC | 42.7.x |
| Kafka client | 3.7.x |

## Deploy

CI: `.github/workflows/ci-balance-service.yml` — test → quarkusBuild → SBOM → image push → ArgoCD sync.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## MCP tenant zákazníků bez client-id

Pojmenovaný OIDC tenant `mcp-customer` (JWT zákazníků pro `/api/v1/mcp-balances/*`, aktivní jen při `BALANCE_MCP_ENABLED`) neuvádí `client-id`. Client-id způsobí, že Quarkus introspekuje jako tento klient každý token, který nelze ověřit proti JWKS, a bez `credentials.secret` odpoví Keycloak `401 invalid_client`. Tokeny se ověřují lokálně proti JWKS a připnutému issueru a `token.audience: openbank-balance-service` token stále váže na tuto službu. Kontrola: CI gate `oidc-inbound-introspection-secret`.

### Syntetické platební rezervace

V sandboxovém pilotu přijímá Balance syntetické rezervace CZK pouze od ověřené služby Transaction
pro určený zdrojový účet každé větve. Nastavte `OPENBANK_BALANCE_SYNTHETIC_HOLDS_SOURCE_ACCOUNT_ID` a povolte
`OPENBANK_BALANCE_SYNTHETIC_HOLDS_ENABLED` až po schválení fixture. Pro zpáteční větev nastavte
`OPENBANK_BALANCE_SYNTHETIC_HOLDS_RETURN_ACCOUNT_ID` na odlišný účet stejné fixture. Pro samotnou
odchozí větev ho nechte nenastavený. Účty musí odpovídat fixture Edge a Ledger. Před nastavením
vazby vypořádejte na obou účtech stávající platby a aktivní rezervace. Při návratu nejprve zakažte nové
rezervace a ponechte vazbu účtu do vypořádání stávajících rezervací. Poté vazbu odstraňte nebo
vraťte obraz služby. Sloupec s původem rezervace ponechte pro opakování a audit.

## Nezávislá kontrola čekající žádosti

**Rozsah kontroly.** `balance.credit`, `balance.debit`.

Ověřte směr změny, částku, měnu a dotčený zůstatek. Před nasazením zvlášť prověřte strojová volání pro vypořádání a přesuny zůstatků.

Na adrese `/api/v1/balances/approvals/{id}/review` použijte UUID žádosti z této služby.
Schvalovatel potřebuje jednu z rolí `ROLE_OPERATOR`, `ROLE_ADMIN`, interaktivní přihlášení
zaměstnance, silné ověření a ověřenou totožnost. Od zadavatele se musí
lišit účet i fyzická osoba. Služba pro GET ověřuje `balance.approval.read`
a pro PATCH `balance.approval.decide`. Samotná role k vyřízení nestačí.

1. Pomocí GET načtěte jednu žádost ve stavu `PENDING`. Zkontrolujte cíl
   a celé zadání v `approval.summary`. Při chybějících, zkrácených nebo
   skrytých údajích kontrolu zastavte.
2. V administraci připraví hlas nástroj `admin.approvals.balanceDisposition`. Relace musí
   zahrnovat roli operátora nebo správce, `agent:view`, `agent:execute`,
   `operator-approvals:decide` i příslušnou roli služby. Schvalovatel v konzoli po dodatečném ověření
   zkontroluje podklady, znovu zadá UUID žádosti a jednou potvrdí svou volbu
   (ADR-0224 D7).
3. PATCH předá výslovný hlas `approve` a přesné hodnoty `requestFingerprint`,
   `action` a `createdAt` z GET. Služba znovu ověří obě identity a uloží
   jedno konečné rozhodnutí. Po `APPROVED` může pouze původní zadavatel
   zopakovat totožný příkaz s `X-Approval-Id` při zachování pravidel pro
   podpis, případné silné ověření klienta a idempotenci. Stav `REJECTED` tento návrh uzavírá.

Při 401/403 ověřte přihlášení, oprávnění a nezávislost schvalovatele.
Při 404/409 znovu načtěte frontu služby. Po vypršení časového limitu nejdřív
ověřte výsledek podle záznamu žádosti a identifikátoru volání. Podklady
ani otisk požadavku neukládejte do logů.

**Provozní ověření.** Při `AUTHZ_FOUR_EYES_NATIVE=true` (výchozí nastavení knihovny)
vyžadují uvedené příkazy obsluhy kladné rozhodnutí autorizační politiky, silné přihlášení
a dvě různé fyzické osoby. Odpověď `202` obsahuje `status: PENDING_APPROVAL` a `approvalId`.
Po nezávislém schválení zopakuje původní zadavatel nezměněný požadavek s hlavičkou
`X-Approval-Id: <approvalId>`. Používá-li příkaz klíč idempotence, zachovejte stejný klíč.
Před dalším pokusem ověřte konečný stav. Přepínač `AUTHZ_FOUR_EYES_ENFORCE` řídí ostatní
akce. Po nasazení ověřte úložiště, frontu, zamítnutí vlastního hlasu, nezávislý hlas
a ochranu před dvojím provedením.
