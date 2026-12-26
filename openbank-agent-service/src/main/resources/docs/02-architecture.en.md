# Architecture

The service follows the hexagonal architecture mandated by [ADR-0002](../../../../docs/adr/0002-hexagonal-architecture.md). The domain layer has **zero framework imports**. Persistence is plain JDBC (no ORM) for proposal, kill-switch, merge-record, and audit-outbox state — the service owns no banking data; its "outputs" are model completions, downstream read calls, merge/proposal evidence rows, and audit events.

## C4 — container view

```
            ┌──────────────────────────────────────────────────────────┐
            │                   openbank-agent-service                  │
            │                                                           │
  admin UI  │  ┌────────────────┐        ┌──────────────────────────┐  │
 ─POST────► │  │  ChatEndpoint  │──────► │     AgentChatService     │  │
 /agent/chat│  └────────────────┘        │  (bounded reasoning loop)│  │
            │                            │   │            │         │  │
  MCP client│  ┌────────────────┐        │   ▼            ▼         │  │
 ─POST────► │  │  McpEndpoint   │──┐     │ ModelGateway  AgentPolicyGate│
   /mcp     │  └────────────────┘  │     │   │            │   │     │  │
            │                       └────►│ McpToolRegistry │   │     │  │
            │                            └───┼──────────┼──┼─────┘  │  │
            └────────────────────────────────┼──────────┼──┼─────────┘
                  ModelProvider (mock /       │          │  └─► OPA sidecar (PDP)
                  openai-compat)  ◄───────────┘          │      :8181
                                                          ▼
                         REST clients ──► account / ledger / transaction / balance /
                                          product-catalog / aml / sanctions / fx /
                                          clearing / interest / dispute / sepa-instant
                         AuditEventPublisher ──► audit-service (Kafka, AI-attributed)
```

## Hexagonal layers

### Domain (`com.openbank.agent.domain`)
Pure Kotlin, no framework:
- `model/ModelTypes.kt` — `ChatMessage`, `ModelRequest`/`ModelResponse`, `ToolSpec`, `StopReason`, `Sensitivity`, `ModelDescriptor`, token usage.
- `policy/AgentPolicy.kt` — `AgentIdentity`, `PolicyQuery`, `PolicyDecision` (with `pdpError` flag), `EnforcementMode` (ADVISORY/BLOCK), `GateOutcome`.
- `McpTypes.kt` — MCP wire types (`ToolDefinition`, `ToolCallResult`, `ToolContent`, `McpResponse`, `McpError`, `InitializeResult`, …).

### Application (`com.openbank.agent.application`)
The use-case orchestration and ports:
- **`AgentChatService`** — the reasoning loop. Builds the system prompt (read-only, treat tool data as untrusted), offers the tool catalogue, calls the gateway, runs each requested tool through the policy gate, caps tool results to fit the model budget, and produces a `ChatOutcome` (reply + per-tool `ToolCallRecord` + `isProposal`). Bounded by `MAX_ITERATIONS = 5`, `MAX_OUTPUT_TOKENS = 512`, `MAX_TOOL_RESULT_CHARS = 3000`.
- **`ModelGateway`** — the single seam every model call passes through (ADR-0031 D6 trust boundary). Resolves a model id to a `ModelDescriptor`, dispatches to the matching `ModelProvider`, pins sensitive context to a self-hosted model, and emits an AI-attributed audit event (model_id, model_version, `prompt_hash` (SHA-256, never raw prompt), token usage, stop reason) for every completion. Token counts distinguish a reported zero from no `usage` block at all: an unmeasured completion audits `null` and reports `LlmCallMetricsPort.TOKENS_UNKNOWN` (-1) in the call metrics, never a fabricated 0 (#20379). `ModelGatewayConfig` / `ModelProvider` are the ports. Every completion also carries the calling agent's charter id as the OpenAI `user` field; LiteLLM's `langfuse_otel` span turns it into `user.id`, which Langfuse records as userId, so the Langfuse → Prometheus bridge (ADR-0112) attributes token cost per agent instead of to `unattributed`. It is an agent id, never a person.
- **`McpToolRegistry`** — the catalogue of read-only tools, their JSON-Schema input, the `tool → charter capability` mapping (deny-by-default for unmapped tools), and the dispatch into the downstream REST clients.
- **`AgentPolicyGate`** — the Policy Enforcement Point (PEP). Asks the `PolicyDecisionPoint`, audits the decision (AI-attributed, ALLOW/DENY), and applies the `EnforcementMode`. In BLOCK mode every DENY stops the call, including a DENY caused by the PDP itself erroring (`pdpError`): the gate fails closed (ERROR log, `pdp_unavailable_denied` outcome), so a dead OPA sidecar halts all tool calls while pods stay Ready. In ADVISORY mode the call proceeds and the DENY is only audited.
- **`CharterRateLimiter` / `CharterRegistry`** — per-agent charter limits (tokens-per-run, runs-per-day) read from config (mirrors `agents.yaml`). In-memory counters; a pod restart resets them (distributed enforcement is a follow-up).
- **`ProposalDetector`** — flags assistant replies that contain a recommended action requiring human confirmation (ADR-0031 D4 HITL).
- **`MergeRecordService`** — the recorded-human-merge lifecycle (ADR-0031 phase 3). Idempotent insert into `agent_merge_record` (`ON CONFLICT DO NOTHING` on the UNIQUE `pr_number`, so webhook redeliveries record nothing); publishes the `agent.pr.merged` audit event (`actorType=HUMAN`, actorId = merging human) through the durable outbox only when a row was actually inserted.
- **`PolicyDecisionPoint`** / **`ModelProvider`** — outbound ports.

### Adapters (`com.openbank.agent.infrastructure`)
- **Inbound:** `mcp/McpEndpoint` (`/mcp` JSON-RPC dispatcher), `chat/ChatEndpoint` (`/agent/chat`, `/agent/models`), `rest/AgentMergeRecordResource` (`/api/v1/agent-merge-records`, ingest + read of the merge evidence).
- **Outbound — persistence:** `persistence/JdbcAgentProposalRepository`, `JdbcKillSwitchRepository`, `JdbcAgentMergeRecordRepository` — plain JDBC repositories (no Panache).
- **Outbound — model:** `model/MockModelProvider` (offline default), `model/OpenAiCompatibleModelProvider` (any OpenAI-shaped backend — Groq, vLLM, Ollama).
- **Outbound — policy:** `policy/OpaPolicyDecisionPoint` (+ `OpaClient`) active when `agent.policy.opa.enabled=true`, fail-closed; `policy/DenyByDefaultPolicyDecisionPoint` as the safe fallback.
- **Outbound — banking:** `client/ServiceClients.kt` — the read-only REST clients, each carrying a client-credentials Bearer via the OIDC client filter (ADR-0031 / ADR-0034).

## Identity & authorization flow

1. **Inbound identity.** On `/mcp` the agent identity is asserted by the `X-Agent-Id` (+ `X-Agent-Plane`) header (phase 1, ADR-0031 D9; SPIFFE/SPIRE SVID is the target, D3). Absent header → `null` → deny-by-default. On `/agent/chat` the loop runs under the fixed `ui-assistant` control-plane identity.
2. **Capability translation.** `McpToolRegistry.capabilityOf(tool)` maps the MCP wire name to a charter *capability* (e.g. `get_account` → `query.ledger.readonly`). An unmapped tool has no capability → DENY.
3. **Policy decision.** `AgentPolicyGate` builds a `PolicyQuery {agent, tool=capability, resource, plane, attributes}` and asks the OPA PDP, which evaluates against the `agents.yaml` charter bundle.
4. **Audit.** Every decision (ALLOW/DENY) becomes an `AuditEvent` with `actorType=AI_AGENT`, operation `agent.mcp.tool_call`.
5. **Outbound auth.** If allowed, the tool's REST client mints an `openbank-services` token (client credentials) and attaches it as a Bearer to the downstream call — least-privilege service principal, never the operator's token.

## Durable audit outbox

The service has no domain-event outbox, but its `agent_audit_outbox` durably records AI-attributed `AuditEvent`s before Kafka delivery. The **model gateway**, **policy gate**, and **merge-record ingest** publish through `AuditEventPublisher` (the ingest attributed to the merging human, `HUMAN` / `agent.pr.merged`); a dispatcher retries broker delivery and `audit-service` deduplicates the producer event id before extending its hash chain.

Each proposal creation or decision stores its state and the corresponding audit event in one database transaction. If the operation fails, both writes roll back. The merge recorder likewise commits its record and durable audit enqueue together. Kafka delivery happens after those database transactions and is at least once, so consumers must deduplicate. This change does not repair historical missing audit events. Kafka activation remains explicitly controlled until the runtime rollout is attested.

## Red-team finding routing (ADR-0404)

An approved red-team finding is handed to a git-native router that opens either a public issue
(mitigated) or a private Security Advisory (exploitable / unclassified), fail-closed. The producer
side lives in this service:

- **Emit.** `application/SecurityFindingEmitter` records a finding as an ordinary agent proposal
  (`kind=security-finding`), keeping the sensitive detail — title, reproducing test, exposure,
  severity — in the proposal metadata (the private HITL inbox), never on any public surface.
- **Route.** `rest/RedteamFindingResource` (`POST /api/v1/redteam-findings/{proposalId}/route`,
  `ROLE_OPERATOR`) calls `application/RouteApprovedFindingService`, fail-closed by guard order:
  `NOT_FOUND` → `NOT_A_FINDING` (wrong `kind`) → `NOT_APPROVED` (state ≠ `APPROVED`) → route.
  Exposure is re-parsed fail-closed, so an unknown value routes privately.
- **Dispatch.** `client/GithubRepositoryDispatchAdapter` (the `RedteamFindingRouterPort`) sends a
  GitHub `repository_dispatch` (`event_type=redteam-finding`) whose `client_payload` carries **only**
  an opaque `proposal_id` plus the two routing enums (`exposure`, `severity`). The finding title and
  reproducing test are removed from `RoutedFinding` by construction, so no attacker free-text can
  reach the router — on a public repo a workflow input shows on the run page and its logs are
  world-readable. `proposal_id` must match `^[A-Za-z0-9_-]{1,64}$`; anything else is refused before
  dispatch (fail-closed, nothing sent), and the router re-validates the identical pattern first.

Routing is **off unless configured**: with `openbank.redteam.github-token` / `openbank.redteam.repo`
absent the adapter sends nothing and the route returns `NOT_CONFIGURED` (`503`); it never opens a
public channel implicitly.

## Resilience

- `quarkus-smallrye-fault-tolerance` on the outbound calls.
- The chat loop degrades gracefully: a model 429 / "request too large" / backend outage returns a friendly message rather than a 5xx; a whole tool round of errors stops offering tools so the model must answer in text.
- Fail-closed PDP: any OPA transport error, or a missing/malformed OPA answer, is a DENY with `pdpError=true`; in BLOCK mode it stops the call (no fallback to advisory).

## Scheduled-job heartbeat

The agent audit outbox poller registers the fleet workflow-liveness heartbeat `agent-audit-outbox-dispatch` (`DomainMetrics.registerWorkflowLiveness`, seeded at startup) and records a success only on its success path: it is registered only while `agent.audit.kafka.enabled` is true, so a disabled dispatcher cannot report success, and a poll with a failed send does not count. `WorkflowLivenessStale` alerts when the age exceeds twice the expected interval.
