# Provoz

## Build

```
./gradlew :openbank-transaction-service:build       # kompilace + testy
./gradlew detekt ktlintCheck koverVerify build      # lokální gate před PR
```

CI je path-scoped (buildují se jen změněné služby). Doménová vrstva má **nula** importů frameworku. Coverage gate (Kover): line coverage ≥ 40 (`build.gradle.kts`); ratchet-only, nikdy níž. Money-path služby míří výš.

### Image

- **pouze fast-jar** — `Dockerfile.deploy` COPYuje `quarkus-app/` na golden runtime. Nikdy `uber-jar` (nechá `quarkus-app/` prázdný → crashloop).
- **Build na hostu, ne in-Docker Gradle.** Generický build: `openbank-infra/scripts/build-push-service.sh transaction-service`.

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Konfigurace (klíčové env)

| Env | Účel | Default (dev) |
|---|---|---|
| `POSTGRES_PASSWORD` | DB credential | `CHANGE_ME_LOCAL_DEV_ONLY` |
| `OIDC_CLIENT_SECRET` | Keycloak client secret (OIDC + oidc-client) | placeholder |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | URL realmu | `http://localhost:8080/realms/openbank` |
| `LEDGER_SERVICE_URL` | ledger REST klient | `http://localhost:8101` |
| `BALANCE_SERVICE_URL` | balance REST klient | `http://localhost:8103` |
| `FX_SERVICE_URL` | fx REST klient | `http://localhost:8119` |
| `BUILD_TIME` / `GIT_COMMIT` | build metadata pro `/api/v1/info` | `unknown` |

Porty: **8102** aplikace, **8085** management (`/q`). Rate limit: `openbank.rate-limit.enabled=true`, `max-concurrent-requests=150`. Outbox poll: každých 5 s, initial delay 5 s.

## Health probes

SmallRye Health je na management rozhraní (`/q`, port 8085):

- **Liveness:** `/q/health/live`
- **Readiness:** `/q/health/ready` (konektivita DB)
- **Metriky:** `/q/metrics` (Micrometer / Prometheus)
- **Standing pro kredit (#19363):** zaúčtování s cílovým účtem se odmítne `422` `TARGET_ACCOUNT_NOT_CREDITABLE`, když account-service zveřejní `mayCredit: false` (`CLOSED`, `FROZEN`, `PENDING_ACTIVATION` nebo omezení). Nečitelný standing je `503`, ne odmítnutí uzavřeného účtu. Rail, který účtuje až po přijetí schématem, musí toto `422` brát jako konečné. Reverse stejné odmítnutí použije na refund účet dřív, než se originál označí `REVERSED`. Branch reverse při nečitelném standingu pořád dokončí potvrzenou trasu.
- **Docs:** `/q/openbank/docs` (tato dokumentace)

OpenTelemetry traces exportují do OTLP `http://localhost:4317` (`service.name = openbank-transaction-service`).

## Serverless tier (ADR-0057)

Transaction-service je **money-path** služba, tedy **T0** dle pravidla `t0_baseline: money_path_services` (`rules.yaml`). T0 = vždy teplá, `min > 0` replik. **Není** kandidátem na scale-to-zero: sedí na synchronní platební cestě (cold start by se přičetl k řetězci synchronních volání ledger/balance). Demotion pod T0 vyžaduje aktualizaci threat modelu dle ADR-0030 + 2 schválení.

## SLO

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl (navrhovaný) | Poznámky |
|---|---|---|
| Dostupnost | 99,9 % | money-path |
| Iniciace p95 latence | TBD | dominována synchronními voláními ledger + balance + (volitelně) FX |
| Zpoždění publikace outboxu | < 10 s | dispatcher běží každých 5 s |
| RTO / RPO | 15 min / 5 min | zděděný platformní cíl (viz pilot account-service) |

Přesná čísla latence SLO jsou TBD do změření v sandboxu; downstream volání ságy mají 2 s connect / 3 s read timeouty (`application.yaml`).

## Runbooky

### Outbox zaseknutý (události se nepublikují)
1. Zkontroluj `transaction_outbox` na řádky se `status='FAILED'` a `last_error`.
2. Dispatcher obaluje publikaci do `@CircuitBreaker` — vyhozený breaker pozastaví publikaci; prohlédni logy na stav breakeru a konektivitu Kafky.
3. Po obnově Kafky se FAILED řádky retryují při dalším pollu (znovu vylistovány `listProcessable`).

### Sága zaseknutá za běhu
1. Najdi platbu v tabulce `transactions` se `status='PENDING'`. Nepoužívej `payment_sagas`: už do ní nic nezapisuje (V14).
2. Otevři v Temporalu workflow `payment-{transactionId}`.
   - **Běží:** stále pracuje nebo se ptá ledgeru a platbu ukončí samo. Pokud je ledger nedostupný, nejdřív obnov ledger.
   - **Selhalo:** nepovedl se poslední zápis stavu platby, nebo workflow skončilo už dřív. Ledgeru se už nikdo neptá a platba zůstává PENDING. Dohledej její journal v ledgeru podle ID transakce (`GET /api/v1/journals/transaction/{transactionId}`); o dokončení musí rozhodnout člověk.
   - **Nenalezeno:** workflow se vůbec nespustilo, nebo jeho historie už vypršela. Neznamená to, že journal neexistuje. Zkontroluj ledger stejným způsobem a rozhodnutí nech na člověku.
3. Journal platby ve stavu PENDING ručně nereverzuj. Ani workflow journal nikdy nereverzuje: platba s platným journalem patří do COMPLETED.
4. Platba FAILED s platným journalem je nesoulad, který musí posoudit člověk.
5. Ponechaný hold neznamená únik prostředků: balance-service expiruje nebranchový hold po TTL 1500 s.

### Reverzace transakce se dvěma účty

`POST /api/v1/transactions/{id}/reverse` odmítne dokončenou transakci, která má zdrojový i cílový účet, pokud nejde o režim pobočky. Odmítnutí je HTTP 422 a původní transakce zůstane `COMPLETED`. Jednostranný debet bez cílového účtu se dál reverzuje. Toto odmítnutí není selhané vypořádání: kredit příjemce zůstává a oprava patří financím.

### Flyway checksum mismatch při startu
- Nikdy nepřepisuj aplikovanou migraci. Pokud checksum mismatch blokuje start, nastav `QUARKUS_FLYWAY_REPAIR_AT_START=true` v gitops env, nech DB ustálit, pak odeber.

### V22 údržba globální idempotence (#13231)
- Registrovaný `BEFORE_EACH_MIGRATE` Flyway callback platí pro V22 i V29 a nastaví v její transakci `lock_timeout` na 5 s; commitnuté bajty V22 zůstávají beze změny. Ohraničuje získání locku, nikoli následný historický scan/backfill.
- V22 spouštěj pouze podle `docs/runbooks/transaction-v22-global-idempotency-maintenance.md`: povinné jsou přesný schválený předmět a okno, writer i retry bariéra s drenáží, rekonsiliace duplicit, kontroly registru a triggerů a rollback podle jednotlivých větví. Existující historie V22 je stop podmínka, nikoli důvod k repair.

### V29 přepnutí outboxu (#18418)

Stejný callback nastavuje pro V29 transakční limit čekání na zámek 5 s a zachovává její kontrolní součet. Pokud získání zámku selže, ověř rollback V29 a opakuj migraci podle schváleného postupu přepnutí Transaction outboxu. Dispatch zůstává pozastavený do ověření připravenosti a ochrany proti souběžnému zápisu.
- Repozitářové testy nenaplňují environment evidence záznam. Deploy holdy transaction, rollout workerů ADR-0355 a re-drive card backlogu zůstávají samostatnými owner rozhodnutími.

### Horizont partitionů `transactions` (#17101)
- `TransactionPartitionMaintainer` běží každých 24 hodin pod cluster lockem a udržuje vytvořené partitiony pro aktuální rok a `openbank.transaction.partition.future-years` dalších let (výchozí 2).
- Neúspěšný běh se celý vrátí zpět (rollback), včetně partitionů a auditních řádků vytvořených dříve ve stejném běhu. Úspěch se zapíše až po commitu a další běh chybějící partitiony naplánuje znovu.
- Opakovaná selhání ukáže `WorkflowLivenessStale` pro `transaction-partition-maintenance`.

### FX kurz nedostupný
- Iniciace v jiné měně selže s `FxRateUnavailableException`, když fx-service nemá kotaci. Ověř `FX_SERVICE_URL` a zdraví fx-service; zúčtování ve stejné měně nejsou dotčena (žádný FX leg).

### Zúčtování z rails nemá Kafka cestu
- Zúčtování z platebních rails se k této službě dostává pouze přes REST (`SettlementAdapter` v sepa-payment volá transaction-service, ADR-0108). Dřívější consumer `payment.scheme-accepted`, jeho kanál, topic, DLQ a msg-override ConfigMap byly 2026-10-17 odstraněny, protože do topicu nikdy žádná služba nepublikovala. Chybí-li zúčtování, hledej v REST klientovi volající rail a v rozhodnutí OIDC/OPA, ne v Kafka lagu nebo DLQ.

### Původ syntetického převodu

Při zadání transakce se ověřený syntetický původ uloží do transakce i outboxu. Worker jej načte
před výběrem účetního endpointu a přenese do událostí o dokončení, selhání a reverzaci. Použití
stejného idempotency klíče pro syntetický a běžný původ vrací HTTP 409. Starší transakce mají běžný
původ.

Před zapnutím syntetického převodu ověřte, že všichni workeři načtou nový sloupec a účetní služba
obsluhuje syntetický endpoint pro důvěryhodnou identitu transaction-service. Při rollbacku zastavte
zadávání syntetických transakcí a dokončete běžící syntetická workflow kompatibilním workerem.

### Vrácení neautorizované platby (#15759)
- `dispute-refund-requests-in` uloží každý požadavek z `openbank.dispute.events` do `dispute_refunds`; plánovač ho zaúčtuje a výsledek ohlásí na `openbank.transactions.dispute-refund.outcome`.
- `DISPUTE_REFUND_BOOKING_ENABLED` (výchozí `false`) řídí jen zaúčtování. Dokud je vypnutý, dostanou vrácení pracovníci jako `MANUAL_DUE`.
- Jedna platba má nejvýše jedno platné vrácení, včetně částečných a ručních, a vrácenou platbu nelze stornovat.
- Zaúčtování, které hlavní kniha trvale odmítne, a převod mezi dvěma účty téhož zákazníka dostanou také pracovníci jako `MANUAL_DUE`.
- Každý pokus o zaúčtování vrácení je jedno volání hlavní knihy, nejvýše 2 s. U účtu vedeného na pobočce jsou to nejvýše čtyři taková volání, dohromady asi 10 s. Temporal pokus opakuje se stejným idempotency klíčem a s pauzou rostoucí z 2 s na 30 s.
- O odmítnutém požadavku se znovu rozhoduje jen s vyšším `refundAttempt`, poté co dispute-service nárok opraví.
- Vyšší `refundAttempt` v jiném stavu dostane odpověď, ale nikdy se nezaúčtuje: znovu `MANUAL_DUE`, dokud platbu dluží pracovník, jinak `REFUSED`.
- Než se přepínač zapne, musí být v Temporalu aktuální (Current) worker z image, který obsahuje kód vracení. Starší worker opakuje zaúčtování, které hlavní kniha trvale odmítla, donekonečna, takže vrácení zůstane `BOOKING`. `temporal worker deployment describe --name payment-execution` musí jako aktuální build ID ukázat digest nového image.
- Výsledky včetně `MANUAL_DUE` odcházejí přes outbox. Dokud je `OPENBANK_OUTBOX_DISPATCH_ENABLED` `false`, zůstane reklamace `REQUESTED`.
- Změna přepínače změní i manifest workerů, a tím jednou restartuje každý jejich pod.
- Stavy, celá kontrola a postup: `docs/runbooks/unauthorised-payment-refund.md`.

## Deploy

GitOps přes ArgoCD (sandbox sleduje deploy branch). U konfliktů image-tagů v gitops manifestech ber `--ours` (čerstvě sestavený tag), nikdy slepě `--theirs`. Ruleset ověřených podpisů vyžaduje, aby commit email odpovídal registrovanému GPG klíči.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Příjem testovacího převodu mezi vlastními účty (#7284)

`POST /api/v1/transactions/synthetic-transfer` vyžaduje ověřenou službu `openbank-edge` a
potvrzení syntetického původu filtrem požadavků. Relay na této metodě je vypnutý, pokud není
nastaveno `openbank.synthetic-transfer.relay-enabled=true`; endpoint toto nastavení vyžaduje bez ohledu na seznam
důvěryhodných identit služby. Z podkladů testovací sady vytvoří převod
0,01 CZK s výjimkou pro vlastní účty. Subjekt, aktuální datum účtování v zóně Europe/Prague a směr
tvoří denní idempotentní klíč. Edge ho posílá v hlavičce `Idempotency-Key` a služba Transaction
odmítne jinou hodnotu. Nový odchozí převod se uzavírá 305 sekund před bankovní půlnocí.
Limit pokrývá 300 sekund běhu canary a 5 sekund pro HTTP požadavek. Návrat v témže bankovním dni
lze zaúčtovat i v tomto okně. Uložený původ určuje syntetickou trasu do ledgeru.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.

## Nezávislá kontrola čekající žádosti

**Rozsah kontroly.** `transaction.reverse`.

Ověřte původní transakci a důvod storna. Před nasazením zvlášť vyzkoušejte automatické storno používané platební službou.

Na adrese `/api/v1/transactions/approvals/{id}/review` použijte UUID žádosti z této služby.
Schvalovatel potřebuje jednu z rolí `ROLE_OPERATOR`, `ROLE_ADMIN`, interaktivní přihlášení
zaměstnance, silné ověření a ověřenou totožnost. Od zadavatele se musí
lišit účet i fyzická osoba. Služba pro GET ověřuje `transaction.approval.read`
a pro PATCH `transaction.approval.decide`. Samotná role k vyřízení nestačí.

U převodu zůstatku při sloučení účtů (`transaction.sweep`) porovnává služba při
rozhodnutí instituci uloženou u návrhu s ověřenou institucí nezávislého operátora.
Původní operátor opakuje shodný příkaz ve stejné instituci. Pokud u starého návrhu
chybí ověřená instituce, vytvořte nový návrh. Původ při opakování nedoplňujte.

Pro storno vyžaduje fronta i obě cesty PATCH příslušnost k tenantovi uloženou službou
z ověřeného přihlášení člověka, který příkaz zadal. O starším návrhu bez této vazby
nelze rozhodnout. Stávající pravidlo pro vlastní organizaci vyžaduje u nezávislého
kontrolora roli ROLE_OPERATOR a přesnou shodu tenanta. Samotná ROLE_ADMIN nestačí.
Rozhodnutí se týká jen návrhu. Storno provede původní zadavatel opakováním příkazu.

1. Pomocí GET načtěte jednu žádost ve stavu `PENDING`. Zkontrolujte cíl
   a celé zadání v `approval.summary`. Při chybějících, zkrácených nebo
   skrytých údajích kontrolu zastavte.
2. V administraci připraví hlas nástroj `admin.approvals.transactionDisposition`. Relace musí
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
