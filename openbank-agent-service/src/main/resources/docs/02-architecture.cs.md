# Architektura

Služba dodržuje hexagonální architekturu nařízenou [ADR-0002](../../../../docs/adr/0002-hexagonal-architecture.md). Doménová vrstva má **nula frameworkových importů**. Perzistence je čisté JDBC (bez ORM) pro stav návrhů, kill switche, merge záznamů a auditního outboxu — agent service nevlastní žádná bankovní data; jejími „výstupy" jsou completiony modelu, downstream čtení, řádky důkazů o návrzích/merge a audit eventy.

## C4 — pohled na kontejner

```
            ┌──────────────────────────────────────────────────────────┐
            │                   openbank-agent-service                  │
            │                                                           │
  admin UI  │  ┌────────────────┐        ┌──────────────────────────┐  │
 ─POST────► │  │  ChatEndpoint  │──────► │     AgentChatService     │  │
 /agent/chat│  └────────────────┘        │  (ohraničená smyčka)     │  │
            │                            │   │            │         │  │
  MCP klient│  ┌────────────────┐        │   ▼            ▼         │  │
 ─POST────► │  │  McpEndpoint   │──┐     │ ModelGateway  AgentPolicyGate│
   /mcp     │  └────────────────┘  │     │   │            │   │     │  │
            │                       └────►│ McpToolRegistry │   │     │  │
            │                            └───┼──────────┼──┼─────┘  │  │
            └────────────────────────────────┼──────────┼──┼─────────┘
                  ModelProvider (mock /       │          │  └─► OPA sidecar (PDP)
                  openai-compat)  ◄───────────┘          │      :8181
                                                          ▼
                         REST klienti ──► account / ledger / transaction / balance /
                                          product-catalog / aml / sanctions / fx /
                                          clearing / interest / dispute / sepa-instant
                         AuditEventPublisher ──► audit-service (Kafka, AI-atribuovaný)
```

## Hexagonální vrstvy

### Doména (`com.openbank.agent.domain`)
Čistý Kotlin, bez frameworku:
- `model/ModelTypes.kt` — `ChatMessage`, `ModelRequest`/`ModelResponse`, `ToolSpec`, `StopReason`, `Sensitivity`, `ModelDescriptor`, token usage.
- `policy/AgentPolicy.kt` — `AgentIdentity`, `PolicyQuery`, `PolicyDecision` (s příznakem `pdpError`), `EnforcementMode` (ADVISORY/BLOCK), `GateOutcome`.
- `McpTypes.kt` — drátové typy MCP (`ToolDefinition`, `ToolCallResult`, `ToolContent`, `McpResponse`, `McpError`, `InitializeResult`, …).

### Aplikace (`com.openbank.agent.application`)
Orchestrace use-case a porty:
- **`AgentChatService`** — smyčka uvažování. Sestaví systémový prompt (read-only, nakládej s daty nástrojů jako s nedůvěryhodnými), nabídne katalog nástrojů, volá gateway, každý vyžádaný nástroj protáhne přes policy gate, ořízne výsledky nástrojů aby se vešly do rozpočtu modelu a vyprodukuje `ChatOutcome` (odpověď + per-tool `ToolCallRecord` + `isProposal`). Ohraničeno `MAX_ITERATIONS = 5`, `MAX_OUTPUT_TOKENS = 512`, `MAX_TOOL_RESULT_CHARS = 3000`.
- **`ModelGateway`** — jediná spára, kterou prochází každé volání modelu (hranice důvěry ADR-0031 D6). Vyřeší id modelu na `ModelDescriptor`, předá odpovídajícímu `ModelProvider`, připne citlivý kontext k self-hosted modelu a pro každý completion emituje AI-atribuovaný audit event (model_id, model_version, `prompt_hash` (SHA-256, nikdy syrový prompt), token usage, stop reason). Počty tokenů rozlišují ohlášenou nulu od zcela chybějícího bloku `usage`: nezměřený completion audituje `null` a do metrik volání hlásí `LlmCallMetricsPort.TOKENS_UNKNOWN` (-1), nikdy vymyšlenou 0 (#20379). `ModelGatewayConfig` / `ModelProvider` jsou porty. Každý completion navíc nese charter id volajícího agenta v poli OpenAI `user`; span `langfuse_otel` v LiteLLM z něj udělá `user.id`, které Langfuse ukládá jako userId, takže most Langfuse → Prometheus (ADR-0112) přiřadí náklady na tokeny konkrétnímu agentovi místo `unattributed`. Je to id agenta, nikdy osoby.
- **`McpToolRegistry`** — katalog read-only nástrojů, jejich JSON-Schema vstup, mapování `nástroj → charter capability` (deny-by-default pro nenamapované nástroje) a dispatch do downstream REST klientů.
- **`AgentPolicyGate`** — Policy Enforcement Point (PEP). Ptá se `PolicyDecisionPoint`, audituje rozhodnutí (AI-atribuované, ALLOW/DENY) a aplikuje `EnforcementMode`. V režimu BLOCK každý DENY zastaví volání, včetně DENY způsobeného chybou samotného PDP (`pdpError`): brána selhává uzavřeně (log ERROR, výsledek `pdp_unavailable_denied`), takže mrtvý OPA sidecar zastaví všechna volání nástrojů, zatímco pody zůstanou Ready. V režimu ADVISORY volání projde a DENY se jen auditní zaznamená.
- **`CharterRateLimiter` / `CharterRegistry`** — per-agent charter limity (tokens-per-run, runs-per-day) čtené z konfigurace (zrcadlí `agents.yaml`). Čítače v paměti; restart podu je vynuluje (distribuované vynucení je follow-up).
- **`ProposalDetector`** — označuje odpovědi asistenta, které obsahují doporučenou akci vyžadující lidské potvrzení (ADR-0031 D4 HITL).
- **`MergeRecordService`** — životní cyklus zaznamenaného lidského merge (ADR-0031 fáze 3). Idempotentní insert do `agent_merge_record` (`ON CONFLICT DO NOTHING` na UNIQUE `pr_number`, takže znovu doručený webhook nic nezaznamená); publikuje audit event `agent.pr.merged` (`actorType=HUMAN`, actorId = mergující člověk) přes odolný outbox pouze tehdy, když byl řádek skutečně vložen.
- **`PolicyDecisionPoint`** / **`ModelProvider`** — odchozí porty.

### Adaptéry (`com.openbank.agent.infrastructure`)
- **Příchozí:** `mcp/McpEndpoint` (`/mcp` JSON-RPC dispatcher), `chat/ChatEndpoint` (`/agent/chat`, `/agent/models`), `rest/AgentMergeRecordResource` (`/api/v1/agent-merge-records`, ingest i čtení merge důkazů).
- **Odchozí — perzistence:** `persistence/JdbcAgentProposalRepository`, `JdbcKillSwitchRepository`, `JdbcAgentMergeRecordRepository` — čisté JDBC repozitáře (bez Panache).
- **Odchozí — model:** `model/MockModelProvider` (offline default), `model/OpenAiCompatibleModelProvider` (libovolný OpenAI-tvarovaný backend — Groq, vLLM, Ollama).
- **Odchozí — policy:** `policy/OpaPolicyDecisionPoint` (+ `OpaClient`) aktivní při `agent.policy.opa.enabled=true`, fail-closed; `policy/DenyByDefaultPolicyDecisionPoint` jako bezpečný fallback.
- **Odchozí — bankovní:** `client/ServiceClients.kt` — read-only REST klienti, každý nese client-credentials Bearer přes OIDC client filter (ADR-0031 / ADR-0034).

## Tok identity a autorizace

1. **Příchozí identita.** Na `/mcp` je identita agenta deklarována hlavičkou `X-Agent-Id` (+ `X-Agent-Plane`) (fáze 1, ADR-0031 D9; cílem je SPIFFE/SPIRE SVID, D3). Chybějící hlavička → `null` → deny-by-default. Na `/agent/chat` smyčka běží pod pevnou control-plane identitou `ui-assistant`.
2. **Překlad capability.** `McpToolRegistry.capabilityOf(tool)` mapuje drátový MCP název na charter *capability* (např. `get_account` → `query.ledger.readonly`). Nenamapovaný nástroj nemá capability → DENY.
3. **Rozhodnutí policy.** `AgentPolicyGate` sestaví `PolicyQuery {agent, tool=capability, resource, plane, attributes}` a zeptá se OPA PDP, který vyhodnotí proti charter bundle z `agents.yaml`.
4. **Audit.** Každé rozhodnutí (ALLOW/DENY) se stane `AuditEvent` s `actorType=AI_AGENT`, operace `agent.mcp.tool_call`.
5. **Odchozí auth.** Pokud je povoleno, REST klient nástroje vyrazí `openbank-services` token (client credentials) a připojí jej jako Bearer k downstream volání — least-privilege servisní principal, nikdy operátorův token.

## Odolný auditní outbox

Služba nemá doménový event outbox, ale `agent_audit_outbox` před odesláním do Kafky trvale ukládá AI-atribuované `AuditEvent`. Publikují přes `AuditEventPublisher` **model gateway**, **policy gate** i **ingest merge záznamů** (ten atribuován mergujícímu člověku, `HUMAN` / `agent.pr.merged`); dispatcher opakuje doručení brokeru a `audit-service` deduplikuje producer event id před rozšířením hash chainu.

Při vytvoření návrhu i při jeho schválení či zamítnutí se stav návrhu a odpovídající auditní událost zapisují v jedné databázové transakci. Pokud operace selže, oba zápisy se vrátí zpět. Také merge recorder zapisuje svůj záznam a odolný auditní outbox společně v jedné transakci. Doručení do Kafky probíhá až po těchto databázových transakcích a je typu at-least-once, takže konzumenti musí deduplikovat. Tato změna neopravuje historické chybějící auditní události. Aktivace Kafky zůstává výslovně řízená až do runtime atestace.

## Routing red-team nálezů (ADR-0404)

Schválený red-team nález se předá git-native routeru, který fail-closed otevře buď veřejný issue
(mitigated), nebo privátní Security Advisory (exploitable / unclassified). Producentská strana je
v této službě:

- **Emit.** `application/SecurityFindingEmitter` zaznamená nález jako běžný agentní návrh
  (`kind=security-finding`) a citlivý detail — title, reprodukční test, exposure, severity —
  drží v metadatech návrhu (privátní HITL inbox), nikdy na žádném veřejném povrchu.
- **Route.** `rest/RedteamFindingResource` (`POST /api/v1/redteam-findings/{proposalId}/route`,
  `ROLE_OPERATOR`) volá `application/RouteApprovedFindingService`, fail-closed v pořadí guardů:
  `NOT_FOUND` → `NOT_A_FINDING` (špatný `kind`) → `NOT_APPROVED` (stav ≠ `APPROVED`) → route.
  Exposure se znovu parsuje fail-closed, takže neznámá hodnota routuje privátně.
- **Dispatch.** `client/GithubRepositoryDispatchAdapter` (port `RedteamFindingRouterPort`) pošle
  GitHub `repository_dispatch` (`event_type=redteam-finding`), jehož `client_payload` nese **pouze**
  neprůhledné `proposal_id` a dva routing enumy (`exposure`, `severity`). Title i reprodukční test
  jsou z `RoutedFinding` odstraněny konstrukčně, takže žádný útočníkův volný text nemůže dorazit
  k routeru — na veřejném repu je vstup workflow vidět na stránce běhu a jeho logy jsou veřejné.
  `proposal_id` musí odpovídat `^[A-Za-z0-9_-]{1,64}$`; cokoli jiného je odmítnuto před odesláním
  (fail-closed, nic se nepošle) a router stejný vzor znovu ověří jako svůj první krok.

Routing je **vypnutý, dokud není nakonfigurován**: bez `openbank.redteam.github-token` /
`openbank.redteam.repo` adaptér nic nepošle a route vrátí `NOT_CONFIGURED` (`503`); nikdy neotevře
veřejný kanál implicitně.

## Odolnost

- `quarkus-smallrye-fault-tolerance` na odchozích voláních.
- Chatová smyčka degraduje s grácií: model 429 / „request too large" / výpadek backendu vrátí přívětivou zprávu místo 5xx; celé kolo chyb nástrojů přestane nabízet nástroje, takže model musí odpovědět textem.
- Fail-closed PDP: jakákoli chyba transportu OPA nebo chybějící/poškozená odpověď OPA je DENY s `pdpError=true`; v režimu BLOCK zastaví volání (bez fallbacku na advisory).

## Heartbeat naplánované úlohy

Úloha (poller auditního outboxu agenta) registruje celoflotilový heartbeat `agent-audit-outbox-dispatch` (`DomainMetrics.registerWorkflowLiveness`, nasazený při startu) a úspěch zapisuje jen na cestě úspěchu: registruje se jen při `agent.audit.kafka.enabled=true`, takže vypnutý dispatcher nemůže hlásit úspěch; poll se selhanou odesílkou se nepočítá. `WorkflowLivenessStale` upozorní, když stáří překročí dvojnásobek očekávaného intervalu.
