<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-agent-service

STRIDE/DFD threat model for the governed agent runtime (the MCP policy-enforcement point + the
reasoning loop), per ADR-0030 D2. Money-path-adjacent: agents may *propose* but never *execute* on
the money path; the `deny` tool tier (`money.transfer`, `money.post.ledger`, `gh.pr.merge`,
`gh.pr.approve`, `secrets.read.raw`) is hard-forbidden for every charter.

- **Status:** Draft (first pass; opened with the ADR-0031 D3 identity-binding change)
- **Last reviewed:** 2026-11-15 (AML decision proposal tool)
- **Owner:** agent-service CODEOWNERS
- **Related ADRs:** ADR-0031 (AI agent governance — this service), ADR-0080 (security hardening /
  pentest follow-ups), ADR-0034 (unified OPA authz), ADR-0002 (hexagonal), ADR-0008 (OTel),
  ADR-0017 (Vault/OpenBao secrets), ADR-0086 (audit hash chain), ADR-0029/0030 (release & supply-chain)

## 0. Posture (read first)

Phase 1 (ADR-0031 D9) is live and **enforcing** (deny-by-default + `block`). Every tool call passes
the `AgentPolicyGate` (in-process charter allow-list + OPA sidecar PDP) and is audited (D5). No agent
takes a state-changing money-path action. The surfaces that accept external input:

- **`/mcp`** (MCP server) — `@RolesAllowed(ROLE_OPERATOR, ROLE_ADMIN, ROLE_COMPLIANCE)`; the agent
  identity is asserted by `X-Agent-Id`.
- **`/agent/chat`** — admin-ui assistant turn (runs as the in-process `ui-assistant` identity).
- **`/api/v1/admin/agents`** — runtime kill-switch, `@RolesAllowed(ROLE_ADMIN)`; actor is the OIDC
  subject, never a body field.
- Scheduled `OversightService` sweep — runs in-process as `compliance-officer` (no external identity).

## 1. Data flow (DFD)

```
operator ──bearer──▶ admin-ui BFF ──bearer + X-Agent-Id──▶ /mcp ──▶ AgentPolicyGate ──▶ OPA sidecar
                                                              │                         (agents.rego)
                                                              ├──▶ McpToolRegistry ──▶ downstream svc REST
                                                              └──▶ AuditEventPublisher
                                                                     (DurableAgentAuditPublisher)
                                                                        │
                                                                        ▼
                                                              agent_audit_outbox (local Postgres,
                                                              same tx as the audited operation)
                                                                        │  AgentAuditOutboxDispatcher
                                                                        ▼  (@Scheduled, gated off)
                                                              Kafka openbank.agent.audit.events
                                                                        │  AgentAuditConsumer
                                                                        ▼
                                                              audit-service → audit_entries
                                                              (append-only, hash-chained)

GitHub Actions (record-agent-merge, ARC runner) ──client_credentials bearer (ROLE_MERGE_RECORDER,
  5-min TTL, minted per run)──▶ POST /api/v1/agent-merge-records ──▶ MergeRecordService
  ──▶ agent_merge_record (Postgres, UNIQUE pr_number = redelivery dedupe)
  └──▶ AuditEventPublisher (same durable outbox, actorType=HUMAN under the merging human)
```

Trust boundaries: (a) browser→BFF (NextAuth session), (b) BFF→agent-service (Keycloak bearer),
(c) agent-service→downstream services (service bearer), (d) agent-service→OPA (localhost sidecar),
(e) agent-service→Kafka (mTLS, KafkaUser `agent-service`, `Write, Describe` on
`openbank.agent.audit.events` and deliberately no `Read` — a component may append to the trail
about itself and may not read it back; `openbank-infra/gitops/components/agent/kafka-agent-mtls.yaml`);
(f) *(removed 2026-09-21, #10383 — no client exists; kept for the history below)*
agent-service→`openbank-communication-service`, client-credentials, read-only
(PublishedStyleProvider, ADR-0285 D5) — fetches the published style for the `ui-assistant`
persona, cached with a short TTL, no baseline fallback (see T-I3). NOT wired into
`AgentChatService.systemPrompt()` or `CatalogReviewService` yet (infrastructure only).
(g) GitHub Actions→agent-service (record-agent-merge, ADR-0031 phase 3): a CI pipeline outside the
cluster identity boundary authenticates as a Keycloak client-credentials client carrying exactly
`ROLE_MERGE_RECORDER` — the only principal that may write `agent_merge_record` rows. The token is
minted per run (5-minute realm TTL), travels in a 0600 header file, and the endpoint is fail-closed:
an unauthenticated/rejected POST fails the workflow run loudly instead of skipping. In-cluster
reachability is enforced by NetworkPolicy (the recorder path is covered by the agent-service netpol)
and the workflow runs on an ARC runner inside the cluster, so the service URL never leaves the
private DNS zone.

## 2. STRIDE

### Workload identity pilot (ADR-0177)

The additional boundary is Kubernetes ServiceAccount issuer → Keycloak → service
bearer token. The stock OIDC provider is hidden on browser login pages. The pilot
uses native JWT Authorization Grant followed by standard RFC 8693 token exchange,
with an explicitly provisioned workload user holding only `ROLE_API`.

- **Spoofing / confused deputy:** validate the issuer's JWKS signature with `RS256`,
  require the sole audience `keycloak`, an enabled federation link and a client
  explicitly allowed to use that issuer. Unknown subjects must not be provisioned
  as a side effect of authentication. Validate wrong audience using a genuinely
  signed assertion; corrupting a JWT proves only signature checking.
- **Replay:** projected ServiceAccount assertions are reusable bearer credentials
  during kubelet rotation. Keep them inside the pod, enforce assertion age and
  expiration, cap the issued token by assertion expiration and request no refresh
  token. Theft during that bounded window remains a risk. Offline JWKS validation
  does not provide immediate pod-deletion revocation; issued tokens expire naturally.
- **Elevation of privilege:** preserve the workload user and `ROLE_API` through
  standard exchange. Do not add operator/admin roles or enable legacy external
  exchange to make a failed test pass. OPA still authorizes individual actions.
- **Availability / rollback:** existing client credentials remain the fallback;
  the service consumer is a later flag-gated rollout. Revert the pilot client's
  JWT grant attributes to disable the new path without deleting the IdP or users.

Evidence: `openbank-infra/e2e/keycloak_workload_identity_test.py` exercises a real
throwaway Keycloak with synthetic signatures: both positive stages, unknown
identity, unauthorized client, wrong/multiple audiences, expiry, signature failure,
browser-provider hiding and the unchanged client-credentials fallback.

### Spoofing

- **T-S1 — agent-identity forgery (privilege selection).** The `/mcp` surface authenticates the
  *operator* but the `X-Agent-Id` header names *which agent charter* to run. Without a binding, any
  authenticated operator could assert a higher-privileged charter (e.g. `ROLE_OPERATOR` asserting
  `compliance-officer`) and inherit its read tools — a vertical privilege escalation through a free
  header. **Mitigation (this change, D3a):** `AgentIdentityBinding` binds the assertable agent-id to
  the operator's *verified* Keycloak roles, **deny-by-default**; a rejected assertion yields no
  identity (deny-by-default at the gate), an empty `tools/list` (no disclosure), and an audited
  `agent.identity.rejected` event attributed to the OIDC subject. **D3b (verify side, this change):**
  `AgentSvidVerifier` accepts a per-run OpenBao-issued client cert (CN = agent id) proven via a
  PoP signature (`X-Agent-Cert` / `X-Agent-PoP` / `-Ts` / `-Nonce`) — chain to the `pki-agent` CA
  (#2405), cert-validity window, signature, timestamp freshness and single-use nonce. **D3b fully
  enforced (#2488):** `AGENT_IDENTITY_SVID_ENFORCED=true` — no SVID = rejected; the D3a header
  binding is now %dev/%test only. **D3b hardening (#2488):** after cert-chain verify, the CN is
  additionally cross-checked against the operator’s D3a role binding (`method=svid_cn_binding`
  audit) — a `compliance-officer` CN is rejected even with a valid cert if the operator holds only
  `ROLE_OPERATOR`. **Residual:** OpenBao outage → BFF mint fails → `/mcp` rejected (fail-secure;
  GitOps break-glass: flip `SVID_ENFORCED=false` and redeploy). OpenBao is HA (Raft 3-node).
- **T-S2 — anonymous reach.** `@RolesAllowed` blocks unauthenticated callers in prod (OIDC on); the
  binding additionally fails closed. In `%dev/%test` OIDC is off (anonymous) and the legacy header
  trust is preserved — acceptable because those profiles never touch real data or a real cluster.
- **T-S3 — security-control off-switches.** Two env flags:
  `AGENT_IDENTITY_BINDING_ENFORCED=false` (disables the D3a role binding) and
  `AGENT_IDENTITY_SVID_ENFORCED` (true = SVID required; false = rollout fallback). Flipping either
  is a change-controlled GitOps PR. `BINDING_ENFORCED=false` must never be set in production;
  `SVID_ENFORCED=false` is the break-glass if the BFF mint path is degraded.

### Tampering

- **T-T1 — audit tampering.** Agent actions emit `AuditEvent`s to the append-only audit-service,
  protected by the per-event hash chain + externally-signed anchors (ADR-0086 / ADR-0031 D5, #2383).
- **T-T2 — policy bypass.** The in-process charter allow-list (ADR-0080) denies out-of-charter
  capabilities *before* the PDP, so a compromised/unreachable OPA sidecar cannot widen privilege
  (fail-closed; `block` mode keeps blocking). In `block` mode a PDP connectivity error is now
  DENIED for every tool (#15758; previously it degraded to advisory with a WARN), reported as its
  own `pdp_unavailable_denied` outcome on `openbank.agent.policy.gate.decisions`. In `advisory`
  mode the call still proceeds. **Residual:** an OPA outage halts all agent tool calls in `block`
  mode (availability traded for integrity).

### Repudiation

- **T-R1.** Every decision (ALLOW/DENY), tool execution, model completion and identity rejection
  is audited with an attributable actor (AI_AGENT for agent actions, the OIDC subject for operator
  actions). Kill-switch flips record the OIDC subject, never a body field.
- **T-R2 (issue #6191, ADR-0031 D5).** Those events reach a durable record and not only a log line.
  Until #6209 the fleet's only `AuditEventPublisher` implementation was the log-only fallback, so
  the DFD arrow above credited a Kafka delivery that no code performed — the evidence for every AI
  action was a log line written by the same process whose behaviour a dispute would put in question.
  `DurableAgentAuditPublisher` (an `@Alternative`) now enqueues into `agent_audit_outbox` inside the
  audited operation's own transaction, so an audit call returns only after the source database has
  acknowledged the row; `AgentAuditOutboxDispatcher` drains it and marks a row published only on
  Kafka ack, leaving a failed send claimed for retry with `last_error` recorded.
  `AgentAuditConsumer` acks the Kafka offset only after `audit_entries` has committed, and the
  producer's `eventId` is the row's `entry_id`, so an at-least-once redelivery de-duplicates rather
  than double-chaining (`AgentAuditRedeliveryIT`).
  **Residual, stated rather than implied:**
  - **The transport is enabled by deployment, not by default.** The baked defaults of
    `AGENT_AUDIT_KAFKA_ENABLED` (agent-service) and `AUDIT_AGENT_AUDIT_KAFKA_ENABLED`
    (audit-service) remain `false`, which keeps local dev and tests fail-closed. The GitOps
    manifests set both to `true`, and audit-service's msg-override ConfigMap supplies the
    consumer's `group.id`/`auto.offset.reset` (#14200). An environment deployed without those
    overrides keeps provenance in agent-service's *local* outbox only, where it never reaches the
    tamper-evident trail.
  - **`aggregate_id` degrades to the `unknown` sentinel.** The envelope spells the acted-on
    resource `aggregateId`; `AuditConsumer.inferAggregateId` derives that column from a fixed chain
    of business id field names and cannot see it. The row is therefore attributable to the actor
    but not joinable to the resource, and `audit_entries` is append-only so it can never be
    corrected. Measured by `AgentAuditEventPersistenceIT`, which asserts the sentinel rather than
    agreeing with it silently.
- **T-R3 (ADR-0031 phase 3) — merge-evidence repudiation.** `POST /api/v1/agent-merge-records` exists
  alongside the additive `POST /api/v1/agent-merge-records/app` for App execution,
  precisely to close the "an agent merged its own PR and nobody can prove a human decided" gap: the
  record of WHO merged an agent-authored PR enters out-of-band (the `record-agent-merge` CI workflow),
  and the agent has no write tool to self-report. Ingest is audited once as `agent.pr.merged` under
  the actual executor: `HUMAN` for direct human merges, `SERVICE` for the trusted GitHub App. The
  approving human is separate authorization evidence, never substituted into the executor.
  **Spoofing controls (trust
  boundary g):** `@RolesAllowed("ROLE_MERGE_RECORDER")` — not `ROLE_ADMIN`, not `ROLE_OPERATOR`; a
  dedicated role on the merge-evidence API, proven by negative IT tests (ROLE_ADMIN-only token →
  403). It may ingest, read schema capability, and read back one committed PR record; it cannot
  enumerate the oversight list or access unrelated resources. The credential is minted per run from a client secret held in GitHub secrets and
  scoped to the recorder job only. **Tampering controls:** `pr_number UNIQUE` + `ON CONFLICT DO
  NOTHING` makes webhook redelivery idempotent — a replayed POST returns the stored row with
  `inserted=false` and emits no second audit event, so the evidence cannot be inflated by re-sending;
  conflicting App executor/head/authorization evidence returns 409. Runtime/checksum audit failures roll back the merge row in the same transaction, so a merge that
  cannot be audited is not recorded as if it were (`AgentMergeRecordApiIT`). **Residual:** the
  recorder authenticates with a shared client secret, so anyone with GitHub secret read access in
  this repo can forge a merge record — mitigations are repo-level (secret scoping, branch protection,
  and the fact that the recorder's own writes land in the same hash-chained trail they extend, where
  a forgery would collide with GitHub's own merge history on dispute) and the workflow is observable
  (fail-closed, tracking issue on failure). A stolen recorder credential still cannot write anything
  else: the role is restricted to merge evidence. **Authorization provenance:** App merges under the `codex/` exclusion
  require the latest trusted premerge decision on the exact head, a successful main owner workflow
  and successful writer job; revocation, foreign identity, missing evidence and API errors fail
  closed. Bounded historical reconstruction is explicitly PR-scoped, with actual request and
  immutable merged-event references; it never certifies SHA approval or historical compliance.
  Later non-codex PR-scoped intent uses a separate `POLICY_PR_AUTO_MERGE` proof: the
  canonical merge's first-parent policy blob must be explicitly reviewed and digest-verified,
  its recognized prefix rule must allow the branch, and the complete owner-request/merge-event
  timeline must match. Unknown policy source, mixed proof families, and exact-head revocation
  fail closed. Policy context does not attest executed workflow source or full historical
  compliance. The additive `/app-policy` endpoint and optional `policyAuthorization` response
  preserve the old closed wire enum; the backend rejects codex downgrades and policy-SHA retry
  conflicts. The producer requires the dedicated capability flag before new-proof writes.
  The producer verifies backend schema capability before writing and independently reads committed
  evidence back. Timestamp bounds reject future observations; retries preserve the original
  historical observation. HTTP/Postgres/outbox regressions cover these properties in
  `AgentMergeRecordApiIT`; proof-validator negatives and real HTTP redirect-isolation regressions
  are enforced by `.github/scripts/test-merge-authorization-proof.py`.

### Information disclosure

- **T-I1 — tool-schema disclosure (pentest FIND-S4-03).** `tools/list` advertises only the calling
  agent's charter tools (ADR-0080). A *rejected* identity returns an empty list. **Residual (accepted):**
  an authenticated operator that presents *no* identity at all (no SVID, no `X-Agent-Id`) still sees the
  full tool-schema list — this is the legacy least-restrictive default and is bounded by the call path,
  which denies every actual invocation at the gate (no charter ⇒ deny-by-default). It is not a data
  path, only schema names; closing it (default-deny on no-identity `tools/list`) is a follow-up.
- **T-I2 — prompt-injection exfiltration (FIND-S4-05).** Untrusted tool results are wrapped in
  data markers; the system prompt forbids following embedded instructions; the charter allow-list +
  gate bound what any missed phrasing could reach. PII is masked on every agent data scope.
- **T-I3 — `communication-service` leg (ADR-0285 D5).** **Information disclosure / tampering** — a
  compromised communication-service serves a poisoned style, or the read exposes something it
  shouldn't. The read is read-only, client-credentials, `GET .../published` only — no write path,
  no customer or operator data crosses this boundary (style content is bank-authored prose, never
  PII). Moot today regardless: nothing composes the fetched style into a live prompt yet
  (PublishedStyleProvider is unused infrastructure, not wired into `AgentChatService.systemPrompt()`
  or `CatalogReviewService`), and unlike `openbank-copilot-service`'s equivalent provider it has no
  git-registered-baseline fallback to poison in the first place — `ui-assistant`'s ADR-0148 registry
  entry has never been split into `core.v1`/`style.v1`, so a total failure returns `null`, not a
  substitute prompt. Blast radius reassessed when a composition cutover is actually proposed —
  *open, tracked with that follow-up*.

### Denial of service

- **T-D1.** Per-charter budgets (`CharterRateLimiter`: runs_per_day pre-flight + tokens_per_run) and
  the kill switch (config baseline + runtime break-glass) bound runaway loops and cost.

### Elevation of privilege

- **T-E1 — charter escalation.** Covered by T-S1 (identity binding) + T-T2 (charter allow-list) +
  the hard-forbidden `deny` tier. No agent can reach `money.transfer` / `gh.pr.merge` regardless of
  identity. Segregation of duties (a dev agent may open a PR but not merge/approve — author ≠
  approver) is enforced by GitHub branch protection + CODEOWNERS today; codifying it in the agent
  policy is **D3b (planned)**.

## 3. Open items (tracked under issue #2386)

- ✅ **D3b SHIPPED:** short-TTL OpenBao `pki-agent` cert per run + PoP; agent identity from a verified
  credential, not a header (#2405 issuer, #2412 verify, #2439 mint). Verify side is flag-gated
  (`svid.enforced`); flip to enforced after the BFF is live (runbook 0007).
- **D3b hardening:** a *verified* SVID currently bypasses the D3a role binding (the CN is trusted as
  the identity). The OpenBao `agent-run` role is constrained to the `ui-assistant` CN so a compromised
  minter cannot forge a higher-privileged charter; a deeper defense (verify the CN against the
  operator's roles) is a follow-up. Requires admin-ui pod compromise to exploit; deny tier untouched.
- **D3b:** author≠approver codified in agent policy (not only GitHub branch protection).
- Explicit per-run OTel trace already live (D7, #2385); LLM-level Langfuse observability planned.
- **`AgentChatService`/`CatalogReviewService` composition cutover (T-I3, ADR-0285 D5):**
  the unwired PublishedStyleProvider was removed (#10383); the cutover reintroduces the read. Unlike
  copilot-service, there is no `core.v1`/`style.v1` registry split for `ui-assistant` to compose
  yet — that is a separate, later decision (registry entry + ADR-0148 evals), not this change.

## 4. Change log

- **2026-11-16 (sanctions false-positive triage, #16381):** New MCP tool `sanctions_review_check`,
  capability `sanctions.review.maker`, compliance-officer only. **New upstream WRITE grant:**
  `service-account-openbank-agent` may call `sanctions.clear` on `POST /api/v3/sanctions/review` as the
  four-eyes MAKER (rule `service-agent-sanctions-review-maker`). It is never granted
  `sanctions.approval.decide`, and self-approval is refused by the approval store, so a human is always
  the checker. **STRIDE-E:** an injected prompt can at most queue pending approvals (bounded by the
  store's per-maker pending limit) that a human must approve one by one; the tool refuses to confirm a
  hit (target CLEAR only) and any check not awaiting review. **Dependency:**
  the control rests on sanctions-service `AUTHZ_FOUR_EYES_ENFORCE="true"`; with it off the review would
  execute unapproved, so `AgentMachineGrantCharterAlignmentTest` fails unless the deployed value is
  `"true"`. **STRIDE-R:** maker is the agent identity (approval `makerActorKind`), checker the human id.
  **Unattended runs cannot submit (#16455 review):** the oversight sweep shares the compliance-officer
  charter, so `sanctions_review_check` is INTERACTIVE_ONLY: never offered to, and refused at
  execution by, the chat loop the sweep runs through, and refused by the tool itself unless a
  verified person drives the MCP session. **Accepted risk (owner, 2026-11-16):** the person who instructed the agent may also be the checker,
  so one human plus the agent can clear a hit; see the sanctions-service threat model for rationale.
  Rollback: revert (drops the rego rule, the ROLE_API admission and the tool together).

- **2026-11-15 (AML false-positive triage):** New MCP tool `aml_propose_case_decision`, capability
  `propose.aml.decision` (tier `write_proposal`), granted to the `compliance-officer` charter only.
  It reads the case through the existing `aml_get_case` path, refuses an unknown target status, a
  closed case, a no-op transition or a rationale under 10 characters, and queues an agent-service
  HITL proposal. **No new trust boundary and no new upstream grant:** agent-service holds no AML
  write client, aml-service is not called with a write, and `shared_m2m_matrix_write_grants` is
  unchanged. **STRIDE-E:** an injected prompt can at most create a proposal; the AML decider of
  record stays the authenticated human who approves and records it (aml-service `decidedBy`), and
  held-payment / monitoring cases keep their own four-eyes flows (ADR-0374). **STRIDE-R:** every
  call is audited as `agent.mcp.tool_exec` with the charter model id; the proposal carries the
  agent's rationale. `ui-assistant` is not granted the capability (FIND-S4-05). Rollback: revert.

- **2026-11-11 (#15758 item 5):** `AgentPolicyGate` fails closed when the policy decision point errors in
  `block` mode (EU AI Act Art. 14). New outcome `pdp_unavailable_denied`. Rollback: revert the commit.

- **2026-10-16 (#12883):** ADR-0031 phase 3 merge-evidence ingest. New inbound trust boundary (g):
  GitHub Actions `record-agent-merge` → `POST /api/v1/agent-merge-records` with a per-run
  client_credentials token scoped to a dedicated `ROLE_MERGE_RECORDER` realm role (least privilege —
  `ROLE_ADMIN` is rejected by design). New STRIDE entry T-R3 (repudiation: who merged an
  agent-authored PR, evidenced out-of-band, idempotent by `pr_number UNIQUE`, audited once as
  `agent.pr.merged` / `HUMAN`). Attestation runbook: `docs/runbooks/0018`.
- **2026-09-21 (#10383):** Removed PublishedStyleProvider, PublishedStylePort and
  CommunicationStyleClient/CommunicationStyleAdapter — zero production consumers, and the
  client's URL was never supplied in gitops (it fell back to localhost). Trust boundary (f) no
  longer exists; T-I3 is moot until the composition cutover rebuilds the read with its URL wired.
- **2026-09-11 (ADR-0285 D5 client infra, T-I3):** Added PublishedStyleProvider (client-credentials
  read of `communication-service`'s published style for the `ui-assistant` persona, cache + short
  TTL, no baseline fallback) and CommunicationStyleClient/CommunicationStyleAdapter.
  Infrastructure only — not called from `AgentChatService.systemPrompt()` or `CatalogReviewService`,
  no runtime behaviour change. New trust boundary (f): outbound, read-only, no customer or operator
  data crosses it. See T-I3 and the matching open item.
- **2026-09-21** — **Own machine identity for the charter-gated read tools (#10486 batch 7).** `TransactionServiceClient`, `SepaInstantServiceClient` and `InterestServiceClient` now mint from a NAMED oidc-client `m2m`, Keycloak client `openbank-agent` (`ROLE_API` only), instead of the shared `openbank-services` client. Upstream grants follow the charters: transaction list/read and SCT Inst list/read are granted, because a charter holds `query.ledger.readonly` / `query.payments.readonly`. Interest gets **no** grant, because no charter holds `query.interest.readonly` (ui-assistant denies it explicitly). The interest tools were already unreachable at the agent gate, and are now unreachable upstream as well. `AgentMachineGrantCharterAlignmentTest` fails if a charter gains that capability without the matching upstream rule. **STRIDE-S:** a new credential at Vault KV `keycloak/agent-service`, projected by `agent-service-m2m-oidc`, env ref `optional: false`. Its compromise reaches four reads, against the shared secret's fleet-wide operator reach. **Repudiation improves:** upstream decisions name the agent runtime. The other read clients (account, balance, catalog, ledger, AML, sanctions, FX, clearing, dispute) stay on the shared client for now. Rollback: revert the commit.


## Credit officer copilot (2026-12-15)

**Assets and authority.** The copilot reads a lending officer dossier, produces an immutable drafting
artefact with exact pointer/value citations and records separate officer quality feedback. It has no
approve, decline, pricing, state-transition or disbursement operation. The deterministic lending engine
and the authorised human remain the credit decision-makers.

**Trust boundaries.** The Admin UI BFF accepts only an authenticated NextAuth session and forwards its
Keycloak bearer to agent-service. Agent-service forwards that same caller bearer to the lending dossier
endpoint; it does not replace the officer with a more privileged service identity. The dossier text is
untrusted data inside explicit markers, model calls have no tools and output must pass strict JSON and
exact citation validation before persistence. The versioned system prompt is loaded from the ADR-0148
registry in `openbank-libs`, so its audited prompt hash resolves to reviewed source. This synchronous,
zero-tool activity deliberately does not add Temporal (ADR-0031 D6); lending origination keeps its
existing independent Temporal workflow.

- **T-CO1 — IDOR across brief UUIDs.** A role alone is insufficient. Brief-by-id, latest-by-application
  and feedback all re-read the exact application's dossier with the caller bearer before returning
  evidence or appending feedback. Downstream denial propagates; a UUID is never treated as authorization.
- **T-CO2 — feedback tampering or repudiation.** Generated JSONB is never updated. V10 stores each
  ACCEPT/EDIT/REJECT event separately with the authenticated actor and timestamp; a database trigger
  rejects UPDATE and DELETE. Existing sandbox feedback is backfilled without changing the brief.
  This is an application audit history, not a replacement for the central hash-chained audit trail.
- **T-CO3 — prompt injection and unsupported claims.** Dossier values cannot supply instructions or tool
  calls. Only exact source pointer/value pairs are accepted as cited facts. The policy block is copied
  from lending, not inferred by the model. Open items may be UNKNOWN or REFER, never a credit verdict.
- **T-CO4 — sensitive-data processing.** The default capability admits only SELF_HOSTED models. Hosted
  processing through the in-cluster LiteLLM endpoint requires the explicit sandbox opt-in and a verified
  synthetic taint from the named service account. An untainted interactive request sees no hosted
  capability and cannot generate through that route; it can still restore and review a service-generated
  brief after lending reauthorization. Real customer PII requires an approved processing route, retention
  and contractual controls.
- **T-CO5 — unsafe restoration.** The BFF validates the application UUID and restores only the newest
  brief whose application passes the same lending check. A missing brief is an empty state, not an
  invented draft; restoration failures do not block the existing human review.

NetworkPolicy must allow agent egress to `lending-service.lending.svc:8126` and lending ingress from
`platform`. Sandbox-only Argo image/network ignore exceptions are not part of the STD target state.
