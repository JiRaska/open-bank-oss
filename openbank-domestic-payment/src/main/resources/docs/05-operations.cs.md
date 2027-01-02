# Provoz

## Build & běh

```bash
# Build (fast-jar, nikdy uber-jar)
./gradlew :openbank-domestic-payment:quarkusBuild

# Lokální brána před PR
./gradlew :openbank-domestic-payment:detekt :openbank-domestic-payment:ktlintCheck \
          :openbank-domestic-payment:koverVerify :openbank-domestic-payment:build

# Image (golden runtime; Temurin 25 jlink + CDS na distroless/cc, ZGC)
# Per-service Dockerfile je deklarativní stub; produkce používá Dockerfile.deploy.
openbank-infra/scripts/build-push-service.sh openbank-domestic-payment
```

> Vždy fast-jar (`-Dquarkus.package.jar.type=fast-jar`) a build na hostu — `Dockerfile.deploy` kopíruje `quarkus-app/` na `openbank-golden-runtime:local`. Image golden runtime běží jako uid 100 / gid 101 (`openbank`).

## Endpointy

| Cesta | Port | Účel |
|---|---|---|
| `/api/v1/domestic-payments/...` | 8116 | business REST API |
| `/api/v1/info` | 8116 | ServiceInfoResource (build metadata) |
| `/api/docs` | 8116 | Swagger UI |
| `/q/openapi` | 8116 | OpenAPI spec |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (tato dokumentace) — management port |
| `/q/health` | 8085 | liveness + readiness (management port) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management rozhraní je zapnuté na **odděleném portu 8085** (`quarkus.management.enabled=true`, root-path `/q`).

## Serverless tier (ADR-0057)

`domestic-payment` je **money-path** služba. Dle ADR-0057 jsou money-path hot cesty **Tier T0 (always-on)** — `minReplicas ≥ 1`, nikdy se neškálují na nulu: synchronní platební hop nesmí spolknout cold-start a PSD2 očekává dostupnost plateb. Tier je odvozen z měřeného chování a CI ho kontroluje proti deklarovanému; nepřiřazuje se zde ručně.

## Konfigurace

| Env var | Default | Účel |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | heslo DB — v produkci **nutno** přepsat (Vault) |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:29092` | Kafka brokeři |
| `SANCTIONS_SERVICE_URL` | `http://localhost:8123` | REST klient sanctions-service (ADR-0032) |
| `AML_SERVICE_URL` | `http://localhost:8117` | REST klient aml-service |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret |
| `OPA_URL` / `OPA_PATH` / `OPA_TIMEOUT_MS` | `http://localhost:8181` / `/v1/data/openbank/rest/allow` / `500` | OPA sidecar (ADR-0034) |
| `AUTHZ_ENFORCE` | `false` | OPA advisory vs enforce |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata v `/api/v1/info` |

Resilience parametry (`openbank.resilience.*`): circuit breaker (volume 15, ratio 0.5, success 5, delay 10s), retry (3, 500ms, jitter 200ms), timeout 15s. Interval pollu outboxu 5s. Rate limit 100 souběžných requestů.

## Health checks

- **Liveness:** `/q/health/live` (port 8085) — restart podu při selhání.
- **Readiness:** `/q/health/ready` (port 8085) — DB + Kafka producer + Redis.
- Flyway `connect-retries: 10` (interval 2s) toleruje pomalou DB při startu.

## SLO (cíle)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Měření |
|---|---|---|
| Dostupnost | 99,9 % (T0 always-on) | `up{service="openbank-domestic-payment"}` |
| Latence p95 GET | < 100 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latence p95 POST (založení vč. sync screeningu) | < 500 ms | zahrnuje round-trip na sanctions-service |
| Outbox lag | < 10 s | stáří PENDING (poll 5s, dávka 25) |
| Chybovost | < 0,1 % 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooky

### Trvalé hodiny odchozího zaúčtování

Přijetí do `SENT_TO_CLEARING` uloží první okamžik splatného zaúčtování ve stejné zamčené transakci s kontrolou revize jako stav a outbox událost, před aktivitou settlementu. Retry zachová tento čas i klíč `domestic-settlement-<paymentId>`. Jen přísně odpovídající dokončená odpověď s identitou transakce dovolí atomicky uložit důkaz zaúčtování a identitu společně se stavem `SETTLED` a outbox událostí. Obecný zápis stavu nesmaže čekající hodiny ani nepotvrdí pokrytí.

`openbank_payment_booking_tracked_pending_oldest_age_seconds{rail="DOMESTIC_CZK"}` měří nejstarší sledovaný čekající záznam napříč obchodními stavy. Při neúplném pokrytí jde o dolní mez; před prvním úspěšným dotazem je NaN, prázdná úspěšně načtená sledovaná množina má nulu. Neúspěšný refresh zachová poslední trvalý čas a stáří dále roste. `openbank_payment_booking_unknown_coverage{rail="DOMESTIC_CZK"}` samostatně počítá záznamy bez začátku/důkazu s neznámým pokrytím. Historické záznamy ve všech stavech zůstávají bez backfillu s neznámou proveniencí; obecný zápis obcházející sledování také zůstane neznámý i po přechodu do terminálního stavu. Jde o konzervativní neznámé historické pokrytí, nikoli důkaz nevyřešenosti každého záznamu. Prázdná sledovaná množina při neznámém pokrytí nedokládá vyřešení všeho.

Tyto hodiny se liší od vytvoření platby, clearingu, refundů i původního gauge uvízlých plateb. Alarmuje na ně `DomesticPaymentBookingUnsettled` (1 h, níže). Nepřidávají historické přiřazení, nový retry klíč, lookup/recovery API ani retenční pravidla.


### Nevyřešené výsledky interního zaúčtování

`openbank_payment_unsettled_total{rail="DOMESTIC_CZK",outcome="..."}` počítá neúspěšné pokusy o zaúčtování. Název v Micrometeru je `openbank.payment.unsettled`. Povolené výsledky jsou `mismatch`, `failed-replay`, `conflict`, `unexpected-status` a `transport-error` pro volání transaction-service a `payee-lookup-unavailable` a `payee-unresolved` pro nedohledaného příjemce interního převodu; všech sedm řad se registruje s nulou před prvním pokusem. Opakované pokusy se počítají samostatně, nejde o počet unikátních plateb. Zrušení coroutine ani úspěšná odpovídající reakce čítač nezvyšují. `failed-replay` označuje dekódovanou odpověď FAILED, nikoli důkaz, že tento požadavek byl replay. Metrika používá label `DOMESTIC_CZK`; požadavek na transakci nadále obsahuje `rail=DOMESTIC` a `instructionType=ONE_OFF`.

Zaúčtování vyžaduje HTTP 201, transakci COMPLETED s identifikátorem a shodu typu, identit účtů, částky, měny, railu a typu instrukce s odeslanými údaji. Neúspěšný či nejistý pokus neposune platbu ze SENT_TO_CLEARING do SETTLED. Existující resilience vůči provideru a politika Temporal activity mohou pokus opakovat; čítač tyto politiky nemění ani znovu nezapočítává vnější obalení výjimky. Při šetření zachovejte `domestic-settlement-<paymentId>`: 409 ani nejistá odpověď nedokazují, že zaúčtování neproběhlo. Před nápravnou akcí ověřte výsledek schváleným reconciliation nástrojem; neměňte klíč ani nepoužívejte nový booking POST jako vyhledávání.

Samotný čítač pokusů nedokládá trvalé stáří ani reconciliation. Samostatné hodiny výše přidávají částečné trvalé pokrytí, nikoli veřejné vyhledání transakce podle idempotentního klíče nebo recovery endpoint; alarm stáří je níže. Existující gauge uvízlých plateb zůstává beze změny a tyto chybějící záruky nedokládá. Nulový čítač ani úspěšný lokální build nedokazují dokončenou reconciliation nebo připravenost nasazení.

### Interní převod s nedohledaným příjemcem

Interní převod (`OWN_ACCOUNTS`, `INTERNAL_CLIENT`) se zaúčtuje s účtem příjemce, nebo vůbec. Na tento účet se služba ptá account-service dvakrát.

**Před odesláním do schématu.** Pokud account-service odpoví, že účet nevede (404 s kódem `ACCOUNT_NOT_FOUND`), nebo údaje neoznačují platné české číslo účtu, platba skončí v `REJECTED` s důvodem `INVALID_ACCOUNT_NUMBER`. Pokud stejný dotaz řekne, že příjemce nelze připsat (`mayCredit: false`), platba skončí v `REJECTED` s `BENEFICIARY_ACCOUNT_CLOSED`. Nic se neodešle ani nezaúčtuje, hodiny bookingu se neotevřou a zákazník dostane oznámení. Pokud account-service neodpoví, nebo odpověď neřekne, zda lze účet připsat, platba se nezamítne; pokračuje dál a settlement se zeptá znovu. Zaúčtování, které transaction-service potom odmítne kódem `TARGET_ACCOUNT_NOT_CREDITABLE`, je konečné: platba skončí v `REJECTED` a neopakuje se.

**Při settlementu**, dřív než se o zaúčtování požádá:

| Odpověď | Započtený výsledek | Co se stane |
|---|---|---|
| Účet nalezen | žádný | Jedno zaúčtování: plátci se částka odepíše, příjemci připíše. |
| Jakákoli jiná chyba včetně 404 bez tohoto kódu, odmítnuté nebo přerušené spojení, nečitelná odpověď | `payee-lookup-unavailable` | Tento pokus o zaúčtování nežádá. Temporal se ptá znovu s rostoucími pauzami, nejvýše 5 minut, až 7 dní. Jakmile account-service odpoví, platba se dokončí sama. |
| Žádná odpověď v 8sekundovém limitu jednoho pokusu | žádný (pokus se zruší) | Tento pokus o zaúčtování nežádá. Hned následují dva další pokusy, potom opakuje Temporal jako výše. |
| 404 `ACCOUNT_NOT_FOUND` nebo údaje, které neoznačují platné české číslo účtu | `payee-unresolved` | Tento pokus o zaúčtování nežádá. Běží stejná opakování, uspějí ale jen tehdy, když účet vznikne. |

Výsledek popisuje jeden pokus. Dřívější pokus nebo pod starší verze mohl zaúčtovat pod stejným klíčem, takže pohyb peněz ukáže jen dohledání `domestic-settlement-<paymentId>` v transaction-service. Dokud není nic zaúčtováno, plátci se nic neodepsalo a transaction-service nedrží žádnou blokaci: platba zůstává `SENT_TO_CLEARING` a plátce může peníze dál utratit. `DomesticPaymentBookingUnsettled` se spustí po 1 h v obou případech bez ohledu na label výsledku.

U `payee-unresolved` postupujte podle části „In-house payment whose payee is not resolved“ v runbooku 0032. Popisuje, jak platbu najít, ověřit zaúčtování, potvrdit, že účet neexistuje, a po souhlasu financí platbu zamítnout: `PATCH /{id}/status` s tělem `{"targetStatus":"REJECTED","rejectReason":"INVALID_ACCOUNT_NUMBER"}` (`rejectReason` je povinný; role `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`). Rozběhnutý pokus může zaúčtovat i po změně stavu, proto po skončení workflow ověřte zaúčtování znovu. Hodiny bookingu zůstanou po zamítnutí otevřené. Odepsání neúčtujte ručně.

Pokud dohledání ukáže zaúčtování bez příjemce, platbu nezamítejte. Runbook ho stornuje a platbu ukončí jako `RETURNED`; příjemci zaplatí jen nová platba. Platba, která už je `SETTLED`, nemá žádný další přechod a eskaluje se.

Externí převod se na příjemce nikdy neptá. Jeho odepsání nemá interního příjemce.

### Platby uvíznuté v RECEIVED

Očekávané, když screening vrátí REVIEW (potenciální zásah ≤ 0,85) nebo když byla sanctions-service nedostupná (fail-closed). Postup:
1. Vypsat držené platby: `GET /api/v1/domestic-payments?status=RECEIVED`.
2. Prohlédnout AML případ v `aml-service` (otevřen s alertem `AML_HOLD` / `SCREENING_UNAVAILABLE`).
3. Vyřešit přes `PATCH /{id}/status` → `VALIDATED` (vyčištěno) nebo `REJECTED` s odpovídajícím důvodem. **Neuvolňovat** automaticky.

### Výpadek sanctions-service

Symptom: každé založení vrací `RECEIVED`, AML případy s `SCREENING_UNAVAILABLE`. Toto je fail-closed záměrně. Obnovit sanctions-service, poté přescreenovat držené platby přes ruční review. Zkontrolovat stav circuit-breakeru REST klienta.

### Rostoucí outbox lag

1. `SELECT count(*) FROM domestic_payment_outbox WHERE status='PENDING';`
2. Zkontrolovat dostupnost Kafky a logy dispatcheru (`DomesticPaymentOutboxDispatcher`).
3. Prohlédnout `FAILED` řádky: `SELECT event_id, last_error, attempt_count FROM domestic_payment_outbox WHERE status='FAILED';` — publish je obalený circuit breakerem, takže výpadek Kafky ho rozpojí a samo se zotaví.

### Aktivace a obnova delegovaného utrácení

Receiver delegovaného utrácení je záměrně ve výchozím stavu vypnutý. Aktivujte jej až poté, co
consumer `openbank.delegation.spend-reservation-state` obnoví projekci od `earliest`, lag je nulový
a projekce po terminální revizi následované opožděnou rezervovanou revizí zůstane terminální. U
kompaktovaného proudu se aplikuje nejvyšší `reservationVersion` z payloadu, nikdy poslední pozorovaný
záznam.

Při přechodu na request fingerprint nejprve zastavte vytváření plateb, nechte doběhnout nakonfigurovaný
timeout requestu (`openbank.domestic.resilience.timeout.value-ms`, aktuálně 15 vteřin), přepněte
všechny writery na zdravý nový image a teprve pak tvorbu znovu otevřete. Použijte blue/green přepnutí,
ne rolling interval se smíšenými verzemi: request přijatý starou instancí a zopakovaný proti nové
během rolling deploye je přesně ten nejednoznačný fingerprint case, kterému má tento cutover
předcházet, ne ho dodatečně řešit. Starý nullable fingerprint záměrně vrací `409
IDEMPOTENCY_KEY_REUSED`; není autoritou pro replay. Nikdy nevyzývejte klienta k novému klíči u
nejednoznačného requestu — vytvořili byste tím druhou platbu za jeden záměr. Ověřte stav platby a
vyžadujte reconciliation operátorem, než rozhodnete, jestli už prošla.

Finalizer zapínejte jako poslední. Smí uvolnit jen binding, který domestic-payment atomicky označil
za neexistující; timeouty a neznámé výsledky zůstávají rezervované. Při zapnutí musí existovat jeho
workflow-liveness signál. Pro rollback zastavte nové delegované vytvoření, vyčistěte/reconcileujte
všechny rezervované bindingy a outbox záznamy a až pak vypněte writer — nikdy neobnovujte Redis ani
neprokázaný legacy fingerprint jako autoritu requestu.

### Nečitelná uložená platba (500)

Každé čtení platby (seznam, detail, potvrzení) odpoví 500 s textem „A stored payment cannot be read“, když řádek obsahuje hodnotu, kterou služba nezná, například `reject_reason` zapsaný přímo do databáze. Seznam záměrně selže celý: nesmí v něm tiše chybět platba. Řádek logu „Stored domestic payment <paymentId> cannot be read“ uvádí platbu, neznámou hodnotu a jako `correlationId` také `traceId` z odpovědi. Pokud hodnotu zapsala novější verze služby (probíhající nasazení nebo návrat ke starší verzi), data jsou v pořádku: nasaďte verzi, která ji zná. Jinak uloženou hodnotu opravte schválenou datovou opravou a původní hodnotu zachovejte v záznamu o této opravě. Nedávejte ji do `reject_detail`, který customer-edge u většiny důvodů dostává. Nikdy nepřidávejte hodnotu výčtu jen proto, aby šel přečíst jeden řádek.

### Nelegální přechod stavu (409)

Volající zkusil přechod, který stavový automat zakazuje (viz [03 — API](./03-api.md)). Není retryovatelné; oprav cílový stav volajícího.

## Deploy / release

- Per-service path-scoped CI (buildují se jen změněné služby).
- Release přes release-please z Conventional Commits; needitovat ručně `version.txt` (aktuálně `0.3.0`) ani `CHANGELOG.md`.
- **Money-path:** vyžaduje 2 schválení + threat model (`docs/threat-models/openbank-domestic-payment.md`); nikdy se neauto-merguje.
- CD: ArgoCD vyzvedne bump image tagu v GitOps manifestech.

## Produkční mTLS volání AML služby

Produkční REST klient AML používá pojmenovanou konfiguraci TLS `aml-authority` a listener AML služby na portu 8443, který vyžaduje klientský certifikát. Nasazení dodává klientský certifikát a svazek důvěryhodné privátní CA; vyžaduje se TLS 1.3. Pokud volání AML po nasazení selhává, zkontrolujte společně klientský certifikát a CA, produkční URL REST klienta a síťovou politiku k listeneru. Lokální vývoj a testy nadále používají HTTP fixture; úspěšný lokální HTTP test sám neprokazuje navázání TLS v nasazení.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

### Alarm nezaúčtované platby a re-drive (#13623)

`DomesticPaymentBookingUnsettled` alarmuje, když jsou nejstarší otevřené hodiny bookingu starší než 1 h (`openbank-infra/gitops/components/payments/prometheus-rules-unsettled.yaml`, testy v `openbank-infra/tests/promtool/payment_unsettled_alerts_test.yaml`). Temporal opakuje settlement každých 5 minut po 7 dní se stejným klíčem; to zhojí přechodný výpadek, nikdy deterministickou odpověď. Postup operátora (dotaz do transaction-service podle klíče, pak reconcile, reverse nebo re-drive, včetně resetu již selhaného workflow) je v `docs/runbooks/0032-payment-rail-unsettled-booking.md`.

## Typ platby v pacs.008 (#13663)

Domácí adaptér výslovně ponechává volitelný blok typu platby nepřítomný. Úroveň služby SEPA je kód
EPC, nikoli kód domácího clearingového schématu; nové pole sdílené knihovny z domácího převodu
nedělá SEPA platbu. Výchozí XML bez bloku se nemění.
`DomesticPaymentPriority.INSTANT` stále nemá odpovídající kód v této zprávě: volba úrovně služby
a lokálního instrumentu domácího schématu zůstává nevyřešená. Toto zachování kompatibility
nedokládá, že se okamžitá priorita předává schématu.

## Příznak vynucování fraud rozhodnutí (#4403, ADR-0084 §4.2)

`openbank.domestic.fraud.enforcement-enabled` (env `OPENBANK_DOMESTIC_FRAUD_ENFORCEMENT_ENABLED`) je ve výchozím stavu **vypnutý**. Dokud je vypnutý, každá platba pokračuje beze změny a případné rozhodnutí se pouze započítá do `openbank_fraud_enforcement_decisions_total{decision,mode="shadow"}`. Před zapnutím kalibrujte podle této metriky.

Po zapnutí workflow aktivita `fraudGate` selhává uzavřeně: pokračuje jen skutečné ALLOW, DECLINE platbu zamítne jako `FRAUD_SUSPECTED` a každý jiný verdikt (CHALLENGE, REVIEW, UNKNOWN, jakýkoli syntetický) platbu před odesláním do schématu pozdrží a otevře případ `FRAUD_REVIEW`. Pozdržení uvolní jen signál workflow `resolveFraudHold(RELEASE)`; signál REJECT nebo žádný signál do 48 h platbu zamítne. Signál odešle rozhodnutí analytika o případu `FRAUD_REVIEW`: `fraud-hold-resolution-in` (env `DOMESTIC_FRAUD_HOLD_RESOLUTION_CONSUMER_ENABLED`, ve výchozím stavu vypnutý) čte `openbank.aml.events`, CLEARED uvolňuje a BLOCKED zamítá. Rozhodnutí platí jen z případu, který otevřela platební cesta (idempotency klíč `aml-<paymentId>-FRAUD_REVIEW`), a jen když běh skutečně čeká; jiný signál se ignoruje a započítá do `openbank_domestic_fraud_hold_signal_ignored{reason}`. Konzumenta zapínejte spolu s příznakem, nikdy jen příznak, jinak každé pozdržení skončí jako `HOLD_TIMED_OUT`. **Falešné pozdržení**: vynucené pozdržení, které analytik označil CLEARED, `openbank_fraud_enforcement_hold_resolutions_total{decision="RELEASE",delivery="DELIVERED"}`. Pozdržení s vypršeným časem nebylo posouzeno a jako falešné se počítá jen v horní mezi. Pozdržení s `basis="SCORING_UNAVAILABLE"` je výpadek dostupnosti, ne signál podvodu. Každý běh platby, včetně běhu znovu spuštěného sweepem screeningu, má stejné ID workflow `domestic-payment-<paymentId>` a rozhodnutí se signalizuje na toto ID bez run id, takže dorazí k běhu, který právě drží platbu; sweep nikdy nespustí druhý běh, dokud je jiný otevřený. `delivery="NOT_WAITING"` znamená, že žádný běh nebyl otevřený (pozdržení už skončilo rozhodnutím nebo timeoutem); loguje se na úrovni WARN a platí aktuální stav platby, před novým rozhodnutím jej ověřte. Cesta zamítnutí neposílá zákazníkovi žádné oznámení (tipping-off). Rollback: nastavte příznak na `false`; již čekající platby dál čekají na signál nebo timeout.

**Doba pozdržení**: `openbank_domestic_fraud_hold_duration_seconds{outcome=RELEASED|REJECTED|TIMED_OUT}` je čas workflow od pozdržení do okamžiku, kdy běh zaznamenal rozhodnutí analytika nebo 48h timeout. Není to pracovní doba analytika. Buckety od 1 min do 48 h (`FraudHoldDurationMeterFilter`); p95 do uvolnění: `histogram_quantile(0.95, sum by (le) (increase(openbank_domestic_fraud_hold_duration_seconds_bucket{outcome="RELEASED"}[7d])))`.

## Identita API na mTLS listeneru

V produkci `/api/*` přijímá pouze bearer autentizaci, a to na prostém HTTP listeneru i na mTLS listeneru s ověřením klienta, a vyžaduje přihlášeného volajícího. Důvěryhodný klientský certifikát je na mTLS listeneru podmínkou TLS spojení, ale slouží jen k autentizaci transportu: nenahrazuje OIDC bearer token volajícího, takže certifikát bez beareru dostane HTTP 401. `GET /api/v1/info` a `GET /api/v1/config` zůstávají veřejná metadata. Role endpointu a OPA nadále rozhodují, co smí přihlášený volající dělat. `DomesticPaymentListenerAuthParityIT` používá produkční podobu listenerů a přes skutečné HTTP ověřuje, že požadavek pouze s certifikátem dostane 401.

## Kontrola účtu plátce před odesláním (ADR-0374)

Těsně předtím, než si `submitScheme` platbu zabere k odeslání do schématu, načte z account-service `standing.mayDebit` účtu plátce. Děje se to se zapnutým i vypnutým řetězcem přijetí, pro každý typ převodu a každého volajícího, i po uvolnění z pozdržení. Odpověď se nikdy neuchovává.

- **`true`**: platba pokračuje. `true` vrací jen účet ve stavu `ACTIVE` bez omezení, takže účty `DORMANT`, `FROZEN`, `CLOSED` a `PENDING_ACTIVATION` neprojdou.
- **`false`, jiný stav účtu než `ACTIVE`, nebo účet, který account-service nezná** (404 s `ACCOUNT_NOT_FOUND`): platba končí `REJECTED` s `DEBTOR_ACCOUNT_BLOCKED`. Nic se neodeslalo ani nezaúčtovalo a událost o změně stavu uvolní delegovanou útratu. Zákazník vidí neutrální text bez důvodu.
- **Žádná použitelná odpověď** (timeout, chyba, chybějící `standing`, jiné id účtu nebo `restrictionReason=ACCOUNT_RESTRICTION_UNKNOWN`): platba se neodešle a zůstává `VALIDATED`. Aktivita se zeptá znovu zhruba po 1 a 7 minutách, dříve, pokud z jejích deseti minut zbývá málo. Když odpověď nedostane ani poslední pokus, platba končí `REJECTED` s `TECHNICAL_ERROR` a plátce ji může zadat znovu.

Platba, která už má `scheme_dispatched_at`, mohla být odeslána, a proto se tu nekontroluje ani neodmítá.

Metriky: `openbank_payment_debtor_standing_checks_total{rail="DOMESTIC",outcome="may_debit|may_not_debit|unavailable"}` (jedna za pokus) a `openbank_payment_debtor_standing_given_up_total{rail="DOMESTIC"}`. Alerty: `DomesticDebtorStandingUnavailable`, `DomesticDebtorStandingGivenUp`, `DomesticDebtorStandingRefusalsHigh`. U prvních dvou ověřte, že account-service běží a že má aktuální pokrytí omezení. U třetího zjistěte, zda odmítnuté platby nemají společný účet plátce, například účet, ze kterého vyplácí některá služba.

Když při zamítnutí platby nejde zjistit vlastníka účtu, pošle oznámení samostatný běh `domestic-failed-notice-<id platby>` na frontě `<fronta railu>-notices`. Opakuje pokusy 7 dní; vzdání se počítá v `openbank_payment_failed_notice_given_up_total`.

Když běh platby selže před odesláním, například proto, že deset minut neběžel žádný worker, zamítne ji úloha spouštěná každých 5 minut. Už rozhodnuté zamítnutí kvůli podvodu nebo sankcím si ponechá svůj důvod, vše ostatní končí jako `TECHNICAL_ERROR`. Majitel účtu dostane oznámení jen tehdy, když žádná kontrola nic nenamítala. Úloha zasahuje jen u platby `VALIDATED` bez `scheme_dispatched_at`, jejíž běh Temporal hlásí jako neúspěšný, a počítá to v `openbank_payment_submission_abandoned_total` podle `step`. Zamítnutí s důvodem `SANCTIONS_HIT`, `AML_HOLD` nebo `FRAUD_SUSPECTED` se majiteli nikdy neoznamuje. Kód schématu `RR04` se mapuje na `AML_HOLD`.

Nasazení nevyžaduje pořadí: workflow platby ani jeho historie se nemění. Rollback je předchozí image; otevřené běhy oznámení pak čekají na novější worker.

## Řetězec přijetí platby (ADR-0374)

`openbank.domestic.admission.enabled` (env `OPENBANK_DOMESTIC_ADMISSION_ENABLED`) je ve výchozím stavu **vypnutý**. Dokud je vypnutý, každá platba jde cestou popsanou výše a žádná platba nikdy není ve stavu `HELD`.

Po zapnutí novou platbu jako první posoudí jedna aktivita. Kontroly běží v pevném pořadí a první zamítnutí posuzování ukončí, takže platba, která má být zamítnuta, nestojí žádné další volání:

1. **Způsobilost účtu**: `standing.mayDebit` účtu plátce z account-service. Hodnota `false` platbu zamítne jako `DEBTOR_ACCOUNT_BLOCKED`.
2. **Sankce**: screening podle ADR-0032. Shoda platbu zamítne jako `SANCTIONS_HIT`, možná shoda ji pozdrží.
3. **Podvod**: skóre podle ADR-0084, vynucované jen při zapnutém `openbank.domestic.fraud.enforcement-enabled`. DECLINE zamítá jako `FRAUD_SUSPECTED`, REVIEW a CHALLENGE pozdrží.

Oprávnění, limity, AML riziko destinace a ověření příjemce na této platební cestě zatím neběží a každé posouzení to zaznamená i s důvodem.

Kontrola, která **nemůže odpovědět** (timeout, nedostupná závislost, dotaz na účet bez `standing`), platbu nikdy nepustí. Platba je ihned `HELD` a posuzuje se znovu každých 15 minut, nejvýše pětkrát. Pokud kontrola odpoví a platbu pustí, platba pokračuje bez zásahu člověka. Pokud neodpoví ani po pátém pokusu, stane se z pozdržení případ.

Jedno posouzení má celkový časový rozpočet 30 sekund (`openbank.domestic.admission.budget`). Když vyprší během dotazu na některou kontrolu, pozdržení zapíše tentýž pokus aktivity: aktivity této služby se po každém volání jiné služby vracejí na svůj Vert.x kontext, takže pozdní odpověď ani timeout nezabrání zápisu, který po nich následuje. Platba, která po timeoutu kontroly zůstane ve stavu `RECEIVED`, je proto závada, ne očekávané čekání.

**Pozdržení, které potřebuje člověka**, zapíše událost `PAYMENT_HELD` ve stejné transakci jako přechod do `HELD`. aml-service z ní otevře právě jeden případ (kód `PAYMENT_HELD`, idempotency klíč `payment-hold:domestic:<paymentId>`). Platební cesta pro pozdržení nevolá žádný endpoint případů. Rozhodnutí o tomto případu pozdržení ukončí: `CLEARED` platbu uvolní, `BLOCKED` ji zamítne jako `AML_HOLD`, jiný stav nechává platbu čekat. Uvolnění nejprve znovu vyhodnotí celý řetězec. Platba se odešle jen tehdy, když každá kontrola odpoví a žádná ji neodmítne: platba, jejíž účet byl během pozdržení zmrazen nebo u které screening nově najde shodu, se zamítne místo odeslání, a dokud některá kontrola stále nemůže odpovědět, platba zůstává `HELD`. Rozhodnutí o případu se vztahuje přesně na důkazy, které případ viděl (`hold_case_reasons` na řádku platby: krok, důvod a otisk důkazů dané kontroly). Stejný důvod s jinými důkazy, například shoda s jinou položkou seznamu, pokryt není, a shoda, která svou položku seznamu neuvádí, není pokryta nikdy. Případ kvůli sankcím ukazuje každou shodnou položku seznamu s jejím seznamem, identifikátorem, jménem a skóre a rozhodnutí platí přesně pro tyto položky. Každé vyhodnocení platby si u sanctions-service vyžádá nový screening; opakovaný pokus téhož vyhodnocení použije stejný klíč požadavku a screening starý 24 hodin se provede znovu. Dokud uvolněné pozdržení čeká na některou kontrolu, každé vyhodnocení, jedno za 15 minut, prověří obě jména znovu. Rozhodnutí o případu nenahrazuje kontrolu, která nikdy neodpověděla, takže výpadek, který z plateb udělal případy, je nemůže odeslat bez screeningu; a pokud kontrola při uvolnění ohlásí něco, na co se případ neptal, platba zůstává `HELD` a vyžádá se další posouzení jako samostatný případ (`hold_review`, klíč případu `payment-hold:domestic:<paymentId>:<n>`), ve stejných 48 hodinách. Pozdržení se zamítne 48 hodin od prvního pozdržení platby, pokud nebylo do té doby uvolněno; rozhodnutí, které přijde později, se odmítne, a rozhodnutí přijaté, ale do té doby neprovedené, se neprovede. Běh si toho všimne do 15 minut. Rozhodnutí přichází kanálem `fraud-hold-resolution-in` (env `DOMESTIC_FRAUD_HOLD_RESOLUTION_CONSUMER_ENABLED`), který musí být zapnutý vždy, když je zapnutý řetězec, jinak každé pozdržení skončí vypršením. Zapnutý musí být i kanál `payment-held-in` v aml-service (env `AML_PAYMENT_HELD_CONSUMER_ENABLED`), jinak se neotevře žádný případ.

Před změnou stavu schválené platby na `VALIDATED` načte platební služba z account-service disponibilní zůstatek účtu plátce v měně platby. Při nedostatku prostředků platbu odmítne s důvodem `INSUFFICIENT_FUNDS` ještě před odesláním do platebního schématu. Pokud použitelný zůstatek nezíská, platba zůstává `HELD` a kontrola se opakuje do uplynutí původní lhůty. Kontrola čte stav zůstatku v okamžiku uvolnění.

Zákazníkovi se nezobrazuje pozdržení ani to, která kontrola platbu zamítla: customer edge čte platbu ve stavu `HELD` jako `RECEIVED`, na zdroji platby i při dohledání podání, a zamítnutí z důvodu `AML_HOLD`, `SANCTIONS_HIT`, `FRAUD_SUSPECTED` nebo `DEBTOR_ACCOUNT_BLOCKED` čte jako `DECLINED`. `rejectDetail` nečte nikdy, protože může nést kód schématu. Operátoři a admin UI čtou skutečný stav, důvod i detail.

**Pozdržení žije na řádku platby, ne v běhu workflow.** Řádek zaznamenává, kdy byla platba pozdržena (`held_at`), kdy byl vyžádán její případ (`hold_case_requested_at`) a jak případ rozhodl (`hold_decision`). Rozhodnutí zapíše na řádek konzument dřív, než se běh cokoli dozví, a běh vždy jen čte řádek: po pobídce a bez ohledu na ni každých 15 minut. Nezáleží tedy na pořadí, v jakém přijde rozhodnutí, běh a restart. Při každém průchodu nabídne sweep opakovaného screeningu běh těm platbám ve stavu `HELD`, které byly kontrolovány nejdéle (`run_checked_at`); Temporal nabídku odmítne, dokud je běh otevřený, a platba, jejíž běh zanikl, dostane nový. Počítá je `openbank_payment_admission_hold_runs_recovered_total`; každý přírůstek je běh, který zanikl. `redrive_attempts` počítá opakování, která skutečně spustila běh, nic jiného.

**Podvod se u platby skóruje jednou.** První skutečné skóre se uloží k platbě a každé další posouzení ho použije znovu, protože fraud-service každé vydané skóre ukládá a počítá.

`PATCH /api/v1/domestic-payments/{id}/status` odpovídá 409 pro platbu ve stavu `HELD` vždy. Při zapnutém řetězci, nebo u platby vytvořené při zapnutém řetězci, odpovídá 409 i ve stavu `RECEIVED`, dokud zbývá pokus opakovaného screeningu nebo je otevřený běh workflow. Platbu ve stavu `RECEIVED` s vyčerpanými pokusy a bez otevřeného běhu už nic nezvedne; operátor ji může ukončit stavem `REJECTED` nebo `CANCELLED` (nikdy `VALIDATED`). Takové platby počítá `openbank_domestic_payments_redrive_exhausted` a upozorňuje na ně `DomesticPaymentRedriveExhausted`. Endpoint nespouští žádné workflow a pozdržení jím uvolnit nelze. Pro `REJECTED` nebo `CANCELLED` odpovídá 409 i tehdy, když je nastavené `scheme_dispatched_at` a platba ještě není `SENT_TO_CLEARING`: platba už mohla být odeslána, takže se operátorská změna neuloží. Po přijetí schématem se zamítnutí ze `SENT_TO_CLEARING` v postupu pro nevyřešeného příjemce výše pořád uloží.

Metriky: `openbank_payment_admission_decisions_total{rail,decision}`, `openbank_payment_admission_step_unavailable_total{rail,step,cause}` (výpadek, nikoli podezřelá platba), `openbank_payment_admission_hold_ends_total{rail,end}`, `openbank_payment_admission_hold_resolutions_total{rail,decision,delivery}` `openbank_domestic_payments_held_oldest_age_seconds` (stáří nejdéle trvajícího pozdržení, počítané od pozdržení; nad 50 hodin upozorňuje `DomesticPaymentHeldPastExpiry`) a `status="HELD"` na ukazatelích neterminálních plateb. `delivery="NOT_WAITING"` znamená rozhodnutí o případu, které nebylo přijato: pozdržení už rozhodnutí mělo, vypršela jeho lhůta, nebo už skončilo; platí aktuální stav platby.

Fronty úloh: běhy před řetězcem se spouštějí na `openbank.temporal.task-queue`, běhy procházející přijetím na témže názvu s příponou `-admission`. Každý pod tohoto buildu poslouchá obě, ať je příznak jakýkoli. Pod image z doby před řetězcem poslouchá jen první, takže úlohu běhu přijetí nikdy nedostane.

Nasazení: s vypnutým příznakem se žádné pořadí nevyžaduje. **Příznak zapněte, až když neběží žádný pod staršího image. Než se starší image znovu spustí, příznak vypněte a počkejte, až žádná platba s `admission_required` není `RECEIVED` ani `HELD`.** Image z doby před V29, který čte frontu přijetí, nezapisuje `admitted_at`, takže platba, kterou přijme, se neodešle a později se zamítne jako technická chyba. Běh spuštěný s vypnutým příznakem je událost po události běh předchozího image, takže ho mohou obsluhovat pody obou image. Běh spuštěný se zapnutým příznakem obsluhují jen pody, které čtou frontu přijetí; dokud žádný neběží, čeká. Příznak se může mezi pody tohoto image lišit: každá nová platba se řídí podem, který ji přijal.

Rollback příznaku: nastavte ho na `false`. Nové platby jdou cestou bez řetězce. Platba vytvořená pro přijetí (`admission_required`) zůstává řetězci na každém podu, ať je jeho příznak jakýkoli: opakované spuštění jí dá běh přijetí, kroky mimo řetězec ji odmítnou schválit, zamítnout i odeslat a odešle se, až když řetězec zapíše `admitted_at`. Jediná výjimka: kontrola opuštěných odeslání zamítne platbu `VALIDATED`, která nebyla odeslána a jejíž běh selhal, i bez `admitted_at`. Platby již ve stavu `HELD` zůstávají na cestě pozdržení, dokud nejsou uvolněny, zamítnuty nebo nevyprší.

**Vypnutí vynucení podvodů během pozdržení** (`openbank.domestic.fraud.enforcement-enabled=false`) uvolní platbu pozdrženou kvůli podvodu, jakmile je její případ CLEARED, aniž by kdokoli rozhodl o důkazech podvodu: kontrola podvodů se už neuplatní. Je to uvolnění řízené operátorem přes konfiguraci. Počítá se jako `openbank_payment_admission_hold_ends_total{end="RELEASED_CONTROL_NOT_APPLICABLE"}` a zapíše se do logu na úrovni WARN s kontrolou, která přestala platit. Kontrola, která žádá posouzení, ale neuvede, co našla (sanctions review bez shodného záznamu, nebo se záznamy, které se do důkazů nevejdou všechny: deset hodnot po 256 znacích pro obě jména dohromady, každý záznam celý v jedné hodnotě, pět hodnot na jméno, když je potřebují obě), se bere jako nedostupná, ne jako k posouzení: platba zůstane HELD bez případu a kontrola se zeptá znovu.

Rollback image na verzi před řetězcem je **dovolen jen po vypnutí přijetí a ve chvíli, kdy žádná platba není ve stavu HELD**. Ten image stav `HELD` nezná: řádek `HELD` nepřečte a frontu přijetí neposlouchá, takže otevřený běh přijetí by uvízl. Postup v tomto pořadí: (1) nastavte `OPENBANK_DOMESTIC_ADMISSION_ENABLED=false` a nasaďte to; (2) počkejte, až `sum(openbank_domestic_payments_non_terminal{service="domestic",status="HELD"}) == 0` (každé pozdržení uvolněno, zamítnuto nebo vypršelo; gauge se obnovuje každých 30 s) a na frontě přijetí není otevřený žádný běh; (3) teprve potom vraťte image. S řádky `HELD` rollback nedělejte: starý kód se je tolerovat neučí.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.

Kontrola krytí držené platby čte zůstatek kapsy v měně platby ze služby Account. Chybějící kapsa ani odpověď pro jiný účet či měnu platbu neuvolní. Před touto změnou klienta nasaďte čtení zůstatku podle měny ve službě Account.

## Pilot trvalého schvalování v PostgreSQL

Nasazení ve výchozím stavu ukládá schválení operátorů do Redis. Pilotní obraz může při sestavení zvolit PostgreSQL pomocí `openbank.approval.store=postgres`. Aditivní migrace V26 se provede i při použití Redis.

Před přepnutím úložiště pozastavte požadavky podléhající schválení a vyčkejte, až doběhne zpracování rozpracovaných požadavků včetně čerpání schválení. Doložte výsledek všech dosud neuzavřených operací a ponechte zápisy pozastavené až do konce přepnutí. Vyčerpané schválení dokládá čerpání oprávnění. Výsledek operace ověřte samostatně v příslušné platbě a outboxu.

Z autorizovaného souhrnného čtení autoritativního zdrojového úložiště doložte, že Domestic Payment nemá žádné platné čekající ani schválené a dosud nevyčerpané žádosti. Samostatně ověřte zdrojovou databázi, jmenný prostor a pokrytí všech procesů, které mohou zapisovat. Fronta Redis zobrazuje pouze čekající schválení. Rozhodnutí schvalovatele odstraní záznam z této fronty a nastaví novou 24hodinovou platnost v Redis. Záznamy ve starším formátu bez ověřeného přiřazení, neznámá platnost nebo neúplné čtení brání potvrzení vyprázdnění.

Pokud úplný souhrn nelze získat, vyčkejte nejdelší ověřenou dobu platnosti všech relevantních formátů záznamů v Redis. Lhůtu počítejte od posledního založení nebo rozhodnutí schvalovatele, po němž mohlo zůstat platné schválení. Výchozí platnost čekajícího schválení i platnost po rozhodnutí jsou v aktuálním Redis 24 hodin. Záznam ve starším formátu si může při převodu do aktuálního formátu Redis ponechat zbývající platnost. Než se spolehnete na uplynutí lhůty, ověřte, že pokrývá i tyto záznamy. Čerpání schválení a výsledky plateb doložte nezávisle na této lhůtě.

Všechny repliky musí používat stejné úložiště schválení. Před návratem zopakujte vyprázdnění a ověření výsledků, zachovejte tabulku PostgreSQL a uchovejte vyčerpaná rozhodnutí, aby nemohla být použita znovu.

Zápisy ponechte pozastavené, dokud kontrola exportů nevrátí `SNAPSHOT_CONSISTENT` s očekávaným počtem připravených replik. Z kořene repozitáře spusťte následující offline kontrolu. Použijte čerstvý export aplikace Payments z Argo CD a pozorovaného objektu Rollout služby Domestic Payment ze stejného autorizovaného sandboxu. Požadovaný objekt Rollout vyrenderujte z nezávisle ověřeného plného commitu GitOps. Deklaraci aplikace Payments vyrenderujte ze stejného ověřeného checkoutu jako `source-app.json`. Exporty uchovávejte mimo repozitář.

```sh
python3 .github/scripts/check-deploy-drift.py --source-revision "$GITOPS_COMMIT" \
  --domestic-approval-rollout source-app.json observed-app.json desired-rollout.json observed-rollout.json
```

Výsledek `NO_GO` nebo neúplná pozorování znamenají, že přechod musí zůstat pozastavený. `SNAPSHOT_CONSISTENT` znamená, že zdrojový repozitář a jeho revize, generace nasazení, počet připravených replik a neměnná reference obrazu se v dodaných exportech shodují. Neříká, pro které úložiště schválení byl obraz sestaven: obraz sestavený pro Redis dá stejný výsledek. Odmítá výslovné nastavení úložiště v proměnné prostředí, importy proměnných a přepsání příkazu či argumentů kontejneru. V rámci samostatného ověření úložiště zkontrolujte také ostatní zdroje konfigurace včetně připojených souborů a výchozího nastavení obrazu. Před obnovením zápisů samostatně ověřte běžící obraz a podepsaný důkaz varianty sestavené pro PostgreSQL. Uchovejte také důkaz vyprázdnění schválení a ověření výsledků plateb.

Záznam v PostgreSQL zachovává původní konec platnosti a vazbu na požadavek. Úklid běží na každé replice. Každá maže nejvýše 500 záznamů za minutu, pokud jsou více než den po vypršení platnosti. Před širším nasazením ověřte restart a převzetí provozu s čekajícím schválením a jediný zápis v ledgeru po opakování stejné platby.

### Vyhledání vyčerpaných schválení bez změny stavu

Vyčerpání schválení a změna platby se potvrzují ve dvou transakcích, vyčerpání jako první. Pád procesu mezi nimi nebo přechod, který služba odmítne, schválení spotřebuje, aniž se platba změní. Opakovaný požadavek s vyčerpaným ID se neprovede. Služba ho znovu pozastaví a vrátí ID nového schválení.

Planovač `ApprovalClaimReconciliation` spouští tento pouze-read dotaz pravidelně — klíč `openbank.domestic.approval-reconciliation.cron`, výchozí každých 5 minut (`0 */5 * * * ?`), s vypínačem `openbank.domestic.approval-reconciliation.enabled` (výchozí `true`). Bean existuje **pouze ve variantě sestavení `postgres`** pro úložiště schválení; výchozí Redis obraz neobsahuje nic z toho. Každý běh nastavi gauge `openbank_domestic_approval_unreconciled_claims` na počet nálezů (0 při čistém běhu, při registraci inicializováno na 0) a zapíše tep `domestic-approval-reconciliation` s očekávaným intervalem 5 minut.

Upozornění (`openbank-infra/gitops/components/payments/prometheus-rules-approvals.yaml`, testováno v `openbank-infra/tests/promtool/approval_reconciliation_alerts_test.yaml`): `DomesticApprovalClaimsUnreconciled` (warning) se spustí, když gauge zůstává nad 0 po dva plánované intervaly (`for: 10m`); fleet pravidlo `WorkflowLivenessStale` se spustí, když běh přestane úspěšně probíhat (stáří přes 2násobek očekávaného intervalu, `for: 15m`); `DomesticApprovalReconciliationGaugeAbsent` (warning) se spustí, když tep existuje, ale řada gauge nikoli — alarm nálezů je pak slepý. Postup operátora při nálezu je v runbooku `docs/runbooks/0032-payment-rail-unsettled-booking.md` („Domestic approval claims unreconciled“).

**Invariant uchování — důkazy končí s retention outboxu.** Dotaz prokáže „žádná změna stavu na schválení neodkazuje“ jen tehdy, dokud řádky SENT outboxu `domestic.payment.status-changed` existují. Proto `openbank.outbox.retention.sent-days` (výchozí 7) musí překračovat součet: interval plánuvání (5 min) + okno čerstvosti dotazu (5 min) + doba života schválení (~2 dny: mažou se den po vypršení, které nastává ~24 h po založení). Nižší hodnota než tento součet se nasadit nesmí, jinak budou vyhledávány i nálezy, které dopad měly. Po uplynutí obou oken zmizí nevyrovnané vyčerpání z dotazu i z tabulky schválení — pokrytí končí s retention, zasahujte uvnitř něj.

Pro ruční kontrolu (vypnutý planovač, nebo pod před nasazením alarmů) spusťte dotaz nad databází plateb:

```sh
psql -X -v ON_ERROR_STOP=1 -f openbank-domestic-payment/src/main/resources/db/reconciliation/approval-claims-without-status-change.sql
```

Výsledek platí jen pro schválení vyčerpaná poté, co tento build běží na všech replikách. Během nasazování replika s předchozím buildem změní stav platby, aniž uloží ID schválení, a dotaz pak její vyčerpání může uvést jako ztracené, přestože se projevilo. Porovnejte `claimed_at` s časem dokončení nasazení a před žádostí o nové schválení zkontrolujte platbu.

Každý řádek je vyčerpání starší než pět minut, na které neodkazuje žádná změna stavu. Služba ukládá ID schválení spolu se změnou, kterou povolilo, takže ztracené vyčerpání nezakryje ani náhradní požadavek, ani změna provedená workflow platby. Porovnejte `payment_status` a `next_status_change_at` se sloupcem `summary`, tedy s požadavkem, který schvalovatel schválil. Je-li změna stále potřeba, zadavatel požadavek odešle znovu a o novém schválení rozhodne druhý operátor. Vyčerpaný záznam nikdy neupravujte. Prázdný výsledek pokrývá jen vyčerpání starší než pět minut, která ještě nebyla smazána.

### Ověření úložiště schválení v sestaveném balíčku

Sestavte kandidáta z čistého checkoutu stejnou úlohou pro balíček a SBOM knihoven jako při vytváření podepsaného obrazu. Pro každou variantu použijte čerstvý adresář buildu služby. Příklad vybírá PostgreSQL při sestavení Quarkus.

```sh
OPENBANK_APPROVAL_STORE=postgres ./gradlew :openbank-domestic-payment:clean \
  :openbank-domestic-payment:verifyPackagedLibrarySbom -Dquarkus.package.jar.type=fast-jar --no-build-cache
python3 openbank-domestic-payment/src/test/scripts/approval_build_variant.py --expected postgres
```

Pro ověření výchozího Redis buildu sestavte službu znovu bez přepínače úložiště, s čerstvým adresářem buildu, a použijte `--expected redis`. Kontrola přečte vygenerované komponenty Arc pro schvalování, znovu ověří doklad SBOM knihoven a vypíše hashe souborů balíčku. Pro doklad vydání uložte pozorování spolu s přesnou revizí zdroje a digestem podepsaného obrazu. Chování běžící služby ověřte samostatně testem restartu.

### Zopakování lokálního důkazu restartu

`approval_restart_e2e.py` se spouští ručně. Žádná úloha CI ho nespouští, úspěšný build proto o restartu ani převzetí provozu nic nevypovídá. Než se o výsledek opřete, spusťte test nad přesnou revizí a výsledek zaznamenejte. CI ověřuje samotné úložiště na skutečném PostgreSQL: přechody stavů, vypršení platnosti, limit čekajících schválení, vazbu na požadavek, úklid a dohledávací dotaz.

Příkazy spusťte z kořene repozitáře s lokálním Dockerem na unixovém socketu, Javou, OPA a Pythonem s knihovnami PyYAML a cryptography. Nejprve stáhněte obrazy podle digestů, sestavte variantu s PostgreSQL a spusťte test:

```sh
python3 openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py --images | xargs -n1 docker pull
OPENBANK_APPROVAL_STORE=postgres QUARKUS_PROFILE=restart-proof ./gradlew :openbank-domestic-payment:quarkusBuild
python3 openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py
```

Test používá dočasné PostgreSQL, Valkey, Redpandu a Temporal na loopbacku. Spouští dva fast-jar procesy s nasazovanou politikou OPA a syntetickými podepsanými tokeny. Po zastavení prvního procesu musí opakovaný požadavek vrátit stejné ID platby a čekající schválení musí zůstat dostupné jinému operátorovi. Důkaz pokrývá jeden záznam platby, jednu událost přijetí, jednu událost změny stavu a jeden workflow Temporal.

### Jak zopakovat lokální ověření restartu a zaúčtování v Ledgeru

Sestavte fast-jary tří navazujících služeb a spusťte stejný test v režimu Ledger. Použijte také variantu fast-jaru Domestic Payment s PostgreSQL a obrazy infrastruktury z testu schvalování.

```sh
QUARKUS_PROFILE=restart-proof ./gradlew :openbank-transaction-service:quarkusBuild :openbank-ledger-service:quarkusBuild :openbank-balance-service:quarkusBuild
python3 openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py --ledger
```

Test odešle syntetickou platbu, dokud worker Domestic Payment neběží. Po zastavení procesu zapne druhý proces worker a přijme stejný požadavek s původním klíčem idempotence. Test ověří stejné ID platby, jedinou vypořádanou platbu, jedinou dokončenou transakci propojenou s platbou, jeden běh Temporal na službu a jediný zaúčtovaný zápis v Ledgeru. Po připsání 100 Kč plátci přes Ledger test ověří, že se po odepsání 40 Kč promítne přes Redpandu účetní zůstatek 60 Kč. Lokálně podepsané tokeny podléhají nasazovaným politikám OPA. Potvrzení clearingu, výsledek kontrol a metadata účtu poskytují lokální testovací služby.

### Jak zopakovat lokální převzetí provozu replikou PostgreSQL

S výše sestavenými artefakty spusťte schválení a zaúčtování do Ledgeru samostatně:

```sh
python3 openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py --failover
python3 openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py --failover --ledger
```

Test vytvoří dočasnou fyzickou repliku z připnutého obrazu PostgreSQL. Počká, až replika zpracuje WAL potvrzený primárem, a ověří, že má čekající schválení i platbu. První JVM Domestic Payment zůstane spuštěná. Test ukončí primár, výslovně povýší repliku a přesměruje na ni lokální databázový endpoint. Schvalovatel po přepnutí přečte čekající schválení přes původní JVM. Scénář schválení ho jednou využije se dvěma odlišnými identitami. Scénář Ledger poté spustí druhou JVM s platebním workerem a ověří, že opakování vede k jediné vypořádané platbě a jednomu odpovídajícímu zápisu.

Výsledek měří dobu od ukončení primáru do připravenosti repliky k zápisu a následnou dobu do přečtení schválení přes původní JVM. Automatické převzetí ověřuje níže uvedený lokální test CloudNativePG. Dobu výpadku a možné ztráty dat při asynchronní replikaci je třeba změřit v cílovém prostředí.

### Jak lokálně ověřit automatické převzetí provozu v CloudNativePG

Test zastaví celý worker vyhrazeného lokálního clusteru KIND. Použijte stejnou sestavu fast-jarů a obrazy jako u ověření restartu. Příkazy níže používají KIND 0.30.0. Vygenerovaná konfigurace vychází z nasazovaného clusteru se dvěma asynchronními instancemi, stejným obrazem PostgreSQL a povinným oddělením instancí na různé uzly. Pro lokální běh použije místní úložiště a vynechá cloudové zálohy a PodMonitor.

```sh
(
set -eu
proof_docker_host=${DOCKER_HOST:-$(docker context inspect --format '{{.Endpoints.docker.Host}}')}
case "$proof_docker_host" in unix:///*) ;; *) exit 1 ;; esac
export DOCKER_HOST=$proof_docker_host
unset DOCKER_CONTEXT
proof_dir=$(mktemp -d)
cnpg_cluster=openbank-cnpg-proof$(date +%s)
proof_script=openbank-domestic-payment/src/test/scripts/approval_restart_e2e.py
cat > "$proof_dir/kind.yaml" <<'YAML'
kind: Cluster
apiVersion: kind.x-k8s.io/v1alpha4
networking:
  apiServerAddress: "127.0.0.1"
nodes:
- role: control-plane
  extraPortMappings:
  - containerPort: 30432
    hostPort: 0
    listenAddress: "127.0.0.1"
- role: worker
- role: worker
YAML
kind create cluster --name "$cnpg_cluster" --kubeconfig "$proof_dir/kubeconfig" \
  --config "$proof_dir/kind.yaml" \
  --image kindest/node:v1.34.0@sha256:7416a61b42b1662ca6ca89f02028ac133a309a2a30ba309614e8ec94d976dc5a
trap 'kind delete cluster --name "$cnpg_cluster" --kubeconfig "$proof_dir/kubeconfig"' EXIT
cat > "$proof_dir/operator.yaml" <<'YAML'
nodeSelector:
  node-role.kubernetes.io/control-plane: ""
tolerations:
- key: node-role.kubernetes.io/control-plane
  operator: Exists
YAML
helm install cnpg cloudnative-pg --repo https://cloudnative-pg.github.io/charts \
  --version 0.29.1 --namespace cnpg-system --create-namespace --wait -f "$proof_dir/operator.yaml" \
  --kubeconfig "$proof_dir/kubeconfig" --kube-context "kind-$cnpg_cluster"
python3 "$proof_script" --cnpg-fixture | \
  kubectl --kubeconfig "$proof_dir/kubeconfig" --context "kind-$cnpg_cluster" apply -f -
kubectl --kubeconfig "$proof_dir/kubeconfig" --context "kind-$cnpg_cluster" -n payments \
  wait cluster/domestic-payment-db --for=condition=Ready --timeout=180s
python3 "$proof_script" --cnpg-kubeconfig "$proof_dir/kubeconfig" --ledger
)
```

Pro každý běh použijte nový cluster. Bez `--ledger` test dokončí zachované schválení s jiným schvalovatelem. Před vyvoláním výpadku ověří vlastnictví lokálních uzlů v Dockeru, samostatný kubeconfig, označení testovacího namespace a obě zapisovací služby spravované CNPG. Počká na přehrání potvrzené platby a čekajícího schválení na replice. Pak zastaví pouze worker s primární instancí a nechá CNPG povýšit repliku. Adresa aplikace na loopbacku zůstává stejná. Výstup měří zvlášť čas přechodu na zapisovatelnou repliku a opětovné připojení původního JVM. Naměřené hodnoty platí pro tento lokální běh s předem přehrátým WAL. Doba výpadku a okno možné ztráty dat při asynchronní replikaci závisejí v nasazení na konkrétním prostředí.

## Platební limity před odesláním (ADR-0374)

Ve výchozím stavu vypnuto: `OPENBANK_DOMESTIC_PAYMENT_LIMITS_ENABLED`. Zapněte až ve chvíli, kdy account-service rezervace obsluhuje a má nastavené výchozí limity, protože bez nich se odmítne každá platba. Řetězec přijetí k tomu zapnutý být nemusí.

Po kontrole účtu plátce si `submitScheme` v account-service rezervuje částku platby pod jejím id. Převody mezi vlastními účty jednoho zákazníka se neomezují.

- **Rezervováno**: platba pokračuje. Rezervace se potvrdí, jakmile je uložené přijetí schématem.
- **Nad limitem na platbu nebo na den, nebo v jiné měně než je měna účtu**: platba končí `REJECTED` s `AMOUNT_LIMIT_EXCEEDED` a neodešle se.
- **Žádná použitelná odpověď** (timeout, chyba, nenastavené limity): platba se neodešle. Zeptá se znovu stejně jako kontrola účtu plátce a poslední pokus ji zamítne s `TECHNICAL_ERROR`.

Částka se uvolní jen tehdy, když platba nikdy neodešla nebo ji schéma odmítlo. Dokud je výsledek nejasný nebo se platba ještě může odeslat, zůstává rezervovaná.

Neúspěšné potvrzení nebo uvolnění na platbě nic nemění. Rezervace zůstane otevřená a částka se ten den dál počítá. Eviduje to `openbank_payment_limit_settlement_failures_total{rail="DOMESTIC"}`. Odpovědi počítá `openbank_payment_limit_answers_total{rail="DOMESTIC",outcome="reserved|over_limit|other_currency|unavailable"}`.

Návrat zpět: přepínač vypněte. Rezervace, které jsou ještě otevřené, tak zůstanou; ovlivňují jen den, kdy vznikly.

## Nezávislá kontrola čekající žádosti

**Rozsah kontroly.** `domestic-payment.transitionStatus`.

Ověřte domácí platební příkaz a požadovaný cílový stav. Skutečný výsledek porovnejte se záznamem platební služby.

Na adrese `/api/v1/domestic-payments/approvals/{id}/review` použijte UUID žádosti z této služby.
Schvalovatel potřebuje jednu z rolí `ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`, interaktivní přihlášení
zaměstnance, silné ověření a ověřenou totožnost. Od zadavatele se musí
lišit účet i fyzická osoba. Služba pro GET ověřuje `domestic-payment.approval.read`
a pro PATCH `domestic-payment.approval.decide`. Samotná role k vyřízení nestačí.

1. Pomocí GET načtěte jednu žádost ve stavu `PENDING`. Zkontrolujte cíl
   a celé zadání v `approval.summary`. Při chybějících, zkrácených nebo
   skrytých údajích kontrolu zastavte.
2. V administraci připraví hlas nástroj `admin.approvals.domesticPaymentDisposition`. Relace musí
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
