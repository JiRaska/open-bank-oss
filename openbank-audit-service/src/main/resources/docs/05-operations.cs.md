# Operations

## Build

```
./gradlew :openbank-audit-service:build           # kompilace + testy
./gradlew detekt ktlintCheck koverVerify build    # lokální gate před PR
```

Build je fast-jar (nikdy uber-jar — viz GitOps pravidla v root CLAUDE.md). Generický image build přes `openbank-infra/scripts/build-push-service.sh openbank-audit-service` (host-side `quarkusBuild`, pak Docker COPYne `quarkus-app/`).

- **Release osa:** `version.txt` (aktuálně `0.3.0`), vlastní release-please z Conventional Commits — neupravuj ručně.
- **API osa:** `openapi.yaml: info.version` (`1.0.0`); major == `openbank.api.version` == `/api/v1` (ADR-0048).

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Runtime konfigurace

| Oblast | Hodnota | Zdroj |
|---|---|---|
| App HTTP port | `8113` | `quarkus.http.port` |
| East-west mTLS port | `8443` (certifikát z privátní CA `audit-service-internal-tls`, klientský certifikát povinný; jen `%prod`) | env `QUARKUS_HTTP_SSL_*`, `quarkus.http.ssl.client-auth` (build time) |
| Management port | `8085`, root-path `/q` | `quarkus.management.*` |
| Datasource | `postgresql://localhost:5432/openbank_audit` | `quarkus.datasource` |
| Flyway | `migrate-at-start: true`, 10 connect retries | `quarkus.flyway` |
| Kafka bootstrap | `localhost:29092` (lokálně) | `quarkus.smallrye-reactive-messaging.kafka` |
| Vstupní kanál | `audit-events-in`, group `audit-service`, `auto.offset.reset=earliest` | `mp.messaging.incoming` |
| OIDC | `…/realms/openbank`, client `openbank-services` | `quarkus.oidc` |
| OTel | OTLP `http://localhost:4317` | `quarkus.otel` |
| Rate limit | zapnuto, max 200 concurrent | `openbank.rate-limit` |
| Auditní kotvy (ADR-0031 D5, ADR-0403 D5) | `signer` hmac (dev) / kms; `format` `classical` (výchozí) nebo `dual` (ECDSA + ML-DSA-87). `dual` vyžaduje nový klasický klíč v `kms-key-id` uvedený v `dual-required-key-ids`, starý klíč v `legacy-kms-key-id` a `ml-dsa-kms-key-id`; `signing-required` musí být `true`; `ml-dsa-trusted-key-ids` drží vyřazené ML-DSA klíče ověřitelné a je povinné, jakmile existuje dvojitě podepsaná kotva | `openbank.audit.anchor.*` (env `AUDIT_ANCHOR_*`) |

Listener 8443 slouží čtení důkazního balíku z lending-service (#11900), které nese token konkrétní osoby; HTTP/8113 zůstává pro stávající volající a sondy (`quarkus.http.insecure-requests: enabled`).

Secrets (`POSTGRES_PASSWORD`, `OIDC_CLIENT_SECRET`) nesou placeholdery `CHANGE_ME_LOCAL_DEV_ONLY`; produkce injektuje reálné hodnoty (Vault, ADR-0017). Placeholdery nikdy nešipuj.

## Serverless / workload tier (ADR-0057)

audit-service je event consumer se stálou, low-latency ingest povinností a 10letým durability mandátem. **Není** dobrý kandidát na scale-to-zero: studený consumer by zaostával za audit streamem a riskoval zmeškání/zpoždění regulované evidence. Klasifikuj jako workload **always-on (warm) tier** podle [ADR-0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md); samotné read API by scale-down sneslo, ale Kafka consumer by měl zůstat rezidentní. (Přesný štítek tieru se nastavuje v konfiguraci FinOps klasifikátoru, ne v této službě.)

## Health probes

SmallRye Health je na management portu:

- **Liveness:** `GET :8085/q/health/live`
- **Readiness:** `GET :8085/q/health/ready` — zahrnuje datasource a Kafka konektivitu.

Metriky: `GET :8085/q/metrics` (Prometheus). Docs: `:8085/q/openbank/docs` (tato dokumentace). Tracing: OTLP do collectoru.

## SLO

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Indikátor | Cíl (návrh) |
|---|---|
| Ingest lag (událost → uloženo) | p99 < 5 s při nominální zátěži |
| Latence read API `GET /entries/{id}` | p99 < 300 ms |
| Dostupnost (read API) | 99,9 % |
| Durability (žádné ztracené audit události) | 100 % — kryto `earliest` replay + neměnný store |
| RTO / RPO | RTO 15 min / RPO 0 pro commitnuté řádky (Kafka replay kryje in-flight) |

## Runbooky

### Consumer lag / události se neobjevují
1. Zkontroluj readiness na `:8085/q/health/ready` (běží Kafka?).
2. Prohlédni lag consumer group `audit-service` na brokeru.
3. Logy jsou JSON (`quarkus.log.console.json`); `AuditConsumer` loguje `Failed to record audit entry` s prvními 200 znaky případného poison payloadu — hledej to. Poison messages jsou spolknuty (offset postoupí), takže trvalé mezery ukazují na parse/DB chybu, ne na back-pressure.
4. Pro backfill po výpadku určuje dosah replay `auto.offset.reset=earliest` consumeru plus retention topiku.

### DB / migrace
- `migrate-at-start` spustí Flyway při bootu. Při checksum mismatch (migrace změněna po aplikaci) dočasně nastav `QUARKUS_FLYWAY_REPAIR_AT_START=true`, pak odeber, jakmile se DB usadí (Flyway pravidlo v root CLAUDE.md). Aplikovanou migraci nikdy nepřepisuj.
- `relation "<table>_seq" does not exist` ⇒ chybí V4 sekvence; spusť migrace znovu.

### Překvapení z neměnnosti
- `UPDATE`/`DELETE` nad `audit_entries` vracející "0 rows affected" je **očekávané** — pravidla `DO INSTEAD NOTHING` tiše no-op. Nepokoušej se "opravit" data na místě; místo toho připoj kompenzační záznam.

## Deploy

GitOps přes ArgoCD (manifesty v `gitops/`). Při merge-konfliktu image tagů ber `--ours` pro image řádky (root CLAUDE.md). Commity musí být podepsané GPG-registrovaným e-mailem.

## Auditní stopa sazeb ČNB

Auditní konzument odebírá `openbank.fx.cnb-policy-rate.published` spolu s ostatními FX topicy. Při úpravách odběru ponechte tento topic v konfiguraci `audit-events-in`: nově publikovaná i opravená sazba pak prochází stejnou archivovanou auditní cestou jako ostatní obchodní události. Pokud záznamy chybí, před opakováním odběru zkontrolujte lag skupiny auditního konzumenta a retenci topicu.

## Nezávislá atestace kotev

Týdenní/manuální workflow exportuje nejvýše 200 posledních kotev přes mTLS listener pomocí dedikovaného klienta `github-audit-anchor-attestation` a akce `audit.anchors.export`; potom je ověří veřejnými klíči získanými přímo z AWS KMS. Úplný postup provisioning a evidence je v runbooku [Independent audit-anchor verification](../../../../docs/runbooks/0014-independent-audit-anchor-verification.md#8-ci-attestation--the-verifier-against-a-live-export).

**Live stav: neověřeno.** AWS OIDC/IAM, provisioning Keycloaku a certifikátů, kontroly nasazené autorizace a sítě, počáteční běh na přesném commitu ani post-rotační/revokační důkazy nebyly dokončeny. Offline testy, security schválení a samotná existence workflow neprokazují live ověření, nasazení ani regulatorní assurance.

## Identita volajícího na mTLS listeneru

Auditní API v produkci používá bearer autentizaci na HTTP i mTLS listeneru. Důvěryhodný klientský certifikát je podmínkou TLS spojení, ale nenahrazuje bearer token volajícího. Bez bearer přihlašovacích údajů API vrací HTTP 401; role endpointu a OPA nadále rozhodují, co smí přihlášený volající číst. Test parity listenerů načítá produkční konfiguraci a přes skutečné HTTP ověřuje přístup bez certifikátu, pouze s certifikátem i s platným bearer tokenem.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Přepsání consumer group pro Kafka

Consumer group id a offset reset pro Kafka kanály této služby nejsou v `application.yaml` nastaveny jako YAML klíče, protože SmallRye Config uvozuje klíče s tečkou a konektor je nikdy nenačte. Dodává je ConfigMap s přepsáním ve formě properties souboru, načítaný přes `QUARKUS_CONFIG_LOCATIONS`. Referenčním vzorem je kanál `party-events-in` ve službě card-issuance-service; komentáře v `application.yaml` na něj odkazují. Jde pouze o změnu dokumentace a komentářů. Žádná hodnota konfigurace ani chování za běhu se nemění.

## Platby treasury a vlastní převody banky v auditním proudu

Konzument odebírá také `openbank.treasury.payments` (uvolnění vlastních plateb banky, připsané
treasury-service) a `openbank.swift.institution-transfers` (stav vlastních převodů: ACCEPTED, SENT,
SETTLED, REJECTED, připsané swift-service). Obě témata jsou na peněžní cestě. Nové téma nemá
potvrzený offset, první odběr ho proto čte od začátku retence.

## Změny registru TPP v auditním proudu

`openbank.psd2.payment.events` nese každý krok platby zadané třetí stranou (`PSD2_PAYMENT_*`): TPP, souhlas,
schválení a výslednou platbu. Zdrojem je psd2-service.

Consumer odebírá také `openbank.tpp.registry.event` (`TPP_REGISTERED` / `TPP_BLACKLISTED`, připsané
tpp-registry-service). Auditní KafkaUser má na topiku oprávnění Read. Nové odebírání nemá uložený offset,
takže poprvé čte topik od začátku retence (#13177).

## Proud provenience agentů (D5)

Kanál `agent-audit-events-in` odebírá téma `openbank.agent.audit.events` s AI-atribučními událostmi z agent-service a připisuje je do auditního úložiště. Nasazený Deployment nastavuje `AUDIT_AGENT_AUDIT_KAFKA_ENABLED=true`; výchozí hodnota v `application.yaml` zůstává `false`, takže lokální běh a testy bez brokeru zůstávají fail-closed. Consumer group je `audit-service-agent-provenance` a offset reset `earliest`, obojí z override ConfigMapy.

`AgentAuditConsumer` potvrdí záznam až po commitu do auditního úložiště. Při chybě dělá NACK místo rethrow, protože handler používá ruční potvrzování a vyhozená výjimka by zrušila Kafka zdroj místo zaparkování záznamu. Kanál používá `failure-strategy: delayed-retry-topic` (viz níže); poison a záznamy, které vyčerpají opakování, končí v tématu `openbank.dlq.audit.agent-audit-events-in`. Opakované doručení již uloženého id události se deduplikuje.

Oba auditní kanály používají failure strategii SmallRye `delayed-retry-topic`. Selhání zápisu způsobené nedostupnou infrastrukturou (zavřený reaktivní pool spojení při vypínání (`HR000092`), odmítnuté spojení nebo SQLSTATE vypínání či spojení Postgresu) se NACKuje bez přepsání tématu. Strategie záznam znovu publikuje do dalšího retry tématu (`openbank.retry.audit.<kanál>_retry_10000`, `_60000`, `_600000`; poslední se opakuje), původní záznam potvrdí, takže zdrojová partition pokračuje, a po prodlevě ho znovu zpracuje. Restart podu není potřeba. Po 25 pokusech nebo 4 hodinách od prvního zpracování záznamu (`delayed-retry-topic.timeout`) jde záznam do DLQ kanálu. Každé jiné selhání je poison: NACKuje se s tématem DLQ jako přepsáním a jde rovnou do DLQ bez opakování. Klasifikace je pouze podle typu výjimky a SQLSTATE (`TransientInfrastructureFailure` v libs-runtime), nikdy podle textu zprávy. Retry témata jsou deklarována v `components/kafka/kafka-retry-topics.yaml` a KafkaUser `audit-service` má Read, Write a Describe na prefix `openbank.retry.audit.`. Limit 4 hodiny pokrývá realistický výpadek databáze (failover, obnova); delší výpadek pošle záznamy do DLQ a níže uvedený runbook je přehraje.

#### Přehrání záznamů z DLQ

Záznamy se do DLQ dostanou buď jako poison, nebo když výpadek úložiště přesáhne limit opakování. Po odstranění příčiny je přehrajte zpět do zdrojového tématu. Přehrání je idempotentní: `agent-audit-events-in` ukládá podle producentova `eventId` a `audit-events-in` podle hlavičky `ce-id` (nebo původní adresy záznamu, pokud producent `ce-id` neposlal). Hlavičky proto musí cestovat se záznamem. Legacy záznam bez `ce-id` dostane při přehrání NOVOU identitu, takže před přehráním ověřte, že řádek ještě neexistuje.

```bash
# 1. Nejprve prohlédnout bez commitu offsetů (jeden záznam na řádek: hlavičky, klíč, hodnota).
kafka-console-consumer.sh --bootstrap-server "$BROKER" --consumer.config client.properties \
  --topic openbank.dlq.audit.agent-audit-events-in --from-beginning --timeout-ms 10000 \
  --property print.headers=true --property print.key=true --property key.separator=$'\t' \
  --property headers.separator=, > dlq-agent.tsv

# 2. Přehrát do zdrojového tématu se zachováním klíče a hlaviček.
kafka-console-producer.sh --bootstrap-server "$BROKER" --producer.config client.properties \
  --topic openbank.agent.audit.events \
  --property parse.headers=true --property parse.key=true --property key.separator=$'\t' \
  --property headers.delimiter=$'\t' --property headers.separator=, < dlq-agent.tsv
```

To je bezpečné pro `openbank.agent.audit.events`, protože audit-service je jeho jediný konzument (agent-service a flaky-test-hunter do něj jen produkují). `openbank.dlq.audit.audit-events-in` takto NEpřehrávejte: legacy kanál odebírá sdílená doménová témata (ledger, platby, …) a znovupublikování do nich spustí znovu všechny ostatní konzumenty. Legacy záznamy z DLQ vyžadují cílené přehrání jen do audit-service, které zatím neexistuje (#17809). Záznamy, které po přehrání skončí v DLQ znovu, jsou skutečný poison.
