---
date: 2026-07-30
decision-status: accepted
delivery-status: partial
authors: [Jiri Raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [authn, authz, ai-agents]
summary: "Staff drive MCP tools under their own realm roles via RFC 8693 on-behalf-of exchange — bounded role subset, act-chain, short TTL; mutations follow an action-class propose/dispose matrix, never channel-based rules."
---

# ADR-0224 — Human-operator MCP channel: on-behalf-of token exchange with bounded role subsets

Extends: ADR-0195 (MCP caller authentication and consent binding).
Relates: ADR-0031 (agent governance), ADR-0034 (unified OPA),
ADR-0177 (workload identity, proposed), ADR-0223 (channel-agnostic authz).

## Context

The MCP plane (ADR-0181/0195) is built for EXTERNAL PSD2 agents: identity
`agent:<id>`, charter capabilities, live consent binding. Backoffice staff
with realm roles (`ROLE_OPERATOR`, `ROLE_COMPLIANCE`, …) have no identity
path to MCP at all — yet the same governed tool surface is exactly what an
operator copilot / AI assistant needs, and the platform direction
(ADR-0203/0217/0222) is agentic operations.

Three ways to admit a human operator were on the table:

1. **Token passthrough** — hand the operator's access token to an arbitrary
   MCP client. Rejected: the token is not audience-bound to mcp-service, the
   client is uncontrolled (CLI agents, IDEs), there is no privilege
   downgrade, and a leak equals full identity. This is the confused-deputy
   shape the MCP authorization guidance warns against.
2. **Charters-per-persona** — define agent charters mirroring staff roles.
   Rejected: it duplicates the role vocabulary into a second matrix — the
   defect class of #2404, which ADR-0223 D5 exists to kill.
3. **On-behalf-of token exchange (RFC 8693)** — the operator exchanges their
   token for an audience-restricted, role-bounded, short-lived token whose
   `act` (actor) claim records the agent session. OPA then evaluates the
   SAME role vocabulary as for REST (ADR-0034's whole point).

ADR-0195 already anticipates this trajectory: the token "MAY start as a
standard Keycloak grant … and SHOULD converge on RFC 8693 once ADR-0177
lands". ADR-0177 is still proposed, so this ADR must not hard-depend on it.

## Decision

We will admit human staff to the MCP plane as a second principal class via
on-behalf-of token exchange, with proposal semantics decided by action
class, not by channel or actor kind.

**D1 — Second principal class on mcp-service: HUMAN staff tokens.** The
operator's access token is exchanged at Keycloak (RFC 8693) for a token
that: is audience-restricted to `openbank-mcp-service`; carries
`roles = requested ∩ granted` (a bounded subset the operator actually
holds); carries an `act` claim identifying the agent session and client;
has a TTL in minutes. mcp-service validates it like any OIDC token and
classifies the principal as `HUMAN` (the classifier
`AuthorizeInterceptor.principalType()` already exists).

**D2 — Session binding instead of consent binding.** Staff hold no PSD2
consent; the binding equivalent is an **agent session** issued from the
admin UI after step-up authentication. The session records the role ceiling
and purpose. mcp-service validates the session LIVE on every call — the
revoke-aware pattern ADR-0195 established with consent-service — so ending
the session (or offboarding the operator) kills outstanding tokens'
usefulness immediately.

**D3 — Action-class matrix, not channel rules.** Money-path and destructive
actions (the same classification as ADR-0223 D4) are ALWAYS propose→dispose,
regardless of whether the maker is a human in the UI, a human via MCP, or an
AI agent — and disposal happens only in the governed UI surface with SCA,
never by free-text chat confirmation. Read-only and low-risk actions execute
directly under `@Authorize`. This removes today's inconsistency where the
UI shows a Freeze button that 403s on click.

**D4 — MCP client registry.** Only allow-listed clients (client_id +
attestation + per-client scope ceiling + kill-switch) may complete the
exchange. Two profiles: *embedded console* (chat surface inside admin UI —
the exchanged token never leaves the BFF; the BFF relays calls server-side)
and *external client* (the OBO token is handed to the client, bounded and
short-lived; DPoP sender-constraining is a documented follow-up, not a
blocker).

**D5 — OPA input carries the act chain.** For MCP calls by humans the PDP
input includes `principal.type=HUMAN`, the bounded roles, and
`act: [agent-session, client]`. Shared predicates (ADR-0034 D1) evaluate
identically to REST; policy can additionally gate on delegation depth and
client identity. Audit events carry channel + act chain (ADR-0226).

## Alternatives considered

- **Token passthrough** — rejected (Context item 1): no audience binding, no
  downgrade, uncontrolled clients, confused deputy.
- **Charters-per-persona** — rejected (Context item 2): duplicates the role
  matrix into a second vocabulary.
- **Sender-constrained tokens (DPoP/mTLS) from day one** — deferred: adds
  client-side key management to every MCP client before the first operator
  benefit lands; recorded as follow-up for external clients.

## Consequences

**Positive**
- One role vocabulary, two channels, one PDP — operators get agentic tooling
  without a parallel permission system.
- Bounded, short-lived, audience-restricted tokens cap the blast radius of
  an MCP client compromise far below an operator's full identity.
- propose/dispose by action class unifies the human and agent control
  philosophy the platform already shipped (ProposedOnly, SCA disposal).
- The embedded-console profile lets the operator copilot ship with zero
  token exposure to any client.

**Negative**
- Keycloak token-exchange flows and the session-validation call add latency
  and a runtime dependency on the identity plane per tool call (cached
  validation with short TTL mitigates; fail-closed on outage).
- Two client profiles double the client-governance surface (registry,
  attestation, kill-switch).

**Neutral**
- When ADR-0177 lands, session issuance SHOULD converge on
  platform-attested exchange; the resource-server contract (D1–D5) is
  unchanged, exactly as ADR-0195 predicted for its own evolution.

## Compliance impact

- PCI DSS: not applicable — no cardholder-data environment scope change.
- DORA: act-chain audit and client registry support ICT asset control and
  incident forensics (third-channel access is inventoried and revocable).
- GDPR: bounded role subsets and purpose-bound sessions support
  data-minimisation and purpose limitation for staff access to PII.
- PSD2: D3 keeps per-transaction SCA at disposal for payment-affecting
  actions (ADR-0089 regime); no change to customer-facing SCA.
- CNB: not applicable — no prudential reporting scope change.

## References

- ADR-0181, ADR-0195 (MCP plane), ADR-0031/0034 (agent governance, unified
  OPA), ADR-0177 (workload identity), ADR-0203/0217/0222 (business-plane
  agents), ADR-0223/0225/0226 (this programme)
- RFC 8693 (OAuth 2.0 Token Exchange)
- openbank-mcp-service McpToolRegistry / McpEndpoint (capability mapping,
  absent = refused)

## D6 — Operator discovery and Admin UI coverage (partial)

ADR-0225 determines visibility, ADR-0228 owns entity resolution and ADR-0229
owns persona navigation. None makes a page, a BFF route or a service tool an
operator grant. Keep the embedded console on the ADR-0056 BFF. Discover on
explicit request through the existing OBO relay. Keep agent-service results
separate even when names match. Empty results can also mean caller resolution
failed. Never infer authorization or successful execution from discovery.

Use the existing navigation catalog and typed entity references for links.
Map each workflow to an owning service, action, effect, input/output contract,
data classification and evidence for each role. Report classified, executable,
human handoff and excluded actions separately. Start with AML list and detail.
Require parity of redaction, record scope and pagination with the UI, including
denial after revocation. An agent adapter qualifies only if the downstream
decision preserves both operator and client restrictions. Do not generate
grants from OpenAPI or route discovery.

Treat returned content as data. Keep record content out of discovery, model
prompts and telemetry by default. Review purpose, retention, data recipients
and export permissions before enabling each workflow. External access requires
D4 admission and a separate data processing review. Pair a single tab explicitly
before typed navigation, expire pairing with the session and protect unsaved
edits. No arbitrary URL, DOM command or generic proxy. D3 dispositions bind to
the reviewed version and expire on change. Reconcile ambiguous outcomes by
idempotency key before retry. Correlate actual outcomes under ADR-0226.

### Embedded operator contract

System → Agent hosts the operator panel when the embedded OBO channel is
enabled. The same-origin JSON-RPC endpoint `/api/agent/admin-mcp` reserves
`admin.*` for local presentation. It authenticates the UI session, checks
the operator permission and resolves the catalog again on selection. A local
result prepares a link. The operator clicks in this tab and the target page
loads through its normal access checks. These steps do not read case data on
behalf of a model. A filter applies to the loaded table, with a visible reset.
The AML register and dispute portfolio keep their original snapshot totals.

| Tool | Operator outcome |
| --- | --- |
| `admin.ui.pages` | Browse permitted destinations in batches of twelve, rechecking roles on each page |
| `admin.ui.search` | Search Czech or English navigation within the caller's visible destinations |
| `admin.ui.navigate` | Resolve an internal catalog destination for review |
| `admin.ui.record` | Select a reviewed record kind and a UUID within the operator's destinations |
| `admin.accounts.queue` | Prepare account status and type in the saved view |
| `admin.transactions.queue` | Prepare transaction status and type in the saved view |
| `admin.review.open` | Review a typed approval, balance-sheet snapshot or other permitted record |
| `admin.reference.open` | Resolve a bounded document or operations identifier within a fixed route |
| `admin.aml.queue` | Select status, risk, assignment and ordering in the register |
| `admin.aml.case` | Open one case by validated UUID |
| `admin.disputes.queue` | Filter the disputes portfolio by status and service deadline |

Service tool requests continue through the existing OBO relay. Discover
under the current operator and execute reviewed reads explicitly. A change
of operator or roles discards the catalog, form and results. The authority
for downstream calls remains with the service. The console or a native approval page
own the final human disposition under D7. Track runtime evidence and the remaining
workflow mappings in #20857.

### Delivery check

In openbank-admin-ui run `npm test -- src/test/operator-tool-catalog.test.tsx
src/test/operator-navigation.test.tsx src/test/obo-mcp-relay.test.ts
src/test/admin-mcp-route.test.ts src/test/operator-workflows.test.ts`.
Expect discovery on demand, typed calls, cancellation on identity change,
denied navigation outside the catalog and independent workflow validation.

The role walkthrough in `src/test/operator-page-parity.test.ts` traverses
`admin.ui.pages` and resolves the exact keys again. A new static workflow
that cannot be reached for any tested role fails the suite. Login, denial,
error, privacy and redirects are outside the workflow denominator. Resolving
a link proves the handoff contract. Page rendering and every mutation need
independent evidence. Exercise the embedded UI with a fresh test server via
`OBO_MCP_ENABLED=true npm run test:e2e -- e2e/embedded-operator-mcp.spec.ts`
under the Admin UI package.

Run `node scripts/admin-mcp-coverage.mjs --csv` to enumerate static evidence.
The pretest hook checks the reviewed surface against the source tree. Review
changes to pages, handlers, controls and registry declarations before running
`node scripts/admin-mcp-coverage.mjs --update`. Static markers can represent
several workflows or miss an indirect call. They require separate role parity
evidence. The hook checks drift, while runtime verification tracks delivery.

Before fleet rollout, measure cold and warm list p95/p99, PDP calls per
request, cache size, response bytes and throttling at target concurrency.
PolicyFilteredToolCatalog evaluates each candidate on a miss. Require bounded
fan-out or batch evaluation before fleet expansion. Roll back by disabling
the embedded profile and reverting the panels. Runtime parity and load
evidence remain outstanding.

## D7 — Staff forms, batch runs and independent review (partial)

Classify each operator tool by what a caller can complete. The original
inventory had 60 entries including 17 transfers to native pages. The
workflow inventory test follows each original operation by its stable key.
A link, a live state check, a draft inspection, acceptance of a job and a
recorded checker decision prove different outcomes. Count each separately.
Use the runtime registry to measure available tools for each role combination.
A tool can cover several controls and a single inbox spans multiple domains.

Extend the embedded profile with typed adapters in the reserved
`admin.form.`, `admin.bulk.` and `admin.approvals.` families. The underlying
service owns the transition, role grant, resource scope and maker/checker
invariant. Each adapter declares a closed schema, a page, a domain permission,
an effect and any additional conditions on the operator. A specialist needs
both operator-channel access and the exact native grant. Adding an adapter
never creates a grant. Reject unknown fields and targets. Never let a model
supply an actor, bearer, permission, service address or execution method.

- **Admission.** Discover local operations only alongside an admitted service
  catalog. Check the current OBO token through `GET /api/v1/mcp/sessions/current`.
  Resolve its subject, live bound session, TTL, client and effective roles in
  mcp-service. Intersect with the authenticated staff roles. Require recent
  step-up for action calls and repeat admission during inspection and submission.
  Domain services receive the staff credential via existing BFF patterns and
  make the final access decision. The exchanged token stays on the MCP plane.
  Correlate operator session, action and request with the domain audit. This
  local adapter path does not propagate an exchanged act chain to a domain API.
- **Review.** A write via `tools/call` returns a pending ticket with a request
  ID. No MCP operation can confirm it. System → Agent shows the exact typed
  arguments and live evidence through a same-origin review handler. The human
  inspects this data, acknowledges scope and confirms explicitly. The ticket
  binds the session, actor, grants, authentication, operation and normalized
  evidence. Refreshing the evidence changes the confirmation challenge.
  Editing the form discards the preview. Changed evidence, lost grants,
  expired authentication or a different user invalidate the disposition.
  The service checks its own concurrency controls and the independent checker.
  A maker confirming submission never counts as that independent checker.
- **Bulk scope.** Use service-owned jobs or named proposals. Show the audience
  reference, version or bounded exposure before a write. Re-read state on
  disposition. Preserve native limits, pauses and independent approvals.
  A service accepting work does not establish completion of a batch.
- **Data and failure modes.** Keep review evidence and the confirmation
  challenge out of the MCP preparation result. Store pending fingerprints
  and opaque identifiers in a bounded process-local map for 90 seconds.
  A restart or replica change can require a new review. Coalesce identical
  pending drafts within one replica, consume a challenge once and never
  auto-retry a write. A timeout can follow a committed operation. Reconcile
  using the request ID and service record before trying again. Cross-replica
  deduplication and exactly-once effects depend on the domain service.
  Use the existing OBO switch to disable this profile.

### Decision review for #20857

The reviewed catalog for this change contains 93 typed operations across
47 forms, 17 bulk tools and 29 approval tools. Of these, 28 read current
information or inspect a target, two stop at a private payment draft and
63 support a human disposition that calls a service. A proposal may still
require an independent checker. A submitted job may still be pending.

Of the original 17 handoffs, ten can submit an operation for the applicable
role, two offer a typed review and five stop at live card or account
inspection. The source checks exercise 12 of the 27 inbox domains with at
least one permitted decision binding. The other 15 remain evidence lookup
or authorized native work. In particular a generic pending-approval summary
cannot authorize a retry as the original maker. The lifecycle of a delegation
is separate from a client action awaiting a second vote.

- **Can an operator supply a grant or choose the checker?** The session uses
  a bounded subset at issuance and live inspection. The console can project
  catalog author and publisher scopes from both bearers. Each pension office
  additionally requires its named realm role, approval scope and strong human
  identity. A role lost during exchange makes that action unavailable. These
  projections never grant a general agent tool or enter the policy role set.
  A catalog administrator needs a real grant from the issuer.
- **Does checking a box meet four eyes?** A maker may send a draft for review.
  A checker uses a different authenticated identity and the service records
  the decision. Bind the target, operation, reason, revision, effective scope
  and immutable evidence when the service supports it. A native document or
  report may require exact re-entry from the current evidence. The panel
  never supplies a vote from the inbox. A changed target invalidates review.
- **What can finish on the money path?** The payment forms validate the rail,
  amount and identifiers and can request verification of the payee. Their
  private preview has no submission control. The dispatcher also refuses
  submission. A conditional pending response after an immediate creation call
  cannot establish a maker-only contract. A new domain path must bind the
  signed order to a separate disposition before any debit or release.
- **Where does a review end?** Card blocking and cancellation, account
  restrictions and closure, grant withdrawal and unconditional merchant
  deletes expose checks only. The caller needs an independent disposition or
  an atomic revision check as applicable. Cases without authoritative decision
  evidence keep a scoped workbench destination. A native read-only queue
  grants no decision permission. Never substitute one queue's identifier for
  another approval contract.
- **What can change between checks?** Recompute the review from live data.
  Bind a relative expiry to the original draft time. Suppress immediate
  duplicate intent on the same replica even if the bearer rotates. This is a
  bounded reconciliation window. Durable idempotency remains service-owned.
  Campaign extraction uses the live segment until the service freezes it.
  State the maximum audience and snapshot status before starting or resuming.
  Pause admission if an exact immutable audience is mandatory.
- **What data reaches the caller?** AML register tools expose only a filtered
  projection of accessible cases with status, risk tier, assignment presence
  and age. Keep names, narratives, supporting documents and live decision
  material in the domain or human review. Keep credentials, proofs and exact
  arguments out of discovery and action logs.

### Alternatives and evidence

A generic BFF replay cannot encode row scope, actor separation, decision
evidence or safe batch bounds. Reuse typed native handlers. Keep a native
handoff for a transaction signature, an unbound transition or a decision
that needs additional evidence. A handoff checks inputs or current state
and opens a destination. It never completes the underlying write.

Run the inventory check and `npm test -- src/test/operator- src/test/mcp-
src/test/admin-mcp-route.test.ts src/test/obo-mcp-relay.test.ts` in the UI.
The registry test compares literal names with actual adapters and checks
persona reachability, closed inputs and review requirements. Boundary and
bulk-flow tests exercise roles, expired grants, changed evidence, two tabs,
independent actors and refusal by the upstream. The service tests exercise
the current-session contract separately. Record real-realm admission,
per-domain audit correlation, retention, recovery, load, native handoffs
and remaining UI controls in #20857 before claiming end-to-end coverage.
