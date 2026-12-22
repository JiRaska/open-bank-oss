# API

REST/RPC kontrakt je formalizován v [`openapi.yaml`](../openapi.yaml) (OpenAPI 3.1.0, `info.version` **1.18.1**). Služba je **interní** — **není** vystavena přes API Gateway externím TPP.

Platí dvě verzovací osy (ADR-0048): release verze (`version.txt`) a API-kontraktová verze (`openapi.yaml: info.version` = `1.18.1`, `openbank.api.version = "1"`). Jsou nezávislé.

## Povrchy

| Povrch | Cesta | Protokol | Auth |
|---|---|---|---|
| MCP server | `POST /mcp` | JSON-RPC 2.0 přes HTTP | identita `X-Agent-Id` (deny-by-default při absenci) |
| Admin asistent | `POST /agent/chat` | JSON | Keycloak OIDC; běží jako `ui-assistant` |
| Registr modelů | `GET /agent/models` | JSON | Keycloak OIDC |
| Capability / kontrola katalogu | `GET` / `POST` `/agent/catalog-reviews` | JSON | Keycloak OIDC; operator/admin/compliance |
| Lidský merge / čtení důkazů | `POST` / `GET` `/api/v1/agent-merge-records` | JSON | Keycloak OIDC (role viz níže) |
| Ingest App merge | `POST /api/v1/agent-merge-records/app` | JSON | `ROLE_MERGE_RECORDER` |
| Health | `GET /q/health/live`, `/q/health/ready` | JSON | žádné (management port 8085) |

## MCP — `POST /mcp`

Jediný JSON-RPC 2.0 dispatcher. Pole `method` vybírá operaci. Notifikační metody (např. `notifications/initialized`) vracejí `204 No Content`; všechny ostatní metody vracejí `200` s JSON-RPC obálkou (úspěch `result` nebo `error`).

| Metoda | Účel |
|---|---|
| `initialize` | Handshake protokolu — vyjednává `protocolVersion` (`2024-11-05`) a vyměňuje capabilities; vrací `serverInfo`. |
| `tools/list` | Vyjmenuje dostupné nástroje (name, description, JSON-Schema `inputSchema`). |
| `tools/call` | Vyvolá pojmenovaný nástroj s `arguments`. Volání je autorizováno policy gate **před** provedením; zamítnutí vrací `ToolCallResult` s `isError=true` a důvodem policy. |
| `ping` | Liveness — vrací `{ "pong": true }`. |

### Metadata obchodního vlastnictví

Každá položka `tools/list` zachovává identitu cílové služby v poli `service`. Štítek
`domain` pochází ze stejné modulové deklarace `governance.yaml` a kanonické taxonomie
domén přibalené při sestavení obrazu služby. Externí infrastruktura bez deklarace je
`Unclassified`; známé bankovní nástroje musí mít doloženého vlastníka.
Historická identita nástrojů `sepa-instant-service` přebírá vlastnictví modulu
`openbank-sepa-instant` bez přejmenování nástrojů nebo změny jejich cíle.

MCP relay v admin UI doplňuje aktuální schválené publikované vlastnictví pouze do
úspěšných odpovědí `tools/list`, pokud metadata předběhnou obraz agent služby. Množina
nástrojů, filtrování podle charteru, capabilities, vstupní schémata a odpovědi
`tools/call` zůstávají zachované.

### Katalog nástrojů (vše read-only)

Nástroje jsou seskupeny podle charter capability, kterou vyžadují (`McpToolRegistry`):

| Capability | Nástroje |
|---|---|
| `query.ledger.readonly` | `get_account`, `get_account_by_iban`, `get_account_balance`, `list_transactions`, `get_transaction`, `get_balance_holds`, `list_ledger_journals`, `get_trial_balance` |
| `read.catalog` | `list_products`, `get_product`, `get_product_fees` |
| `query.compliance.readonly` | `aml_list_cases`, `aml_get_case`, `sanctions_list_checks`, `sanctions_get_check`, `sanctions_list_pending` |
| `propose.aml.decision` | `aml_propose_case_decision` — pouze HITL návrh; případ se změní až rozhodnutím člověka |
| `sanctions.review.maker` | `sanctions_review_check` — podá review hitu jako maker; účinné až po schválení jiným člověkem (checker) |
| `query.payments.readonly` | `fx_list_rates`, `fx_get_rate`, `clearing_list_batches`, `clearing_get_batch`, `clearing_get_batch_items`, `sepa_instant_list`, `sepa_instant_get`, `sepa_instant_list_by_debtor` |
| `query.interest.readonly` | `interest_list_accruals`, `interest_get_accruals`, `interest_accrual_summary` |
| `query.disputes.readonly` | `dispute_list`, `dispute_get`, `dispute_list_by_account`, `dispute_get_timeline` |

Nástroj, který **není** v mapě capabilities, nemá capability a je **zamítnut by default** — registrace nového nástroje bez mapování selže uzavřeně (fail closed), tiše neobejde governance.

> Poznámka ke schématu: číselné argumenty nástrojů (`limit`, `size`) jsou záměrně deklarovány jako JSON `string`. Groq llama backend často emituje číselné argumenty jako stringy a odmítá `integer` schéma; handler je koerzuje přes `asInt()`, takže string schéma je akceptováno i správné.

### Příklad — `tools/call`

```json
{ "jsonrpc": "2.0", "id": 3, "method": "tools/call",
  "params": { "name": "get_account_balance",
              "arguments": { "accountId": "550e8400-e29b-41d4-a716-446655440000" } } }
```

## Admin asistent — `POST /agent/chat`

Spustí jeden řízený tah asistenta. Požadavek `ChatRequest`:

| Pole | Typ | Poznámky |
|---|---|---|
| `messages` | `ChatTurn[]` (povinné) | historie konverzace, nejstarší první; `role ∈ {system,user,assistant,tool}` (neznámá → `user`) |
| `model` | string? | id modelu; vynechte pro default gateway |
| `context` | string? | kontext stránky z admin UI, např. `"admin page /accounts"` |

Odpověď `ChatResponse`:

| Pole | Typ | Poznámky |
|---|---|---|
| `reply` | string | finální odpověď asistenta |
| `model` | string | id modelu, který vyprodukoval odpověď |
| `toolCalls` | `ToolCallRecord[]` | transparentní záznam na pokus o nástroj: `{ tool, allowed, resultPreview }` — `resultPreview` nese důvod zamítnutí policy, když `allowed=false` |
| `isProposal` | bool | true, když odpověď obsahuje doporučenou akci vyžadující lidské potvrzení (ADR-0031 D4) |

Smyčka vynucuje charter `ui-assistant`: pre-flight kontrolu runs-per-day (přes limit → okamžitá zpráva, model se neúčtuje) a post-run kontrolu tokens-per-run (varování připojené k odpovědi).

## `GET /agent/models`

Vrací default id modelu a každý povolený model v registru gateway: `{ default, models: [{ id, provider, sensitivity }] }` kde `sensitivity ∈ {HOSTED, SELF_HOSTED}`.

## Catalog Intelligence — `/agent/catalog-reviews`

Obě operace vyžadují roli `ROLE_OPERATOR`, `ROLE_ADMIN` nebo `ROLE_COMPLIANCE`.

- **`GET /agent/catalog-reviews`** vrací capability kontroly katalogu: zda je nakonfigurovaná trasa způsobilá, její režim, nakonfigurované výchozí id modelu a povolené popisy modelů. Seznam vychází z registru modelů služby a zásad nasazení; endpoint neověřuje dostupnost poskytovatele ani nezaručuje, že upstream model právě odpovídá. UI přebírá modely z této odpovědi a id modelů nezakóduje napevno.
- **`POST /agent/catalog-reviews`** přijímá UUID `offeringId` a `revisionId` a volitelné `model` z allow-listu capability. Pokud chybí, služba použije nakonfigurovaný výchozí model. Načte přesně určenou revizi katalogu, ověří, že je stále ve stavu `DRAFT`, a odmítne snapshot delší než 64 000 znaků. Model dostane připnutý snapshot bez nástrojů. Jediným uloženým výsledkem je položka `PROPOSED` ve frontě human-in-the-loop; operace nemění, nepublikuje ani neruší obsah katalogu.

Hostovaná kontrola je výjimkou pouze pro katalog a sandbox. `catalog-review.allow-hosted-models` má výchozí hodnotu `false`; sandbox deployment ji zapíná výslovně. Při zapnutí server povolí pouze registrované modely `openai-compat`, jejichž nakonfigurovaný endpoint odpovídá in-cluster gateway LiteLLM. Použije již nakonfigurovaný výchozí model a existující rozpočtové limity LiteLLM; nepřidává přihlašovací údaje poskytovatele ani přímou trasu k poskytovateli. V nasazeních bez tohoto opt-inu zůstává pro kontrolu katalogu zachován požadavek na self-hosted model pro citlivý kontext. Výjimka nemění směrování ostatních agentních workflow.

Neplatné identifikátory, revize mimo stav `DRAFT`, příliš velký snapshot nebo model mimo allow-list vracejí `400`; chybějící způsobilá nakonfigurovaná trasa nebo nedostupný model vrací `503`. Úspěšná odpověď obsahuje id/stav návrhu, hash kontextu, omezené nálezy a použité id modelu.

## Skutečné sloučení a lidské schválení — `/api/v1/agent-merge-records`

Fáze 3 ADR-0031 ukládá **skutečného vykonavatele merge** odděleně od **lidského schvalovatele**.
Důkazy posílá důvěryhodný CI recorder; nástroje agenta nemohou vlastní merge samy prohlásit.

- `POST /api/v1/agent-merge-records`: pouze `ROLE_MERGE_RECORDER`. Povinná pole zůstávají
  `agentId`, `prNumber`, `prUrl`, `headBranch`, `mergedBy`, `mergedAt`, `title`; `proposalId` a
  `source` jsou volitelné. Původní endpoint vždy zaznamenává lidského vykonavatele. Neznámá
  pole starých požadavků ignoruje a nikdy je nepoužije jako identitu App ani autorizační důkaz.
- `POST /api/v1/agent-merge-records/app`: samostatná aditivní operace pouze pro App a roli recorder.
  Vyžaduje `mergedByType=GITHUB_APP`, `mergedById`, `headSha`, `mergeCommitSha` a nenulovou
  `authorization`; vstup s lidským typem vykonavatele odmítá.
  `mergedBy` stále obsahuje skutečnou App. Autorizace nese lidský login/id/čas a odkaz na důkaz.
  `OWNER_WORKFLOW_EXACT_HEAD` / `HEAD` váže rozhodnutí vlastníka před merge na přesné SHA tohoto
  PR, včetně `statusId` a `workflowRunId`.
- `LEGACY_PR_AUTO_MERGE` / `PR` platí jen pro merge nejpozději `2026-10-23T19:42:17Z`.
  Uchovává pozorovanou lidskou žádost o auto-merge, uzel PR, neměnný uzel/čas merge události a
  čas pozorování. **Nepotvrzuje schválení SHA ani historický soulad s pravidly.** Budoucí časy
  a rozporné důkazy odmítá. Nové App merge vyžadují přesný důkaz workflow pro HEAD.
- `GET /api/v1/agent-merge-records/capabilities`: pouze recorder; před zápisem musí potvrdit verzi
  schématu 2. `GET /api/v1/agent-merge-records/{prNumber}`: pouze recorder, čtení potvrzeného
  záznamu nebo 404. Samotná `ROLE_ADMIN` tyto dvě operace nepovoluje.
- `GET /api/v1/agent-merge-records?agentId=` nadále čtou `ROLE_OPERATOR`, `ROLE_ADMIN` a
  `ROLE_COMPLIANCE`, od nejnovějších a s volitelným filtrem agenta.

Opakování vrací původní záznam s `inserted=false` bez další auditní události. Rozporný App
vykonavatel, HEAD, merge nebo autorizace vrací 409; nové pozorování historického důkazu ponechá
původní čas. Neplatný nebo chybějící důkaz vrací 400. Záznam i outbox vznikají atomicky a chyba
auditního zápisu vrátí transakci zpět. App má auditní typ `SERVICE`, člověk `HUMAN`.
Přesměrování HTTP recorder odmítá, aby neodeslal credential jinému příjemci.

Nejprve nasadit aditivní migraci V7 a nový backend, potom zapisovat schéma 2. Historii doplní
workflow vlastníka na `main` s nezávislým čtením každého výsledku. Nový zelený běh sám neopraví
starší mezeru. Rollback ponechá důkazy a zastaví App ingest před návratem nekompatibilního readeru;
nesmí mazat autorizace jen proto, aby se starší backend jevil jako kompatibilní.

## Chybový model

- **MCP / RPC:** JSON-RPC `error` objekt se standardními kódy — `-32700` parse, `-32600` neplatný požadavek, `-32601` metoda nenalezena, `-32602` neplatné params, `-32603` interní.
- **Na úrovni nástroje:** chyby *uvnitř* nástroje (špatné argumenty, nedostupný downstream, deny policy) se vracejí jako `ToolCallResult` s `isError=true` a čitelným `text`, odlišně od RPC chyb, aby se model mohl zotavit.
- **Na úrovni chatu:** rate-limit / výpadek modelu degraduje na přívětivou `reply` (HTTP 200), nikdy ne syrový 5xx.
- **REST ingest:** chybějící/prázdné povinné pole nebo ne-UUID `proposalId` u ingestu merge záznamu se mapuje na `400` přes sdílené mapování `IllegalArgumentException` (libs-runtime), nikdy na 500.

## Verzování

Hlavičky `X-API-Version` / `X-Service-Version` a `/api/v1/info` poskytuje `openbank-libs`. Verze MCP protokolu (`2024-11-05`) se vyjednává zvlášť při `initialize` a je nezávislá na verzi HTTP API.

## Kontrakty nástrojů pro čtení sankčních kontrol

`sanctions_list_checks`, `sanctions_get_check` a `sanctions_list_pending` předávají tělo odpovědi sanctions-service přes `RestDownstreamReadAdapter`. Seznamové nástroje vracejí pole; čekající kontroly mají stav `POTENTIAL_HIT`. Neznámé id zůstává chybou404 navazující služby a nezmění se na vymyšlený výsledek bez nálezu.

Čtyři consumer Pact interakce pokrývají seznam, známou kontrolu, čekající kontroly a chybějící id. Používají skutečný adaptér a ručně implementovaného klienta připojeného k Pact mocku. Provider replay čte připravený záznam přes skutečné HTTP a PostgreSQL. Testy neprokazují mapování anotací skutečného REST klienta, platnost JWT, vynucení politik, vlastnictví ani úplnost vrácené populace.

## Navazující kontrakt rezervací zůstatku

`get_balance_holds` volá `GET /api/v1/balances/{accountId}/holds` a předává pole `holds` beze změny,
včetně citlivých důvodů a referencí. Poskytovatel filtruje uvolněné/expirované řádky, ale neuvolňuje
prostředky. Spotřebitelský Pact pokrývá aktivní rezervaci, prázdný výsledek a předání 401 bez identity;
kanonický kontraktní test objevuje Pact drift CI. Fixture neprokazují živý token, předání hlavičky
customer-edge ani produkční rozhodnutí OPA. Poskytovatel zachovává RBAC/OPA i volitelnou kontrolu vlastníka.

## Nástroje pro tvorbu produktů jako kódu (ADR-0352 §12)

Pět MCP nástrojů umožňuje chartě `product-author` navrhovat a kontrolovat Product IR v1. Běží
v procesu nad `ProductToolkit` (openbank-libs-domain), tedy nad přesně týmiž funkcemi, které volá CLI
`obp`, a vracejí kanonický JSON toolkitu beze změny — CLI i MCP proto pro stejný dokument dávají
identické bajty (gate `product-ir-authoring-parity`). Žádný z nich nevolá jinou službu.

| Nástroj | Oprávnění | Úroveň | Argumenty | Účinek |
|---|---|---|---|---|
| `product_lint` | `product.lint` | read | `ir` | schéma, limity běhu, jedinečnost `ruleId`; pro neplatný dokument `{ok:false, problems}` |
| `product_compile` | `product.compile` | read | `ir` | kanonické IR a `revisionHash` |
| `product_simulate` | `product.simulate` | read | `ir`, `portfolio`, `from?`, `to?` | přehraje fixture portfolia čistým interpretem; nic neúčtuje |
| `product_diff` | `product.diff` | read | `irA`, `irB`, `portfolio` | kanonický JSON `ProductBehaviourDiff`, který tiskne `obp diff --behavioural`, pro jeden vstupní dokument (rozsah, účty, pohyby); diff, který nezachoval peníze, je chyba; nic neúčtuje |
| `product_explain` | `product.explain` | read | `ir`, `ruleId` nebo `instruction` | JSON pointer pravidla v kanonickém IR |
| `product_propose` | `product.propose` | write_proposal | `ir`, `offeringId`, `schemaId`, `schemaVersion`, `rationale` | zapíše plán DRAFT revize jako HITL návrh; do katalogu nic nezapisuje |

Nástroj pro publikaci, podpis ani schválení neexistuje. `product.publish` a `product.sign` jsou
v `tool_tiers.deny` (agents.yaml) a jednotkový test shodí build, pokud název kteréhokoli
registrovaného nástroje obsahuje `publish`, `sign` nebo `approve`. Publikace zůstává lidským
katalogovým krokem se čtyřma očima (ADR-0259) a podpis vázaný na identitu patří publikační cestě
katalogu (ADR-0352 §4). Textové JSON argumenty jsou omezeny na 256 KiB, `rationale` návrhu na 4 KiB.

Výsledek nástroje má `isError = true` právě tehdy, když by `obp` pro stejný vstup skončil nenulovým
kódem — neplatné IR (`{ok:false, problems}`, tytéž bajty, které obp vypíše na stderr), neznámé
`ruleId` nebo cizí instrukce — takže agent, který čte jen `isError`, nikdy nepovažuje selhání za úspěch.

## Vysvětlení bez přístupu k nástrojům

`GET /agent/models` deklaruje `capabilities.toolFreeChat: true`. Klient, který potřebuje pouze vysvětlení důkazů, nejprve ověří tuto schopnost a potom odešle `POST /agent/chat` s `allowTools: false`. Pro stávající klienty zůstává výchozí hodnota `true`.

Omezený běh modelu nenabízí žádné nástroje a na stávající hranici volání odmítne i nevyžádaný požadavek modelu na nástroj. Zachovává směrování modelů, autorizaci, chartu, limity, audit i nouzové zastavení. Odpověď potvrzuje `toolsRestricted: true`; klient před přijetím vysvětlení ověří také prázdné `toolCalls`. Odmítnutý požadavek modelu tak může vést k nedostupnému vysvětlení, nikdy ke spuštění nástroje.

Vysvětlení omezených metadat testu je interpretace. Nenahrazuje zaznamenaný výsledek ani schválení vydání. Starší server schopnost neoznamuje; přísný klient ponechá důkazy dostupné a označí vysvětlení za nedostupné.

Operátorský chat bez nástrojů má prostor nejvýše 2 048 výstupních tokenů včetně uvažování modelu. Odpověď zastavená výstupním limitem nebo prázdná odpověď se audituje jako nedostupná a vrací HTTP 503; neúplné vysvětlení se nevrací jako úspěšná odpověď. Běžný chat zachovává stávající limit 512 tokenů.

## Směrování přijatého nálezu red teamu (idempotentní)

`POST /api/v1/redteam-findings/{proposalId}/route` předá SCHVÁLENÝ návrh `security-finding` routeru z ADR-0404. Směrování je idempotentní a bezpečné i při souběžných voláních. Volání nejprve nález zamkne jednou podmíněnou aktualizací (`metadata.routing_claimed_at`), pak odešle a nakonec zaznamená výsledek:

- Úspěšné odeslání nastaví `metadata.routed_at` a zámek ponechá. Každé další volání vrátí **`409`** („finding already routed") a nic neodešle.
- Volající, který zámek prohraje se souběžným voláním, rovněž dostane `409`; odeslání proběhne právě jednou.
- Neúspěšné nebo nenakonfigurované odeslání (`503`) zámek odstraní, takže volání lze zopakovat.
- Zámek starší než 10 minut se považuje za opuštěný a lze jej převzít (viz Provoz).

`409` se vrací také tehdy, když návrh není SCHVÁLENÝ nebo není `security-finding`. Autentizovaný subjekt, který nález vložil (`POST /api/v1/redteam-findings`), se ukládá jako `metadata.emitted_by`; tentýž subjekt nemůže návrh schválit ani zamítnout na `/api/v1/proposals/{id}/decision` (`409`, oddělení povinností).

### Podklady pro posouzení provozní odolnosti

`GET /agent/resilience/entities/{entityId}/establishments/{establishmentId}/arrangements/{arrangementId}/evaluations/{evaluationId}` je ve výchozím stavu vypnutý (`openbank.agent.resilience-evidence.enabled=false`) a dokud je vypnutý, vrací `404`. Zapnutí stále závisí na službě provozní odolnosti z #20099 a #20100. Po zapnutí čte uložené vyhodnocení regulatorních režimů z této služby. Volání je dostupné rolím compliance a risk. Cílová služba ověřuje oprávnění volajícího pro danou entitu, pobočku a smluvní vztah. Agentní služba odmítne odpověď s jiným rozsahem nebo identifikátorem. Endpoint vrací deterministický výsledek zdrojové služby bez modelové inference.
