# Provoz

## Build

```
./gradlew :openbank-analytics-sink:build          # pouze unit, bez infry (buildovatelné offline)
./gradlew :openbank-analytics-sink:build -PwithDocker   # spustí i Docker-backed adaptérové ITy
./gradlew detekt ktlintCheck koverVerify build     # lokální gate před PR
```

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

- **Tech:** Kotlin / Quarkus 3 LTS / JDK 25 (`jvmToolchain(25)`). Závislosti: SmallRye Reactive Messaging (Kafka), SmallRye Health, Micrometer/Prometheus, OpenTelemetry, OIDC, Scheduler, Fault Tolerance, kotlinx-coroutines.
- Výchozí task `test` je **pouze unit a bez infry** (zachovává příslib offline-buildovatelnosti); adaptérové ITy s `@Tag("integration")` (ClickHouse / Vault / Apicurio / S3) se samy přeskočí bez Dockeru a běží jen s `-PwithDocker`.
- **SBOM:** CycloneDX (`cyclonedxBom`, schéma 1.5, runtime classpath).

> **Poznámka k Dockerfile:** `openbank-analytics-sink/Dockerfile` je deklarativní stub. Stub službu nestaví; pipeline z něj čte řádek `EXPOSE`.

## Konfigurace (env)

Všechny externí závislosti jsou **opt-in** přes env, výchozí jsou offline no-op/logging bindingy:

| Oblast | Klíčové env proměnné | Výchozí |
|---|---|---|
| Cíl sinku | `ANALYTICS_SINK_TYPE` (`clickhouse`), `CLICKHOUSE_URL/DB/USER/PASSWORD` | LoggingAnalyticsSink (offline) |
| Rekonciliace | `ANALYTICS_RECONCILE_CRON` (`0 30 2 * * ?`), `ANALYTICS_RECONCILE_SOURCE_BACKEND` (`http`), `..._ENDPOINTS` | jen sklad, bez zdroje |
| Backfill | `ANALYTICS_BACKFILL_CHUNK` (`PT24H`) | — |
| Schema governance | `ANALYTICS_SCHEMA_BACKEND` (`apicurio`), `ANALYTICS_SCHEMA_KNOWN`, `ANALYTICS_SCHEMA_STRICT` | config katalog, brána otevřená |
| Výmaz | `ANALYTICS_ERASURE_BACKEND` (`vault`), `ANALYTICS_VAULT_*` | NoOpCryptoErasure |
| Zákaznický MCP ingest | `ANALYTICS_MCP_INGEST_ENABLED` | `false`; při zapnutí startup guard vyžaduje Vault + trvalé ClickHouse bindingy |
| WORM | `ANALYTICS_WORM_BACKEND` (`s3`), `ANALYTICS_WORM_S3_*` | zrcadlo/logging |
| Rezidence | `ANALYTICS_RESIDENCY_REGION` (`eu-north-1`), `..._ALLOWED`, `..._ENFORCE` (`true`) | vynuceno |
| Auth | `OIDC_CLIENT_SECRET` | dev placeholder (blokován v prod) |

## Deploy & FinOps tier

- **Mimo request-path** (asynchronní Kafka konzument + nízkoprovozní operátorský REST), takže služba je **kandidátem na scale-to-zero** podle ADR-0057. FinOps klasifikátor čte naměřené signály (Kafka consumer lag + active fraction, HTTP idle ratio, využití CPU/replik) a doporučí tier; páka zpět na `min>0` je naměřený zásah do p95 SLO. Tier je **unclassified/declared v CI**, ne ručně tvrzený (TBD do výstupu klasifikátoru).
- **Guardrail:** při scale-to-zero musí být Kafka consumer lag dohnán v rámci RPO; alert `AnalyticsSinkConsumerBacklog` (níže) hlásí sink, který nedrénuje.

## Health probes

- **Readiness:** specifická readiness kontrola ingestu záměrně neexistuje (#19268). Předchozí četla stáří poslední události (`now - occurredAt`) a počet karanténovaných zpráv. Stáří události je stáří *jedné* události: přehraná nebo zpožděná událost ho udělala obří i u zcela dohnaného sinku a jedinou repliku srazila na `0/1` až do restartu, zatímco sink, který přestal konzumovat, si nechal poslední malou hodnotu a zůstal Ready. Počet karanténovaných zpráv se v rámci procesu nikdy nesnižuje. Readiness odpovídá na „umí tento pod obsluhovat a ingestovat“; zastaralost a karantény jsou alerty (níže). Hodnoty jsou gauge v sekci Telemetrie. Regresní test (`AnalyticsSinkBootSmokeIT`) ingestuje starou událost a velký počet karanténovaných zpráv a vyžaduje, aby `/q/health/ready` zůstalo 200.
- **Zastavený nebo zaostávající sink (alert, ne probe):** `AnalyticsSinkConsumerBacklog` (`prometheus-rules-analytics-sink.yaml`) se spustí, když consumer-group lag skupiny `analytics-sink` (a záložní skupiny `openbank-analytics-sink`) za 30 minut nikdy neklesl na nulu, nebo když skupina `analytics-sink` jako celek nemá žádnou lag řadu, zatímco Kafka exporter běží (chybějící jednotlivý partition se nezjistí). Pro výpadek ClickHouse se nespouští, ten se projeví růstem DLQ. Klidné období (lag přesně nula) ho nikdy nespustí. Používá `kafka_consumergroup_lag` z brokeru, ne stáří události ani čas od posledního ingestu.
- **Karanténované záznamy (alert):** `AnalyticsSinkQuarantinedRecords` se spustí, když `openbank_analytics_dead_letter_total` za posledních 30 minut vzrostlo (gauge per proces; restart na 0 je tichý, záznam po restartu je vidět) a sám zmizí: asi 30 minut po novém záznamu na běžícím podu, asi 10 minut, když záznam už byl při prvním scrapu podu (historii drží počet a `dead_letter_events`). Existuje proto, že karanténované zprávy se ackují a nikdy nedojdou do Kafka DLQ, takže je nevidí ani consumer lag, ani alerty `DeadLetterTopic*`. Počítá se: nezpracovatelný payload, neznámé schéma, party-bearing událost bez party. Zatím se nepočítají dvě karanténní cesty volitelného MCP channel consumeru.
- **Telemetrie (jen reporting):** `openbank_analytics_ingest_lag_seconds` je **stáří poslední ingestované události** (`now - occurredAt`, `-1` před první událostí). Není to consumer lag a mění se jen s další událostí. `openbank_analytics_last_ingest_epoch_ms` je čas posledního ingestu a `openbank_analytics_dead_letter_total` počet zpráv karanténovaných tímto procesem od startu (po restartu se nuluje).
- **Liveness:** standardní SmallRye Health.
- **Startup:** `DataResidencyValidator` přeruší boot, pokud `residency.region` není na allow-listu (při `enforce=true`).
- **Endpointy:** management port 8086, root-path `/q` (`/q/health`, `/q/metrics`, `/q/openbank/docs`).

## Observabilita

- **Metriky:** Micrometer → Prometheus (`/q/metrics`).
- **Tracing:** OpenTelemetry OTLP → `http://...:4317`, `service.name=openbank-analytics-sink`.
- **Logy:** JSON console logging (`quarkus.log.console.json=true`) mimo dev.

## SLO (návrh)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl |
|---|---|
| Ingest freshness (consumer-group lag) | nulový lag aspoň jednou za 30 min (alert `AnalyticsSinkConsumerBacklog`) |
| Míra dead-letterů | hlásí `openbank_analytics_dead_letter_total`, alert `AnalyticsSinkQuarantinedRecords` a alerty DLQ topicu; readiness podle ní neblokuje |
| Rekonciliační drift | 0 nevysvětlených per-agregát verzních neshod při denním běhu |
| Dostupnost (operátorský REST) | best-effort — mimo money-path |

## Rollout, DLQ a rollback zákaznického MCP

Nový Kafka channel vyžaduje **dvě nasazení**, protože Argo aplikuje `analytics-sink-msg-override`
před novým image. Pojmenování channelu, který běžící image nezná, způsobí odmítnutí startu SmallRye
s SRMSG00071.

1. Consumer změna dodá kód, deklaraci `mcp-channel-in`, V18 schéma/replay plán, DLQ topic a Kafka ACL
   s `ANALYTICS_MCP_INGEST_ENABLED=false`. Záměrně **nepřidává** MCP klíče do `override.properties`.
   ACL pokrývá `openbank-analytics-sink` (dočasnou SmallRye fallback skupinu) i `analytics-sink-mcp`
   (cílovou skupinu).
2. Nechte sestavit a nasadit image obsahující channel. Ověřte skutečnou revizi podu/image, nikoli
   pouze stav Argo `Synced`.
3. Samostatný follow-up přidá do `override.properties`
   `mp.messaging.incoming.mcp-channel-in.group.id=analytics-sink-mcp` a
   `mp.messaging.incoming.mcp-channel-in.auto.offset.reset=earliest`; poté ověřte, že běžící consumer
   skutečně vstoupil do skupiny `analytics-sink-mcp`.
4. Aplikujte/ověřte V18 a potvrďte, že image byl sestaven s
   `openbank.analytics.erasure.backend=vault` a `openbank.analytics.sink.type=clickhouse`.
   `McpIngestPrerequisite` musí najít funkční držitele klíčů/shredder, trvalé `erased_subjects` a
   trvalý tool-call sink. Teprve potom nastavte `ANALYTICS_MCP_INGEST_ENABLED=true` a restartujte pod.

Existují dva různé failure stores. Malformed/superseded fakt se po redaktované karanténě ACKne
(otisk obsahu, žádný původní payload). Trvalý výpadek závislosti Vault/ClickHouse se NACKne a SmallRye
zapíše **původní** záznam do `openbank.dlq.analytics-sink.mcp-channel-in` s retencí 30 dní. Záznam
může obsahovat surové party UUID. Prohlížejte/přehrávejte jej pouze autorizovaným operátorským
procesem, nejprve obnovte selhavší závislost a před uplynutím retence vypořádejte všechny DLQ záznamy.
Malformed karanténu nepřehrávejte odhadováním redaktovaného těla; obnovte upstream záznam.

Rollback znamená nastavit `ANALYTICS_MCP_INGEST_ENABLED=false` nebo po vyřízení či zaparkování
rozpracovaných zpráv vrátit image. Nikdy jako rollback zkratku nemažte `erased_subjects`, Vault klíče
ani DLQ evidenci. Obnova warehouse musí před opětovným zapnutím ingestu zahrnout/rekonciliovat
tombstones vůči nezávislé evidenční stopě výmazů. Odebrání pouze follow-up group override vrátí
channel na fallback skupinu a změní vlastnictví offsetů; nenahrazuje vypnutí ingestu.

## Runbooky

- **Hlásí `AnalyticsSinkQuarantinedRecords`:** přečti `dead_letter_events.error` (obvyklá příčina: producent posílá neznámé nebo novější schéma, nebo party-bearing událost bez party), oprav producenta a pak přehraj `raw_payload` běžnou mapovací cestou.
- **Hlásí `AnalyticsSinkConsumerBacklog`:** zkontroluj lag Kafka consumer-group `analytics-sink` (`kafka_consumergroup_lag`), že consumer má přidělené partitiony, a jeho topic ACL; výpadek ClickHouse je jiný signál: selhaný zápis se zopakuje a pak se NACKne do `openbank.dlq.analytics-sink.analytics-events-in`, offset postoupí a lag zůstane nula, takže se projeví jako `DeadLetterTopicGrowing` (viz `docs/runbooks/dlq-undrained.md`; podrobnosti `docs/runbooks/analytics-sink-alerts.md`); při scale-to-zero ověř, že workload nastartoval a dohání. Readiness zůstává záměrně UP, takže Ready pod neznamená, že sink drénuje. Vysoké `openbank_analytics_ingest_lag_seconds` samo o sobě závada není (přehraná událost je ze své podstaty stará).
- **Rostoucí dead-lettery:** prozkoumej `dead_letter_events.error`; obvyklou příčinou je producent emitující neznámé/novější schéma. Po opravě producenta operátor přehraje `raw_payload` normální mapovací cestou. U zprávy, kterou nešlo zparsovat, obsahuje `raw_payload` jen topic, partition, offset a velikost (`bytes=`): přečti ji ze zdrojového topicu, dokud ji drží. Při `ANALYTICS_SCHEMA_STRICT=true` srovnej i katalog schémat (config nebo Apicurio).
- **Záznamy zaparkované v `openbank.dlq.analytics-sink.analytics-events-in`:** trvalé selhání zápisu sinku se NACKne a SmallRye zapíše původní záznam do tohoto topicu (key i value StringSerializer, explicitně v `application.yaml`, ověřeno `AnalyticsEventsDlqIT`), takže uložená hodnota jsou bajty producenta. Záznamy zaparkované PŘED touto opravou nesou hodnotu podruhé JSON-zakódovanou: pokud uložená hodnota začíná uvozovkou, před jakýmkoli přehráním odeber právě jednu vrstvu JSON stringu a `eventId` čti až po odebrání. Viz `docs/runbooks/dlq-undrained.md`.
- **Rekonciliační neshoda:** přečti `GET /api/v1/analytics/reconciliation/last`; spusť **backfill na čtyři oči** (`POST /backfill/proposals` → schválení jiným operátorem → execute) k zaplnění mezery; řádek `backfill_audit` je evidence.
- **GDPR žádost o výmaz:** `POST /api/v1/analytics/erasure`; očekávej buď crypto-shred, nebo doložené odmítnutí pod zákonným hold.
- **Integrity challenge:** přepočítej leaf hashe z `bronze_events` a ověř, že reprodukují každý `integrity_anchors.merkle_root` (autoritativní kopie ve WORM/S3 Object Lock).

## Opakované aplikování schématu warehouse

PostSync job používá generovaný plán příkazů místo historické posloupnosti migrací.
Po změně SQL vstupů jej obnov příkazem `python3 .github/scripts/clickhouse_replay_plan.py --write`.
Tabulky a doplnění sloupců/indexů předcházejí konečným definicím views v pořadí závislostí.
`CREATE OR REPLACE VIEW` opravuje i ručně odchýlené definice. Samostatný campaign doplněk musí
odpovídat přesné historické definici a nesmí přepsat novější autoritativní view.
CI a FinOps zachovávají oddělené vlastnictví tabulek.

Generovaný ConfigMap a aktualizovaný `REPLAY_PLAN_SHA256` v Jobu commituj společně do
kontrolované revize PR. Job obsahuje ručně spravované nastavení nasazení, proto jej merge train
při regeneraci nesmí nahradit. Pokud sestavení carrieru změní otisk, aktualizuj PR vůči aktuálnímu
`main`, přegeneruj oba soubory a před sloučením nech novou revizi zkontrolovat.

Každý příkaz se potvrzuje samostatně. Přerušený plán lze idempotentně opakovat; na již aktuálním
katalogu jeho prefixy zachovávají konečné definice views. Upgrade starého schématu je postupný,
nikoli atomické přepnutí. Rollback musí zachovat bezpečný plán nebo zastavit jeho aplikování do
připravení revidované dopředné opravy; návrat historického replay jobu obnoví dočasné starší views.
Plán nemaže tabulky ani obchodní řádky.

## Follow-upy (TBD)

- Zatím žádný verzovaný `openapi.yaml` + contract test (viz [03 — API](./03-api.md)).
- Žádný `version.txt` — služba **zatím není release component** (není v `release-please-config.json`); `build.gradle.kts` fixuje `0.1.0-SNAPSHOT`.
- Per-service `Dockerfile` zůstává deklarativní stub; runtime image skládá `Dockerfile.deploy`.

## Důkazy k vydání

Analytics sink načítá verzi sestavení ze souboru `version.txt`. Release Please vytváří značky komponenty ve tvaru `analytics-sink-v<verze>`. Vydávací workflow sestaví CycloneDX SBOM z přesného zdrojového kódu Gradle označeného tagem a u vydání na GitHubu zveřejní podepsaný balíček důkazů a oficiální doklad o původu SBOM. Kontrola celé flotily ověřuje balíček i identitu zdrojové revize. Evidence nasazení dál samostatně sleduje digest běžícího obrazu.
