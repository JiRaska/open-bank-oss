# Provoz

## Build & běh

```bash
# Build (fast-jar — nikdy uber-jar)
./gradlew :openbank-swift-service:quarkusBuild

# Dev režim (live reload; OIDC vypnuto v %dev)
./gradlew :openbank-swift-service:quarkusDev

# Lokální brána před PR
./gradlew detekt ktlintCheck koverVerify build
```

Docker image: skládá `.github/workflows/Dockerfile.deploy` z fast-jaru sestaveného na hostu do `openbank-golden-runtime` (Temurin 25 jlink + CDS na distroless/cc, non-root uživatel `openbank` uid 100 / gid 101, fast-jar layout `quarkus-app/`, `-XX:+UseZGC`, `EXPOSE 8122`; ADR-0410). Obecný build helper: `openbank-infra/scripts/build-push-service.sh swift-service` (host-side `quarkusBuild`, ne Gradle v Dockeru).

## Endpointy / porty

| Cesta | Port | Účel |
|---|---|---|
| `/api/v1/swift/...` | 8122 | business REST API |
| `/api/docs` | 8122 | Swagger UI (`always-include: true`) |
| `/api/v1/info` | 8122 | ServiceInfoResource (build metadata) |
| `/q/openapi` | 8085 | OpenAPI dokument |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (tato dokumentace) |
| `/q/health` | 8085 | SmallRye Health (liveness + readiness) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management rozhraní běží na samostatném portu (`quarkus.management.port: 8085`, root-path `/q`).

## Konfigurace

| Env proměnná | Výchozí | Účel |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB heslo — **MUSÍ být přepsáno v prod (Vault)** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — **MUSÍ být přepsáno v prod** |
| Kafka bootstrap | `localhost:29092` | `quarkus.smallrye-reactive-messaging.kafka.bootstrap-servers` |
| Redis hosts | `redis://localhost:6379` | podpora cache/idempotence |
| `OPA_URL` | `http://localhost:8181` | OPA sidecar base URL (ADR-0034) |
| `OPA_PATH` | `/v1/data/openbank/rest/allow` | OPA query path |
| `OPA_TIMEOUT_MS` | `500` | timeout OPA rozhodnutí |
| `AUTHZ_ENFORCE` | `false` | OPA **výchozí advisory**; přepni na enforce |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata v `/api/v1/info` |

Bezpečnostní hlavičky jsou nastaveny na HTTP vrstvě (CSP `default-src 'self'`, HSTS, `X-Frame-Options: DENY`, nosniff atd.). CORS povoluje `http://localhost:3000` s `Idempotency-Key` mezi povolenými hlavičkami.

## Resilience (z konfigurace)

- **Rate limit:** zapnuto, `max-concurrent-requests: 200`.
- **Circuit breaker:** request-volume-threshold 10, failure-ratio 0.4, success-threshold 3, delay 15s.
- **Retry:** max 2, delay 1s, jitter 0.5s. **Timeout:** 60s.
- **Outbox dispatch** má vlastní SmallRye Fault Tolerance anotace (viz [02 — Architektura](./02-architecture.md)).

## Health checks

- **Liveness:** `/q/health/live` (port 8085) — běh JVM + ArC.
- **Readiness:** `/q/health/ready` (port 8085) — dosažitelnost datasource (a nakonfigurované messaging/redis).

Graceful shutdown: `quarkus.shutdown.timeout: 30s`.

## Serverless tier (ADR-0057)

`openbank-swift-service` je **money-path** HTTP služba ([ADR 0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md)). Vysokohodnotové wire instrukce jsou citlivé na dostupnost, takže vhodný tier je **T0 — Always-on** (`minReplicas ≥ 1`, nikdy neškáluje na nulu); přesun na nižší tier by vyžadoval ADR-0030 threat model + 2 schválení a musel by být odůvodněn měřeným chováním v nečinnosti. Tier je odvozen z měřeného provozu, ne přiřazen ručně.

## SLO (cíle)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Měření |
|---|---|---|
| Dostupnost | 99,9 % | `up{service="swift-service"}` |
| Latence p95 GET | < 100 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latence p95 POST (submit) | < 300 ms | zahrnuje validaci + DB zápis |
| Outbox lag | < 5 s (dispatcher pollu je každých 5s) | stáří pending na `swift_outbox` |
| Chybovost | < 0,1 % 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooky

### Nevyřešené výsledky interního zaúčtování

`openbank_payment_unsettled_total{rail="SWIFT",outcome="..."}` počítá neúspěšné pokusy vůči transaction-service. Povolené hodnoty jsou `mismatch`, `failed-replay`, `conflict`, `unexpected-status` a `transport-error`; všech pět řad se registruje s nulou před prvním pokusem. Opakované pokusy se počítají samostatně, nejde tedy o počet unikátních zpráv. Zrušení coroutine ani úspěšná odpovídající reakce čítač nezvyšují. `failed-replay` označuje dekódovanou odpověď FAILED, nikoli důkaz, že tento požadavek byl replay.

Zaúčtování vyžaduje HTTP 201, transakci COMPLETED s identifikátorem a shodu s odeslanými údaji. Ostatní výsledky neprokazují dokončení zaúčtování; nezávislý ACK/odmítnutí může změnit obchodní stav. Při šetření zachovejte klíč `swift-settlement-<messageId>`: 409 ani nejistá odpověď nedokazují dokončené zaúčtování. Před nápravnou akcí ověřte výsledek schváleným reconciliation nástrojem; neměňte klíč ani nepoužívejte nový booking POST jako vyhledávání. transaction-service stále nemá veřejné vyhledání podle idempotentního klíče; runbook čte jeho databázi. Alarm nezaúčtované zprávy popisuje sekce níže.

### Outbox lag / události neproudí

1. Počet pending: `SELECT count(*) FROM swift_outbox WHERE status='PENDING'`.
2. Prozkoumej selhání: `SELECT event_id, attempt_count, last_error FROM swift_outbox WHERE status='FAILED'`.
3. Zkontroluj logy dispatcheru pro `SwiftOutboxDispatcher` (otevřený circuit breaker?) a dosažitelnost Kafka brokeru.
4. Dispatcher běží každých 5s s `concurrentExecution = SKIP`; zaseknutý publish vyhodí breaker (otevře po 10 voláních při poměru selhání 0.5, delay 5s).

### Flyway checksum mismatch při startu

Symptom: `FlywayValidateException`. Příčina: aplikovaná migrace byla upravena. Fix: nastav `QUARKUS_FLYWAY_REPAIR_AT_START=true`, restartuj, pak flag odstraň, jakmile se DB usadí. Nikdy nepřepisuj aplikované migrace.

### Chybějící `swift_outbox_seq`

Symptom: outbox INSERT selže s `relation "swift_outbox_seq" does not exist`. Příčina: `V3` neaplikováno. Fix: zajisti spuštění migrace V3; pokryto CI gate `hibernate-sequence-guard`.

### Konflikt idempotency key

Opakovaný submit se stejným `idempotencyKey` vrátí stávající zprávu. `409` značí duplicitní klíč s konfliktním payloadem — neopakuj; oprav klienta nebo použij nový klíč.

### MT103 zadržená po možném odeslání do schématu

Před předáním MT103 schématu služba zapíše `scheme_dispatched_at`. Zpráva ve stavu `VALIDATED` s tímto sloupcem už mohla být odeslána. Služba ji sama neodešle, neodmítne ani nezaúčtuje a `ack` i `reject` odpovídají 409. Po 15 minutách se spustí `SwiftMessageDispatchHeld`. `GET /api/v1/swift/{id}` vrací `schemeDispatchedAt`.

Pro tento stav zatím není žádná akce v API. Končí jen ruční změnou v databázi a ta vyžaduje **důkaz od schématu a dva lidi**: tiket s id zprávy, písemnou odpovědí nebo výpisem schématu, schvalovatelem a tím, kdo změnu provede.

```sql
-- swift-service-db, read-only.
SELECT id, transaction_reference, currency, amount_minor_units, value_date, created_at, scheme_dispatched_at,
       booking_redrive_stopped_at, booking_redrive_stop_reason, booking_proven_at
FROM swift_messages
WHERE message_type = 'MT103' AND status = 'VALIDATED' AND scheme_dispatched_at IS NOT NULL
ORDER BY scheme_dispatched_at;
```

**1. Zeptej se schématu.** Hledej v jeho výpisu podle reference, částky a data, nebo se zeptej jeho obsluhy. „Zatím není ve výpisu“ nic nedokazuje. Že zpráva nedorazila, dokáže jen výpis za celou dobu po `scheme_dispatched_at` nebo písemná odpověď. Nikdy neposílej znovu, abys to zjistil.

**2. Zapiš odpověď.** Pro příkaz (a) musí být `booking_redrive_stopped_at` NULL; je-li vyplněné, použij místo něj transakci uvedenou níže. Spusť právě jeden z těchto dvou příkazů jako vlastník aplikace a čekej `UPDATE 1`. Při `UPDATE 0` přestaň a řádek přečti znovu. (a) platí, když schéma zprávu přijalo; (b), když ji odmítlo nebo prokazatelně nemá.

**Před (a) ověř, že zákazníkovi ještě nebylo nic strženo.** Najdi `swift-settlement-<messageId>` v transaction-service (dotaz v [runbooku 0032](https://github.com/JiRaska/open-bank-oss/blob/main/docs/runbooks/0032-payment-rail-unsettled-booking.md#swift-outbound-booking), krok 1) a na účtu příkazce hledej od `scheme_dispatched_at` dál odepsání s touto částkou, měnou nebo referencí pod jakýmkoli jiným klíčem, včetně ručních zápisů v účetní knize. Oba výsledky zapiš do tiketu. Existuje-li odepsání pod jiným klíčem, nespouštěj (a) a nemaž zarážku: vyřeš to s finančním oddělením. Důvod zarážky nedokazuje, že nikdo nezaúčtoval ručně.

```sql
-- (a) The scheme ACCEPTED it.
UPDATE swift_messages
SET status = 'SENT', booking_first_due_at = scheme_dispatched_at, booking_clock_covered = TRUE,
    updated_at = now(), version = version + 1
WHERE id = '<messageId>' AND message_type = 'MT103' AND status = 'VALIDATED'
  AND scheme_dispatched_at < now() - interval '15 minutes';

-- (b) The scheme REJECTED it, or PROVABLY has no such message.
UPDATE swift_messages
SET scheme_dispatched_at = NULL, debtor_standing_next_at = now()
WHERE id = '<messageId>' AND message_type = 'MT103' AND status = 'VALIDATED'
  AND scheme_dispatched_at < now() - interval '15 minutes';
```

**3. Dokonči ji.**

- Po (a) zprávu během několika minut zaúčtuje opakování zaúčtování, pod obvyklým klíčem a bez volání schématu. Ověř stav `COMPLETED` a vyplněné `booking_proven_at`. Jinak pokračuj podle [runbooku 0032](https://github.com/JiRaska/open-bank-oss/blob/main/docs/runbooks/0032-payment-rail-unsettled-booking.md#swift-outbound-booking). Ruční změna nepublikuje událost `SENT`; `COMPLETED` se publikuje jako obvykle.
- Po (b), pokud je zapnuté odesílání do schématu i opakování kontroly účtu, zprávu do minuty převezme plánovač, a protože je starší než 15 minut, odmítne ji neodeslanou s důvodem `TECHNICAL_ERROR` a publikuje událost. Ověř stav `REJECTED`. Je-li jedno z nich vypnuté (`SWIFT_SCHEME_SUBMISSION_ENABLED`, `SWIFT_DEBTOR_STANDING_RETRY_ENABLED`), plánovač neběží: zavolej místo toho `POST /api/v1/swift/{id}/reject` s neutrálním důvodem. Zákazník pak může platbu zadat znovu jako novou.

**Je-li `booking_redrive_stopped_at` vyplněné,** zaúčtování se po (a) nespustí. S důvodem `operator-ack` nebo `operator-reject` patří zarážka u zprávy `VALIDATED` k rozhodnutí operátora, které bylo odmítnuto. Samotné tyto dva důvody neznamenají, že je bezpečné zarážku smazat: někdo mohl později zaúčtovat ručně a krok S1 runbooku 0032 pak nic nezmění ani nezaznamená tiket. Zarážku smaž jen tehdy, když je důvod jeden z těchto dvou, `booking_proven_at` je NULL a kontrola odepsání výše nenašla nic pod jiným klíčem. Ve všech ostatních případech ji nech a postupuj podle [runbooku 0032](https://github.com/JiRaska/open-bank-oss/blob/main/docs/runbooks/0032-payment-rail-unsettled-booking.md#swift-outbound-booking). Je to jediná výjimka z jeho pravidla zastavenou zprávu znovu nespouštět. Obě změny proveď v jedné transakci, pod jedním schválením:

```sql
-- Expect UPDATE 1 from BOTH statements. Otherwise run ROLLBACK instead of COMMIT.
BEGIN;

UPDATE swift_messages
SET booking_redrive_stopped_at = NULL, booking_redrive_stop_reason = NULL
WHERE id = '<messageId>' AND booking_redrive_stop_reason IN ('operator-ack', 'operator-reject')
  AND booking_proven_at IS NULL AND booking_waived_at IS NULL;

UPDATE swift_messages
SET status = 'SENT', booking_first_due_at = scheme_dispatched_at, booking_clock_covered = TRUE,
    updated_at = now(), version = version + 1
WHERE id = '<messageId>' AND message_type = 'MT103' AND status = 'VALIDATED'
  AND scheme_dispatched_at < now() - interval '15 minutes';

COMMIT; -- ROLLBACK; unless both returned UPDATE 1
```

**Zadrženou zprávu nelze odeslat znovu.** Plánovač nikdy neodešle zprávu starší než 15 minut. Vždy nastav oba sloupce jako v (b): s `debtor_standing_next_at` NULL by zprávu nic nepřevzalo.

Selhání, které prokáže, že nic neodešlo, například odmítnuté spojení nebo otevřený circuit breaker, není zadržení. Claim se vymaže a další kontrola se naplánuje jedním zápisem, takže se zpráva zkontroluje a odešle znovu v rámci omezeného opakování níže. Zůstane-li schéma nedostupné, zpráva se odmítne s `TECHNICAL_ERROR`. Každé jiné selhání, například timeout, claim ponechá.

## Testy & pokrytí

- Testy: `SwiftServiceTest`, `SwiftMessageTest` (Quarkus JUnit5, AssertJ, MockK).
- Pokrytí: Kover line floor **40 %** (money-path baseline, ratchet-only, dle `rules.yaml`); zvyšuj s přibývajícími testy směrem k cíli 70 % pro money-path.

## Deploy / release

- **Release osa:** release-please vlastní `version.txt` (aktuálně `0.2.0`); nikdy needituj ručně. Changelog řídí Conventional Commits.
- **API osa:** `openapi.yaml: info.version` (1.0.0) bumpováno nezávisle z OpenAPI diffu.
- CI je path-scoped (buildí se jen změněné služby). CD přes ArgoCD při bumpu image tagu.
- **Money-path:** každý PR vyžaduje 2 schválení + udržovaný [threat model](../../../../docs/threat-models/openbank-swift-service.md).

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Hodiny odchozího zaúčtování (#13623)

Nullable interní `targetAccountId` v generované odpovědi musí odpovídat odeslanému null.
Jinak shodná dokončená odpověď s interním cílovým účtem zůstává nevyřízeným výsledkem
`mismatch`, nikoli důkazem tohoto externího SWIFT zaúčtování. Vynechaný nebo explicitně null
cílový účet je při shodě ostatních údajů nadále přijat (#13217).

Přijetí MT103 uloží první čas splatnosti zaúčtování atomicky se SENT a existující stavovou
událostí před voláním transaction-service. Chybějící účet povinnost neuzavírá. Pouze striktně
ověřená odpověď 201 COMPLETED s identitou transakce dovolí atomicky uložit lokální důkaz,
COMPLETED a stavovou událost. Souběžný ACK/odmítnutí nebo změna revize blokuje zastaralé
dokončení; stav callbacku se nepřepisuje. Chybějící lokální důkaz neznamená, že poskytovatel
nezaúčtoval. Rekonciliace používá původní klíč `swift-settlement-<messageId>`; nový retry ani klíč
nevzniká.

`openbank_payment_booking_tracked_pending_oldest_age_seconds{rail="SWIFT"}` je dolní mez stáří
nejstarší sledované povinnosti bez lokálního důkazu. Zůstává číselná i při nenulové
`openbank_payment_booking_unknown_coverage{rail="SWIFT"}` pro nepokryté historické řádky MT103.
Dotaz nefiltruje obchodní stav: ACKNOWLEDGED/REJECTED není důkaz zaúčtování. Před prvním
úspěšným dotazem je hodnota NaN, známá prázdná sledovaná množina má nulu nezávisle na neznámém
pokrytí. Chyba dotazu zachová čas v cache, stáří dále roste a nezaznamená se úspěch workflow.
Nullable sloupce nedoplňují smyšlené historické časy. Alarmuje na ně `SwiftBookingUnsettled` (30 min, níže); re-drive níže opakuje jen sledované závazky;
nepřibývá veřejné API ani automatické historické opravy.

### Alarm nezaúčtované zprávy (#13623)

`SwiftBookingUnsettled` alarmuje, když jsou nejstarší otevřené hodiny zaúčtování MT103 starší než 30 minut (`openbank-infra/gitops/components/payments/prometheus-rules-unsettled.yaml`, testy v `openbank-infra/tests/promtool/payment_unsettled_alerts_test.yaml`). swift-service volá transaction-service jednou za přijatou zprávu; cokoli neprokázaného pak znovu zkouší re-drive níže, a pokud ani ten zaúčtování neprokáže, k operátorovi se dostane signál stáří. Platí to i pro zprávu bez id účtu příkazce nebo s nečitelným datem valuty, kterou čítač výsledků nevidí. Náprava (dotaz do transaction-service podle klíče, pak reconcile nebo reverse) je v sekci SWIFT v `docs/runbooks/0032-payment-rail-unsettled-booking.md`. `ack`/`reject` hodiny nezavírají a nesmí se jimi alarm umlčet.

### Re-drive zaúčtování (#13686)

`SwiftSettlementRedriveScheduler` běží každých 60 s a znovu zkouší zaúčtovat každou MT103 ve stavu `SENT` s otevřenými hodinami zaúčtování (`booking_first_due_at` nastaveno, `booking_proven_at` null), starší než `openbank.swift.settlement-redrive.min-age` (2 min). Volá transaction-service znovu pod stejným klíčem `swift-settlement-<messageId>` s požadavkem sestaveným z uložené zprávy, takže datum valuty je datum z pole 32A, nikdy dnešní. Nikdy znovu neodesílá do schématu. Souběžné běhy nemohou volat oba: každou zprávu si jedním podmíněným UPDATE zabere token s 2min leasem a každý další zápis je podmíněný tímto tokenem. Neprokázaný pokus se počítá v `booking_redrive_attempts` a další čeká `min(2 min * 2^(n-1), 1 h)`; po 10 pokusech se zpráva označí `booking_redrive_exhausted_at`, zvýší se `openbank_payment_unsettled_total{rail="SWIFT",outcome="redrive-exhausted"}` a otevřené hodiny dál drží `SwiftBookingUnsettled` v alarmu. Zastavený sweep zachytí `WorkflowLivenessStale` (`swift-settlement-redrive`). Vypínač: `SWIFT_SETTLEMENT_REDRIVE_ENABLED` (výchozí `true`). Zprávu, kterou operátor už potvrdil nebo odmítl, re-drive nebere (není `SENT`); řeší ji runbook. Uložená odpověď `FAILED` nebo neshodná se vrací při každém pokusu stejně, re-drive se na ní vyčerpá a nápravou je opět runbook. Alarm (30 min) může vzniknout, když re-drive ještě běží (10 pokusů trvá asi 6 h), proto každá ruční náprava začíná zastavením podle runbooku ve čtyřech očích (`booking_redrive_stopped_at`, odmítnuto, dokud re-drive drží živý claim); zastavenou zprávu sweep nikdy nezabere. `ack`/`reject` re-drive také zastaví, při živém claimu vrátí 409 a hodiny zaúčtování nechají otevřené. Nečitelné uložené datum valuty se počítá jako `outcome="bad-data"` a vyčerpá se hned; chyba databáze u jedné zprávy se počítá jako `outcome="redrive-error"` a sweep pokračuje. Zastavení nezruší volání, které už běží: re-drive zaseknutý po vypršení leasu může po zastavení ještě zaúčtovat; důkaz se zapíše a počítá se `outcome="late-completion"`. Každé ruční zaúčtování proto musí použít stejný klíč `swift-settlement-<messageId>`, až po dotazu do transaction-service na tento klíč. Zprávu, u níž žádné zaúčtování nedluží (např. odmítnutou po ACSC), uzavře čtyřoký waive z runbooku (`booking_waived_at`, důvod, schvalovatel); zmizí z gauge stáří, z alarmu i ze sweepu. Služba tyto sloupce nikdy nezapisuje.

Ověřené pozdní zaúčtování po rozhodnutí ACK/REJECT uloží důkaz transakce bez přepsání rozhodnutí a bez události COMPLETED. Výsledek `late-completion` vyžaduje porovnání existující transakce se stejným klíčem. Výjimka vyžaduje úplný čas, neprázdný důvod a schvalovatele, nikoli částečné NULL údaje.

## Typ platby v pacs.008 (#13663)

Adaptér krycí platby SWIFT výslovně ponechává volitelný blok typu platby sdíleného builderu
nepřítomný. Přeshraniční krycí platba nesmí deklarovat úroveň služby EPC SEPA jen proto, že
používá stejný XML builder. Zpráva bez bloku se nemění; tato úprava kompatibility knihovny
nemění účetní vypořádání, callbacky ani pravidla opětovného zpracování.

## Vlastní převody banky uvolněné treasury

Událost treasury `treasury.payment.released.v1` (kanál `treasury-payments-in`) se stane jedním
vlastním převodem banky na platbu, odeslaným jako pacs.009 po trase, kterou uvolnění určuje; stav se
publikuje na `openbank.swift.institution-transfers`. Uvolnění s datem valuty starším než
`institution-transfer.value-date-past-tolerance-days` je odmítnuto (DT01). Převod se nikdy neposílá
naslepo znovu a známý převod se nikdy neodmítne: nejasné odeslání se řeší dotazem na schéma podle
UETR. Sweeper (`institution-transfer.resolution.*`: `every`, `initial-delay`, `min-age`,
`batch-size`) se ptá na neznámá odeslání a SENT převody starší než `min-age`. Záznam, který konzument
nezpracuje, jde do dead-letter podle konfigurace kanálu.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.

## Kontrola účtu plátce před odesláním MT103 (#15724)

Těsně před odesláním MT103 do schématu se služba zeptá account-service
(`GET /api/v1/accounts/{accountId}`, mTLS na 8443, vlastní strojová identita), zda lze účet plátce
zatížit.

| Odpověď | Výsledek |
|---|---|
| ACTIVE a `standing.mayDebit = true` | Zpráva se zabere a odešle. |
| `standing.mayDebit = false`, jiný stav než ACTIVE nebo neznámý účet (404 s kódem `ACCOUNT_NOT_FOUND`) | `REJECTED`, důvod `PAYMENT_NOT_EXECUTED`. Neodesláno, nezaúčtováno. |
| Žádná použitelná odpověď: nedostupná služba, jakékoli jiné 404, neúplná odpověď, neaktuální data o omezeních | Zůstává `VALIDATED`, neodeslaná, a kontrola se opakuje. |

`SwiftDebtorStandingRetryScheduler` opakuje kontrolu po 1, 2 a 4 minutách
(`openbank.swift.debtor-standing-retry.*`), včetně sankčního screeningu. Po poslední, asi po 7
minutách, je zpráva `REJECTED` s důvodem `TECHNICAL_ERROR` a zákazník může platbu zadat znovu.
Stejně, už bez další kontroly, skončí zpráva starší než 15 minut, například když plánovač stál.
`PAYMENT_NOT_EXECUTED` nikdy neříká, proč účet nelze zatížit. Výsledky počítá metrika `openbank_swift_debtor_standing_total{outcome}`. Alarmy: `SwiftDebtorStandingUnavailable`
a `SwiftDebtorStandingExhausted`. První se spustí při druhé chybějící odpovědi, asi 3 minuty po první, tedy
dřív než dojde k odmítnutí.

**Pořadí nasazení:** politika account-service, která dává `service-account-openbank-swift` akci
`account.read`, musí běžet dřív než tato verze swift-service. Bez ní je každé čtení účtu zamítnuto a každá
MT103 skončí asi po 7 minutách jako `REJECTED` s důvodem `TECHNICAL_ERROR`. Při návratu nechte oprávnění
v platnosti, dokud neskončí poslední pod této verze.

**Před návratem na verzi starší než #20387:** zastavte odesílání MT103 do schématu a počkejte, až s tím poběží
všechny pody. Outbox běží dál. Pak nasaďte starší verzi a odesílání nechte zastavené, dokud běží. Jinak nasaďte
opravenou novější verzi. Návrat, který odebírá jen oznámení zákazníkovi, tohle nepotřebuje; postupujte podle
části o oznámení. Návrat před obě změny potřebuje obojí: nejdřív kroky pro oznámení, potom tyto.

Tuto verzi nasaď až ve chvíli, kdy běží account-service s #20383 a je ověřeno, že pro běžný účet vrací
`mayDebit=true`. Do té doby ji nenasazuj.

Pořadí se sanctions-service: nejdřív verze swift-service, která čte `truncated`, potom verze
sanctions-service, která ho posílá.

MT103 se ukládá rovnou s časem prvního opakování (`debtor_standing_next_at`, za 5 minut), takže zprávu,
jejíž zpracování se přerušilo, třeba restartem, převezme stejný plánovač. Zpráva `VALIDATED` s NULL
čeká z jiného důvodu, nebo je starší než tato kontrola, a plánovač ji nikdy nevezme. Zpráva s vyplněným `scheme_dispatched_at` se
nekontroluje, neopakuje ani neodmítá. Vlastní převody banky (pacs.009) nezatěžují účet zákazníka a
nekontrolují se.

MT103 bez `orderingCustomerAccountId` je odmítnuta se stavem 400.

## Oznámení zákazníkovi po odmítnutí (#15724)

Platba podaná přes customer-edge nese id strany zákazníka. Když je odmítnuta kvůli kontrole účtu, kvůli
tomu, že kontrola nedostala odpověď, nebo schématem, zapíše se odmítnutí i žádost o oznámení v jedné
transakci. Outbox pošle žádost do `openbank.notification.requests` (šablona `TRANSACTION_FAILED`, jeden
neutrální text). O tom, která odmítnutí se oznamují, rozhoduje `CustomerRejection`. Odmítnutí ze
screeningu a rozhodnutí operátora se neoznamují.

- Jedno oznámení na platbu: žádost vytvoří jen zápis, který zprávu odmítl, a notification-service zahodí
  opakovaný `deduplicationKey` (id zprávy).
- Bez id strany se nic neoznamuje: zprávu podal personál nebo jiná služba, nebo je uložená bez něj.
- Odmítnutí nezávisí na Kafce. Když chybí oprávnění k topicu, řádek se zkouší znovu, pak skončí `DEAD`
  a spustí se `SwiftOutboxDeadLettered`. Opravte oprávnění a zařaďte řádek znovu.

`openbank.swift.customer-notice.enabled` (`SWIFT_CUSTOMER_NOTICE_ENABLED`) je **ve výchozím stavu vypnutý**
a dokud je vypnutý, žádný řádek s oznámením nevznikne. Nasazujte v tomto pořadí:

1. Nasaďte oprávnění v Kafce.
2. Nasaďte verzi s vypnutým přepínačem a počkejte, až ji poběží všechny pody.
3. Přepínač zapněte samostatným nasazením stejné verze.

Platba odmítnutá při vypnutém přepínači oznámení nedostane, ani po jeho zapnutí. Vypnutí zastaví jen nová
oznámení; už zapsané řádky se dál posílají do správného topicu.

**Před návratem na verzi bez oznámení:** přepínač vypněte, nechte nasazení doběhnout a ověřte, že nezbývá
neodeslané oznámení:

```sql
SELECT status, count(*) FROM swift_outbox
WHERE event_type = 'swift.customer-notice.requested' AND status IN ('PENDING', 'FAILED', 'DISPATCHING')
GROUP BY status;
```

Vracejte se až při nule řádků. Pokud neubývají, třeba kvůli chybějícímu oprávnění, nechte je vyčerpat
pokusy: řádek `DEAD` se už nezpracuje. Tito zákazníci oznámení nedostanou, samotné odmítnutí to neovlivní.
Řádek `DEAD` s oznámením zařaďte znovu, až když všechny pody běží ve verzi s oznámením.
