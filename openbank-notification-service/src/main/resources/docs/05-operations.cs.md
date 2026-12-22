# Provoz

## Build & běh

```bash
# Build (lokálně, fast-jar — nikdy uber-jar)
./gradlew :openbank-notification-service:quarkusBuild

# Běh v dev módu (live reload; OIDC vypnuté, mailer mockovaný)
./gradlew :openbank-notification-service:quarkusDev

# Lokální gate před PR
./gradlew detekt ktlintCheck koverVerify build
```

Generický build image: `openbank-infra/scripts/build-push-service.sh notification-service` (nejdřív host-side `quarkusBuild`, pak Docker COPY `quarkus-app/`).

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Endpointy

| Cesta | Port | Účel |
|---|---|---|
| `/api/v1/notifications/...` | 8112 | čtení notifikací |
| `/api/v1/devices` | 8112 | registr push device tokenů |
| `/api/v1/ops/dispatch/...` | 8112 | break-glass řízení výpravy |
| `/api/v1/info` | 8112 | ServiceInfoResource (build metadata) |
| `/api/docs` | 8112 | Swagger UI |
| `/q/openapi` | 8085 / 8112 | OpenAPI specifikace |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (tato dokumentace) |
| `/q/health` | 8085 | liveness + readiness |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Vyhrazené **management rozhraní** je zapnuté na portu **8085** (`quarkus.management`) a nese health, metriky a docs; business API je na **8112**. (Management je pod test profilem vypnutý.)

## Konfigurace

| Env var | Default | Účel |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | heslo DB — **v produkci NUTNO přepsat přes Vault** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret |
| `SLACK_WEBHOOK_ENABLED` | `false` | zapnutí oversight webhooku (ADR-0059) |
| `SLACK_WEBHOOK_URL` | (nenastaveno) | Slack incoming-webhook URL — injektováno z Vaultu, nikdy v gitu |
| `OPENBANK_NOTIFICATION_WEBHOOK_TEAMS_ENABLED` | `false` | zapnutí Teams oversight webhooku |
| `OPENBANK_NOTIFICATION_WEBHOOK_TEAMS_URL` | (nenastaveno) | URL Teams webhooku — injektovat z Vaultu, nikdy neukládat do gitu |
| `OPENBANK_NOTIFICATION_EGRESS_ALLOWED_HOSTS` | `hooks.slack.com,oauth2.googleapis.com,fcm.googleapis.com` | přesné hosty oddělené čárkou pro Slack, Teams a FCM; před zapnutím Teams přidat host daného tenanta |
| `FCM_ENABLED` | `false` | zapnutí FCM push adaptéru |
| `FCM_SERVICE_ACCOUNT_JSON` | (nenastaveno) | FCM service-account JSON (Vault) |
| `FCM_PROJECT_ID` | (nenastaveno) | volitelné, fallback z JSON |
| `APNS_ENABLED` | `false` | zapnutí APNs push adaptéru |
| `APNS_KEY_ID` / `APNS_TEAM_ID` / `APNS_BUNDLE_ID` | / / `tech.openbank.app` | APNs identifikátory |
| `APNS_PRIVATE_KEY` | (nenastaveno) | .p8 PKCS#8 EC klíč (Vault) |
| `APNS_SANDBOX` | `false` | true → APNs sandbox host |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata v `/api/v1/info` |

Push adaptéry a oversight webhooky jsou **ve výchozím stavu vypnuté**. Vypnutý push adaptér vrací `SKIPPED` bez odeslání; nejde o přijatou zprávu. Vypnutý webhook vrací false. Přihlašovací údaje jsou za běhu injektované z Vaultu přes ExternalSecret — nikdy commitnuté. Před zapnutím Teams přidejte přesný host tenanta do seznamu povolených hostů; nepovolený host se odmítne bez odeslání požadavku.

## Health checky

- **Liveness:** `/q/health/live` (port 8085) — JVM + ArC. Restart podu při selhání.
- **Readiness:** `/q/health/ready` — reaktivní DB spojení. Flyway na startu opakuje připojení 10× po 2 s.

## Serverless / workload tier (ADR-0057)

notification-service je řízená událostmi a nárazová (reaguje na upstream události), což z ní dělá kandidáta pro **scale-to-zero / scale-from-zero** workload tiery [ADR 0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md). Výhrady specifické pro tuto službu:

- `@Scheduled` outbox tick (každých 5 s) a trvalá Kafka consumer subscription znamenají, že **nejde** o čistě request-driven HTTP workload — scale-to-zero musí počítat s tím, že consumer group drží přiřazenou partition. Klasifikace tieru je **TBD** do běhu FinOps klasifikátoru.

## SLO

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Měření |
|---|---|---|
| Dostupnost | 99,5 % | Prometheus `up{service="notification-service"}` |
| Consumer lag | < 5 s | lag consumer-group na `openbank.notification.requests` |
| Úspěšnost doručení e-mail/push | best-effort (ne peněžní cesta) | rozložení `notifications.status` |
| Tick výpravy outboxu | každých 5 s, batch 25 | `NotificationOutboxDispatcher` |
| Chybovost (REST) | < 0,5 % 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooky

### Notifikace se nedoručují

1. Je výprava zastavená? `GET /api/v1/ops/dispatch` — pokud `state=HALTED`, operátor sáhl po break-glass. Obnovte přes four-eyes (`/resume/propose` + *jiný* aktér `/approve`).
2. Zkontrolujte consumer lag na `openbank.notification.requests`; zkontrolujte logy `NotificationConsumer` na parse/processing chyby.
3. EMAIL zaseknutý v `PENDING`/`FAILED`? Ověřte SMTP (`quarkus.mailer.*`); v dev je mailer mockovaný.
   Který kanál drží řádky bez výsledku, ukáže `openbank_notification_pending_stale_by_channel{channel=...}`: řádky PENDING starší než 15 minut rozdělené podle kanálu (`EMAIL`, `PUSH`, `INBOX` a `OTHER` pro uložený kanál, na který se už nedoručuje, např. zrušené `SMS`/`IN_APP`). Součet kanálů odpovídá `openbank_notification_pending_stale`. Hodnota `-1` znamená, že dotaz selhal, ne nula řádků. Čtení produkční tabulky není potřeba.
   Migrace V21 uzavřela řádky PENDING, které nic nemohlo dokončit: zrušený kanál jako `FAILED`/`channel_retired` a jakýkoli jiný řádek PENDING starší než 30 dní jako `FAILED`/`outcome_unknown`. Řádek PENDING nic znovu neodesílá, takže starší řádek je k prošetření, ne rozeslání v běhu.
4. PUSH `FAILED` s "no active devices"? Party nemá žádné ACTIVE `device_tokens`, nebo jsou FCM/APNs adaptéry vypnuté (pak je push no-op SENT).

### Zastavení / obnovení výpravy (break-glass)

```bash
# Zastavení (jeden aktér)
curl -XPOST .../api/v1/ops/dispatch/halt -d '{"reason":"incident #123"}'
# Obnovení vyžaduje four-eyes:
curl -XPOST .../api/v1/ops/dispatch/resume/propose -d '{"reason":"cleared"}'   # aktér A
curl -XPOST .../api/v1/ops/dispatch/resume/{id}/approve -d '{"reason":"ok"}'    # aktér B (≠ A) → 422 pokud A==B
```

### Push tokeny jsou odmítány

Odmítnutí poskytovatelem (`UNREGISTERED` / `BadDeviceToken`) automaticky označí řádek `device_tokens` jako `INVALID`, takže vypadne z budoucího rozesílání. Žádná manuální akce; rostoucí počet INVALID signalizuje zastaralé instalace klienta.

### Poison message na topicu

Neparsovatelný payload se zaloguje a potvrdí (nezaklíní partition). Prozkoumejte zalogovaný payload; opravte producenta.

## Deploy / release

- Per-service path-scoped CI; release-please vlastní `version.txt` (aktuálně `0.4.0`) a changelog z Conventional Commits.
- CI běží testy proti izolovanému PostgreSQL na test JVM přes Testcontainers (#578); Kafka je v testech in-memory (jen `@Incoming` kanál), `@Scheduled` outbox tick je pod testem vypnutý.
- CD přes ArgoCD při bumpu image tagu (GitOps); u konfliktů image tagu berte `--ours`.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.
