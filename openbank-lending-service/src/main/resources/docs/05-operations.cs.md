# Provoz

## Build

```
./gradlew :openbank-lending-service:build
./gradlew detekt ktlintCheck koverVerify build   # lokální brána před PR
```

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

- Konvenční plugin `openbank.quarkus-service` (ADR-0049 D1).
- Práh pokrytí: kover **40% LINE** (money-path baseline, ratchet-only; aspirovaný cíl 70%). REST/CDI/reflection třídy jsou z metriky vyloučeny.
- Image: **pouze fast-jar** (`-Dquarkus.package.jar.type=fast-jar`); Dockerfile.deploy kopíruje `quarkus-app/` na golden runtime. Build na hostiteli (`openbank-infra/scripts/build-push-service.sh openbank-lending-service`), nikdy in-Docker Gradle.

## Konfigurace (klíčové env proměnné)

| Proměnná | Výchozí | Účel |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB heslo. ⬜ Žádný `BootstrapVerifier` neexistuje, takže tento placeholder při startu nic neblokuje (#8426) — v prod hodnota přichází přes `secretKeyRef` z ESO/OpenBao v `lending-service.yaml` (ADR-0007) |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | `http://localhost:8080/realms/openbank` | OIDC issuer |
| `LEDGER_SERVICE_URL` | `http://localhost:8101` | base REST klienta ledger-service |
| `LENDING_LEDGER_BACKEND` | `none` | `rest` aktivuje `RestLedgerPostingAdapter` (build-time přepínač) |
| `LENDING_LEDGER_SYSTEM_ACTOR_ID` | `…00aa` | `createdBy` na ledger zápisech |
| `LENDING_GL_*` | (UUID výchozí) | GL leaf účty: loans-receivable, funding-clearing, interest-income, interest-receivable, loan-loss-expense, loan-loss-allowance |
| `LENDING_ACCRUAL_EVERY` | `24h` | Interval akruálního průchodu úročení |
| `LENDING_ACCRUAL_BATCH_SIZE` | `500` | Počet splátek na akruální průchod |
| `LENDING_PROVISIONING_EVERY` | `24h` | Denní interval IFRS 9 provisioningu (ADR-0028 Fáze 3) |
| `LENDING_PROVISIONING_BATCH_SIZE` | `500` | Počet způsobilých úvěrů v jednom dotazu; cyklus pokračuje až do vyčerpání úvěrů bez záznamu pro daný den |

`LENDING_LEDGER_BACKEND` je **build-time** (`@IfBuildProperty`): vybírá adaptér při sestavení image, ne za běhu.

Zpoždění před prvním plánovaným obnovením compliance balíčků určuje `lending.compliance.refresh-initial-delay` (výchozí `10s`).

## Porty & probes

- **App:** `8126`. **Management:** `8086`, root-path `/q` (`quarkus.management.enabled=true`).
- **Health (SmallRye):** `/q/health`, `/q/health/live`, `/q/health/ready` na management portu.
- **Metriky:** Micrometer → Prometheus na `/q/metrics`. **Tracing:** OpenTelemetry OTLP → `http://localhost:4317` (`service.name=openbank-lending-service`).
- **Docs:** `/q/openbank/docs` (Docs-as-Service, ADR-0019). **Swagger UI:** `/api/docs`.
- Bezpečnostní hlavičky nastaveny globálně (HSTS, CSP `default-src 'self'`, X-Frame-Options DENY, nosniff, Referrer-Policy, Permissions-Policy). Logy jsou JSON mimo dev.

## Serverless tier (ADR-0057)

Lending je **money-path služba** a money-path služby jsou ve výchozím stavu **T0** (`rules.yaml: t0_baseline = money_path_services`) — vždy zapnuté, bez scale-to-zero. Členství v T0 je posvátné: demote by vyžadovalo ADR-0030 threat model + 2 schválení. In-process naplánovaná servicing smyčka (úročení) je další argument proti scale-to-zero.

## SLO (cílové)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl |
|---|---|
| Dostupnost | 99.9 % (T0, vždy zapnuté) |
| Latence čtení (p99) | < 200 ms |
| Latence decision/disburse (p99) | < 500 ms (vč. hopu účetního zápisu při `backend=rest`) |
| Zpoždění výdeje outboxu | < 10 s (dispatcher tiká každých 5 s) |
| RTO / RPO | 15 min / 5 min (viz DORA mapování, [06 — Compliance](./06-compliance.md)) |

## Runbooky

### Roste backlog outboxu
Řádky `lending_outbox.status` uvíznou neodeslané a `attempt_count` stoupá ⇒ zkontroluj Kafka konektivitu a `last_error`. Dispatcher (`@Scheduled every 5s`, batch 25, `SKIP` překryv) opakuje automaticky; trvalý backlog ukazuje na broker nebo topic `openbank.lending.events`. Nemazat řádky — jsou zárukou at-least-once doručení.

### Důkazní balík a retence SENT řádků (#11900)
`GET /api/v1/lending/applications/{id}/evidence` čte řetězec audit-service (`GET /api/v1/audit/evidence/{id}`, `AUDIT_SERVICE_URL`) s **vlastním tokenem volajícího** — nikdy přes m2m klienta. 401/403 z audit-service se předávají dál; cokoli jiného je **503**. Návrat k `lending_outbox` záměrně neexistuje.

`lending_outbox` maže doručené řádky jako každý jiný outbox (ADR-0329), ale přepínač je tu **vypnutý** (`LENDING_OUTBOX_RETENTION_ENABLED`, výchozí `false`), dokud jednou neprojde tato kontrola shody. audit-service odebírá `openbank.lending.events` od 2026-07-31; události starší než retence topicu v tu chvíli se do řetězce nemusely nikdy dostat a jejich smazání z outboxu by je ztratilo.

1. Přesná shoda podle id události (audit použije `eventId` producenta jako `entry_id`, pokud ho payload nese). Vyexportujte id z lendingu a dohledejte je v auditu:
   ```sql
   -- DB lendingu
   SELECT event_id FROM lending_outbox WHERE status = 'SENT';
   -- DB auditu, s těmito id v dočasné tabulce `lending_ids(event_id uuid)`
   SELECT l.event_id FROM lending_ids l LEFT JOIN audit_entries a ON a.entry_id = l.event_id WHERE a.entry_id IS NULL;
   ```
2. Pojistka pro payloady bez `eventId` (audit pak záznam klíčuje podle adresy v Kafce): počty na žádost nesmí být v auditu nižší.
   ```sql
   -- DB lendingu
   SELECT aggregate_id, count(*) FROM lending_outbox WHERE status = 'SENT' GROUP BY 1;
   -- DB auditu
   SELECT aggregate_id, count(*) FROM audit_entries WHERE source_service LIKE '%lending%' GROUP BY 1;
   ```
3. Žádné chybějící id a žádná žádost s menším počtem v auditu ⇒ nastavte `LENDING_OUTBOX_RETENTION_ENABLED=true`. Cokoli chybí ⇒ **nezapínejte**; důkazy těch úvěrů existují jen v outboxu a nejdřív je třeba je přehrát do řetězce.

### Selhává účetní zápis
Při `LENDING_LEDGER_BACKEND=rest` jdou zápisy přes `LedgerCallGuard` (fault tolerance) do `ledger-service POST /api/v1/journals`. Selhání se projeví v disburse/repay/writeoff. Ověř `LEDGER_SERVICE_URL`, OIDC token služby a že GL účty `LENDING_GL_*` existují v účtové osnově. Zápisy jsou idempotentní (reference = idempotency key ledgeru), takže je bezpečné je opakovat.

### Akruální průchod úročení neběží / má zpoždění
Zkontroluj logy `InterestAccrualScheduler` ("interest accrual pass: N installments accrued"). Interval je `LENDING_ACCRUAL_EVERY` (výchozí 24h, delayed 30s). Průchod je idempotentní (příznak `interest_accrued`); zmeškané okno se samo zhojí dalším tikem, protože vybírá všechny splatné-ale-nenaběhnuté splátky.

### Cyklus IFRS 9 provisioningu neběží / nezaúčtoval deltu
Zkontroluj logy `ProvisioningCycleScheduler` ("IFRS 9 provisioning cycle {period}: N loans assessed, M provisioning journals posted"). Výchozí interval je 24h (zpoždění 60s) a `period` je vykazovací datum (`yyyy-MM-dd`). Průchod postupně načítá dávky neterminálních úvěrů bez řádku pro daný den, dokud krátká dávka nepotvrdí vyčerpání. Nula zaúčtovaných zápisů může být správná při nezměněném ECL; úplnost ověř podle řádků `loan_provisioning` a metriky `openbank_lending_provisioning_unprovisioned`, nikoli podle počtu zápisů. Selhaný průchod nebo nenulový počet chybějících úvěrů **není** dokončený vykazovací den. Restart v témže dni může idempotentně pokračovat. Po změně dne nelze dnešní stav úvěrů, splátek, zajištění a rizikových parametrů tiše zpětně přiřadit nedokončenému předchozímu dni; je nutné řízené odsouhlasení nebo uložené historické vstupy.

Každý průchod nejprve trvale zapíše `provisioning_cycle_run` se stavem `RUNNING` a teprve potom účtuje jednotlivé úvěry. `COMPLETE` smí zapsat až po ověření nulového počtu chybějících úvěrů. Pád procesu ponechá `RUNNING`, neúplný nebo nečitelný výsledek kontroly ponechá `INCOMPLETE`. Při dalším běhu se kalendářní dny vynechané od posledního zaznamenaného data zapíší jako `MISSED`; první zaznamenaný den je výchozí bod nasazení. Přehled dá `SELECT period, status, started_at, checked_at, missing_loans FROM provisioning_cycle_run WHERE status <> 'COMPLETE' ORDER BY period` a metrika `openbank_lending_provisioning_unresolved_prior_days`. Úspěšný novější den starý řádek nevymaže ani nepotvrdí úspěch workflow; na tento stav upozorní `LendingProvisioningPriorDayUnresolved`.

U starší mezery zachovej řádek běhu a porovnej potvrzené řádky `loan_provisioning` a reference allowance outboxu s nezávisle uchovanými důkazy o úvěrech a účetních zápisech daného dne. Chybějící řádky ani deníky nevytvářej z dnešního proměnlivého stavu. V případu odsouhlasení zaznamenej dotčenou populaci, nejistoty, rozhodnutí schvalovatele a reference případné schválené účetní korekce **k aktuálnímu datu**. Řádek běhu zůstává neuzavřený, dokud nevznikne kontrolovaný mechanismus uzavření; nepřepisuj jej na `COMPLETE` jen kvůli utišení alertu.

### Doúčtování do hlavní knihy (jednorázové, #10746)
Pro úvěry, jejichž účetní historie se do hlavní knihy nikdy nedostala (#6057). ROLE_FINANCE nebo ROLE_ADMIN (pouze lidé), dvě různé osoby (#10618). Celý postup lze provést v administraci: Rozvaha a riziko → Doúčtování úvěrů.
1. **Zkouška nanečisto** (nic nezapisuje): `GET /api/v1/lending/ledger-backfill/plan?cutoverDate=<dnes>&disbursedBefore=<datum>`. Ověřte `executable=true`, `plan.tieOut[*].ties=true` a `glTotals`.
2. **Návrh** (maker): `POST /api/v1/lending/ledger-backfill/requests`.
3. **Schválení** (checker, jiný uživatel financí nebo admin): `POST /requests/{id}/decide`. Vlastní schválení vrací 422.
4. **Provedení**: `POST /requests/{id}/execute?execute=true` v den cut-overu. 409 znamená, že se kniha od schválení změnila, cut-over uplynul, nebo běží jiné provedení.
5. U selhání se úvěr zastaví na první chybě a žádost zůstává APPROVED. Po opravě krok 4 zopakujte. Už zaúčtované zápisy se v hlavní knize přehrají bez účinku.
6. **Storno**: každý zápis stornujte v ledger-service (`reverseJournal`) podle klíče `loan:<id>:…`.
Zápisy se účtují k datu cut-overu, s původním datem události ve `valueDate`. Pouze hlavní kniha: na účet klienta se nic nepřipisuje.

### Pozdní migrace opravných položek V26 (#13026)

V26 se dostala do main až po V27. Při `validate-on-migrate: false` může výchozí pořadí Flyway ponechat V26 neaplikovanou, přestože migrace při startu skončí úspěšně. GitOps Rollout služby dočasně nastavuje `QUARKUS_FLYWAY_OUT_OF_ORDER=true`, aby i databáze s V27 vytvořila `provisioning_cycle_attempt` a `provisioning_cycle_run.current_attempt_id`.

Zachovej deployment holdy a kontroly povýšení image. Před schváleným nasazením ověř `flyway_schema_history` každé cílové databáze; historie zdrojů ani CI nedokládají nasazený stav. Po migraci ověř úspěšné záznamy V26/V27, schéma pokusů a zachování souhrnů opravných položek i podpisových hashů. Opakovaná migrace nesmí zdvojit zpětně doplněné záznamy V26.

Dočasnou proměnnou prostředí z GitOps odstraň až poté, co **každá** cílová databáze eviduje úspěšnou V26. Přesnou výjimku kontroly historického pořadí ponech, dokud Git stále dokládá dřívější příchod V27. Zachovej identity potvrzených SQL migrací; obnova nepoužívá Flyway repair ani přečíslování. Návrat schématu popisuje V26 a před odstraněním vyžaduje export historie pokusů.

### Flyway checksum mismatch při startu
Nikdy nepřepisuj nasazenou migraci. Nastav dočasně `QUARKUS_FLYWAY_REPAIR_AT_START=true`, nech DB ustálit a pak odstraň.

## Pojmenování metrik

Vlastní čítače Micrometeru nesou předponu `openbank.` (vynucuje CI brána `metric-name-prefix`). Čítače SLA originace se scrapují jako `openbank_lending_origination_docs_sla_reminder_total` a `openbank_lending_origination_four_eyes_sla_escalation_total`; dřívější názvy `lending_origination_*` bez předpony se po nasazení této verze už nevydávají, takže externí dotazy na ně je nutné upravit.

## Deploy

GitOps (ArgoCD) dle platformního vzoru. Při konfliktech image-tagů ber `--ours` (čerstvě sestavený tag), `--theirs` pro RBAC/config/env (CLAUDE.md). Verzování a changelog vlastní release-please z Conventional Commits — nikdy ručně needituj `version.txt` ani `CHANGELOG.md`.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Účast na uzávěrce dne (ADR-0342, #13167)

Lending hlásí každý dokončený účetní den (pražský čas) do ledger-service jako účastník `lending`
(`LendingCloseParticipationScheduler`, každou hodinu v :40; `lending.close.report-cron`, zpětné okno
`lending.close.lookback-days`, výchozí 3). Podkladem je `lending_close_job_run` (V28): jeden řádek na
den a úlohu (`accrual`, `provisioning`).

- Obě úlohy proběhly, nic nebylo odmítnuto a deníky opravných položek jsou doručeny: RAN.
- Úloha neproběhla, právě běží nebo deníky opravných položek čekají v outboxu: zatím se nehlásí nic,
  ledger den drží.
- Odmítnutí `409 ACCOUNTING_DAY_CLOSED`, selhání, neúplné pokrytí, DEAD řádek outboxu nebo běh
  zkrácený dávkovým limitem i po vyčerpání rozpočtu: REFUSED s pevnou kategorií.
- Značka běhu starší než drain-budget × (lookback + 1) + 30 min (výchozí 70 min): REFUSED `pass started and never completed`; další běh výpočtu úroků ten den dopočítá a zapíše jako RAN.
- Oba intervaly vypnuté (`off`): SKIPPED.

Výpočet úroků zpracovává zkrácené dávky v rámci rozpočtu (`drain-budget` PT10M, `max-drain-rounds`
100) a každý běh nejprve dopočítá dřívější dny v okně, které zůstaly REFUSED kvůli zkrácení, a zapíše
je jako RAN. Den ve stavu REFUSED drží uzávěrku do pozdějšího RAN nebo výjimky operátora v ledgeru.
Hlášení po uzavření dne se uloží jako `late` a den nepohne.

### Trvalé potvrzení časového rozlišení (#13708)

Před voláním ledgeru uloží `lending_accrual_progress` (V28) úplný datovaný požadavek splátky,
deterministickou referenci a identitu transakce. Opakování použije stejný požadavek včetně původního
data a GL účtů, nikoli dnešní hodiny či účtový rozvrh. Potvrzuje jej pouze odpověď POSTED se shodnou
identitou transakce a datem zápisu. Odmítnutí uzavřeného dne zůstává viditelné; tentýž idempotency klíč
se nikdy nepřesměruje na jiné datum.

Jediná lokální DB transakce dokončí záměr, označí splátku, uloží existující outbox událost
`loan.interest_accrued` a zvýší počet položek pracovního dne a journalů skutečného dne potvrzení.
Selhání další splátky neztratí již potvrzený prefix. Potvrzení ledgeru následované lokálním rollbackem
ponechá záměr čekající; přesné opakování jej může jednou dokončit. Čekající záměr brání RAN.
Výmaz nevyřešeného záměru sleduje životní cyklus splátky a zachová pouze agregovanou nejistotu
`unreconciled` dotčených pracovních/požadovaných dnů, kterou úspěšný běh nesmaže. Dispozici řeší
existující řízené dorovnání či waiver v ledgeru. Nevzniká zákaznický tombstone ani nová retenční lhůta.
Rollback zachová tabulky V28 i čekající důkazy; návrat kódu nedokazuje, že vzdálený zápis nenastal.

## Zdrojové důkazy denní uzávěrky

Dokončené akruály, provisioning i rozpracované průchody zůstávají podkladem i po vypnutí scheduleru.
Chybějící, běžící či nedoručená práce opravných položek hlásí stabilní REFUSED a odvolá dřívější
kladný výsledek. V30 ukládá skutečné potvrzení doručení atomicky se SENT, odděleně od dočasného
outboxu. Datumový index podporuje ohraničenou měsíční kontrolu. U existující databáze začíná pokrytí
následující pražský kalendářní den; dříve smazaná doručení jsou neznámá a nemohou knihu kvalifikovat.
Nová databáze pokrývá skutečnosti zapsané od svého vzniku. Historie vyžaduje schválený přechod.
Rollback zachovává potvrzení, pokrytí i účetní historii. Hold trvá do vyhodnocení celého živého
měsíce a ceny čtení při skutečném objemu dat.


Pozorované povinnosti úloh se ukládají odděleně od dokladů skutečných běhů. Vypnutí nebo přesun scheduleru po odmítnutí chybějící práce povinnost neodstraní, ani po restartu. Vyřeší ji skutečně dokončený běh nebo doložená výjimka v ledgeru. Pozorování nevyrábí dokončené běhy ani zpětně neodvozuje nikdy nepozorované plány. Rollback zachová tabulku povinností i běhů.

## Údaje o životním cyklu úvěru s datem účinnosti (#9890)

Lending publikuje událost `loan.exposure_fact` ve verzi 1 do stávajícího tématu událostí Lending.
Outbox ukládá zaplacení splátky, změnu splátkového kalendáře a konečné splacení, odpis či storno
ve stejné lokální transakci jako zdrojovou změnu. Událost o čerpání obsahuje původní čas zaúčtování
a samostatný čas potvrzení převodu prostředků. Lending ji uloží ve stejné outboxové transakci jako
původní událost o čerpání, jakmile je zaúčtován úvěrový zápis a převod prostředků klientovi vrátí
stav `COMPLETED`. Stejná kontrola platí při opakování požadavku se stejným klíčem. Zaplacená splátka obsahuje
uhrazenou jistinu a úrok podle kalendáře a zbývající jistinu podle kalendáře. Oznámení o ukončení
a zesplatnění mohou předcházet konečnému splacení.

AnaCredit ukládá tyto údaje odděleně. Pro kontrolu úvěrů vzniklých dříve jsou potřeba samostatně
ověřené historické podklady. Chybějící vstupy pro výkaz eviduje #9890.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.

## Nedokončené úhrady úvěru

Úhrada se před stržením z účtu dlužníka zapíše jako `PENDING`. Splatný úrok, který ještě není časově
rozlišený, se rozliší jako první; pokud se jeho účetní den mezitím uzavřel, přesune se do otevřeného dne. Když není znám výsledek stržení, zápisu do
hlavní knihy nebo závěrečného uložení, zůstane `PENDING` a úvěr do jejího dokončení odmítá další úhrady,
odpis, změnu splátkového kalendáře, vypořádání i odstoupení. Každé opakování použije uložené rozdělení
i reference, takže se nic nestrhne ani nezaúčtuje dvakrát.

Úloha `lending-repayment-recovery` běží každých `lending.repayment.recovery-interval` (proměnná
`LENDING_REPAYMENT_RECOVERY_INTERVAL`, výchozí `60s`) a v jednom průchodu zopakuje nejvýše 20 úhrad. Každou
zkusí pět minut po přijetí a pak každých pět minut. Volající může kdykoli sám zopakovat původní požadavek
se stejným `Idempotency-Key` nebo stejné volání úhrady splátky.

| Metrika (štítek `service="lending"`) | Význam |
|---|---|
| `openbank_lending_repayment_pending` | Počet úhrad ve stavu `PENDING` |
| `openbank_lending_repayment_pending_oldest_age_seconds` | Stáří nejstarší z nich, 0 když žádná není |

Úhrada přejde do `REFUSED` jen tehdy, když se z účtu prokazatelně nic nestrhlo: transaction-service pod její
referencí eviduje transakci `FAILED`, nebo odmítla jediný odeslaný požadavek stavem 400 či 404. Odmítnutí po
předchozím požadavku bez odpovědi o tom předchozím nic neříká, proto úhrada zůstane `PENDING`. Jakmile je
vyplněné `debit_confirmed_at`, úhradu už nelze odmítnout. Dokončí se, až hlavní kniha přijme všechny řádky;
do té doby zůstává `PENDING`.

Chybějící krytí se běžně projeví jedním požadavkem bez odpovědi a následným odmítnutím, protože platba to
vzdává déle, než lending čeká. Tyto případy samy neskončí:

| Případ | `debit_confirmed_at` | Co ověřit |
|---|---|---|
| První požadavek na stržení zůstal bez odpovědi a každý další je odmítnut stavem 400 nebo 404 | prázdné | Zda transaction-service eviduje transakci pod `debit_reference` |
| Transakce zůstává `PENDING` nebo `PROCESSING`, nebo je `REVERSED` | prázdné | Workflow platby, případně kdo a proč transakci stornoval |
| transaction-service trvale odpovídá 403, 409 nebo 422 | prázdné | Oprávnění, stav účtu a co eviduje pod referencí |
| Hlavní kniha odmítá časové rozlišení úroku z jiného důvodu než kvůli uzavřenému dni | prázdné | Důvod v logu lendingu. Nic se nestrhlo |
| Hlavní kniha odmítá některý řádek, například kvůli neaktivnímu účtu | vyplněné | Důvod v logu lendingu. Dlužníkovi se už strhlo |
| Úvěr opustil knihu, přestože úhrada byla otevřená | obojí | Jak k tomu došlo; žádná známá cesta to nedělá |

`LendingRepaymentPendingTooLong` se spustí, když je nejstarší úhrada starší než 30 minut po dobu pěti minut.
Řádky najdete dotazem
`SELECT id, loan_id, source, requested_at, debit_attempts, debit_confirmed_at FROM loan_repayment WHERE status = 'PENDING'`;
ověřte, co pod jejich referencemi eviduje transaction-service a hlavní kniha. Endpoint pro ruční uzavření
takové úhrady neexistuje. Řádek neupravujte.

Časové rozlišení úroku uloží celý požadavek na hlavní knihu do `lending_accrual_progress` ještě před
odesláním a opakování odešle přesně tento požadavek. Když nasazení změní formát uloženého požadavku
a některé rozlišení ještě není dokončené, nová verze ho odmítne s chybou `Persisted accrual request schema
changed; reconciliation is required`. Úrok splátky pak zůstane nerozlišený a úhrada, která na něj čeká,
zůstane `PENDING`.

- Před takovým nasazením ověřte, že dotaz
  `SELECT installment_id, loan_id, reference, requested_date FROM lending_accrual_progress WHERE completed_at IS NULL`
  nic nevrací. Jinak nechte běžící verzi tato rozlišení nejdřív dokončit.
- Pokud už k tomu došlo, vraťte se k verzi, která požadavek uložila (v mezích, které pro návrat stanoví
  její migrace), nechte ji rozlišení dokončit a nasaďte znovu. Pokud se vrátit nelze, potřebuje nová verze
  opravu, která přečte i starý formát.
- Řádek neupravujte ani nemažte: hlavní kniha už pod `reference` může zápis evidovat.

Storno zpětného zaúčtování označí každý úvěr v `loan_ledger_void` ještě před prvním protizápisem. Těsně
před označením a znovu před přechodem do `UNWOUND` porovná pod zámkem úvěru jeho zápisy se schváleným
plánem. Úvěr, který se liší, má úhradu nebo časové rozlišení úroku bez potvrzení, selže a neoznačí se.
Označený úvěr nepřijme úhradu, časové rozlišení úroku, opravné položky, odpis, změnu kalendáře ani žádný
krok ukončení. Značka se neodstraňuje: zápis bez odpovědi už může být v hlavní knize. Když storno skončí
v půlce, spusťte stejný požadavek znovu, nebo navrhněte nové storno, pokud jeho datum uplynulo nebo se
plán změnil. Pokud už některý jiný úvěr stornovat nelze, nový plán obsahuje jen označené úvěry. Do té doby
se vykazují také jako úvěry bez opravné položky.

## Nedokončená vypořádání a odstoupení

Vypořádání nebo odstoupení uloží částky a reference do `loan_exit` před prvním zápisem do hlavní knihy. Když
selže zápis nebo závěrečné uložení, řádek zůstane otevřený (`completed_at IS NULL`) a úvěr odmítá úhrady,
odpis, změnu splátkového kalendáře, storno zpětného zaúčtování i každý další krok ukončení. Časové rozlišení
úroku na něm nezačne; tvorba opravných položek pokračuje, protože úvěr je stále v knize. Do dokončení si úvěr
ponechá předchozí stav. Každé opakování zaúčtuje uložené částky pod uloženými referencemi; nebrání mu ani
vypršelé vyčíslení, ani uplynulá lhůta pro odstoupení.

Úloha `lending-repayment-recovery` je opakuje ve stejném průchodu a stejným tempem jako úhrady, také nejvýše
20 najednou. Volající může kdykoli zopakovat původní požadavek.

| Metrika (štítek `service="lending"`) | Význam |
|---|---|
| `openbank_lending_exit_open` | Počet nedokončených vypořádání a odstoupení |
| `openbank_lending_exit_open_oldest_age_seconds` | Stáří nejstaršího z nich, 0 když žádné není |
| `openbank_lending_exit_earlier_journal_total` | Hlavní kniha už pod referencí zápis měla. Štítek `amount` je `same`, `different` nebo `unknown` |

`LendingExitOpenTooLong` se spustí, když je nejstarší z nich starší než 30 minut po dobu pěti minut. Řádky
najdete dotazem
`SELECT loan_id, kind, requested_at, principal_reference, charge_reference FROM loan_exit WHERE completed_at IS NULL`;
důvod odmítnutí je v logu lendingu. Ověřte, co pod oběma referencemi eviduje hlavní kniha. Trvalé odmítnutí
obvykle způsobuje nastavení samotné hlavní knihy, například neaktivní účet. Opravte ho tam; další opakování
ukončení dokončí. Endpoint pro zrušení neexistuje, protože část už může být zaúčtovaná. Řádek neupravujte.

Odstoupení i vypořádání nejdřív dokončí časová rozlišení úroku, která na úvěru už začala. Dokud některé z nich
hlavní kniha odmítá, volající dostává `WITHDRAWAL_INCOMPLETE` nebo `SETTLEMENT_INCOMPLETE`, žádost zůstává
zaznamenaná a pod `withdraw-<loan>` ani pod referencemi vypořádání hlavní kniha zatím nic neeviduje. Log lendingu
pak u ukončení uvádí odmítnutí tohoto rozlišení. Najdete ho dotazem
`SELECT installment_id, reference, requested_date FROM lending_accrual_progress WHERE loan_id = '<loan>' AND completed_at IS NULL`;
opravte to, co hlavní kniha odmítá. Uzavřený účetní den nic nevyžaduje, rozlišení se samo přesune do otevřeného
dne. U chyby `Persisted accrual request schema changed` postupujte podle pravidel pro časové rozlišení výše. Další
opakování dokončí rozlišení a potom i odstoupení nebo vypořádání.

Verze před `loan_exit` si o neúspěšném pokusu nic neuložila. Než zopakujete vypořádání nebo odstoupení, které
selhalo na té verzi, porovnejte, co hlavní kniha eviduje pod `settle-<quote>-principal`,
`settle-<quote>-compensation`, `withdraw-<loan>` a `withdraw-interest-<loan>`, s tím, co se dluží teď.

Když se takový pokus zopakuje bez kontroly, hlavní kniha odpoví starým zápisem a ukončení se přesto dokončí.
Pak vzroste `openbank_lending_exit_earlier_journal_total{amount="different"}`, spustí se
`LendingExitAmountDiffers` a log lendingu uvede referenci a úvěr: rozdíl opravte v hlavní knize. Upozornění
po šesti hodinách samo skončí. `same` a `unknown` se počítají jen při prvním pokusu. Obvykle jsou
neškodné, protože `same` způsobí i ztracená odpověď nebo druhý pod, a proto na ně není upozornění.

## Stínové porovnání s produktovou IR (ADR-0352 fáze 3)

O rozdělení každé úhrady rozhoduje lending sám. Každé rozhodnutí se navíc zapíše do
`lending_product_shadow_input`, a to ve stejné transakci, která potvrzuje úhradu. `ProductShadowScheduler`
o něm později rozhodne znovu podle produktové IR s ověřeným podpisem z té revize katalogu, na kterou je úvěr
připnutý, a počítá shody a rozdíly. Nic neúčtuje a neexistuje režim, ve kterém by rozhodovala IR.

Úhrada nikdy nečeká na katalog, OpenBao ani na porovnání. Jediný nový důvod, proč může selhat, je samotný
zápis řádku, a to ještě před pohybem peněz. Vstup, který nelze sestavit, se zahodí a započte jako
`input_unknown`. Úhrada odmítnutá s `REPAYMENT_EXCEEDS_DUE` se zaznamená až po vrácení své transakce,
v samostatné transakci; když tento zápis selže, volající dostane stejné odmítnutí.

| Vlastnost pod `openbank.lending.product-shadow` | Výchozí | Význam |
|---|---|---|
| `enabled` (`LENDING_PRODUCT_SHADOW_ENABLED`) | `true` | Zapíná porovnávání. Záznam rozhodnutí, mazání částek a mazání starých řádků běží i při vypnutí |
| `every` (`LENDING_PRODUCT_SHADOW_EVERY`) | `5m` | Interval úlohy |
| `batch-size`, `max-batches-per-run` | `200`, `10` | Vstupů v dávce a dávek v jednom běhu |
| `fact-retention` | `P30D` | Stáří, po kterém se zaznamenané částky smažou bez ohledu na výsledek |
| `evidence-retention` | `P180D` | Jak dlouho po výsledku zůstává dokončený řádek. Pod `P90D` služba odmítne start: řádky jsou důkazem pro pozdější přepnutí |
| `verification.mode` | `disabled` | `openbao` ověřuje přes Transit rolí `lending-ir-verify`, která smí jen ověřovat (runbook 0027). `hmac` je pro vývoj a testy a v produkci odmítne start |

Výsledky na řádku a `reason` metriky `openbank_product_shadow_not_comparable_total{consumer="lending"}`:

| Výsledek | Význam a postup |
|---|---|
| `AGREED` | Stejné rozdělení podle složek, nebo částku odmítly obě strany. Částky se hned smažou |
| `DIVERGED` | IR rozhodla jinak. `diverged_components` jmenuje složky; `DECISION` znamená, že jedna strana odmítla, `OTHER_POSTING`, že IR pohnula penězi, kterými lending nehýbe. Spustí `ProductShadowDiverged`. Částky zůstanou do konce retence |
| `PIN_UNKNOWN` | Úvěr vznikl dřív, než se identita IR začala připínat. U starých úvěrů je to očekávané; nikdy ji nedoplňujte |
| `NO_IR` | Revize byla vydaná bez IR |
| `PIN_INCOMPLETE` | Revize při sjednání měla IR, ale bez úplné podepsané identity (chybí podpis nebo je některé pole vadné). Úvěr nepůjde porovnat nikdy. Revizi najdete v logu služby; opravte její vydání, aby se nové úvěry připnuly. Když log žádnou revizi neuvádí, zkontrolujte řádek úvěru a fronty: stav `SIGNED` s tímto kódem znamená poškozenou identitu uloženou v lendingu, ne chybu katalogu |
| `OUT_OF_SCOPE` | Úhrada jedné splátky. Platí celou určenou splátku, splatnou i nesplatnou, a pořadí rozdělení nepoužívá, takže pravidlo IR o ní nic neříká. Když jsou týden jen takové úhrady, `ProductShadowOnlyOutOfScope` (info) hlásí, že důkazy nepřibývají |
| `VERIFICATION_DISABLED` | `verification.mode` je `disabled`: neporovnává se nic |
| `VERIFICATION_FAILED` | Podpis není platný, nebo revize z katalogu není ta, na kterou je úvěr připnutý. Prověřte jako první |
| `REVISION_UNAVAILABLE`, `VERIFIER_UNAVAILABLE` | Katalog nebo OpenBao neodpověděly, nebo se lending do OpenBao nepřihlásil. Opakuje se, potom `…_EXHAUSTED` |
| `TRANSIENT_FAILURE_EXHAUSTED`, `CLAIM_EXHAUSTED` | Na vstupu opakovaně selhalo samo porovnání (důvod `processing_failed`); třídu výjimky uvádí log služby |
| `RULE_UNMAPPED`, `IR_FACT_UNSUPPORTED`, `IR_EVALUATION_FAILED` | IR nemá pravidlo pro úhradu, čte údaj, který lending nedodává, nebo ji nešlo vyhodnotit |
| `INPUT_UNKNOWN`, `FACTS_EXPIRED` | Uložený vstup je nepoužitelný, nebo byl smazán dřív, než se porovnal |

Každý vstup se zkouší nejvýš 16krát. Odstup se zdvojnásobuje od 10 minut nejvýš na 12 hodin, takže poslední
pokus přijde asi 5 dnů po prvním. Pokus spotřebuje i běh, který spadne nebo ztratí zábor (15 minut).
`compared` a `not_comparable` započtou vstup jednou, až když je jeho řádek hotový; každý dřívější pokus počítá
`openbank_product_shadow_retried_total{reason}`. `openbank_product_shadow_persist_failed_total`,
`…_lost_lease_total` a `…_touch_failed_total` počítají výsledky, které se nezapsaly, zábory, které převzal jiný
běh, a neúspěšná prodloužení záboru.

Žádný z důvodů se nepočítá jako shoda. Úloha se hlásí jako workflow `lending-product-shadow`; společné
alerty `ProductShadowStalled`, `ProductShadowComparedNothing`, `ProductShadowOnlyOutOfScope` a `ProductShadowDiverged` ji pokrývají přes štítek.
`ProductShadowEvidenceLost` se spustí, když vstup skončí s příponou `_EXHAUSTED` nebo jako `FACTS_EXPIRED`; `ProductShadowOutcomeNotWritten`,
když se výsledek nezapsal nebo se ztratil zábor a proces po 15 minutách stále běží. `ProductShadowStalled` může
znamenat i to, že se každý pokus opakuje, nejen že úloha neběží.

Vstup s výsledkem končícím na `_EXHAUSTED` lze znovu porovnat jen do doby, než jeho částky (`amount IS NOT NULL`)
smaže `fact-retention` (`P30D` od zaznamenání). Bez nich skončí jen jako `INPUT_UNKNOWN` a řádek s výsledkem
`FACTS_EXPIRED` už nepůjde porovnat nikdy. Endpoint pro to není. Jde o zkontrolovanou změnu v databázi,
provedenou po odstranění příčiny a v době, kdy frontu žádný běh nezpracovává: v `lending_product_shadow_input`
nastavte `status = 'PENDING'`, `attempts = 0`, `next_attempt_at = now()` a vymažte `claimed_at`, `claim_token`,
`completed_at` a `outcome`, jen u řádků, jejichž výsledek končí na `_EXHAUSTED`.


## Nezávislá kontrola čekající žádosti

**Rozsah kontroly.** `lending.disburse`, `lending.collateralRegister`.

Rozlište čerpání úvěru od zápisu zajištění. Porovnejte úvěr a přesnou operaci s předloženými podmínkami.

Na adrese `/api/v1/lending/approvals/{id}/review` použijte UUID žádosti z této služby.
Schvalovatel potřebuje jednu z rolí `ROLE_LENDING_OFFICER`, `ROLE_ADMIN`, interaktivní přihlášení
zaměstnance, silné ověření a ověřenou totožnost. Od zadavatele se musí
lišit účet i fyzická osoba. Služba pro GET ověřuje `lending.approval.read`
a pro PATCH `lending.approval.decide`. Samotná role k vyřízení nestačí.

1. Pomocí GET načtěte jednu žádost ve stavu `PENDING`. Zkontrolujte cíl
   a celé zadání v `approval.summary`. Při chybějících, zkrácených nebo
   skrytých údajích kontrolu zastavte.
2. V administraci připraví hlas nástroj `admin.approvals.lendingDisposition`. Relace musí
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
