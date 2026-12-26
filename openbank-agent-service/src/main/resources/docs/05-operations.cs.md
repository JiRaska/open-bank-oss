# Provoz

## Build

```
./gradlew :openbank-agent-service:build           # kompilace + testy
./gradlew detekt ktlintCheck koverVerify build     # lokální brána před PR
```

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

- **Balení:** fast-jar (nikdy uber-jar — Dockerfile.deploy COPYuje `quarkus-app/` na golden runtime). Generický build/push: `openbank-infra/scripts/build-push-service.sh openbank-agent-service` (host-side `quarkusBuild`, ne Gradle v Dockeru).
- **Image:** viz [`Dockerfile.deploy`](../../../../.github/workflows/Dockerfile.deploy) — fast-jar na golden runtime.
- **DB:** Flyway migrace `V1`–`V6` se aplikují při startu (fronta návrhů, kill-switch, audit outbox, merge záznamy — viz [04 — Data](./04-data.md)); obvyklé Flyway checksum/repair runbooky platí jako u jakékoliv JDBC služby.

## Konfigurace (prostředí)

| Proměnná | Default | Účel |
|---|---|---|
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | secret pro klienta `openbank-services` (resource server + odchozí client-credentials) |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | `http://localhost:8080/realms/openbank` | issuer Keycloak realmu |
| `OIDC_TLS_VERIFICATION` | `required` | profil `%dev` ho uvolní na `none` pro lokální Keycloak přes http |
| `AGENT_DEFAULT_MODEL` | `mock-echo` | default model id gateway |
| `AGENT_MODEL_ENDPOINT` | `http://litellm.ai-platform.svc:4000/v1` | base URL `openai-compat` backendu. Výchozí je in-cluster LiteLLM gateway, jediný workload, který smí komunikovat s hostovaným LLM providerem (ADR-0174/0175) — stejná hodnota, jakou nastavuje nasazení. Registrovaná model id jsou `model_name` gateway, ne id providera, takže přímá URL providera je neobsluhuje (#5736) |
| `AGENT_MODEL_API_KEY` | *(fallback na `GROQ_API_KEY`)* | klíč pro `openai-compat` backend. V nasazení jde o **virtuální** klíč LiteLLM, nikoli klíč providera (OpenBao/ESO — nikdy v gitu) |
| `GROQ_API_KEY` | *(prázdné)* | legacy/local-dev fallback předchozího, při přímé komunikaci s Groq |
| `AGENT_POLICY_ENFORCEMENT` | `advisory` | `advisory` (jen audit) nebo `block` (vynutit DENY) — ADR-0031 D9 |
| `OPENBANK_REDTEAM_GITHUB_TOKEN` | *(prázdné)* | token pro ADR-0404 router red-team nálezů; **chybí ⇒ routing vypnutý** (route vrátí `NOT_CONFIGURED`/`503`, nic se neodešle) |
| `OPENBANK_REDTEAM_REPO` | *(prázdné)* | `owner/repo`, kam se nález odešle; chybějící má stejný vypnutý/fail-closed efekt jako token |
| `OPENBANK_REDTEAM_GITHUB_API_BASE` | `https://api.github.com` | GitHub API base pro volání `repository_dispatch` |
| `BUILD_TIME`, `GIT_COMMIT` | `unknown` | provenience pro `/api/v1/info` |

Commitovaná konfigurace dodává pouze **offline `mock-echo`** provider, takže build a testy nepotřebují síť ani API klíč. Reálné backendy se přidávají jako položky `model-gateway.models` bez změny kódu.

## Porty

| Port | Účel |
|---|---|
| 8109 | aplikační HTTP (`/mcp`, `/agent/*`, `/api/v1/agent-merge-records`) |
| 8085 | management — `/q/health/*`, `/q/metrics`, `/q/openapi`, `/q/openbank/docs` (root-path `/q`) |

## Health probes

- **Liveness:** `GET /q/health/live` (SmallRye Health).
- **Readiness:** `GET /q/health/ready`.
- Obě na management portu 8085. Kubernetes probes míří na management port.

## Pozorovatelnost

- **Metriky:** Micrometer → Prometheus na `/q/metrics`.
- **Tracing:** OpenTelemetry (Quarkus extension); log formát nese `traceId` a `correlationId`.
- **AI pozorovatelnost:** každý completion modelu a rozhodnutí o volání nástroje je AI-atribuovaný audit event (viz [04 — Data](./04-data.md)); ADR-0031 D6 cílí na Langfuse nad OTel pro sledování approval-without-edit-rate (runtime, zatím ne v tomto modulu).

## Deploy & FinOps tier (ADR-0057)

- Cloud-agnostický substrát, GitOps přes ArgoCD, scale-to-zero defaultně pro nejnižší tier, který spouštěč služby dovolí ([ADR-0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md)).
- agent-service **není** money-path služba, takže **není** připnuta k vždy-zapnutému T0 tieru. Je spouštěna na požadavek (admin UI / MCP klient) bez závislosti na event-loopu, takže je kandidátem na **scale-to-zero** tier; skutečný tier je **odvozen z naměřeného provozu**, ne ručně přidělen, a brána declared-vs-measured to drží poctivé. (Přesný tier: odvozen v CI — zde TBD.)
- Bezstavová vrstva uvažování + žádný bankovní stav ⇒ studený start je levný; vlastní důkazní tabulky ([04 — Data](./04-data.md)) jsou obyčejná Postgres data bez doménového stavu, který by bylo po restartu třeba sladit.

## SLO (návrh)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Cíl | Target |
|---|---|
| Dostupnost MCP `tools/list` / `ping` | 99,9 % |
| `/agent/chat` p95 latence | ohraničeno model backendem; smyčka je omezena na 5 iterací × 512 output tokenů |
| Rozhodnutí policy-gate (OPA dosažitelná) | p95 < 50 ms |

Latenci chatové cesty dominuje upstream model; free Groq tier vynucuje rozpočet ~12k tokenů/min, proto jsou výsledky nástrojů oříznuty (`MAX_TOOL_RESULT_CHARS = 3000`). `ToolResultShaper` nejdřív zúží hlavní seznamové nástroje na klíčová pole, pak vypustí celé koncové řádky a modelu sdělí, kolik z kolika jich vidí. MCP klienti dál dostávají úplný výsledek.

## Runbooky

### Asistent říká „the model backend is temporarily unavailable"
Gateway degradovala s grácií při chybě modelu. Zkontrolujte: `AGENT_DEFAULT_MODEL`, přítomnost `GROQ_API_KEY` a stav backendu. Zpráva 429 / „rate-limited" znamená, že se spustil rozpočet tokens-per-minute free tieru — zkuste znovu za pár sekund.

### Asistent říká „those tools couldn't be reached"
Celé kolo nástrojů chybovalo (auth/konektivita). Ověřte: secret klienta OIDC `openbank-services`, URL downstream služeb (`quarkus.rest-client.*.url`) a že downstream služby běží. Smyčka po neúspěšném kole přestane nabízet nástroje a odpoví textem — to je záměr, ne pád.

### Každé volání nástroje je DENIED
Očekávané pod `advisory` jen pokud je nástroj nenamapovaný (deny-by-default) nebo na `/mcp` nebyl deklarován `X-Agent-Id`. Pod `block`: zkontrolujte, že OPA sidecar (8181) je dosažitelný a charter bundle z `agents.yaml` je načten. Pokud je **nedosažitelný sám PDP**, režim `block` nyní selže uzavřeně: každé volání nástroje je zamítnuto s výsledkem `pdp_unavailable_denied` (čítač `openbank.agent.policy.gate.decisions{outcome}`, ERROR log), včetně plánovaného oversight sweepu. Pod `advisory` volání nadále projde. Nastavte alert na tento výsledek a opravte OPA sidecar, aby se obnovila volání nástrojů.

### Zapnutí vynucení
Nastavte `AGENT_POLICY_ENFORCEMENT=block` v env deploye, jakmile je v cíli přítomen OPA sidecar. Není třeba redeploy kódu; kill-switch / charter změny žijí v `agents.yaml` + OPA bundle.

### Ingest zaznamenaného lidského merge (ADR-0031 fáze 3)
GitHub Actions workflow `record-agent-merge` postuje každý mergovaný PR agenta na `POST /api/v1/agent-merge-records` se servisním credential `ROLE_MERGE_RECORDER`. Ingest je idempotentní podle `prNumber`: znovu doručený webhook nic nevloží (`ON CONFLICT DO NOTHING`) a vrátí `200` s původním záznamem a `inserted=false`, **bez druhého auditního eventu**. Chybí-li merge v důkazech: nejdřív zkontrolujte log běhu workflow (zamítnutý nebo neautentizovaný POST tam selhává hlasitě), pak roli ingest credential a dosažitelnost Postgres služby.

## Směrování nálezů red teamu: zámky a čtyři oči

`POST /api/v1/redteam-findings/{id}/route` nález před odesláním zamkne v `agent_proposal.metadata` (`routing_claimed_at`), po úspěchu nastaví `routed_at` a při selhání zámek odstraní. Pokud pod zemře mezi zamčením a výsledkem, zámek zůstane; po **10 minutách** se považuje za zastaralý a další volání jej převezme, takže není třeba ruční oprava. Opakované nebo souběžné volání v tomto okně vrátí `409` a nic neodešle. Odeslání, které oprávněně trvá déle než 10 minut, by se po převzetí mohlo zopakovat. Chcete-li zopakovat nález s drženým zámkem, počkejte 10 minut; metadata ručně neupravujte.

Čtyři oči: autentizovaný subjekt, který nález vloží, se ukládá jako `metadata.emitted_by` a `ProposalService.decide()` tentýž subjekt jako schvalovatele odmítne (`409`, stejná chyba oddělení povinností jako u `proposed_by`). Operátor, který nález vložil, potřebuje ke schválení jiného operátora.

## Verze & release

Vydávaná komponenta (přítomen `version.txt`) — aktuálně `1.27.4`. Verzování vlastní release-please z Conventional Commits; neupravujte ručně `version.txt` ani `CHANGELOG.md`. API-kontraktové bumpy (`openapi.yaml: info.version`) se klasifikují z OpenAPI diffu, nezávisle na release verzi (ADR-0048).

## Produkční mTLS volání AML služby

Produkční REST klient AML používá pojmenovanou konfiguraci TLS `aml-authority` a listener AML služby na portu 8443, který vyžaduje klientský certifikát. Nasazení dodává klientský certifikát a svazek důvěryhodné privátní CA; vyžaduje se TLS 1.3. Pokud volání AML po nasazení selhává, zkontrolujte společně klientský certifikát a CA, produkční URL REST klienta a síťovou politiku k listeneru. Lokální vývoj a testy nadále používají HTTP fixture; úspěšný lokální HTTP test sám neprokazuje navázání TLS v nasazení.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Přepsání consumer group pro Kafka

Consumer group id a offset reset pro Kafka kanály této služby nejsou v `application.yaml` nastaveny jako YAML klíče, protože SmallRye Config uvozuje klíče s tečkou a konektor je nikdy nenačte. Dodává je ConfigMap s přepsáním ve formě properties souboru, načítaný přes `QUARKUS_CONFIG_LOCATIONS`. Referenčním vzorem je kanál `party-events-in` ve službě card-issuance-service; komentáře v `application.yaml` na něj odkazují. Jde pouze o změnu dokumentace a komentářů. Žádná hodnota konfigurace ani chování za běhu se nemění.

## Rekonstrukce důkazů podle pravidel pro PR

Pro `codex/` zůstává povinné schválení přesného HEAD. U ostatních sloučení App lze doložit
pozorovanou lidskou žádost pro PR jen podle výslovně prověřeného neměnného blobu pravidel z prvního
rodiče merge commitu. Neznámý blob vyžaduje review zdroje a běžné PR, nikoli provozní výjimku.
Důkaz má rozsah PR; nedokládá schválení SHA ani splnění všech historických kontrol. Producer před
zápisem do `/api/v1/agent-merge-records/app-policy` vyžaduje číselnou verzi schématu 2 a příznak
`policyPrAuthorization: true`, poté nezávisle přečte `policyAuthorization`. Staré pole
`authorization` je pro tento důkaz null. Před doplněním historie ověřte skutečně nasazený backend,
migraci V8 a nové UI. Zachovejte původní čas pozorování, prošetřete konflikty 409 a při rollbacku
uchovejte důkazy. Deployment holdy uvolňujte samostatným governance PR až po doložení všech
podmínek. Zelený běh recorderu sám neprokazuje opravu historických chybějících řádků.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.
