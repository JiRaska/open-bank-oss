# Provoz

## Schvalování odvolání platby

Migrace V8 ukládá při prvním vložení platby údaj `tenant` z ověřeného tokenu pracovníka,
kterého vydavatel identifikuje také pomocí `person_id`. Opakované podání zachová původní
přiřazení. Platby před V8, podání služeb a platby bez těchto údajů zůstanou bez přiřazení.
Při návratu ke starší verzi ponechte sloupec v databázi a pozastavte odvolávání plateb.

Pro nový test zadejte přes nativní API novou syntetickou platbu pod oprávněným pracovníkem
testovacího tenantu. Po vypořádání použijte její ID. Návrh i schválení vyžadují dvě různé
oprávněné osoby ze stejného tenantu. Schvalovatel se silně ověří a po schválení navrhovatel
zopakuje původní příkaz. Pokud tenant chybí, prověřte údaje u vydavatele identity a původní
podání. Tenant nelze odvodit z IBAN, těla požadavku, schválení ani současného operátora.

## Build

```
./gradlew :openbank-sepa-instant:build
./gradlew detekt ktlintCheck koverVerify build   # lokální brána před PR
```

Sestaveno přes konvenční plugin `openbank.quarkus-service` (ADR-0049 D1). Kover práh řádkového pokrytí **40 %** (money-path baseline, jen ratchet; cíl 70 %).

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Image a deploy

- **Vždy fast-jar, nikdy uber-jar** — `Dockerfile.deploy` kopíruje `quarkus-app/` na golden runtime; uber-jar ho nechá prázdný → crashloop (gotcha repa).
- Build na hostiteli, ne in-Docker Gradle: `openbank-infra/scripts/build-push-service.sh openbank-sepa-instant`.
- Nasazeno přes GitOps/ArgoCD.

## Serverless tier (ADR-0057)

**T0 — Always-on.** sepa-instant je v `rules.yaml: money_path_services` a cesta submitu je **synchronní peněžní hop, kde latence studeného startu je nepřijatelná** (zúčtování do 10 s). Dle [ADR 0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md): `minReplicas ≥ 1`, **nikdy neškáluje na nulu**, plná dostupnost. Demotion T0→níže by potřeboval ADR-0030 threat model + 2 schválení — money path je posvátná.

## Porty a endpointy

- **App:** 8127 (HTTP). Bezpečnostní hlavičky nastaveny globálně (HSTS, CSP `default-src 'self'`, X-Frame-Options DENY, nosniff, atd.).
- **Management:** 8085, root path `/q` (health, metriky, docs).
- Swagger UI: `/api/docs`.
- Docs-as-Service: `/q/openbank/docs` (ADR-0019).

## Health probes

SmallRye Health (`quarkus-smallrye-health`) na management portu:
- `/q/health/live` — liveness.
- `/q/health/ready` — readiness (zahrnuje reaktivní datasource).

## Pozorovatelnost

- **Metriky:** Micrometer → Prometheus (`/q/metrics`).
- **Trasování:** OpenTelemetry OTLP → `:4317` (resource atribut `service.name = openbank-sepa-instant`).
- **Logy:** JSON konzole (`quarkus.log.console.json = true`) mimo dev; plain text v `%dev`.

## SLO (money-path, indikativní)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Indikátor | Cíl |
|---|---|
| Latence submit→rozhodnutí (vč. prověrky) | < 10 s (execution-timeout = 10 s) |
| Dostupnost | T0 always-on; v souladu s kontinuitou money-path |
| RTO / RPO | 15 min / 5 min (platformová výchozí, viz ADR-0057/DORA) |

## Konfigurační páky

| Vlastnost | Výchozí | Význam |
|---|---|---|
| `openbank.sct-inst.execution-timeout-seconds` | 10 | deadline watchdogu nastavený při přechodu do PROCESSING |
| `openbank.sct-inst.recall-window-days` | 10 | okno pro recall |
| `openbank.rate-limit.max-concurrent-requests` | 500 | strop souběhu |
| `openbank.resilience.circuit-breaker.*` | vol 20 / ratio 0.3 / succ 10 / 5 s | breaker prověrkového hopu |
| `openbank.resilience.retry.*` | 2 / 100 ms / 50 ms jitter | retry |
| `openbank.resilience.timeout.value-ms` | 10000 | timeout volání |
| `AUTHZ_ENFORCE` | false | OPA advisory vs enforce (ADR-0034) |
| `SANCTIONS_SERVICE_URL` | `http://localhost:8123` | REST klient sankcí |
| `AML_SERVICE_URL` | `http://localhost:8117` | REST klient aml |

Tajemství (`POSTGRES_PASSWORD`, `OIDC_CLIENT_SECRET`) přicházejí z prostředí; výchozí hodnoty `CHANGE_ME_LOCAL_DEV_ONLY` jsou pouze dev placeholdery.

## Runbooky

### Platby uvízlé v PENDING
Nárůst `PENDING` znamená, že sankční brána platby drží — buď skutečné REVIEW výstupy, nebo pravděpodobněji **sanctions-service je nedostupná** (fail-closed, ADR-0032 §C). Zkontroluj health sanctions-service a stav circuit-breakeru. Každá podržená platba má otevřený AML případ (`AML_HOLD` nebo `SCREENING_UNAVAILABLE`); řeš přes aml-service / compliance ops. Platby jsou uloženy, nikdy ztraceny.

Řádek `PENDING` s nastaveným `scheme_dispatched_at` už mohl odejít. Znovu ho neodesílej. Timeout, reset spojení nebo čekající pacs.002 (`RCVD`/`ACSP`) nárok ponechá (`SCHEME_UNAVAILABLE` nebo `SCHEME_PENDING`). Jen selhání, které prokáže, že nic neodešlo — odmítnuté spojení, neznámý hostitel, otevřený circuit breaker nebo lokální chyba sestavení — nárok uvolní, a opakování stejného idempotency klíče smí odeslat stejné payment id, dokud nevypršel instantní limit. Sankční hold nárok nemá a při opakování se neodesílá.

### Zpoždění publikace událostí
Ve zdrojovém kandidátu #12181 se platba a řádek události commitují společně; `SctInstOutboxDispatcher` opakuje doručení do `openbank.sepa.instant.events`. Před použitím postupu pro outbox nejdřív ověř nasazenou revizi a migraci Flyway V5: samotná větev není důkaz nasazení. Zkontroluj backlog `PENDING`/`FAILED` v `sct_inst_outbox`, stav relaye a dostupnost brokeru. Řádek `DEAD` je terminální a vyžaduje rozhodnutí vlastníka podle [runbooku obnovy outboxu](../../../../docs/runbooks/sepa-instant-outbox-recovery.md); nulový zpracovatelný backlog nedokazuje doručení. Opakování je at-least-once: potvrzení brokerem před `markSent` může zdvojit Kafka zprávu se stejným `ce-id`. Před zapnutím relaye nejdřív nasaď a ověř deduplikaci `ce-id` v auditním konzumentovi; samotná změna zdroje nedokazuje pořadí nasazení ani neopravuje historické mezery.

### Flyway checksum mismatch při startu
Způsobeno přepsanou aplikovanou migrací. Dočasná oprava: nastav `QUARKUS_FLYWAY_REPAIR_AT_START=true` v GitOps env, pak odeber, jakmile se DB ustálí. Nikdy nepřepisuj aplikovanou migraci.

### Timeout provedení
Platby v `PROCESSING` po `execution_timeout_at` jsou vyzvednuty `findTimedOut` (parciální index) a přepnuty na `TIMEOUT` s událostí `SctInstPaymentTimeout`.

## Produkční mTLS volání AML služby

Produkční REST klient AML používá pojmenovanou konfiguraci TLS `aml-authority` a listener AML služby na portu 8443, který vyžaduje klientský certifikát. Nasazení dodává klientský certifikát a svazek důvěryhodné privátní CA; vyžaduje se TLS 1.3. Pokud volání AML po nasazení selhává, zkontrolujte společně klientský certifikát a CA, produkční URL REST klienta a síťovou politiku k listeneru. Lokální vývoj a testy nadále používají HTTP fixture; úspěšný lokální HTTP test sám neprokazuje navázání TLS v nasazení.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Volání vypořádání do transaction-service

Vypořádání se vyžaduje přes sdílenou fasádu `TransactionClient` z generovaného modulu `openbank-client-transaction` (ADR-0319), která je nově jediným místem interpretujícím HTTP odpověď transaction-service. Stav 2xx se prokazuje ze stavového řádku dříve, než se čte tělo; přijme se jen HTTP 201 s čitelným tělem odpovídajícím požadavku (typ, zdrojový účet, částka, měna, platební schéma, typ instrukce), přičemž `COMPLETED` znamená vypořádáno a `PENDING`/`PROCESSING` fasáda vyhodí jako nejisté a platba se zopakuje. Vše ostatní - 409, 400/422, jiné kódy 2xx, nečitelné nebo neodpovídající tělo i jakékoli 3xx/401/403/404/5xx nebo selhání spojení - končí jako `SettlementUnavailableException`, takže se platba zopakuje se stejným idempotentním klíčem (`sct-inst-settlement-<paymentId>`) a opakování přehraje stejné zaúčtování místo vytvoření druhého. Konfigurace se nezměnila.

## Typ platby v pacs.008 (#13663)

Tato větev sestavuje zprávy SCT Inst s `PmtTpInf/SvcLvl/Cd=SEPA` a
`PmtTpInf/LclInstrm/Cd=INST`. Sdílený builder vkládá blok za `PmtId`; stávající kontrola proti
XML schématu ověří výslednou zprávu před voláním brány.
Mění se odchozí zpráva schématu, nikoli platební API, účetní klíče či pravidla opakování.
Použijte běžný revidovaný release a znovu sestavte konzumenty sdílené knihovny; zdrojový kód
a lokální testy simulátoru nedokládají přijetí zprávy nasazenou externí bránou schématu.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.

## Platební limity před odesláním

`SCT_INST_PAYMENT_LIMITS_ENABLED` je ve výchozím stavu vypnutý. Nejdřív povolte předávání do schématu. Před zapnutím
ověřte dostupnost account-service, vlastní identitu této služby a schválené limity v EUR. Bez odpovědi
se platba neodešle a založí se případ `LIMIT_UNAVAILABLE`. Časový limit okamžité platby běží od vytvoření platby
včetně screeningu: odpověď limitu, která přijde později, platbu ukončí jako `TIMEOUT` a částku uvolní. Výslovné
zamítnutí platbu ukončí. Opakování pod původním ID je možné jen po důkazu,
že požadavek neodešel. Při nejistém výsledku zůstává částka rezervovaná. Po přijetí platby se rezervace
potvrdí i při zpoždění zaúčtování. Částka se uvolní pouze po prokázaném odmítnutí.

Při návratu zastavte nové platby, porovnejte rezervace se záznamy schématu a pak přepínač vypněte.
Neúspěšná potvrzení a uvolnění řešte přes původní službu se stejným ID platby.

## Nezávislá kontrola čekající žádosti

**Rozsah kontroly.** `sctInstPayment.recall`.

Přiřaďte žádost o vrácení k původní okamžité platbě. Připsání vrácených peněz ověřte zvlášť.

Na adrese `/api/v1/sepa-instant/approvals/{id}/review` použijte UUID žádosti z této služby.
Schvalovatel potřebuje jednu z rolí `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`, interaktivní přihlášení
zaměstnance, silné ověření a ověřenou totožnost. Od zadavatele se musí
lišit účet i fyzická osoba. Služba pro GET ověřuje `sctInstPayment.approval.read`
a pro PATCH `sctInstPayment.approval.decide`. Samotná role k vyřízení nestačí.

1. Pomocí GET načtěte jednu žádost ve stavu `PENDING`. Zkontrolujte cíl
   a celé zadání v `approval.summary`. Při chybějících, zkrácených nebo
   skrytých údajích kontrolu zastavte.
2. V administraci připraví hlas nástroj `admin.approvals.sepaInstantDisposition`. Relace musí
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
