---
date: 2026-12-02
decision-status: proposed
delivery-status: partial
followup: "#16324, #17926, #6646 — S2b Balance-funded permits and later Legal Orders adoption remain"
authors: [OpenBank contributors]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [accounts, compliance, authz, admin-ui]
summary: "Legal orders run in one LegalCase domain (enforcement, info request, insolvency, estate, seizure). Every blocking source emits one Restriction type; one projection feeds ledger, balance, cards, payments, lending and channels, fail-closed."
---

# ADR-0397 — Legal Orders operating model and a shared account-restriction model

**Delivery audit (2026-12-08).** The shared restriction model and initial Legal Orders slices are delivered. The posting-permit prerequisite and later adoption phases keep the operating model partial.

## Context

ADR-0395 (jurisdictional legal processes and protected funds; `accepted/partial`, on its
own branch and not yet on `main`) decided how a served court or executor order becomes
versioned legal effects applied through the existing money owners, with shared contracts
in `openbank-libs-legal`. Per its own delivery section (PR #17949) it delivers a pure
`LegalEffectRevisionGuard` with no production consumer yet; the Ledger posting permit is
**designed, not delivered**, and follows in a later slice. ADR-0396 (generic insolvency)
decided that insolvency is fed by a monitored register rather than a served instrument
and has its own effect kinds (stay, redirect, stop set-off). ADR-0374 gave payments one
HELD state; ADR-0247 made a fraud hold a party-level hold/release pair. None of them
decides three things this ADR is needed for:

1. **How the bank operates legal orders day to day**: one case inbox, one work queue,
   one set of roles, one approval and disclosure path, regardless of order type.
2. **How a restriction is represented once**, whatever its source. Today four unrelated
   mechanisms each say "this money may not move", each in its own shape:

   | Mechanism | Evidence | Limit |
   | --- | --- | --- |
   | Account freeze | `openbank-account-service/.../domain/model/Account.kt`: `FreezeOrigin { OPERATOR, PARTY_STANDING }`, `AccountStatus.FROZEN` | All-or-nothing; no legal origin; no amount; no protected remainder. |
   | Payment HELD | ADR-0374 (`proposed/planned`) | A payment state, not a restriction; its timeout must never release a legal attachment (ADR-0395 D2). |
   | Fraud hold | ADR-0247 (`proposed/planned`) | Party-level only; fraud-specific event. |
   | Adverse state | `openbank-engagement-service/.../domain/model/Eligibility.kt`: `AdverseState { FRAUD_HOLD, ARREARS, DISPUTE_OPENED, ERASURE_REQUESTED }` | No INSOLVENCY or ENFORCEMENT value; issue #6646 records that ADR-0269 suppression has no upstream feed for them. |

   A new country pack or a new order type should not need a fifth.
3. **Who may see what.** `openbank-admin-ui/src/lib/auth/roles.ts` has no general
   legal-operations role (only the product-scoped `PENSION_LEGAL_APPROVER`; the comment on
   document templates says *"No dedicated \"legal\" role exists yet"*); Customer 360 is gated on
   `compliance:view` only (`src/lib/navigation/catalog.ts`), so a frontline operator who
   must explain a blocked account to a customer cannot see that a block exists, while
   anyone who can see it sees everything.

Corrections to the brief this ADR was drafted from, from repository evidence:

- ADR-0396 (then 0394) explicitly rejected *insolvency as an instrument type inside the
  enforcement model*. D1 below therefore unifies the **case shell** (intake, timeline,
  deadlines, documents, assignment, revisions, audit), not the instrument and effect
  model; each case type keeps its own body and effect kinds.
- ADR-0395 assigns money allocation and protected funds to **Balance**, and ADR-0039
  makes Ledger the golden source. The restriction projection in D2 therefore decides
  *which restrictions are effective*, never *how much money is available*; the ledger
  posting fence is a fail-closed backstop, not the place amounts are computed.
- `StandingReason` in `Account.kt` is documented as deliberately excluding the freeze
  origin. That is the existing tipping-off seam D7 builds on, not a gap to close.
- `AccountService.freezeAccount` always notifies the customer, which ADR-0395 already
  calls unsuitable for orders with notification restrictions. A legal block therefore is
  not a freeze at all (D2).
- A blanket fail-closed on a stale projection would contradict ADR-0395 D2 ("not an
  automatic freeze of all customers during a connector outage") and would block
  protected amounts the law requires to stay payable. D2 scopes it.

No regulatory or programme deadline has been supplied. Every jurisdiction remains gated
on ADR-0380 market evidence and pack activation (D3).

## Decision

### D1 — One Legal Orders domain, one `LegalCase` shell

`openbank-legal-process-service` (ADR-0395) owns a single `LegalCase` aggregate with
`type ∈ { ENFORCEMENT, INFO_REQUEST, INSOLVENCY, ESTATE, CRIMINAL_SEIZURE }`. Common to
every type:

- issuer reference(s), our reference, subject party/accounts, jurisdiction and pack
  revision;
- four distinct instants: `issuedAt`, `servedAt` (or `publishedAt` for register-triggered
  types), `knownAt`, `appliedAt` — never inferred from queue processing time; the gap
  `servedAt→appliedAt` is a reported exposure (D8);
- a `representationRef` to the Party representation of whoever may act for the debtor
  (ADR-0396 Decision 3) — never an authoritative disposition holder of its own;
- original evidence (document hash, channel receipt), an append-only revision history,
  deadlines, assignment and an audit trail of every read and write.

Types differ by **trigger** (delivery for ENFORCEMENT, INFO_REQUEST, CRIMINAL_SEIZURE and
ESTATE; register publication for INSOLVENCY per ADR-0396), by their typed body and effect
kinds (ADR-0395 attachment/disclosure/protection; ADR-0396 stay/redirect/stop set-off),
and by country pack. INFO_REQUEST produces no restriction, only a disclosure response.
ESTATE (death of a client) and CRIMINAL_SEIZURE are reserved as enum values now so the
shell and screens are not reshaped later, but are **deferred**: no intake, effect kinds or
pack until a later ADR or amendment specifies them.

### D2 — One `Restriction` type, one projection, owners unchanged

**Type.** A `Restriction` carries: `source ∈ { LEGAL, FRAUD, AML, OPERATOR, PARTY_STANDING }`
(closed enum, extended only by ADR); for `source = LEGAL` a `legalKind ∈ { ENFORCEMENT,
INSOLVENCY, ESTATE, CRIMINAL_SEIZURE }` mirroring the case type (no `INFO_REQUEST`: that
case type produces a disclosure, never a restriction) (ADR-0396's
"source LEGAL, subtype INSOLVENCY" is this field); `scope` = party | account | pocket |
instrument; `extent` = FULL or an amount with currency; `protectedAmount` where a pack
defines one; effect flags such as `DEBTOR_DISPOSITION_SUSPENDED`; an optional
`representationRef`; `revision`; reason codes (held only by the source service, never published); `tippingOffClass ∈ { NONE, RESTRICTED }`;
`sourceRef` and validity. It is emitted as a **hold/release pair** with a monotonic
revision per `(sourceRef, scope)` — the ADR-0247 wire shape, generalised — plus a
**PENDING** state: a restriction decided but whose terms (amount, scope detail) are not yet
projected. PENDING fails closed on that restriction's scope only. An old release can never
lift a newer hold.

**Who may act is not on the Restriction.** Who may act for the debtor (insolvency
administrator, court representative, heir) is a Party representation (ADR-0232, ADR-0284;
ADR-0396 Decision 3). A Restriction or `LegalCase` carries only a `representationRef` to
that Party record and the effect `DEBTOR_DISPOSITION_SUSPENDED`; it is never an
authoritative disposition holder. Admission resolves the acting party through Party.

**Placement.** A new `openbank-libs-restriction` module (pure Kotlin; depends only on
`openbank-libs-domain` identifiers), accepted explicitly as a new bounded-context lib
under ADR-0317 — not `libs-domain` (ADR-0317 keeps business packages out of the core) and
not `libs-legal` or `libs-fincrime` (either would make every reader depend on another
context's contracts, the coupling ADR-0317 measured as 57 rebuilds per change).

**Need-to-know, at the source.** Each source service publishes restriction events
**already stripped**: opaque restriction id, scope, extent, protected amount, effect
flags, revision, validity, `tippingOffClass`. `source`, `legalKind`, reason codes,
`sourceRef` and `representationRef` stay in the source service (one exemption: the Ledger
fence receives `source`, because precedence between a LEGAL permit and an OPERATOR, AML or
FRAUD FULL restriction depends on it; it never receives a reason code) and are resolvable only
through its audited, permissioned lookup. For `AML` and `legalKind = CRIMINAL_SEIZURE` the
source forces `tippingOffClass` to `RESTRICTED` and cannot lower it, and their streams carry
topic ACLs (D5). The projection and its readers — account-service included — therefore
never learn that a restriction is AML- or seizure-sourced.

**Projection and authority.** One restriction projection, hosted in **account-service**
(which already owns `FreezeOrigin` and `AccountStanding`), consumes the stripped streams
and publishes the effective set per scope to a compacted topic with a watermark. It is
authoritative only for **standing** (FULL extent at party or account scope). An
amount-extent restriction is authoritative only as a Balance encumbrance (ADR-0039,
ADR-0395 D2); the projection mirrors it for display and gating, never for arithmetic.

**Ledger fence scope (S2) — a second, enforcing copy.** The posting fence is hosted in
**ledger-service** (`RestrictionProjectionService`, the S2 restriction posting fence Flyway migration,
`PUT /api/v1/ledger/restrictions/{restrictionId}`). The restriction owner pushes each
decided restriction revision there; Ledger is the **enforcement point** and is
authoritative for whether a posting may proceed. The account-service projection (Kafka,
effect-only) remains the **read model** for standing and channels and is authoritative for
nothing that moves money. Both copies are keyed by `(restrictionId, revision)`: each
applies a revision only if it is higher than the one it holds, so replays and reordering
converge, and the account-service watermark plus a periodic reconciliation (Ledger's
revisions versus the projection's, per restriction id) report any divergence as a finding.
Where they disagree, Ledger's fence decides the posting and the stricter outcome is shown.

**Freshness and proof of absence.** A reader may treat a scope as unrestricted only if it
has consumed the topic up to watermark W and W is within its declared freshness bound.
Consumers embed the library reader; no value movement makes a synchronous call to the
projection on its hot path.

**Restriction versus permit.** Two mechanisms, one per question:

- *What does the customer see as available?* — the **Balance encumbrance**. For a LEGAL
  amount restriction it is placed by an idempotent outbox command from
  legal-process-service and netted from available by Balance's own cover check; it does
  not depend on the projection.
- *May any debit post on a legally covered pocket?* — the **Ledger permit** (ADR-0395's
  original design). With the Ledger flag on, Ledger requires and consumes a single-use,
  revision-bound posting permit for **every** debit on a pocket covered by an active LEGAL
  restriction, amount or full, in the journal's transaction. Protected (unseizable) funds
  stay payable because Balance issues permits for them (S2b); a forced remittance is
  permitted the same way. No permit, no debit.

**Readers and what each does with it** (each keeps its own truth):

| Reader | Effect |
| --- | --- |
| Ledger | Restriction fence on the posting path. Non-legal FULL and PENDING restrictions refuse a debit on their scope. With `openbank.ledger.restriction.legal-enforcement-enabled` on, every debit on a pocket covered by an active LEGAL restriction (amount or full) needs a Balance-issued permit, consumed in the journal's transaction. **Staged activation:** the flag defaults to `false` and is switched on only once Balance-funded permit issuance (S2b) exists — until then LEGAL restrictions block nothing at Ledger and Balance encumbrances are the only legal block. Pockets with no enrolled restriction post freely and take no extra lock. Where fence and projection disagree the stricter outcome wins. |
| Balance | Splits available / blocked / protected; owns the amount arithmetic and allocation per ADR-0395 D2. Available already nets legal and other holds. |
| Cards | Read Balance only (the ADR-0039 cover hold); no second, asynchronous restriction view in the authorisation. |
| Payments | Admission's standing stage reads the projection (proposed amendment to ADR-0374, below). |
| Lending | Default/acceleration trigger and no new credit, per pack (ADR-0396 decision item 5, termination ground keyed to the case id). |
| Engagement | `AdverseState` gains `INSOLVENCY` and `ENFORCEMENT` from the stripped effect plus a permissioned lookup, closing #6646. |
| Customer edge | Reason class and amounts only (D7). |

**Account standing, no new freeze origin.** A legal block is **not** an
`AccountStatus.FROZEN` transition and `FreezeOrigin` does **not** gain `LEGAL`: the freeze
path (`AccountService.freezeAccount`) always notifies the customer, and a second origin
would need precedence rules against `OPERATOR` and `PARTY_STANDING`. Instead
`AccountStanding` is derived from the restriction set: `StandingReason` gains
`ACCOUNT_RESTRICTED`, which by design carries no origin. Customer notice of a legal block
follows the case's notice permission (ADR-0395), never the freeze notification. Partial
legal blocking is a Balance hold; the all-or-nothing freeze stops being the default
response to an order.

**Fail-closed, scoped.** With a stale projection a reader blocks debits on scopes that
carried a restriction at the last good watermark, and admits everything else
(escalation to the legal-ops queue is a later slice; until then only an alert on
projection staleness) rather than stopping every customer — ADR-0395 D2
forbids an automatic fleet-wide freeze on a connector outage. Debits within a protected
amount stay payable. An empty list read from a stale projection is "unknown", never
"unrestricted". LEGAL amount restrictions are unaffected by staleness because they live
in Balance.

**Adjacent ADRs — proposed amendments, not decided here.** ADR-0247 (fraud hold) and
ADR-0374 (payment HELD) are owned by their own ADRs. Follow-ups propose that ADR-0247 emit
its hold/release pair as a `Restriction` with `source = FRAUD`, and that ADR-0374's
standing stage read this projection with HELD referencing the opaque restriction id and a
HELD timeout never releasing a restriction. ADR-0396 depends on this ADR for the shared
type, not the reverse.

### D3 — Packs: one envelope, obligations, typed deadlines, evidenced activation

Legal, insolvency and estate packs use one envelope: ADR-0258 trusted schema and
deterministic hash, ADR-0354 four-eyes activation. Each requirement maps to an obligation
and control in `openbank-libs/governance/regulatory-obligations.yaml` /
`compliance-controls.yaml` (ADR-0379). A deadline is a typed rule (`duration`, `unit`,
`from` instant, calendar id) evaluated against a statutory calendar supplied as pack data and
implemented in `openbank-libs-legal` against the `BusinessCalendar` interface in
`openbank-libs-domain` (a legal calendar is not the ledger business date — ADR-0395).
Payout ordering is pack-defined too. Activation requires attestations and ADR-0253
evidence that the effects carried work in a non-production run; `state: active` alone
activates nothing.

### D4 — Admin UI "Legal cases" area

A new navigation area with its own owner `legal`, containing:

- **Intake**: data-box messages, the executor registry feed and scanned post; signature
  and sender verification; AI extraction of fields with **mandatory human confirmation of
  every effect-driving field** (subject, amount, scope, instants) before any restriction
  is emitted.
- **Work queue** with deadlines/SLA, ageing and assignment.
- **Case detail**: timeline, effects and their application status per reader, the
  Balance calculation (blocked/protected/available), documents, audit.
- **Responses**: disclosure scoped by bank secrecy to what the order asks, four-eyes,
  sent through the channel adapter, with the exact content sent recorded.
- **Payouts**: only after legal force, ordered by service time, maker ≠ checker.
- **Insolvency register monitoring**, **protected accounts**, **KPIs** (D8),
  **connector health**, and a **read-only country-pack viewer**.

Reused, not rebuilt: `ApprovalStore`/`PendingApproval` (ADR-0155) with a new `legal`
source in the unified approval inbox (ADR-0227); the AML case and four-eyes panel
template; `DocumentsPanel` and the document renderer; PII reveal-with-reason; Temporal
(ADR-0101) for deadlines and payouts. A generic **SLA work-queue component** is built
for legal and kept reusable; adoption by AML, KYC or complaints is not committed here.

### D5 — Roles and access

New realm roles in the staff realm files — `openbank-infra/gitops/components/keycloak/realm-template.json`,
`openbank-infra/docker/keycloak/realm/openbank-realm.json` and
`.github/workflows/keycloak/openbank-realm.json`; never in `customers-realm-template.json`: `ROLE_LEGAL_INTAKE`, `ROLE_LEGAL_OFFICER`, `ROLE_LEGAL_APPROVER`,
`ROLE_LEGAL_COUNSEL`, `ROLE_LEGAL_SUPERVISOR` (`PENSION_LEGAL_APPROVER` stays a
product-scoped approver and is not subsumed). The minimal operating set is intake,
officer and approver; counsel and supervisor are kept because PR #17945 already ships all
five, and may stay unassigned until needed; OPA actions `legal.*` in
`rules.yaml: authz.role_action_matrix`; matching admin-ui permissions. `COMPLIANCE`, `DPO`
and `AUDITOR` keep their existing meaning. A `legal:restricted` permission is required to
open CRIMINAL_SEIZURE cases and any restriction with `tippingOffClass = RESTRICTED`.

- Maker ≠ checker is enforced in the domain (the approver of a response, payout or
  release cannot be its maker), not only in the UI or OPA.
- Every read of a legal case is audited.
- **No service account may emit, release or pay out a legal restriction**: no `legal.*`
  write appears in `shared_m2m_matrix_write_grants.declared`, and no role held by a
  service account in any realm is granted a `legal.*` write.
- **One exception, for projection only.** Exactly one machine identity,
  `service-account-openbank-legal-process`, may call `ledger.restriction.apply` to push a
  restriction revision into the Ledger fence; the rego rule denies every other principal.
  Admitting any further machine identity to the Ledger fence requires amending this ADR;
  non-legal FULL blocks (fraud, AML, operator) reach the fence only once their owner is
  admitted that way.
  This does not breach the rule above: the call **projects** a restriction already decided
  and four-eyes-approved in legal-process-service; it creates, widens or releases nothing
  that was not decided upstream, and the revision check refuses anything older.
  `ledger.restriction.apply` is a rego-only action outside
  `rules.yaml: authz.role_action_matrix`, so `shared_m2m_matrix_write_grants.declared`
  cannot record it (`check-matrix-write-grants.py` rejects unmatched entries). Instead the
  exception is pinned by a rego test that fails if the identity check is removed, and is
  documented in the ledger threat model (`docs/threat-models/openbank-ledger-service.md`).
  Follow-up: decide whether the write-grant register should also cover rego-only actions.
- Frontline roles see only the minimal restriction panel (D6).
- Kafka ACLs: the unstripped AML and criminal-seizure restriction streams (and the
  source lookups behind them) are readable only by their source service and the
  legal/compliance case services; every other consumer, account-service included, reads
  the stripped stream only.

### D6 — Customer 360 "Legal restrictions" panel

The 360 page gate widens from `compliance:view` alone to a permission set **only after**
every existing 360 panel (KYC, AML, …) carries its own permission, with an access test
that a frontline role sees the restriction panel and nothing else. The panel is shaped by
role: **frontline** — that a restriction exists, available and protected
amounts, how to obtain a protected account, and nothing at all about the source for
`RESTRICTED` tipping-off classes (the panel shows the same "restricted — refer to
back office" text it shows for any other reason); **legal** — full case link;
**lending/collections** — impact flags (no new credit, default trigger); **compliance**
— all; **auditor** — read-only all.

### D7 — Customer channel

customer-edge exposes the restriction reason **class** (`LEGAL_ORDER`, `INSOLVENCY`,
`ACCOUNT_RESTRICTED`) and the available and protected amounts; the app shows a banner with
what the customer can still do. For `tippingOffClass = RESTRICTED` nothing beyond the
existing `StandingReason` is exposed — the account reads as restricted with no source.

What frontline and the customer may be told is bounded by statute, and the section numbers
below are **unverified** against the current consolidated texts (to be confirmed in the
CZ pack): the enforcement order is delivered to the debtor by the court or executor, not
by the bank (Civil Procedure Code, o.s.ř., provisions on enforcement by attachment of a
bank account — cited around §§ 303–304, unverified; Executions Code, ex. řád, parallel
provisions, unverified); the bank must not disclose to the client that a suspicious-
transaction report or AML investigation exists (Act No. 253/2008 Coll. on AML,
confidentiality provision cited as § 38, unverified). For those, the bank shows only
that the account is restricted and the available and protected amounts.

### D8 — KPIs as declared metrics

Declared as SLOs-as-code (ADR-0088): time served→applied, deadline breaches, backlog age,
auto-match/straight-through rate, extraction corrections, restrictions with no matching
release after case closure. Names state what is established — `applied`, `accepted`,
`sent` — never `delivered` or `executed` for anything the bank cannot observe.

### D9 — Delivery order: effects before screens

A Legal cases screen whose actions do not yet move a restriction is a facade. Slices:

1. **S1** `openbank-libs-restriction` type + watermark reader; stripped source streams; account-service projection; `StandingReason.ACCOUNT_RESTRICTED`.
2. **S2** Ledger restriction fence and permit check behind `openbank.ledger.restriction.legal-enforcement-enabled=false` (branch `agent/shared-restriction-fence`); Balance available/blocked/protected and legal encumbrances; scoped fail-closed tests.
2b. **S2b** Balance-funded permit issuance (ADR-0395); only then the Ledger flag is switched on per environment, with evidence (ADR-0253).
3. **S3** Lending and engagement `AdverseState` (#6646); payments and fraud once the ADR-0374/ADR-0247 amendments are accepted.
4. **S4** `LegalCase` shell in legal-process-service using ADR-0395's revision guard; ENFORCEMENT and INSOLVENCY (ADR-0396) bodies emitting restrictions.
5. **S5** Roles, OPA `legal.*`, realm templates; approval-inbox `legal` source.
6. **S6** Admin UI Legal cases area, Customer 360 panel, SLA work-queue component.
7. **S7** customer-edge reason class + app banner; KPIs/SLOs.

## Alternatives considered

- **Per-domain flags** (each service keeps its own freeze/hold field fed by its own
  events). Cheapest now; it is today's shape. Rejected: four representations already
  disagree (all-or-nothing freeze vs. amount hold vs. party hold), each new source must
  be wired into every reader, and "missing input" means "unrestricted" in some of them.
- **A separate insolvency case root** (ADR-0396 as first drafted). Keeps insolvency
  independent. Rejected for the *shell* only: two inboxes, two queues and two role
  models for one legal team; the instrument/effect separation ADR-0396 argued for is
  kept inside the type body.
- **A bought case-management tool** integrated over APIs. Mature queues and SLA. Rejected
  as the system of record: effects would cross a vendor boundary before reaching the
  ledger fence, the restriction would still need its own model, and bank-secrecy data
  would leave the platform; it may still be used for document intake behind the channel
  adapters.
- **Synchronous restriction engine call from every debit.** Always fresh. Rejected: it
  puts one service on every money path's availability; a compacted projection with a
  freshness bound and fail-closed reader gives the same safety without the coupling.

## Consequences

**Positive**
- One restriction vocabulary across legal, fraud, AML, operator and standing sources;
  partial blocking and protected amounts replace the all-or-nothing freeze.
- One legal operating surface, one role model, reusable approval and SLA components.
- #6646 gets its upstream feed.

**Negative / risks**
- **Projection availability is critical.** A stale projection blocks previously
  restricted scopes and escalates the rest; its freshness needs an SLO and an alert before
  S2 ships, and the escalation path needs staffing, or an outage either stops payments or
  leaves new restrictions unapplied for the staleness window (legal amount restrictions
  excepted, since they live in Balance).
- **Legal-block gaps.** Until S2b switches the Ledger flag on, a LEGAL FULL restriction is
  enforced only by the projection-fed standing and Balance; a stale projection leaves a
  newly served FULL restriction unapplied for the staleness window. Independently, the
  interval `knownAt → appliedAt` (before the Balance encumbrance commits) is open for
  every legal order; it is measured (D8) and alerted, not closed by design.
- **Three hold models converge.** ADR-0247 and ADR-0374 need amendments to build on this
  type; the existing freeze must be re-emitted. Each is a cross-service change with ordering risk.
- **Frontline UX is not researched.** The D6/D7 wording for tipping-off classes needs
  legal review and user research before S6; until then frontline sees amounts only.
- Five new roles add realm, OPA-bundle and admin-ui surface (bundle restamp per the root
  `CLAUDE.md`).

**Neutral**
- ADR-0395 and ADR-0396 keep their effect models; this ADR adds the shell and the shared
  restriction they both emit.

### Gates

No existing gate covers this. Planned, advisory first: (a) a checker that every module in
`rules.yaml: money_path_services` that debits money depends on the
`openbank-libs-restriction` reader, with explicit exemptions for modules that read only
Balance available (card authorisation, per D2) — the exemption list is in the checker and
must name its reason; (b) a deny check that no `legal.*` write is declared
in `shared_m2m_matrix_write_grants` and that no role held by a service account in any of
the three staff realms is granted one. `check-matrix-write-grants.py` does not cover (b):
it inspects only roles a service account already holds, and a declaration permits rather
than forbids.

## Delivery check

- `ls -d openbank-libs-restriction openbank-legal-process-service` lists both.
- `grep -nE '^\s+ACCOUNT_RESTRICTED,?\s*$' openbank-account-service/src/main/kotlin/com/openbank/account/domain/model/Account.kt` finds the `StandingReason` constant, and `grep -nE '^\s+LEGAL,?\s*$'` in the same file prints nothing (no `FreezeOrigin.LEGAL`).
- `grep -n 'legal-enforcement-enabled: true' openbank-ledger-service/src/main/resources/application.yaml` (or its gitops override) once Balance-funded permit issuance is live.
- `grep -n 'INSOLVENCY\|ENFORCEMENT' openbank-engagement-service/src/main/kotlin/com/openbank/engagement/domain/model/Eligibility.kt` finds both `AdverseState` values.
- `grep -c 'ROLE_LEGAL_'` ≥ 5 in each of the three staff realm files, and 0 in `customers-realm-template.json`.
- `grep -n "owner: 'legal'" openbank-admin-ui/src/lib/navigation/catalog.ts` finds the area.
- Three named S2 Ledger fence tests: (a) with the flag on, a debit on an enrolled
  LEGAL-covered pocket without a permit is refused; (b) a debit on an unenrolled pocket
  posts and takes no advisory lock; (c) with the flag off, LEGAL restrictions block
  nothing while non-legal FULL and PENDING restrictions still refuse.
- S2b acceptance: a debit within the protected amount of a LEGAL-covered pocket succeeds
  on a Balance-issued permit.

```bash
test -d openbank-libs-restriction/src/main && echo openbank-libs-restriction  # shared restriction library
git grep -n -E 'BalanceFundedPermit|BALANCE_FUNDED_PERMIT' -- openbank-ledger-service/src/main openbank-delegation-service/src/main  # required S2b Balance-funded permit issuance
```

## What this ADR does not decide

- The statutory content of any country pack (ADR-0395, ADR-0396, ADR-0380 own that).
- Protected-funds arithmetic and creditor priority (Balance, ADR-0395 D2).
- Estate and criminal-seizure effect kinds and their legal triggers.
- The channel adapters' wire formats and the extraction model choice.
- Whether AML case management later moves onto the LegalCase shell.

## Compliance impact

- PCI DSS: not applicable — no cardholder data is added; cards read an authorisation limit.
- DORA: the restriction projection becomes a critical dependency of payment services; its
  freshness SLO and fail-closed behaviour are recorded above.
- GDPR: case reads are audited, disclosure is scoped to what the order requests, and
  frontline and customer views are minimised by role.
- PSD2: not applicable — no change to payment initiation or SCA; restricted debits are
  refused before execution via the existing admission chain.
- CNB: execution of court and executor orders and insolvency effects are bank obligations;
  per-country activation is evidenced via packs, not claimed by this ADR.

## References

- ADR-0039, ADR-0088, ADR-0101, ADR-0155, ADR-0210, ADR-0227, ADR-0232, ADR-0247,
  ADR-0253, ADR-0258, ADR-0269, ADR-0284, ADR-0303, ADR-0317, ADR-0322, ADR-0354,
  ADR-0367, ADR-0374, ADR-0379, ADR-0380, ADR-0395, ADR-0396
- Issues #16324, #17926, #6646
