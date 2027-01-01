# Provoz

## Build & běh

```bash
# Build (lokálně, host-side fast-jar — nikdy uber-jar)
./gradlew :openbank-ledger-service:quarkusBuild

# Dev mód (live reload; chování OIDC + scheduleru upraveno přes %dev)
./gradlew :openbank-ledger-service:quarkusDev

# Lokální brána před PR
./gradlew :openbank-ledger-service:detekt ktlintCheck koverVerify build

# Build/push image (nejprve host-side build)
openbank-infra/scripts/build-push-service.sh ledger-service
```

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

Build používá convention plugin `openbank.quarkus-service` (ADR-0049 D1). Kover floor je vynucen na **40 %** řádků (`koverVerify` napojeno na `check`); money-path cíl je 70 %. Provider-side Pact verifikace běží proti sdílenému adresáři `pacts/` (ADR-0063).

Pro přehrání dvou přesných interakcí zápisu žurnálu ze služby Transaction spusťte
`:openbank-ledger-service:transactionSyntheticProviderPactTest` s parametry
`-Dtransaction.synthetic.pact.file=/absolutni/cesta/k/pact.json` a
`-Dtransaction.synthetic.pact.sha256=<sha256>`. Test spusťte samostatně pro každý schválený
snapshot Pactu workeru. Test používá dočasné instance PostgreSQL, Redpanda a Valkey, ověřuje
obě cesty zápisu a jejich uloženou syntetickou klasifikaci a kontroluje odmítnutí
neověřeného požadavku na syntetický žurnál. Identita Transaction platí pouze v testovací
fixture. Úloha nezveřejňuje výsledky ověření do Pact Brokeru.

Za běhu má klient `openbank-transaction` metodou omezený relay syntetické klasifikace na
`POST /api/v1/journals/synthetic` a `POST /api/v1/journals/booked`; běžná cesta zápisu
žurnálu tuto klasifikaci pro tohoto klienta nepřebírá. Pro jiné volající mohou existovat další
úzce omezené relaye. Syntetická cesta zachovává `ROLE_API` nebo `ROLE_OPERATOR` a `ledger.create`;
cesta booked zachovává `ROLE_API`, `ledger.create` a kontrolu identity workloadu Transaction.
Tento relay je ve výchozím stavu vypnutý. Jeho zapnutí přes
`OPENBANK_SYNTHETIC_TRANSFER_RELAY_ENABLED` vyžaduje také přesnou dvojici
`OPENBANK_SYNTHETIC_TRANSFER_SOURCE_ACCOUNT_ID` a `OPENBANK_SYNTHETIC_TRANSFER_TARGET_ACCOUNT_ID`.
Syntetický žurnál smí obsahovat pouze tyto dva účty, jeden debit a jeden kredit a částku
0,01 CZK v původní i základní měně. Běžné zaúčtování (`synthetic: false`, bez hlavičky taintu) zůstává
beze změny.

## Endpointy

| Cesta | Port | Účel |
|---|---|---|
| `/api/v1/journals/...` | 8101 | obchodní REST API (kniha) |
| `/api/v1/ledger/fx-revaluation` | 8101 | ops trigger FX revalvace |
| `/api/v1/info` | 8101 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (tato dokumentace) |
| `/q/openapi` | 8085 | OpenAPI spec |
| `/q/swagger-ui` | 8085 | Swagger UI (jen dev) |
| `/q/health` | 8085 | liveness + readiness |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management endpointy jsou na dedikovaném **management portu 8085** (`quarkus.management.root-path: /q`); obchodní API je na **8101**.

### Ověření API na produkčních listenerech

Produkční HTTPS listener vyžaduje důvěryhodný klientský certifikát pro TLS spojení. Pro každý požadavek `/api/*` vyžaduje tento i nešifrovaný HTTP listener OIDC bearer token: samotný certifikát nevytváří identitu volajícího pro API. Požadavek pouze s certifikátem musí vrátit 401; platný bearer token pokračuje do stávajících kontrol rolí a oprávnění. Integrační test parity používá nastavení obou produkčních listenerů.

Toto pravidlo listeneru samo nezapíná vynucování OPA. `AUTHZ_ENFORCE` má v `application.yaml` výchozí hodnotu `false`; nasazení ji musí výslovně nastavit na `true`, aby rozhodnutí OPA blokovala požadavky. Vynucování čtyř očí se zapíná samostatně a také má výchozí hodnotu `false`.

## Konfigurace

| Env proměnná | Výchozí | Účel |
|---|---|---|
| `QUARKUS_DATASOURCE_REACTIVE_URL` / `..._JDBC_URL` | `…localhost:5432/openbank_ledger` | reaktivní (app) + JDBC (Flyway) datasource |
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | heslo DB — **v prod MUSÍ být přepsáno přes Vault** |
| `KAFKA_BOOTSTRAP_SERVERS` | (cluster) | Kafka brokeři pro outbox topic |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret |
| `FX_SERVICE_URL` | `http://localhost:8119` | REST base fx-service (kurzy ČNB) |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata pro `/api/v1/info` |
| `openbank.ledger.partition.*` | viz níže | knoby životního cyklu partitionů |
| `OPENBANK_LEDGER_FACTORING_BINDINGS` | nenastaveno (zápisy factoringu dostanou 503) | dvojice `STRANA:účet`, které smí factoring účtovat, oddělené čárkou |

Knoby partitionů (`application.yaml`): `future-years: 2`, `retention-years: 10`, `drop-enabled: false`, `dry-run: true`. Přepnutí `drop-enabled`/`dry-run` je vědomá, archivovaná operátorská akce — DROP je fyzicky destruktivní.

Bezpečnostní response hlavičky (CSP, HSTS, X-Frame-Options DENY, nosniff, atd.) jsou nastaveny v `application.yaml`. Rate limiting: `openbank.rate-limit` (max 100 souběžných požadavků).

## Serverless tier (ADR-0057)

ledger-service je **money-path / T0** služba. T0 je nejvyšší tier dostupnosti a **nescaluje se na nulu** — je vždy zapnutá s `replicas: 1` (invariant jediného zapisovatele outboxu, ADR-0050 N4). Scale-to-zero klasifikátor money-path služby explicitně vylučuje; demotace z T0 by vyžadovala ADR-0030 threat model + 2 schválení.

## Health checky

- **Liveness:** `/q/health/live` — běží JVM + ArC. Restart podu při selhání.
- **Readiness:** `/q/health/ready` — reaktivní PG spojení + Kafka producer.

Flyway má `connect-retries: 10` / interval `2s`, takže pod toleruje pomalou DB při startu.

## SLO

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Měření |
|---|---|---|
| Dostupnost | 99,95 % (money-path / T0) | `up{service="ledger-service"}` |
| Latence p95 GET (journals/trial-balance) | < 150 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latence p95 POST (zaúčtování) | < 300 ms | vč. validace vyvážení + insertu do outboxu |
| Zpoždění outboxu | < 10 s (tick dispatchu = 5 s) | stáří pending v `ledger_outbox` |
| Předvaha | vždy dává nulu | `GET /journals/trial-balance` `balanced=true` |
| Chybovost | < 0,1 % 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooky

### Roste zpoždění outboxu

1. Spočítej PENDING: `SELECT count(*) FROM ledger_outbox WHERE status='PENDING'`.
2. Zkontroluj dostupnost Kafky a logy ticku dispatchu: `kubectl logs -l app=ledger-service | grep LedgerOutboxDispatcher`.
3. Invariant jediného zapisovatele: ledger Deployment **musí** zůstat `replicas: 1`. NEškáluj na víc replik kvůli vyčištění backlogu — to rozbije in-JVM `SKIP` garanci jediného nárokování (`FOR UPDATE SKIP LOCKED` je evidované zlepšení pro multi-writer).
4. Opakovaná selhání řádku posouvají řádek k DEAD (ohraničeno, ADR-0050 N5); zkontroluj `last_error` / `attempt_count`.

### Předvaha nedává nulu

Ber jako P1 incident integrity účetnictví. Per-měnové vyvažování (ADR-0025) je vynuceno při zaúčtování, takže nenulová předvaha ukazuje na korupci dat nebo chybu směrování partitionu. Zmraz účtování, pořiď snapshot knihy a rekonciliuj proti `balance-service` před jakýmkoli opravným zápisem. Opravy jsou pouze stornem — nikdy needituj zaúčtovaný zápis.

### Vynechaná / opakovaná FX revalvace

Denní běh automatizuje `FxRevaluationScheduler`. Opakování pro obchodní den: `POST /api/v1/ledger/fx-revaluation?date=YYYY-MM-DD` (operátor). Je idempotentní (`fx-reval-{date}`) — jeden zápis na den, opakování ve stejný den je no-op. Chybějící kurz ČNB pro měnu přeskočí jen daný řádek (logováno WARN).

### Plánovaná úloha selhala

FX revalvace, údržba partitionů a kontrola čerstvosti tie-outu běží pod cluster lockem. Neúspěšný běh se vrátí zpět (rollback) a zaloguje, workflow liveness se zapíše až po commitu.

- **FX revalvace:** další denní běh přecení otevřenou pozici fixingem svého dne. Zápis za neúspěšný den neúčtuje. Neúspěšný den zopakujte postupem popsaným výše, ale jen před dalším denním během (ve výchozím nastavení 15:00 Europe/Prague). Po něm už ho zpětně nedoplňujte: otevřená pozice je přeceněná novějším fixingem a zápis s dřívějším datem by zkreslil pozdější den.
- **Údržba partitionů:** další denní běh chybějící partitiony naplánuje znovu.
- **Kontrola čerstvosti tie-outu:** jen čte; další hodinový běh kontrolu zopakuje.

### Horizont / retence partitionů

`JournalPartitionMaintainer` posouvá horizont automaticky. Ověř partitiony: `\d+ journal_entries`. Akce životního cyklu jsou v `partition_lifecycle_audit`. Neprázdný `journal_entries_default` (audit řádek DEFAULT_NONEMPTY) znamená, že roll-forward zaostal — prozkoumej, než zablokuje ATTACH nového partitionu.

## Matice verzí tech stacku

| Komponenta | Verze |
|---|---|
| Kotlin | 2.3.20 |
| Quarkus | 3.33.2 LTS |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime) |
| PostgreSQL | 16 |
| Jackson | 2.17.2 |
| Hibernate Reactive (Panache) | přes Quarkus BOM |
| SmallRye Reactive Messaging (Kafka) | přes Quarkus BOM |

## Deploy / release

Per-service path-scoped CI (buildují se jen změněné služby). Release osu vlastní **release-please** z Conventional Commits — needitovat ručně `version.txt`/`CHANGELOG.md` (aktuální release `1.2.0`). CD: ArgoCD sleduje tag image v deployment manifestu. U konfliktů tagu image v GitOpsu vždy `--ours`.


### FINREP Pact fixture

Broker ověření FINREP odvozuje reportovaný měsíc z požadavků vybraného kontraktu a používá vlastní testovací databázi. Reset fixture odmítne cizí closed-period ID a ponechá zapnutý trigger neměnné evidence. Regresní testy pokrývají historický červen 2026 i současný červen 2000 v obou pořadích, včetně odmítnutí DELETE evidence. Produkční validace frozen evidence se nemění.

## Povinný syntetický původ účetního zápisu

`POST /api/v1/journals/synthetic` použije pravidla pro zaúčtování a vyžaduje ověřený syntetický
původ. Bez potvrzení důvěryhodné identity služba vrátí HTTP 403 před zaúčtováním. Použití stejného
idempotency klíče pro různé klasifikace původu vrací HTTP 409. Starší verze ledgeru syntetický
endpoint neobsluhuje, takže požadavek workeru selže před zaúčtováním.

## Účty pro zápisy factoringu

Zápisy ověřeného klienta `openbank-factoring` jsou přijaty, jen když jsou označené jako syntetické
a každý řádek se `subAccountId` odpovídá dvojici v `openbank.ledger.factoring-bindings`
(`CREDIT:<prodávající>,DEBIT:<dlužník>`). Kontrola vazeb se vztahuje na řádky zákazníků.
U nového zápisu factoringu musí mít každý řádek na kontrolním účtu vkladů podúčet zákazníka.
Platí to pro vyhrazený endpoint, rezervované klíče i ověřeného klienta factoringu. Shodné opakování
vrátí uložený zápis bez dalšího zaúčtování. Při chybě zkontrolujte účet dodavatele nebo odběratele
a přiřazení závazku z rezervy. Před nasazením vypořádejte nevyřízené požadavky starších verzí.
Chybějící podúčet na řádku kontrolního účtu vkladů vrací 503 místo 422, takže starší factoringový
worker požadavek opakuje a operaci neoznačí za neúspěšnou. Opakování ukončí jeho aktualizace.

V obou následujících případech se nic nezaúčtuje:

- **503, lze opakovat:** nastavení chybí, je prázdné nebo chybné. Hledejte při startu podu ERROR
  s názvem `openbank.ledger.factoring-bindings`; vypíše chybné položky a jediná z nich zastaví všechny
  zápisy factoringu. Opravte hodnotu v Gitu a restartujte pody, protože se čte při startu. Factoring
  požadavek opakuje sám, i u zápisu, který už byl zaúčtován.
- **403, konečné:** zápis neodpovídá platnému nastavení nebo není označený jako syntetický. Porovnejte
  hodnotu s účty v konfiguraci factoringu a s odpovídajícím nastavením transaction-service a ověřte, že
  klient je v `OPENBANK_SYNTHETIC_TRUSTED_PRINCIPALS`. Odmítnuté operace je pak potřeba obnovit ve
  factoringu.

Konečnou odpověď 403 dostane i opakovaný požadavek na zápis, který už je zaúčtovaný, a to ve dvou
případech: jeho dvojice byla po zaúčtování odebrána nebo změněna, nebo klient chybí v seznamu důvěryhodných
identit. Uložený zápis zůstává, ale factoring operaci eviduje jako odmítnutou a je potřeba ji tam obnovit.

**Než dvojici odeberete nebo změníte, ověřte, že ve factoringu nečeká žádná účetní operace.** Hodnotu
nastavte ve stejném nasazení jako image, který ji čte.

## Nasazení rezervací factoringových zápisů

Vyhrazená cesta `/api/v1/journals/factoring` vytvoří před zápisem rezervaci v ledgeru a zkontroluje ji
v databázové transakci zápisu. Přesné opakování historického zápisu může rezervovat shodné údaje,
neshoda zůstává odmítnutá. Stávající obecná factoringová cesta je stále kompatibilní a tuto kontrolu
nepoužívá, takže tato verze nezaručuje možnost bezpečného globálního posunu účetního data.
Obecný zapisující proces může zaúčtovat zápis, zatímco vyhrazená cesta čeká na rezervaci. Ani stav
`FAILED` ve factoringu po neshodě `409` a chybějící lokální `journalId` nedokazují, že zápis nevznikl.
Vyhledejte původní transakci přes `GET /api/v1/journals/transaction/{transactionId}` a porovnejte ověřený
původ, částky, účty, řádky a datum s operací. Dokončujte tentýž zápis jen při přesné shodě; jinak nechte
operaci zablokovanou k posouzené účetní rekonciliaci. Nevytvářejte nový klíč ani datum.

Cestu nejprve nasaďte na všechny ledger pody a ověřte jejich připravenost, až pak převeďte klienta
factoringu. Nenastavujte záložní volání obecné cesty. Budoucí posun data vyžaduje samostatně posouzený
přechod, který ukončí všechny zapisující procesy bez této kontroly a nechá doběhnout staré požadavky.
Do té doby zůstává operace s `ACCOUNTING_DAY_CLOSED` odmítnutá pod původní účetní identitou
a datem; kvůli obcházení uzávěrky nevytvářejte náhradní klíč.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Účastníci uzávěrky dne: autorizace (#13167)

`PUT /api/v1/ledger/accounting-days/{date}/participants/{participant}` se autorizuje vlastní akcí
`ledger.close.participate`, nikdy `ledger.create`. `ledger_rest_ext.rego: close_participant_accounts`
přiřazuje každému strojovému účtu JEDINÉHO účastníka, za kterého smí hlásit (interest, lending, billing, treasury); use
case pak ověří volajícího proti `openbank.ledger.close.participants.<name>.principal`. Přidání
účastníka jsou tedy tři úpravy: `rules.yaml: close_participants`, mapa v `application.yaml` ledgeru a
položka v rego mapě (pak přegenerovat bundly). Deklarovaní účastníci: interest, lending, billing, treasury. Režim: `shadow`.

Billing se připojuje jako účastník uzávěrky pro svůj měsíční cyklus. Hlásí na vlastní identitě,
klientovi Keycloak `openbank-billing` (`service-account-openbank-billing`), nikoli pod sdíleným
principalem `openbank-services`, kterým účtuje své žurnály. Vymezený grant `ledger.close.participate`
pro `participants/billing` je jediným ledger grantem tohoto účtu; vlastní `ledger.create` nemá.

Treasury se připojuje jako účastník uzávěrky pro hodinové časové rozlišení úroků z obchodů a pro
žurnály obchodů daného dne. Hlásí na identitě, kterou už účtuje žurnály, klientovi Keycloak
`openbank-treasury` (`service-account-openbank-treasury`). Jeho položka v mapě přidává
`ledger.close.participate` jen pro `participants/treasury`; stávající granty `ledger.create` a čtení pro
nostro se nemění a za jiného účastníka hlásit nemůže.

## Offline přehrání historického FINREP

Sestavení definuje explicitní úlohu `historicalFinrepPactTest`, která lokálně přehraje jeden ověřený historický artefakt FINREP Pact proti poskytovateli ledger. Nejde o ověření přes broker: nikdy nemění selektory brokeru, nepublikuje výsledky a odmítne běžet, pokud zadaný commit poskytovatele není 40místné hex SHA, které je předkem `origin/main`. Není součástí výchozího sestavení.

## Důkaz testovacího převodu (#7284)

Vyhrazený klient `openbank-synthetic-transfer-verifier` může načíst důkaz jediného syntetického
zápisu odpovídajícího oběma nastaveným účtům, částce 0,01 CZK a požadované transakci.
Identifikátory účtů dodává sandboxová testovací sada. Při nejednoznačných či neúplných
podkladech trasa důkaz neposkytne.

## Poznámka k pozorovatelnosti: odmítnutí zmrazeného období

Při `openbank.ledger.period-lock.mode=enforce` každé odmítnutí zvýší `openbank_ledger_period_lock_decisions_total{outcome="refused"}` (štítky `operation`, `period_type`) a odpověď HTTP nese `code=ACCOUNTING_PERIOD_FROZEN`. Odmítnutí kvůli fiskálnímu roku nese `ACCOUNTING_YEAR_CLOSED` a nemá vlastní čítač; hledá se podle kódu odpovědi v access logu. Jde jen o dokumentaci: pro žádný z kódů není definováno upozornění a nenulový počet `refused` je očekávaný, kdykoli volající účtuje zpětně do uzavřeného měsíce.


### Vyhrazený příjem účetních zápisů poplatků

Rozhraní je ve výchozím stavu vypnuté. Vyžaduje ověřeného klienta billing služby, schválené
oprávnění `ledger.billing.fee` a zapnutí vyhrazeného rozhraní. Obecné rozhraní pro zápis
žurnálu tohoto klienta odmítá. Úmysl před zaúčtováním rezervuje datum, mapování účtů a při
stornu jediný slot pro původní žurnál. Opakování musí použít stejný klíč i obsah. Po ztrátě
odpovědi dohledá zaúčtování registr idempotence. Pokud se rezervovaný účetní den uzavře dřív,
než žurnál vznikne, obě operace se liší:

- Storno opakované se stejným klíčem přesune úmysl na otevřený účetní den a zaúčtuje se v něm. Pokud
  zatím není otevřený žádný pozdější den, vrátí `409` a stejný klíč uspěje po jeho otevření. Ruční zásah
  není potřeba.
- Účtování poplatku zůstává odmítnuté s `409 ACCOUNTING_DAY_CLOSED`. Billing označí poplatek za
  neúspěšný a ten se znovu naúčtuje pod novým schváleným klíčem (runbook 0033). Původní klíč
  nikdy neopakujte ve snaze zápis vynutit.

Úmysl, ke kterému existuje žurnál, své datum nikdy nemění.

U nových zápisů faktoringu v CZK ověřuje hlavní kniha účtový rozvrh. Pohledávky používají 1200, klientské vklady 2100 a poplatky 4003. Rezervu lze zaúčtovat jen jako závazek na 2210. Financování jej zvyšuje, dobropis, regres a uvolnění rezervy jej snižují.

## Nezávislá kontrola čekající žádosti

**Rozsah kontroly.** `ledger.reverse`.

Porovnejte původní účetní zápis a důvod storna. Před nasazením zvlášť ověřte kompenzační postup transakční služby.

Na adrese `/api/v1/journals/approvals/{id}/review` použijte UUID žádosti z této služby.
Schvalovatel potřebuje jednu z rolí `ROLE_OPERATOR`, `ROLE_ADMIN`, interaktivní přihlášení
zaměstnance, silné ověření a ověřenou totožnost. Od zadavatele se musí
lišit účet i fyzická osoba. Služba pro GET ověřuje `ledger.approval.read`
a pro PATCH `ledger.approval.decide`. Samotná role k vyřízení nestačí.

1. Pomocí GET načtěte jednu žádost ve stavu `PENDING`. Zkontrolujte cíl
   a celé zadání v `approval.summary`. Při chybějících, zkrácených nebo
   skrytých údajích kontrolu zastavte.
2. V administraci připraví hlas nástroj `admin.approvals.ledgerDisposition`. Relace musí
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
