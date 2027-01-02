# Operations

## Build & run

```bash
# Build (lokálně)
./gradlew :openbank-account-service:quarkusBuild

# Run dev mode (live reload)
./gradlew :openbank-account-service:quarkusDev

# Docker (z openbank-infra/)
docker compose build account-service
docker compose up -d account-service
```

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Endpointy

| Path | Port | Účel |
|---|---|---|
| `/api/v1/accounts/...` | 8100 | business REST API |
| `/api/v1/authorizations/...` | 8100 | správa oprávnění |
| `/api/v1/info` | 8100 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8100 | **Docs-as-Service** (tato dokumentace) |
| `/q/openapi` | 8100 | OpenAPI spec |
| `/q/swagger-ui` | 8100 | Swagger UI (jen dev) |
| `/q/health` | 8100 | liveness + readiness |
| `/q/metrics` | 8100 | Prometheus |

## Konfigurace

| Env var | Default | Účel |
|---|---|---|
| `POSTGRES_HOST` | `localhost` | DB host (in docker: `openbank-postgres`) |
| `POSTGRES_PASSWORD` | `openbank_pgpass_local_dev` | DB password — **MUSÍ být přepsán v prod přes Vault** |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:29092` | Kafka brokers |
| `REDIS_URL` | `redis://localhost:6379` | Idempotency cache |
| `KEYCLOAK_URL` | `http://localhost:8080` | OIDC issuer |
| `QUARKUS_LOG_LEVEL` | `INFO` | per-package: `com.openbank.account=DEBUG` |

⬜ **Toto se nekoná.** V `openbank-libs` žádný `BootstrapVerifier` není (`git grep BootstrapVerifier -- '*.kt'` vrací 0) — ADR-0017 ho předepisuje a jeho delivery note uvádí, že dodán nebyl. Start se tedy při dev placeholderu v prod profilu nepřeruší, protože to nekontroluje nic.

Co drží heslo mimo prod: nasazený manifest `openbank-infra/gitops/components/accounts/account-service.yaml` bere credentials přes `secretKeyRef` z ESO/OpenBao (ADR-0007) a neobsahuje žádný `CHANGE_ME` ani `_local_dev_only` literál. Je to vlastnost konfigurace, ne boot-time kontrola — nasazení se špatnou hodnotou nebude odmítnuto, jen selže při připojení k databázi (#8426).

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC running. Restart pod při fail.
- **Readiness:** `/q/health/ready` — DB connection pool + Kafka producer + Redis.

Probe nastavení v `k8s/account-service.yaml`:

```yaml
livenessProbe:
  httpGet: { path: /q/health/live, port: 8100 }
  initialDelaySeconds: 30
  periodSeconds: 10
readinessProbe:
  httpGet: { path: /q/health/ready, port: 8100 }
  initialDelaySeconds: 10
  periodSeconds: 5
```

## SLO

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Měření |
|---|---|---|
| Availability | 99.9% (8.76h/rok downtime) | Prometheus `up{service="account-service"}` |
| Latence p95 GET | < 100 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latence p95 POST (open account) | < 300 ms | obsahuje DB write + outbox insert |
| Outbox lag | < 2 s | `account_outbox_pending_age_seconds` (custom metric) |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Outbox lag roste

1. Check `account_outbox` PENDING count: `SELECT count(*) FROM account.account_outbox WHERE status='PENDING'`
2. Check Kafka broker reachability: `kcat -L -b kafka:9092`
3. Check dispatcher logs: `kubectl logs -l app=account-service | grep AccountOutboxDispatcher`
4. Pokud > 10k PENDING: zvyš batch size (`OUTBOX_BATCH_SIZE=500`) a počet dispatcher threadů.

### Idempotency key conflict

Symptom: 409 `idempotency-key-mismatch`. Příčina: klient reuse key s jiným payloadem. Akce: NE retry — fix client, nebo nový key.

### DB connection pool exhausted

Pool size: 30 (default). Pokud saturated:

1. Check active queries: `SELECT * FROM pg_stat_activity WHERE datname='openbank' AND application_name='account-service'`
2. Long-running TX? Kill: `SELECT pg_cancel_backend(pid)`
3. Zvyš pool: `quarkus.datasource.reactive.max-size=50` (přes config map).

### Otevření účtu odmítnuto: PRODUCT_CATALOG_UNAVAILABLE / PRODUCT_REVISION_NOT_PUBLISHED

Od ADR-0341 D1 se účet otevře jen s pinem PUBLIKOVANÉ revize katalogu (fail-closed na pinu; při
odmítnutí se nic neuloží). Výsledky počítá `openbank_account_product_revision_pin_total{outcome}`
(`pinned`, `catalog_unavailable`, `no_published_revision`, `product_not_found`, `product_not_eligible`).

- Roste `catalog_unavailable`: product-catalog neběží, je škálovaný na nulu, nebo odmítá token služby
  (401/403 se počítá sem, nikdy jako „nenalezeno“). Čtení katalogu používá sdílený resilience profil
  `read` (timeout 2 s, 2 opakování, circuit breaker); zkontrolujte pody katalogu a URL / Host override
  rest-clientu `product-catalog-api`. Otevření z onboardingu (Kafka) se opakuje a pak jde do DLQ, takže
  se po obnovení katalogu přehraje.
- `no_published_revision`: produkt nemá k okamžiku otevření publikovanou revizi. Vlastník katalogu ji
  publikuje; služba to nemůže obejít.
- `openbank_account_product_revision_unpinned` je dluh backfillu (účty z doby před V33); nesmí růst.
  Růst znamená, že nějaká cesta otevření pin vynechala. Viz 04-data, plán backfillu.

### Jaké standing vracejí čtení účtu?

`openbank_account_standing_answers_total{account_status, may_debit, may_credit}` počítá každé zodpovězené
čtení jednoho účtu (`GET /api/v1/accounts/{accountId}` a `GET /api/v1/accounts/iban/{iban}`) podle vráceného
standing. `may_debit` a `may_credit` mají hodnotu `true`, `false` nebo `unavailable`; `unavailable` znamená, že
standing nešlo zjistit, a nikdy se nepočítá jako `false`. Seznamy, odmítnutá čtení a neznámé účty se
nepočítají. Štítky neobsahují žádný identifikátor. Když počítání selže, čtení se přesto zodpoví.

- Než na standing začne záviset další služba, `increase(...{account_status="active", may_debit="true",
  may_credit="true"}[1h])` nad nulou ukazuje, že běžná čtení vracejí některému volajícímu použitelnou
  odpověď. Neukazuje, že účty smí číst i vlastní identita nové služby; to ověřte zvlášť.
- Roste `unavailable`: nejdřív zkontrolujte `openbank_account_restriction_source_failure_active`.

### Product-IR onOpen shadow (ADR-0352 §9)

Rozhoduje původní cesta otevření; shadow pouze porovnává. `ProductShadowScheduler` (každých 5 min,
`openbank.account.product-shadow.*`) zařadí potvrzené účty s pinem do `account_product_shadow_input`
(V43) a každý znovu rozhodne hookem `onOpen` revize, na kterou byl účet připnut, až po ověření
publikačního podpisu (`openbank.account.product-shadow.verification.mode`: výchozí `disabled`,
`openbao`, `hmac` jen dev/test). Nikdy neběží uvnitř otevření, takže ho nemůže zablokovat, zdržet ani
shodit. Odmítnuté otevření nezapíše řádek, porovnávají se tedy jen povolená otevření.
`openbank.account.product-ir.decision-mode` je výchozí `shadow`; neznámá hodnota zastaví start.

ADR-0403 D5 (#18533): `openbank.account.product-shadow.verification.accepted-key-ids` vyjmenuje všechny klasické klíče, kterými smí být revize podepsána (bez nastavení jen `key-id`); podpis jiným klíčem ověřením neprojde. `dual-required-key-ids` určuje značkový klíč (nový `product-ir-publish-v2` duálního formátu): revize podepsaná tímto klíčem musí nést ML-DSA-87 polovinu, která se lokálně ověří klíčem z `ml-dsa-trusted-keys` (`keyId:base64`, veřejný klíč Transit klíče OpenBao `product-ir-publish-ml-dsa`), jinak je výsledkem `verification_failed`. Bez poloviny smí projít jen klíče z `legacy-key-ids` (výchozí `product-ir-publish`); klíč v2 tam nikdy neuvádějte. Služba odmítne start v každém režimu, když přijímaný klíč (včetně `key-id`) není ani značkový, ani legacy, když je obojí, když značkový klíč nemá důvěryhodný klíč, nebo když jsou nastavené důvěryhodné klíče a žádný klíč není značkový. Jakmile je lokálně uložena duální revize produktu, pozdější revize bez poloviny je odmítnuta, i po restartu. Polovina se ukládá s lokální kopií (sloupce `ml_dsa_key_id`, `ml_dsa_signature`). Všechny tři hodnoty nastavte u každého konzumenta dřív, než product-catalog přepne na formát `dual`.

**Nevracejte product-catalog z `dual` na `classical`.** Každá další revize produktu, který už duální revizi má, je pak podepsána bez poloviny a služba ji trvale a záměrně odmítá. Chybnou duální revizi nahraďte další duální. Stejně nevratné je zahození sloupců z V46 při rollbacku: lokální kopie je neměnná a čte se před katalogem, takže revize se značkovým klíčem bez uložené poloviny je odmítnuta a už se znovu nenačte (poznámka k rollbacku uvnitř V46 tvrdí „until re-fetched“, což neplatí; aplikovaná migrace se nemění).

`decision-mode: ir` (hotové, nikde zapnuté): ověřený hook `onOpen` rozhodne otevření dříve, než se cokoli
zapíše (i před passport intentem), k okamžiku pinu, a odmítne, kde rozhodnout nedokáže; původní cesta nikdy
nerozhoduje místo něj. Start selže pro `ir` s `verification.mode=disabled` nebo s ověřovatelem, který nejde
sestavit (chybějící secret, nečitelný CA soubor). Odmítnutí vrací 503 `PRODUCT_IR_UNAVAILABLE` + `Retry-After` (důvody
`REVISION_UNAVAILABLE`, `VERIFIER_UNAVAILABLE`, `RESOLUTION_FAILED`) nebo 422 `PRODUCT_IR_UNDECIDABLE`;
důvod je v logu a v `refused_total{reason}`, odmítající pravidlo vrací
422 `PRODUCT_IR_REJECTED`. Série (registrované na 0 v každém režimu):
`openbank_product_ir_opening_decision_total{outcome=ALLOWED|NO_ONOPEN_RULES|REJECTED|REFUSED}` a
`openbank_product_ir_opening_refused_total{reason}`. Před nastavením `ir` v prostředí: nulová divergence
shadow tam a funkční ověření `openbao`. Rollback: `ACCOUNT_PRODUCT_IR_DECISION_MODE=shadow`.

Série (`consumer="account"`): `openbank_product_shadow_inputs_total`,
`openbank_product_shadow_compared_total{product,rule_id}`, `openbank_product_shadow_diverged_total{product,rule_id}`,
`openbank_product_shadow_not_comparable_total{reason}`; workflow liveness `account-product-shadow`.

- `diverged_total` nad nulou: IR by odmítlo otevření, které původní cesta povolila. Přečtěte řádek fronty
  (`outcome = 'DIVERGED'`, `rule_id`) a revizi; nepřepínat.
- `not_comparable{reason="verification_disabled"}`: ověření je vypnuté, nic se neporovnává. Nikdy to
  není shoda.
- `not_comparable{reason="rule_unmapped"}`: pravidlo `onOpen` závisí na atributech zákazníka, které stav
  při otevření nenese; počítá se, neporovnává.
- Workflow stale: scheduler přestal uspívat; hledejte v logu podu `product shadow`.
- `openbank_product_shadow_completed_total{outcome}` počítá každý dokončený řádek fronty jednou (vstupy se
  s ním sesouhlasí); `openbank_product_shadow_persist_failed_total` počítá řádky, které nešlo zapsat (lease je
  vrátí s dalším pokusem). Dokončené řádky se mažou po `retention-days` (90).
- Alert `ProductShadowEvidenceLost`: řádek po 12 pokusech skončil s příponou `_EXHAUSTED`, takže o tomto otevření
  není žádný verdikt. Alert `ProductShadowOutcomeNotWritten`: řádek nešlo zapsat nebo se ztratil nárok na něj a
  proces po 15 minutách stále běží. `ProductShadowStalled` může znamenat i to, že každý pokus končí jako
  `TRANSIENT_FAILURE`, nejen že scheduler neběží.
- Znovuotevření: řádek s výsledkem končícím na `_EXHAUSTED` lze znovu porovnat, dokud řádek existuje
  (`retention-days` od dokončení, výchozí 90). Vlastní údaje nenese; comparator znovu přečte účet a jeho pin
  a účet, který už neexistuje, skončí jako `SOURCE_MISSING`. Dokud řádek existuje, intake otevření znovu
  nezařadí. Endpoint pro to není. Jde o zkontrolovanou změnu v databázi, provedenou po odstranění příčiny
  a v době, kdy frontu žádný worker nezpracovává: v `account_product_shadow_input` nastavte
  `status = 'PENDING'`, `attempts = 0`, `next_attempt_at = now()` a vymažte `claimed_at`, `claim_token`,
  `completed_at` a `outcome`, jen u řádků, jejichž výsledek končí na `_EXHAUSTED`.
- `openbank_product_shadow_verifier_config_failed_total` nad nulou: ověření je špatně nastavené (neznámý režim,
  `hmac` v produkci, chybějící secret, nečitelný CA soubor). Služba přesto startuje a otevírání účtů to
  neovlivní, shadow ale nic neporovnává, dokud se konfigurace neopraví.
- Předpoklady pro `verification.mode=openbao` (tato služba je nezajišťuje): role v OpenBao pro account
  s `verify` jen na publikační klíč, `verification.openbao.ca-file` s CA OpenBao a egress NetworkPolicy
  do OpenBao.

## Tech-stack version matrix

Auto-generated z `libs.versions.toml` při buildu, dostupné v `/api/v1/info` payloadu:

| Komponenta | Verze |
|---|---|
| Kotlin | 2.3.20 |
| Quarkus | 3.33.2 LTS |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime) |
| Gradle | 9.5.1 |
| PostgreSQL driver | 42.7.x |
| Kafka client | 3.7.x |
| Jackson | 2.18.x |

## Lokální dev

```bash
# Spusť infra (postgres, kafka, redis, keycloak)
make up

# Spusť service v dev mode
./gradlew :openbank-account-service:quarkusDev

# Test endpoint
curl -H "Authorization: Bearer $(./scripts/get-token.sh)" \
     http://localhost:8100/api/v1/accounts

# Live edit kódu → automatic restart, no rebuild needed
```

## Deploy / release

CI per-service pipeline (`.github/workflows/ci-account-service.yml`):

1. `./gradlew :openbank-account-service:test` — unit + integration testy
2. `./gradlew :openbank-account-service:quarkusBuild` — fast-jar build
3. CycloneDX SBOM generation
4. Docker image build → push to registry
5. CD: ArgoCD picks up new tag from `k8s/account-service.yaml` bump

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Volání transaction-service

Úvěrování uvítacího bonusu se odesílá přes sdílenou fasádu `TransactionClient` z generovaného modulu `openbank-client-transaction` (ADR-0319), která HTTP odpověď klasifikuje na jednom místě. Stav 2xx znamená přiznáno jen tehdy, když fasáda přečte transakci ve stavu COMPLETED a adaptér ověří přítomnost jejího identifikátoru; jakýkoli jiný stav 2xx (FAILED, probíhá, nečitelné tělo) se vyhodí jako nejistě dokončený a zopakuje se se stejným idempotentním klíčem. Odpověď 409 nebo odmítnutí 400/422 nadále způsobí selhání přiznání, stejně jako dříve výjimka klienta. Jakýkoli jiný stav nebo ztracené spojení se vyhodí, aby volající zopakoval pokus; požadavek musí zachovat původní idempotentní klíč `welcome-bonus-<accountId>`. Tento zdroj nedokládá živou ochranu poskytovatele pro každé souběžné nebo vícedenní opakování. Konfigurace se nezměnila.

Chybějící identifikátor transakce zůstává nejistým výsledkem a nikdy nepotvrdí přiznání bonusu. Zachovává se tím původní požadavek vazby potvrzení. Oprava nemění přijímané stavy 200/201/202/206. Existující logování výjimek mimo tuto kontrolu není prohlášené za anonymní.


### Identita pro čtení publikované revize

Čtení produktu a publikované revize používá vlastní pojmenovaný klient `m2m` služby account.
Před nasazením musí konfigurace vydavatele tokenů dodat tomuto klientovi scope `catalog:read`;
role operátora není potřeba. Odmítnutí autorizace dál zablokuje otevření účtu jako nedostupný
katalog. Před aktivací ověřte čtení publikované revize běžnou identitou služby; změna zdrojů
ani testovací token nedokládají živou konfiguraci. Při návratu odeberte společně grant pro
čtení, scope a výběr klienta. Již uložené vazby účtů na revize zůstanou zachované.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.

### Sandboxová fixture bez vítacího bonusu

Nastavte `OPENBANK_WELCOME_BONUS_EXCLUDED_PARTY_ID` na UUID vyhrazené syntetické party a před
jejím založením nebo aktivací ověřte nasazení Account. Operátorské Party API přijímá zadané UUID.
Výjimka zachová aktivaci účtů CURRENT a SAVINGS a pro toto UUID vynechá kredit i jeho notifikaci.
Pokud výjimku nepotřebujete, nechte proměnnou nenastavenou.

Čtení zůstatku účtu přijímá volitelnou měnu ISO 4217. Zadaná měna vybírá odpovídající aktivní kapsu, při vynechání se nadále používá primární měna účtu. Chybějící kapsa či zůstatek vrací 404. Tuto kompatibilní změnu nasaďte před požadavky Domestic na měnu držené platby.

## Halda testovací JVM

Testy účtu s `@TestProfile` běží v `accountProfileTest`, jedna třída na JVM a dvě JVM současně. Úloha vybírá každou anotovanou třídu, včetně profilové třídy deklarované v jiném testovacím souboru. Zbytek sady zůstává ve sdíleném workeru s 3g. Boot s `@TestProfile` ponechá classloader v paměti a další zvýšení haldy tento růst neomezí. Fork každé testovací třídy haldu uvolnil, ale překročil 45minutový timeout service CI, proto sdílený worker opouštějí jen profilové třídy (#18722).


## Nezávislá kontrola čekající žádosti

**Rozsah kontroly.** `account.freeze`.

Ověřte konkrétní účet a důvod blokace. Tato fronta má vlastní identifikátory odlišné od návrhů změn životního cyklu účtu.

Na adrese `/api/v1/accounts/approvals/{id}/review` použijte UUID žádosti z této služby.
Schvalovatel potřebuje jednu z rolí `ROLE_OPERATOR`, `ROLE_ADMIN`, interaktivní přihlášení
zaměstnance, silné ověření a ověřenou totožnost. Od zadavatele se musí
lišit účet i fyzická osoba. Služba pro GET ověřuje `account.approval.read`
a pro PATCH `account.approval.decide`. Samotná role k vyřízení nestačí.

1. Pomocí GET načtěte jednu žádost ve stavu `PENDING`. Zkontrolujte cíl
   a celé zadání v `approval.summary`. Při chybějících, zkrácených nebo
   skrytých údajích kontrolu zastavte.
2. V administraci připraví hlas nástroj `admin.approvals.accountDisposition`. Relace musí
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
