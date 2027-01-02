# Provoz

## Build & běh

```bash
# Build (lokálně) — fast-jar (nikdy uber-jar)
./gradlew :openbank-interest-service:quarkusBuild

# Dev mód (live reload; OIDC vypnut v %dev)
./gradlew :openbank-interest-service:quarkusDev

# Lokální brána před PR
./gradlew detekt ktlintCheck koverVerify build
```

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

Build image je host-side fast-jar (`-Dquarkus.package.jar.type=fast-jar`); Dockerfile.deploy COPYuje `quarkus-app/` na golden runtime. Generický build: `openbank-infra/scripts/build-push-service.sh interest-service`.

## Fail-safe daňového profilu

Selhané čtení daňového profilu spadne na profil CZ rezidenta fyzické osoby a zvýší
`openbank_interest_tax_profile_resolution_fail_safe_total`. Čítač se registruje při startu a na
čerstvém podu má hodnotu `0`. Alert `InterestTaxProfileFailSafe` zazní při jakémkoli přírůstku; viz
runbook `docs/runbooks/interest-tax-profile-fail-safe.md`.

Chybový status nebo timeout z account-service či party-service přijde mimo Vert.x context požadavku.
Volání pro daňový profil, adresář účtů a zaúčtování do ledgeru se vracejí na context volajícího
(`resumeOnCallerContext`), takže kapitalizace pokračuje s fail-safe profilem a neselže na
`HR000068`. Nové odchozí volání, po kterém následuje krok v databázi, potřebuje totéž.

## Endpointy & porty

| Cesta | Port | Účel |
|---|---|---|
| `/api/v1/interest/...` | 8125 | byznysové REST API |
| `/api/v1/interest/withholding/remittances/...` | 8125 | API odvodu srážkové daně |
| `/api/v1/info` | 8125 | ServiceInfoResource (build + verze) |
| `/api/docs` | 8125 | Swagger UI |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (tato dokumentace) |
| `/q/openapi` | 8085 | OpenAPI spec |
| `/q/health` | 8085 | liveness + readiness |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

> Management endpointy běží na odděleném management portu **8085** (`quarkus.management.enabled`, root-path `/q`). App HTTP port je **8125**.

## Konfigurace

| Env proměnná | Default | Účel |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | heslo DB — **v prod MUSÍ být přepsáno přes Vault (ADR-0017)** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — **v prod přepsat přes Vault** |
| (datasource reactive URL) | `postgresql://localhost:5432/openbank_interest` | připojení DB |
| (OIDC auth-server-url) | `http://localhost:8080/realms/openbank` | OIDC issuer |
| (Redis hosts) | `redis://localhost:6379` | Valkey (zapojeno; ve v1 bez idempotency-key toku) |
| (OTEL endpoint) | `http://localhost:4317` | OpenTelemetry OTLP |

Naplánované úlohy (konfigurační klíče pod `openbank.interest`):

| Klíč | Default | Účel |
|---|---|---|
| `accrual-cron` | `0 0 1 * * ?` | denní accrual tick (01:00) |
| `capitalization-cron` | `0 0 2 1 * ?` | měsíční kapitalizační tick (02:00 prvního dne) |
| `day-count-convention` | `ACT_365` | výchozí počítání dní, není-li na konfiguraci |
| `openbank.outbox.poll-interval` | `5s` | tick outbox dispatcheru |

Placeholder tajemství jsou jen pro dev; produkce musí injektovat reálné hodnoty přes Vault (ADR-0017).

Všechna odchozí volání mezi službami (ledger, transaction-service, account-service, party-service a od #8481 i čtení produktového katalogu) se autentizují pojmenovaným oidc-clientem `ledger`: Keycloak klient `openbank-interest` s vlastním secretem `OIDC_LEDGER_CLIENT_SECRET`, nikdy sdílený principal `openbank-services`. Čtení produktového katalogu má pro `service-account-openbank-interest` v `account_rest_ext.rego` oprávnění `catalog.read` (pouze publikovaná verze); sdílený klient s `OIDC_CLIENT_SECRET` zůstává nakonfigurovaný jako výchozí, ale žádný rest-client jej nevybírá.

### Odmítnuté sazby z katalogu

`openbank_interest_catalog_rate_rejected_total` počítá publikované revize vkladů, jejichž sazbu
Interest nepřevzal; jiné produkty se nepočítají. Alert `InterestCatalogRateRejected` svítí dva dny.
Dřívější sazba produktu, pokud existuje, platí dál a produkt bez ní neúročí nic. Důvod je
v `catalog_interest_event_receipts.reason` s výsledkem `REJECTED`. Odmítnutá revize se
znovu nečte. Publikujte opravenou, s těmito výjimkami:

- Důvod uvádí sazbu spravovanou operátorem: před publikací ji deaktivujte, jinak se odmítne i oprava.
  `DELETE /api/v1/interest/rates/{id}` sazbu zruší okamžitě a pro všechna data, takže produkt neúročí
  nic, dokud oprava nezačne platit. Udělejte to až po posledním úročení starou sazbou a těsně před
  začátkem platnosti opravy.
- Vklad má pásmovou sazbu: tu Interest nepodporuje a každou takovou revizi odmítne.

Katalog přijme opravu jen s pozdějším začátkem, než měla odmítnutá revize. Pro dny mezi nimi platí
dřívější sazba, nebo žádná.

### Odpovědi autentizace při čtení událostí katalogu

Interest vystavuje metriku `openbank_interest_catalog_cursor_auth_responses_total` na
provozním endpointu `/q/metrics` (port 8085). Čítač zaznamenává přijaté odpovědi HTTP
`401` a `403` na `GET /api/v2/events` s pevným štítkem `status="401"` nebo `status="403"`.
Použijte sběr metrik služby Interest a porovnejte přírůstek podle stavu za stejné
období jako selhání plánovače snímků katalogu. Porovnává se konec cesty požadavku, takže
se započítá i základní URL s předponou cesty.

Obě řady se registrují při startu a na čerstvém podu mají hodnotu `0`. Alertujte na jejich
růst, například
`increase(openbank_interest_catalog_cursor_auth_responses_total{status=~"401|403"}[15m]) > 0`,
nikdy na chybějící řadu: chybějící řada znamená nedostupný sběr metrik, ne přijatý token.

Chyby před odesláním požadavku, například při získávání tokenu, se nezapočítávají.
Přijatý stav dokládá odpověď na tento požadavek. Příčinu v IAM ani úspěšnou
synchronizaci katalogu z něj nelze určit.

## Health checky

- **Liveness:** `/q/health/live` (port 8085) — JVM + ArC běží.
- **Readiness:** `/q/health/ready` (port 8085) — reaktivní DB pool + Kafka producer.

Flyway běží `migrate-at-start` s `connect-retries: 10` (interval 2s), takže pod při studeném startu počká na DB.

## Alert na nedostupný zůstatek při akruaci

`InterestAccrualBalanceUnavailable` se spustí při jakémkoli nárůstu počtu `balance_unavailable` u
akruace za 2 dny (`openbank_workflow_units_total`). Služba tuto řadu registruje s nulou už při
startu, takže Prometheus vidí i první chybu po restartu.

## Záznam kapitalizovaných úroků pro výpisy (ADR-0392)

`openbank.interest.record-only-enabled` má výchozí hodnotu `false`. Po zapnutí zapisuje
kapitalizace se zaúčtovaným journalem a kladnou čistou částkou interní příkaz
`interest.record-only.command.v1` do outboxu ve stejné databázové transakci jako kapitalizaci
a srážkovou daň. Příznak řídí pouze vytváření těchto příkazů v outboxu; `false` nezastaví
kapitalizaci ani obnovu rozpracovaných případů. Dispatcher pod stávající identitou interest
služby požádá transaction-service
o záznam čisté částky k zaúčtovanému journalu. Transaction-service ověří journal a použije jeho
stabilní identifikátor transakce, aby opakované doručení vytvořilo jedinou položku. Interest
uloží označení syntetických dat z úspěšného potvrzení Ledgeru. Dispatcher přenese uložené
označení do odchozího HTTP požadavku.

Při každém nasazení s různými verzemi replik pozastavte příjem syntetických kapitalizací
a obnovu rozpracovaných případů. Před nasazením dokončete rozpracované kapitalizace a poté
ponechte syntetický příjem i obnovu pozastavené, dokud všechny repliky Interest neběží na této
verzi. Ověřte, že plánovaná obnova dokončí syntetický případ s původním označením. Nové
kapitalizace uloží ověřené označení požadavku před voláním Ledgeru. Syntetická opakování
používají rozhraní Ledgeru určené pouze pro syntetické zápisy. Důvěru produkčního Ledgeru
pro Interest ponechte vypnutou; před aktivací v sandboxu ověřte všechny repliky Interest
a důvěru Ledgeru pouze v sandboxu. Chybějící nebo rozporné uložené označení zastaví
obnovu před voláním Ledgeru a zvýší metriku `openbank_interest_capitalization_claims_provenance_blocked_total`.
Takové případy odsouhlaste na základě nezávisle ověřeného původního označení a dokladů Ledgeru.
Ledger odmítne opakování, jehož označení se liší od původního journalu. Příznak při tomto nasazení ponechte vypnutý,
dokud neověříte obnovu syntetického případu. Před povolením syntetických kapitalizací
aktualizujte všechny repliky Interest. Starší verze neumějí uložené označení přečíst.

Příznak ponechte vypnutý, dokud všechny repliky účtující kapitalizaci nezapisují ověřený
původ služby interest. Všechny
neuzavřené případy kapitalizace z doby před tímto přechodem porovnejte s Ledgerem podle
původního klíče idempotence a dokončete jejich obnovu před zapnutím vytváření příkazů.
Ověřte, že žádný takový případ nezůstal otevřený, a uschovejte seznam obnovených a již
zaúčtovaných journalů pro odsouhlasení výpisů. Opakování vrátí původní journal a nedoplní
chybějící původ. Vyžaduje-li obnovené zaúčtování položku ve výpisu, řešte ji schválenou
výjimkou s doložením vlastníka journalu a stávajícího zaúčtování.

Po zapnutí ověřte v sandboxu
kapitalizaci, odpovídající položku transakce a shodu výpisu se zůstatkem. Přechodná selhání
dispatchingu se opakují s rostoucí prodlevou. Při konečném konfliktu přejde příkaz do stavu
`DEAD` k prověření operátorem.

Hodnota `false` zastaví vytváření nových příkazů. Existující příkazy zůstávají připravené
k odeslání. Před návratem verze dispatcheru zkontrolujte čekající a neúspěšné příkazy.

Před návratem kterékoli repliky Interest na verzi před migrací V24 zastavte ruční
i plánovanou kapitalizaci a obnovu rozpracovaných případů. Odsouhlaste syntetické případy,
dokud současná verze umí přečíst jejich uložené označení. Zahrňte i případy, pro které
Ledger dosud journal nezaúčtoval. Starší verze označení ignoruje a mohla by zaúčtovat
běžný journal. Během návratu verze ponechte sloupec i doklady o odsouhlasení.

## FinOps workload tier (ADR-0057)

`interest-service` je **money-path služba** (je uvedena v `rules.yaml: money_path_services`),
protože kapitalizace a odvody srážkové daně zapisují do Ledgeru. Workload má několik tvarů
spouštění:

- **Asynchronní outbox dispatcher** (Kafka publisher) — kandidát **T2** (event → 0) (KEDA na consumer-group lag / backlog outboxu).
- **Periodický scheduler** (accrual/kapitalizační cron) — tvar **T3** (periodicky, bez listeneru); rozvrh musí workload probudit.
- **HTTP read/admin plocha** — kandidát **T1** (HTTP → 0), tolerující cold-start v rámci SLO.

Dle ADR-0057 je tier **odvozen z měřeného chování**, ne přiřazen ručně. Uvedené tvary spouštění nemění klasifikaci služby jako money-path ani nepovolují škálování na nulu. Outbox dispatcher pinuje Deployment na `replicas: 1` (garance jednoho writeru, ADR-0050) a cron úlohy musí běžet dle rozvrhu. Před změnou deklarovaného tieru slaďte money-path a invarianty dispatcheru a scheduleru.

## SLO

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Měření |
|---|---|---|
| Dostupnost | 99,5 % (admin/dávková plocha) | Prometheus `up{service="interest-service"}` |
| Latence p95 GET | < 150 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latence p95 kapitalizace | < 500 ms | zahrnuje resolve daňového profilu + DB zápisy + insert outboxu |
| Lag outboxu | < 30 s | stáří pending na `interest_outbox` |
| Error rate | < 0,5 % 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

(Cíle jsou dokumentační default; ověřte proti platformovému SLO registru — TBD.)

## Runbooky

### Roste lag outboxu

1. Spočítejte pending: `SELECT count(*) FROM interest_outbox WHERE status='PENDING'`.
2. Zkontrolujte dosažitelnost Kafky a topic `openbank.interest.accrual.event`.
3. Zkontrolujte logy dispatcheru: `kubectl logs -l app=interest-service | grep InterestOutboxDispatcher`.
4. Publisher má circuit breaker (`failureRatio 0.5`, `delay 5000ms`); opakovaná selhání směřují řádek k přechodu DEAD (ADR-0050 N5). Prozkoumejte `last_error` / `attempt_count`.

### Kapitalizace selže s „No active rate config"

Příčina: žádný řádek `interest_rate_configs` aktivní pro produkt k `toDate`. Akce: vytvořte/aktivujte konfiguraci sazby přes `POST /api/v1/interest/rates` pokrývající období.

### Srážka vypadá špatně (daň 0 kde se čeká, nebo naopak)

1. Ověřte měnu úroku — ve v1 se sráží jen **CZK**; ne-CZK je `DEFERRED_FX` (daň 0).
2. Ověřte profil příjemce — v1 vždy resolvuje na fail-safe CZ rezidenta fyzickou osobu (15 %); cesty právnická osoba / smlouva / osvobození vyžadují fast-follow resoluce party daní.
3. Prozkoumejte řádek `withholding_tax`: `treatment`, `rate`, `taxable_base`, `tax_amount`.

### Odvod sestaven, ale hotovost neodešla

Záměrně: `interest-service` nepřesouvá hotovost. Událost `interest.withholding.remitted.v1` deleguje odvod na downstream daňový/reporting konzument, který dávku přepne na `SETTLED`. Kontrolujte konzumenta, ne tuto službu.

## Matice tech stacku

Automaticky vystaveno v `/api/v1/info` (z `libs.versions.toml`):

| Komponenta | Verze |
|---|---|
| Kotlin | 2.x (platformový pin) |
| Quarkus | 3.x LTS |
| JDK runtime | 25 (Temurin jlink na openbank-golden-runtime) |
| PostgreSQL | 16 (reaktivní `pg-client` + JDBC pro Flyway) |
| Kafka client | SmallRye Reactive Messaging |

## Deploy / release

- Per-service path-scoped CI: test (unit + Testcontainers PostgreSQL/Valkey na JVM, in-memory Kafka), `quarkusBuild` fast-jar, SBOM, build/push image, ArgoCD zvedne tag.
- **Release osa** (release-please) je řízena `version.txt` + Conventional Commits; **osa API kontraktu** je `openapi.yaml: info.version` (ADR-0048). Nevynucujte jejich rovnost.
- GitOps: u konfliktů image-tagů berte `--ours` (čerstvě sestavený tag); u RBAC/config berte `--theirs` nebo řešte ručně.

## Připnutí revize katalogu (ADR-0341)

Při zapnuté synchronizaci katalogu účet akruuje podle publikované revize, ke které je **připnut**, nikdy
podle "aktuálně platné" sazby. Řádek v `account_rate_revision_pins` se potvrzuje společně s prvním úspěšným
akruálem účtu pod katalogovou sazbou. Určení sazby, první pin a zápis akruálu sdílejí jednu transakci, kterou
vlastní vyhrazený port jednotky práce akruálu; selže-li zápis akruálu, pin se vrátí zpět. Adaptér transakce
vyžaduje CDI, bez produkčního průchozího záložního řešení. Konflikt přirozeného klíče se řeší čtením
potvrzeného vítěze až po vrácení neúspěšné transakce. Migrace V20 doplnila pin každému existujícímu účtu podle
jeho posledního nezrušeného akruálu pod katalogovou konfigurací; účty s provozní sazbou pin nemají a zůstávají
na provozní sémantice.

Vyhledání sazby pro akruál filtruje požadovanou měnu. Čistě čtecí vyhledání platné sazby bez měny si
zachovává chování nezávislé na měně. Volitelný filtr se sestavuje před navázáním parametrů, takže zástupný
symbol testu na null nemůže způsobit selhání odvození typu v PostgreSQL. Přednost účtu, produktový výchozí
záznam a řazení podle data účinnosti zůstávají beze změny.

**Chování fail-closed.** Účet je odmítnut (`POST /accrue` vrací `409`), pokud pin existuje, ale jeho revize se
nepřeloží na uloženou sazbu, nebo má účet katalogovou historii akruálů bez pinu. Katalogová sazba se nikdy
nepoužije: účet nic neakruuje. V denním běhu se účet počítá jako **selhaný**, zapíše WARN a zvýší
`openbank.interest.accrual.catalog.revision.unresolved`; běh je proto neúplný, záznam závěrkové úlohy je
REFUSED a ledger **drží účetní den** místo toho, aby ho uzavřel bez tohoto úroku. Na čítač upozorňuje alert
`InterestAccrualCatalogRevisionUnresolved`. Opravte cache (nebo chybějící pin) a spusťte znovu pro stejné
obchodní datum; akruál je idempotentní na účet a den. Katalogová účinná sazba zjištěná u nepřipnutého účtu
selže stejným způsobem a počítá se jednou, v `openbank.interest.accrual.catalog.rate.unpinned`, který má
zůstat na nule.

## Účast na závěrce dne (ADR-0342)

Interest hlásí ledgeru jako účastník `interest`. Obchodní datum každého běhu připsání i kapitalizace je účetní den ledgeru (`Europe/Prague`, přes `AccountingClock`), nikoli kalendářní datum UTC; běh mezi 00:00 a 02:00 pražského času se proto zapíše pod den, který ledger skutečně uzavírá. Běh kapitalizace, ve kterém byl některý pár odmítnut (409 uzavřeného dne) nebo selhal z jiného důvodu, se eviduje jako neúplný a hlásí se jako `REFUSED` s počty a pevnými kategoriemi selhání; jako `RAN` se hlásí jen plně kapitalizovaný běh. Totéž platí pro připsání: účet, jehož připsání selhalo nebo jehož zůstatek account-service nedodal, způsobí `REFUSED`, stejně jako zaseknutý claim kapitalizace, který se obnovou nepodařilo dokončit. Den ve stavu `REFUSED` nebo s chybou se sám znovu nespustí; zbývá jen opakovat běh pro STEJNÉ pražské obchodní datum (ruční `POST /accrue/all` a `/capitalize` toto datum používají jako výchozí a jsou idempotentní na účet a den) nebo waiver operátora na stránce uzávěrky dne v ledgeru. `openbank_workflow_last_success_age_seconds{workflow="interest-close-participation"}` se obnoví jen tehdy, když ledger hlášení z daného běhu přijal, takže nedostupný ledger nebo trvalé 403/404 nechá zazvonit alert na zastaralost.

Automatické doklady denní uzávěrky a jejich nová souhrnná varování obsahují pouze obchodní datum, počty a pevné kategorie selhání včetně příznaku chyby seznamu účtů. Zákaznické identifikátory, identifikátory účtů či produktů ani původní text výjimky nebo odmítnutí se do tohoto nového toku hlášení nekopírují. Nejde o tvrzení, že jsou anonymizovány všechny starší logy služby. Důvod výjimky a identita operátora v ledgeru zůstávají záměrnými auditními osobními údaji; do důvodu výjimky nepatří zákaznické podrobnosti. Výchozí režim zůstává shadow a změna nepovoluje aktivaci.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Zaúčtování odvodu srážkové daně

Konzument odvodu srážkové daně zaúčtovává debet přes sdílenou fasádu `TransactionClient` z generovaného modulu `openbank-client-transaction` (ADR-0319). Dávku vypořádá jen čitelná transakce ve stavu COMPLETED; jakýkoli jiný stav 2xx (FAILED, probíhá, nečitelné tělo) se vyhodí jako nejistě dokončený a zopakuje se se stejným idempotentním klíčem. Odpověď 409 je idempotentní úspěch. Odmítnutí 400/422 vyhodí `WithholdingRemittanceBookingFailedException`, takže konektor událost přesměruje do DLQ. Jakákoli jiná odpověď nebo ztracené spojení se vyhodí a zopakuje se se stejným idempotentním klíčem. Datum splatnosti, které není ISO datum, se odmítne jednorázově před opakováním a skončí v DLQ. Konfigurace se nezměnila.

Před logováním opakovaných pokusů se u výjimek nejistého dokončení zachová pouze řízený stav a odstraní se příčiny dekódování těla, které mohou obsahovat odpověď poskytovatele. Počty pokusů a původní idempotentní klíče se nemění. Ostatní logování výjimek a sdílený logger zavírání odpovědi nejsou součástí této omezené záruky.

## Stínový komparátor produktového IR (ADR-0352, fáze 3)

`openbank.interest.product-ir.decision-mode` určuje, která cesta rozhoduje. `shadow` (výchozí): rozhoduje a účtuje aritmetika `InterestService`; stín pouze měří. `ir`, přepnutí podle ADR-0352 §9: u účtu připnutého ke katalogové revizi (ADR-0341), jehož časové rozlišení běží pod konfigurací té revize, rozhoduje částku rozlišení i hrubou kapitalizaci IR s ověřeným podpisem (`InterestIrDecisionService`); operátorské výjimky a nepřipnuté účty zůstávají na původní aritmetice a srážková daň také (IR v1 ji neumí vyjádřit). Ověřené revize předem načítá `ProductShadowScheduler` mimo cestu účtování ve vlastním běhu (`interest-product-ir-preload`, každých `openbank.interest.product-shadow.every`, poprvé hned po startu), takže selhání načítání nikdy nezastaví příjem stínu; transakce rozlišení nikdy nevolá katalog ani OpenBao. Načítání každou revizi také předem prověří zkušebním rozlišením a kapitalizací: revize, kterou IR strukturálně rozhodnout neumí (věrnostní bonus, více pásem, chybějící pravidlo rozlišení, chybějící pravidlo kapitalizace (kromě nulové pevné sazby), nepodporovaný tvar pravidla nebo zaokrouhlení, sazba nebo konvence počítání dnů jiná než v připnuté konfiguraci sazby, nesoulad měny, chyba vyhodnocení), se označí jako nezpůsobilá a jednou se započte do `openbank_interest_product_ir_preload_refusals_total{reason}`, kde důvod jmenuje konstrukt (např. `PRODUCT_IR_RULE_UNMAPPED:bonus`). Odmítnuté připnuté rozhodnutí nikdy nerozhodne původní cesta a nic se nezaúčtuje; každé odmítnutí se počítá v `openbank_interest_product_ir_refusals_total{reason}` a spouští alert `InterestProductIrRefused`. **Deterministické** odmítnutí (nezpůsobilá revize, nenamapovaný konstrukt, nesoulad sazby či počítání dnů, chyba vyhodnocení) se ve výsledku běhu započte jako `irRefused`, odděleně od přechodných selhání, a běh **není úplný**: doklad o uzávěrce ho hlásí jako odmítnutí (`PRODUCT_IR_REFUSED`), ledger den drží a živost workflow nezaznamená úspěch. Opakování ho neodstraní. Kontrola způsobilosti při načítání a alert `InterestProductIrRefused` se ozvou před prvním odmítnutým během; nastavte `decision-mode` zpět na `shadow` (nebo opravte revizi) a obchodní den spusťte znovu. Předem se načítají všechny připnuté revize a také každá použitá revize, ke které se ještě může připnout nový účet: první rozlišení totiž zapisuje připnutí ve vlastní transakci a odmítnutí ji vrátí zpět. Účet, jehož první rozlišení přijde dřív než načtení revize, se odmítne jako `PRODUCT_IR_NOT_PRELOADED`; opakovaný běh po dalším načtení uspěje. Revize vydaná bez IR není způsobilá (`PRODUCT_IR_NO_IR`) a je to konečné. Nová revize s IR pomůže jen účtům, které ještě nejsou připnuté; účty připnuté ke staré revizi ji mají natrvalo (ADR-0341), takže o nich lze rozhodovat jen v režimu `shadow`. Před přepnutím na `ir` taková připnutí zkontrolujte. **Přechodné** odmítnutí (`PRODUCT_IR_NOT_PRELOADED`, `PRODUCT_IR_IDENTITY_MISMATCH`) selže jako každé jiné selhání rozlišení; den zůstane držený, dokud opakovaný běh neuspěje. Identita: interest nemá mapování productId na productCode, kontrolou je proto záznam připnutí: konfigurace sazby připnuté revize musí patřit rozhodovanému produktu a jeden kód produktu se nikdy nepřijme pro dva produkty. Kapitalizaci rozhoduje IR jen tehdy, když všechna rozlišení v sadě vznikla pod konfigurací připnuté revize; jakékoli rozlišení podle operátorské výjimky ponechá celou sadu na původní cestě. Rozhodnutá hrubá částka se zmrazí s nárokem (`claimed_gross_amount`, V23) a při opakování se přehraje, nikdy znovu nerozhoduje; nárok z doby před V23 se při opakování zaokrouhlí původní cestou a IR se neptá. Rozhodnutí počítá `openbank_interest_product_ir_decisions_total{kind}`. `ir` s ověřováním `disabled` nebo s vypnutým schedulerem stínu odmítne nastartovat. `ProductShadowScheduler` běží každých `openbank.interest.product-shadow.every` (výchozí 5 minut, ve výchozím stavu zapnutý) a vystavuje metriku živosti workflow `interest-product-shadow` (ADR-0237). Každý běh nejdřív zařadí potvrzená časová rozlišení a kapitalizace za posledních `lookback-days` (výchozí 35), které ještě nemají řádek ve frontě. Potom každé z nich znovu rozhodne produktovým IR revize připnuté k účtu podle ADR-0341. IR a jeho podpis se čtou z product-catalog jednou za revizi a uchovávají se jako lokální neměnná kopie; cesta účtování katalog nikdy nevolá.

Porovnává se bit po bitu a bez tolerance: denní časové rozlišení ve scale 6 proti `Post` časového rozlišení z IR a HRUBÁ kapitalizace ve scale měny proti `Post` kapitalizace z IR. Srážková daň (ADR-0033) se neporovnává, protože IR v1 pro ni nemá konstrukci. Tyto případy se nikdy neporovnávají a počítají se jako `rule_unmapped`: časové rozlišení podle individuální sazby operátora místo připnuté sazby, TIERED IR s více než jedním pásmem (původní cesta uplatní jednu sazbu na celý zůstatek) a věrnostní bonus. Kapitalizaci u revize bez pravidla kapitalizace lze porovnat jen tehdy, když období narostlo přesně o nulu: porovná se s nulou pod označením pravidla `_no-capitalise-rule`. Jakákoli nenulová částka zůstává `rule_unmapped` a v režimu `ir` se odmítne; stejně tak každá, na kterou IR odpoví nulou, přestože se naběhlá částka zaokrouhlí na peníze. Pravidlo rozlišení či kapitalizace je `rule_unmapped` a není způsobilé pro `ir`, když má podmínku `when`, když sdílí spouštěč s jakýmkoli jiným pravidlem než oznámením nebo plánem, nebo když produkt používá jiné zaokrouhlení než `INTEREST_ACCRUAL` a `LEDGER_POSTING` nebo `capitalisationRounding: DOWN`. Každý z těchto tvarů by mohl bez chyby vyplatit méně úroku. Výsledek `AGREED` tedy nedokazuje, že je revize způsobilá pro `ir`: tato kontrola běží jen v režimu `ir`, proto po přepnutí a před dalším během rozlišení ověřte na každém podu, že `openbank_interest_product_ir_preload_completed_timestamp_seconds` je čerstvý, ne starší než několik period `openbank.interest.product-shadow.every` (0 znamená, že žádné načtení zatím nevyřídilo všechny připnuté a otevřené revize) a že `openbank_interest_product_ir_preload_ineligible_revisions` je 0. Podepsaná sazba a konvence počítání dnů se s připnutou konfigurací sazby porovnávají zde a znovu při každém rozhodnutí (`PRODUCT_IR_TERMS_MISMATCH:rate` nebo `:day-count`), protože jakmile rozhoduje `ir`, stínové porovnání srovnává IR s jeho vlastními částkami a takový rozdíl nevidí. Pokud první zůstává na 0 nebo zaostává, nebo druhá není 0, vraťte `shadow`. Účet bez připnutí (sazba spravovaná operátorem) se počítá jako `no_ir` s výsledkem `NO_PIN`.

Ověření podpisu nastavuje `openbank.interest.product-shadow.verification.mode`: `disabled` (výchozí; nic se neporovná a každý vstup s IR se počítá jako `verification_disabled`), `openbao` (Transit `verify` na klíči `product-ir-publish` s rolí služby, která má jen `verify`) nebo `hmac` (pouze dev a test; produkční spuštění s ním odmítne nastartovat). V režimu `openbao` se klient přihlašuje kubernetes-auth rolí `interest-ir-verify` (ServiceAccount `interest/interest-service`) a volá TLS listener OpenBao `https://openbao.vault.svc:8203`, přičemž důvěřuje jen privátní CA v připojeném `ca.crt` (`openbank.interest.product-shadow.verification.openbao.ca-file`). Zřízení: runbook 0027, *Product IR signing*. Každý `Post` z IR se před porovnáním kontroluje na zachování peněz. Metriky jsou sdílené řady `openbank_product_shadow_*` s `consumer="interest"`. Alerty jsou sdílené `ProductShadowStalled`, `ProductShadowComparedNothing` a `ProductShadowDiverged`. Služba smí přejít na IR až poté, co je rozdíl nulový po celou měsíční periodu v obou scale (ADR-0352 §9–§10).

ADR-0403 D5 (#18533): `openbank.interest.product-shadow.verification.accepted-key-ids` vyjmenuje všechny klasické klíče, kterými smí být revize podepsána (bez nastavení jen `key-id`); podpis jiným klíčem ověřením neprojde. `dual-required-key-ids` určuje značkový klíč (nový `product-ir-publish-v2` duálního formátu): revize podepsaná tímto klíčem musí nést ML-DSA-87 polovinu, která se lokálně ověří klíčem z `ml-dsa-trusted-keys` (`keyId:base64`, veřejný klíč Transit klíče OpenBao `product-ir-publish-ml-dsa`), jinak je výsledkem `verification_failed`. Bez poloviny smí projít jen klíče z `legacy-key-ids` (výchozí `product-ir-publish`); klíč v2 tam nikdy neuvádějte. Služba odmítne start v každém režimu, když přijímaný klíč (včetně `key-id`) není ani značkový, ani legacy, když je obojí, když značkový klíč nemá důvěryhodný klíč, nebo když jsou nastavené důvěryhodné klíče a žádný klíč není značkový. Jakmile je lokálně uložena duální revize produktu, pozdější revize bez poloviny je odmítnuta, i po restartu. Polovina se ukládá s lokální kopií (sloupce `ml_dsa_key_id`, `ml_dsa_signature`). Všechny tři hodnoty nastavte u každého konzumenta dřív, než product-catalog přepne na formát `dual`.

**Nevracejte product-catalog z `dual` na `classical`.** Každá další revize produktu, který už duální revizi má, je pak podepsána bez poloviny a služba ji trvale a záměrně odmítá. Chybnou duální revizi nahraďte další duální. Stejně nevratné je zahození sloupců z V25 při rollbacku: lokální kopie je neměnná a čte se před katalogem, takže revize se značkovým klíčem bez uložené poloviny je odmítnuta a už se znovu nenačte.

### Co stín opakuje

Verdiktem o IR je jen vyhodnocení, které interpret odmítne (`ProductEvaluationException`); to uzavře vstup jako `IR_EVALUATION_FAILED` hned při prvním pokusu. Výpadek verdiktem není: neúspěšné přihlášení k OpenBao je `VERIFIER_UNAVAILABLE` a každé jiné neočekávané selhání (například chyba databáze) se do řádku zapíše jako `TRANSIENT_FAILURE`; obojí se opakuje. Vstup má 12 pokusů s odstupem, který roste po 10 minutách, dohromady asi 11 hodin, a potom skončí pod svým důvodem s příponou `_EXHAUSTED`. Nárok, jehož worker skončil nebo nedokázal řádek zapsat, vyprší po 15 minutách a počítá se jako pokus; řádek, který jen opakovaně přišel o workera, skončí jako `CLAIM_EXHAUSTED`. Worker svůj nárok před každým vstupem obnoví a zapisuje jen tehdy, když ho stále drží, takže opožděný worker nezmění řádek, který jiný převzal nebo dokončil.

Přechodné selhání není důvodem `not_comparable`. Sledujte `openbank_product_shadow_completed_total{outcome}` a výsledky s příponou `_EXHAUSTED`: o tyto důkazy připravil službu výpadek delší než okno opakování. `openbank_product_shadow_persist_failed_total` počítá řádky fronty, které nešlo zapsat, a `openbank_product_shadow_lost_lease_total` nároky, které převzal jiný worker, vše s `consumer="interest"`. Metriky porovnání se započtou až po zápisu řádku. `ProductShadowEvidenceLost` se spustí, když vstup skončí s příponou `_EXHAUSTED`, `ProductShadowOutcomeNotWritten`, když řádek nešlo zapsat nebo worker přišel o nárok a proces po 15 minutách stále běží. `ProductShadowStalled` může znamenat i to, že každý pokus končí jako `TRANSIENT_FAILURE`, nejen že scheduler neběží.

Nárok platí pro celou dávku, a když vyprší, započte se pokus každému řádku, který v ní zůstal, i těm, ke kterým se worker vůbec nedostal. Asi 12 vypršených nároků za sebou, tedy zhruba 3 hodiny opakovaných pádů workera, proto může uzavřít jako `CLAIM_EXHAUSTED` i řádky, které se nikdy nezpracovaly. Do stejných 12 pokusů se počítají i ty, které už spotřebovalo opakování. Takový výsledek nic neříká o IR ani o daném řádku; nejdřív hledejte příčinu pádů.

Řádky s výsledkem končícím na `_EXHAUSTED` lze znovu porovnat bez časového omezení, dokud existuje časové rozlišení nebo kapitalizace, na které ukazují: řádek fronty sám žádné údaje nedrží a komparátor znovu čte zdrojový řádek i připnutí účtu. Řádek, jehož zdroj už neexistuje, skončí jako `SOURCE_MISSING`. Zdroj se do fronty sám znovu nezařadí, protože jeho řádek ve frontě už existuje. Endpoint pro to není. Jde o zkontrolovanou změnu v databázi, provedenou po odstranění příčiny pádů a v době, kdy frontu žádný worker nezpracovává: nastavte `status = 'PENDING'`, `attempts = 0`, `next_attempt_at = now()` a vymažte `claimed_at`, `completed_at` a `outcome`, jen u řádků, jejichž výsledek končí na `_EXHAUSTED`.

## Zdrojové důkazy denní uzávěrky

Akruál a kapitalizace jsou samostatné požadované běhy. Chybějící dokončený běh hlásí REFUSED,
i když tím odvolá dřívější RAN. Prázdný průchod nepotvrzuje skutečně vykonanou peněžní práci.
Reporter obnovuje dokončené dny od dřívější z hranice nastaveného zotavení a začátku předchozího
kalendářního měsíce. Stejný uložený výsledek zachovává zdrojovou identitu i časový mezník ledgeru.
Nové hlášení zneplatní původní měsíční důkaz; zpětně neopraví neúplnou uzávěrku. Nasazovací hold
a shadow pozorování zůstávají do vyhodnocení celého živého měsíce a provozní ceny tohoto čtení.

Uložené vlastnictví úlohy přežívá změnu cronu: nastavení kapitalizace na `off` nepřevede existující odmítnutý běh na SKIPPED. Odmítnutí dál zadržuje uzávěrku; úspěšné opakování zachová důkaz provedené práce i při vypnutém cronu.


Pozorované povinnosti úloh se ukládají odděleně od dokladů skutečných běhů. Vypnutí nebo přesun scheduleru po odmítnutí chybějící práce povinnost neodstraní, ani po restartu. Vyřeší ji skutečně dokončený běh nebo doložená výjimka v ledgeru. Pozorování nevyrábí dokončené běhy ani zpětně neodvozuje nikdy nepozorované plány. Rollback zachová tabulku povinností i běhů.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.
