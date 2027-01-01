---
date: 2026-07-30
decision-status: accepted
delivery-status: partial
followup: "#5679 — track pending-list coverage independently of the shared ApprovalItem projection"
authors: [Jiri Raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [governance, admin-ui, authz]
summary: "The inbox design covers 16 ApprovalResources. Today 19 resources project pending approvals into ApprovalItem with payloadRef set to null. The inbox is read-only. D4 calls for governed UI decisions with SCA for money-path actions."
---

# ADR-0227 — Unified approval inbox: one disposition point for human and agent proposals

**Current implementation.** The original decision counted 16 resources. The
[shared projection](../../openbank-libs-domain/src/main/kotlin/com/openbank/libs/approval/ApprovalItem.kt)
now covers 19. `PendingApproval.toApprovalItem` sets `payloadRef` to `null` because
the stored fingerprint cannot retrieve the maker's request. The
[inbox route](../../openbank-admin-ui/src/app/api/approvals/pending/route.ts)
federates pending lists separately. A common response shape alone does not establish
which queues the supervisor can see.
<!-- summary-requires: 19 resources -->
<!-- summary-requires: payloadRef set to null -->

**Delivery note (2026-10-06, branch `agent/adr-0227-inbox-contract`).** D1 and D3 are
shipped; D4 remains, deliberately.

- **D1 (canonical `ApprovalItem`)** — the contract exists in
  `openbank-libs-domain` (`ApprovalItem`, `ApprovalMaker`, `ApprovalRiskClass`,
  `PendingApproval.toApprovalItem`) and the shared `ApprovalEndpointSupport` projects it
  for all 19 shared-store ApprovalResources by extending `ApprovalResponse` **additively**
  (new fields `summary`, `domain`, `amount`, `currency`, `riskClass`, `payloadRef`, all
  optional) — no resource file changed, and the class remains a plain delegate (not a CDI
  bean), so the `AuthorizeInterceptor` four-eyes bean-presence invariant is untouched. The
  18 services whose `openapi.yaml` declares `ApprovalResponse` got the additive properties
  plus a MINOR `info.version` bump per the ADR-0048 api-contract gate (additive ⇒ MINOR);
  communication-service declares no approval schema and is unchanged. Honest sourcing,
  recorded in the type KDocs: `summary` comes from the persisted request binding;
  `amount`/`currency` are null for every record today because the maker's request body is
  not persisted (only its SHA-256 fingerprint is — a null is never "zero amount");
  `payloadRef` is null because the fingerprint is an integrity digest, not a retrievable
  pointer; `riskClass` is UNKNOWN server-side because the authoritative classification is
  rules.yaml `four_eyes` action-class metadata the store cannot see — deriving it in the
  BFF from a static, drift-guarded copy of that metadata was chosen over coupling the
  inbox read to the OPA bundle.
- **D3 (inbox filters)** — `/approvals` gains amount-band, risk-class and age facets
  (`filterAndSortDomainApprovals` in `src/lib/approvals/triage.ts`), with the amount band
  and age band treating absent values as outside every band rather than guessing. The
  inbox stays read-only: no bulk approve, disposal still in the governed per-domain flows.
- **D4 (governed disposal enforcement) remains**, and this note records why it is not in
  this branch: D4's server-side refusal of disposal outside the governed UI must be
  **action-class based** (money-path and destructive classes), but ADR-0224 amended the
  proposal mechanism on the **channel** dimension and explicitly rejected channel-based
  refusal. Shipping D4 on top of the current ADR-0224 text would either re-litigate that
  rejection or enforce on the wrong axis, so D4 needs an ADR-0224 amendment first
  (action-class-based enforcement) before the disposal endpoint can require the
  approver's own UI session plus SCA for money-path classes.

This delivery note predates acceptance. D4 was outstanding at the time of the note.

**Delivery note (2026-08-19).** Phase 1 exists and the ADR's premise about D1 is stale: the
sixteen `ApprovalResource`s do **not** carry sixteen item shapes — they all sit on the shared
`com.openbank.libs.approval.ApprovalStore` / `PendingApproval`, and `findPending` in
libs-domain already documents itself as D2's read side. So D1 is effectively delivered, and the
real gap is coverage of the *read*: measured 2026-08-19, only **2 of 16** services expose a
pending-list `@GET` (sanctions #3472, lending), and the BFF route `/api/approvals/pending`
federated only lending and the agent plane. Every money-path domain — ledger, transaction,
sepa-payment, domestic-payment, balance, sepa-instant, fx, clearing, swift — is invisible to the
supervisor screen, and an unread source renders identically to a source with nothing in it.

That PR closed the smaller half: sanctions was already serving its queue and the inbox was not
reading it. **2026-08-19 (this PR, ledger-service).** Ledger did not even have the smaller half —
it served `PATCH /api/v1/journals/approvals/{id}` (decide) but no `GET` (list), so a
`ledger.reverse` four-eyes decision parked at 202 was discoverable only by whoever had been
handed its id out of band, on the highest-priority money-path service per #5679's own ordering.
Now serves `GET /api/v1/journals/approvals`, federated into `/api/approvals/pending` as a fourth
source. **3 of 16 services now expose a pending list (sanctions, lending, ledger); 13 remain**
(transaction, sepa-payment, domestic-payment, balance, sepa-instant, fx, clearing, swift, account,
billing, consent, notification, party) — tracked in #5679, one PR per service (each an API change
under ADR-0048). D3 (filters, risk bands) and D4 (SCA-bound disposal in the governed UI) are
untouched.

Relates: ADR-0155 (four-eyes mechanism), ADR-0223 D4 (four-eyes rollout),
ADR-0224 D3 (action-class propose/dispose), ADR-0031 (agents propose, humans dispose).

## Context

Maker-checker exists in the platform — sixteen times over, once per service
(account, balance, billing, clearing, consent, domestic-payment, fx, ledger,
lending, notification, party, sanctions, sepa-instant, sepa-payment, swift,
transaction), each with its own `ApprovalResource`, its own item shape, and
its own idea of where the checker looks. The admin UI's `/approvals` screen
covers exactly ONE of these sources: the AI agent's proposal queue
(`/api/agent/proposals`).

The 2026-07 admin-UI audit found the consequences:

1. **A supervisor cannot answer "what is waiting on me, bank-wide?"** without
   walking sixteen service UIs or APIs. In practice they don't — approvals
   age invisibly inside each domain.
2. **Disposal UX is inconsistent**: some services surface their queue in the
   admin UI, some in customer-edge, some nowhere at all (lending's credit
   decisions have no UI surface today).
3. The platform's control philosophy is already *propose → dispose*
   (ProposedOnly guard, ops-message maker-checker, AI agent proposals), but
   there is no shared vocabulary for a proposal across domains, so every new
   approvable operation re-invents it.
4. ADR-0224 D3 extends the same philosophy to the MCP channel: any
   money-path/destructive action becomes a proposal — and needs one governed
   place where it is disposed, with SCA for payment-affecting actions.

## Decision

We will make approvals a single platform concept with one disposition surface.

**D1 — Canonical `ApprovalItem` contract** (in openbank-libs): `{ id,
domain, action, summary, amount?, currency?, riskClass, maker { id, channel,
at }, state, payloadRef }`. Services keep their domain workflows but project
their pending items into this shape — the existing sixteen ApprovalResources
gain a canonical projection rather than a rewrite.

**D2 — One inbox API.** audit-service is NOT the owner (it is an
append-only store); the inbox is a BFF-federated query: the admin UI calls
`/api/approvals` which fans out to each service's canonical pending list and
merges by `(riskClass, at)`. A future event-fed store may replace federation
when volume justifies it — the contract (D1) does not change.

**D3 — `/approvals` becomes the real inbox**: filterable by domain, amount
band, risk class, age; bulk-approve is FORBIDDEN for money-path (each
disposal is individually SCA-bound per ADR-0089). The AI agent proposal
queue becomes one filter facet of the same screen, not a separate concept.

**D4 — Disposal only in the governed UI.** Approving from a chat, an MCP
client, or a raw API client is refused server-side for money-path and
destructive classes (ADR-0224 D3); the disposal endpoint requires the
approver's own authenticated UI session plus SCA where applicable, and
self-approval is refused uniformly (the
`SelfApprovalNotAllowedException` pattern generalised).

## Alternatives considered

- **Keep per-service approval screens** — rejected: the audit evidence shows
  the supervisor's aggregate view does not exist today and cannot be built
  from sixteen shapes; the cost is paid in invisible aging approvals.
- **Event-fed central approval store now** — rejected as phase 1: it
  duplicates pending-state into a new service with its own failure modes;
  federation over the canonical contract delivers the inbox without the
  store, and the contract survives the later swap.

## Consequences

**Positive**
- One queue, one SLA view, one place DORA/SOX evidence points at when asked
  "who approved this".
- New approvable operations inherit the inbox by implementing one contract —
  no new UI per domain.
- The MCP channel's proposals (ADR-0224) and human UI proposals share one
  disposition discipline.

**Negative**
- Sixteen projection adapters to write (thin, but each needs a test).
- Federation adds latency to the inbox page (parallel fan-out, cached
  per-domain; acceptable at current volumes).

**Neutral**
- None.

## Compliance impact

- PCI DSS: not applicable — no cardholder-data environment scope change.
- DORA: a single approval trail supports ICT change-control evidence.
- GDPR: not applicable — approval metadata carries staff, not customer, PII.
- PSD2: D3/D4 keep per-transaction SCA at disposal for payment-affecting
  approvals (ADR-0089 regime).
- CNB: segregation-of-duties evidence is queryable from one surface.

## References

- ADR-0155, ADR-0176 (ops-message maker-checker), ADR-0223 D4, ADR-0224 D3,
  ADR-0031
- The sixteen `*ApprovalResource.kt` files across the fleet; admin-ui
  `/approvals` (agent-proposal-only today)
