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

Stav končí akcí **dvou lidí s důkazem od schématu**: jeden zapíše odpověď, jiný ji schválí ([03 — API](./03-api.md)). Ruční změna v databázi níže je jen pro případ, že akce není k dispozici. Vždy veď tiket s id zprávy, písemnou odpovědí nebo výpisem schématu a oběma lidmi.

```sql
-- swift-service-db, read-only.
SELECT id, transaction_reference, currency, amount_minor_units, value_date, created_at, scheme_dispatched_at,
       booking_redrive_stopped_at, booking_redrive_stop_reason, booking_proven_at
FROM swift_messages
WHERE message_type = 'MT103' AND status = 'VALIDATED' AND scheme_dispatched_at IS NOT NULL
ORDER BY scheme_dispatched_at;
```

**1. Zeptej se schématu.** Hledej v jeho výpisu podle reference, částky a data, nebo se zeptej jeho obsluhy. „Zatím není ve výpisu“ nic nedokazuje. Že zpráva nedorazila, dokáže jen výpis za celou dobu po `scheme_dispatched_at` nebo písemná odpověď. Nikdy neposílej znovu, abys to zjistil.

**2. Zapiš odpověď.** `POST /api/v1/swift/{id}/dispatch-resolutions` s `SENT`, `NOT_SENT` nebo `REFUSED` a odkazem na důkaz. Oba účty potřebují claim `person_id` a druhý z nich i druhý faktor. Odpoví-li služba, že osoba, která zprávu vytvořila, není známa, použij ruční změnu níže. Druhá osoba důkaz ověří a schválí přes `PATCH …/{resolutionId}`.

- Před schválením `SENT` nebo `NOT_SENT` ověř, že platbu nikdo nezaúčtoval ani neodeslal ručně, hledej v účetní knize ruční zápis a potvrď `noManualBooking: true`. Odepsání z účtu prohledá služba sama. `ALREADY_DEBITED`: neúčtuj ani neposílej znovu a vyřeš to s finančním oddělením. Spustí se i kvůli nesouvisejícímu odepsání stejné částky. Odpověď transakce vypíše: je-li u každé prokázáno, že jde o jinou platbu, druhá osoba schválí znovu a uvede je v `unrelatedDebits` s důvodem. Odepsání, které nese id zprávy, uvést nelze. `DEBIT_CHECK_UNAVAILABLE`: zkontroluj transaction-service a oprávnění `transaction.search` v její politice a zkus to znovu.
- Po `NOT_SENT` plánovač zprávu do minuty zkontroluje a odešle, nebo ji neodeslanou odmítne, když je datum valuty starší než jeden pracovní den podle kalendáře měny (`openbank.swift.debtor-standing-retry.value-date-past-tolerance-business-days`; u jiných měn než EUR a CZK se vynechávají jen víkendy). Je-li plánovač nebo odesílání do schématu vypnuté, nic ji nepřevezme.
- 409 kvůli zastavenému zaúčtování znamená, že ho někdo řeší ručně. Postupuj podle [runbooku 0032](https://github.com/JiRaska/open-bank-oss/blob/main/docs/runbooks/0032-payment-rail-unsettled-booking.md#swift-outbound-booking).

**2b. Jen bez akce: ruční změna.** Pro příkaz (a) musí být `booking_redrive_stopped_at` NULL; je-li vyplněné, použij místo něj transakci uvedenou níže. Spusť právě jeden z těchto dvou příkazů jako vlastník aplikace a čekej `UPDATE 1`. Při `UPDATE 0` přestaň a řádek přečti znovu. (a) platí, když schéma zprávu přijalo; (b), když ji odmítlo nebo prokazatelně nemá.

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

**Ruční změnou nelze zprávu odeslat znovu.** Bez `release_window_started_at`, které nastavuje jen akce, plánovač nikdy neodešle zprávu starší než 15 minut. Vždy nastav oba sloupce jako v (b): s `debtor_standing_next_at` NULL by zprávu nic nepřevzalo.

Selhání, které prokáže, že nic neodešlo, například odmítnuté spojení nebo otevřený circuit breaker, není zadržení. Claim se vymaže a další kontrola se naplánuje jedním zápisem, takže se zpráva zkontroluje a odešle znovu v rámci omezeného opakování níže. Zůstane-li schéma nedostupné, zpráva se odmítne s `TECHNICAL_ERROR`. Každé jiné selhání, například timeout, claim ponechá. Důkaz platí jen tehdy, když klient schématu nesleduje přesměrování; `follow-redirects` pro něj nezapínej.

Zpráva, jejíž obsah neodpovídá formátu schématu, například bez jména příkazce, se odmítne hned s důvodem `MESSAGE_NOT_VALID`. Nic se neodeslalo a stejný obsah by selhal znovu. Když selže samotná kontrola formátu, zpráva se podle ní neposuzuje: zůstává `VALIDATED` a neodeslaná, začíná znovu se všemi pokusy a závadu této služby hlásí `SwiftMessageCheckFailed`.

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

### MT103 zastavená sankčním screeningem

Zadržení se uloží do `swift_screening_cases` spolu s událostí `PAYMENT_HELD` v outboxu. Případ z ní otevře aml-service (kanál `payment-held-in`, zapíná ho `AML_PAYMENT_HELD_CONSUMER_ENABLED` v jejím manifestu) a oznámí ho na `openbank.aml.events`. Dokud to neudělá, swift-service posílá stejnou událost znovu po 5, 15, 35 a 75 minutách a dál každou hodinu. Klíč případu je stejný, takže případ vznikne vždy jen jeden. O takovém případu rozhodují dva analytici compliance, jeden navrhne a jiný potvrdí, a nikdo z nich nesmí být osoba, která zprávu vytvořila. Když token této osoby neuvedl její id, nelze případ uvolnit, jen rozhodnout `BLOCKED`, nebo zprávu odmítne operátor.

**Před prvním rozhodnutím zkontroluj poskytovatele identit:** každý analytik potřebuje claim `person_id`, dva analytici různé hodnoty a ten, kdo zprávu vytvořil, třetí. Ten, kdo potvrzuje, potřebuje navíc druhý faktor, který token uvádí v `amr` (`otp`, `mfa`, `hwk`, `swk`, `sc`, `fido` nebo `webauthn`). U zadrženého odeslání claimy potřebují dva operátoři: kdo rozhoduje, musí být jiná osoba než navrhovatel i tvůrce zprávy a potřebuje druhý faktor. Bez těchto claimů služba odpoví 409, každé zadržení trvá a jediná cesta ven je odmítnutí. Operátor může zadrženou zprávu sám odmítnout, tím se nikdy neodešle, ale nemůže ji potvrdit (ACK).

Odmítnutí screeningem otevírá svůj případ přímo, pro informaci. Když to nejde, zkouší se znovu po 1, 2 a 4 minutách a dál každých 15 minut, dokud není otevřený (`openbank.swift.screening-case-retry.*`).

Rozhodnutí o případu přichází z `openbank.aml.events` a platí jen s klíčem uloženého zadržení a původem `PAYMENT_HOLD_INTAKE`:

| Rozhodnutí | Zadržená zpráva |
|---|---|
| `CLEARED` | Do minuty projde znovu screeningem, kontrolou účtu a zabráním. Případ vypisuje všechny položky seznamů, které sanctions-service vrátila pro obě jména, a jeho uvolnění platí pro všechny. Seznam, který je pro případ příliš dlouhý nebo není potvrzený jako úplný, uvolnit nelze. Nový nebo změněný nález uvolnění ruší a zprávu znovu zastaví. S datem valuty starším než jeden pracovní den se neodeslaná odmítne. |
| `BLOCKED` | `REJECTED`, důvod `SANCTIONS_HIT`. |
| cokoli jiného | Zůstává zadržená. |

- `SwiftScreeningHoldWaiting`: nejstarší zadržení trvá déle než dvě hodiny. Požádej compliance o rozhodnutí. Je-li rozhodnuto, podívej se na consumer group `swift-service-screening-decisions` a topic `openbank.dlq.swift-service.screening-decisions-in`. Přehrát záznam je bezpečné, platí jen první rozhodnutí.
- `SwiftScreeningHoldNotClearable`: zadržení, které nikdo nemůže uvolnit; důvod je na prvním řádku případu. `CLEARED` tu nic neuvolní: jména se prověří znovu a z toho, co se najde, vznikne nový případ. Když ani ten nejde uvolnit, zprávu odmítni: compliance rozhodne `BLOCKED`, nebo operátor zavolá `POST /api/v1/swift/{id}/reject`.
- `SwiftScreeningCaseNotOpened`: zadržení nebo odmítnutí nemá případ déle než 10 minut. U zadržení zkontroluj v tomto pořadí: zapnutý příjem v aml-service, `openbank.dlq.aml.payment-held-in` a `openbank.dlq.swift-service.screening-decisions-in`. Když případ existuje a ztratilo se jen jeho oznámení, přehraj ten záznam, nebo o případu rozhodněte, i to alarm ukončí. U odmítnutí zkontroluj aml-service. Zadržená zpráva, kterou operátor odmítl, se sem už nepočítá, ale o její případ se žádá dál.
- `SwiftScreeningMetricsAbsent`: stáří se neměří.

Zprávy `VALIDATED` bez uloženého zastavení se nedotkne žádný alarm, plánovač ani rozhodnutí.

**Pořadí nasazení:** topic pro dead letters, oprávnění KafkaUseru a politika transaction-service s `transaction.search` pro `service-account-openbank-swift` musí běžet dřív než tato verze. Stejně tak verze aml-service, která otevírá a oznamuje případy SWIFT, a v ní zapnutý příjem (`AML_PAYMENT_HELD_CONSUMER_ENABLED`). Bez prvních dvou nezačne consumer číst, bez politiky nelze schválit `SENT`. Verze sanctions-service, která posílá `truncated`, se nasazuje až po této verzi a po verzi domestic-payment, která čte `truncated`. Zprávu zadrženou kvůli shodě lze uvolnit, jen když sanctions-service potvrdí její seznam jako úplný. Jinak čeká nebo se odmítne a hlásí ji `SwiftScreeningHoldNotClearable`. Hromadné uvolnění neexistuje: každá zadržená zpráva potřebuje vlastní rozhodnutí dvou lidí, počítej s tím při plánování směn.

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
a `SwiftDebtorStandingExhausted`. `submission-reopened` znamená, že schéma nebylo dosaženo, `message-check-failed`, že selhala kontrola formátu. První alarm se spustí při druhé chybějící odpovědi nebo druhém nedosažení schématu, asi 3 minuty po první, tedy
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
tomu, že kontrola nedostala odpověď, kvůli obsahu, který formát schématu nedovoluje, nebo schématem,
zapíše se odmítnutí i žádost o oznámení v jedné transakci. Platí to i pro odmítnutí schématem, které
u pozdržené zprávy zapsaly dvě osoby. Outbox pošle žádost do `openbank.notification.requests` (šablona `TRANSACTION_FAILED`, jeden
neutrální text). O tom, která odmítnutí se oznamují, rozhoduje `CustomerRejection`. Odmítnutí ze
screeningu, případ s rozhodnutím `BLOCKED` ani vlastní odmítnutí operátorem se neoznamují.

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

## Nezávislá kontrola čekající žádosti

**Rozsah kontroly.** `swift.send`.

Ověřte vázaný požadavek, cíl a druh zprávy. Odeslání ověřte zvlášť v záznamu o doručení.

Na adrese `/api/v1/swift/approvals/{id}/review` použijte UUID žádosti z této služby.
Schvalovatel potřebuje jednu z rolí `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`, interaktivní přihlášení
zaměstnance, silné ověření a ověřenou totožnost. Od zadavatele se musí
lišit účet i fyzická osoba. Služba pro GET ověřuje `swift.approval.read`
a pro PATCH `swift.approval.decide`. Samotná role k vyřízení nestačí.

1. Pomocí GET načtěte jednu žádost ve stavu `PENDING`. Zkontrolujte cíl
   a celé zadání v `approval.summary`. Při chybějících, zkrácených nebo
   skrytých údajích kontrolu zastavte.
2. V administraci připraví hlas nástroj `admin.approvals.swiftDisposition`. Relace musí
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
