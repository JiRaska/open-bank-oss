---
date: 2026-12-02
decision-status: proposed
delivery-status: partial
followup: "none — remaining payment rails and event/origin propagation must adopt the mandate scope"
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [ai-agents, payments, authz, sca]
summary: "Each propose-capable MCP grant carries a customer spending mandate (per-payment, rolling total, payees, expiry) checked at proposal create and again at approval; widening needs SCA; executed payments carry an agent-origin reference."
---

# ADR-0400 — Customer spending mandates, per-account time-boxed scopes and agent-origin marking for customer MCP connections

**Delivery audit (2026-12-08).** The customer mandate and enforcement path is live in code and enabled in production configuration. Origin marking has not reached every mandated rail, so the accepted scope remains partial.

Amends: ADR-0383 (D3 grant shape, D6 proposal store). Relates: ADR-0249 (D3 spend reservations),
ADR-0312 (trusted payees), ADR-0402 (trusted payment contacts), ADR-0086 (single-use SCA challenge), ADR-0374 (admission chain),
ADR-0384 (channel observability), ADR-0233 (agent grantees).

## Context

ADR-0383 decided that a customer MCP client is an `MCP_CLIENT` delegation grantee that may read and
**propose** a payment, never execute one, and that every proposal is executed only after the
customer approves it in the bank app with full SCA. It bounds the channel with platform-wide
numbers (10 open proposals, 20 created per day, 24 h expiry, a 1 000 000 hard amount cap). This ADR
is needed because none of those numbers is the **customer's**: a customer cannot say "this
assistant may propose at most 2 000 CZK per payment, 10 000 CZK a week, only to my trusted contacts,
until the end of the month", and nothing after execution says which assistant a payment came from.

Adjacent decisions and why they do not cover it:

- **ADR-0383** fixes the capability allow-list and the propose-only rule. It sets no per-grant
  ceilings and no payee restriction; its Alternatives row rejects MCP *execution* within ceilings,
  not customer-set *proposal* limits.
- **ADR-0249 D3** counts cumulative spend through reservations on grants that hold
  `ACCOUNT_INITIATE_PAYMENT`. An `MCP_CLIENT` grant can never hold that capability (ADR-0383 D3), and
  the reservation is a claim on money a delegate moves itself. Here the owner moves the money after
  SCA, so the authoritative record of what the assistant has proposed and the owner has approved
  already exists: the proposal store.
- **ADR-0233** (`proposed/planned`) gives bank-chartered agents execution within ceilings. A
  third-party client is not a chartered agent; the constraint shape is shared, the authority is not.
- **ADR-0402** owns the payment-contact directory per party (persons and entities; it generalises
  the ADR-0312 trusted-payee store). This ADR reads that directory; it does not create a second one.

What already exists and is reused, measured on `main` 2026-12-02:
`McpConnectCustomerResource.select` creates one `MCP_CLIENT` grant **per selected account**, each
with its own capability set and `validTo`; `DelegationExpirationJob` expires ACTIVE grants and
publishes `DelegationExpired` (v1, carrying `granteeType` and `granteeClientId`) through the outbox;
`PaymentProposalService.reconcileGrant` rejects a PENDING proposal whose grant is no longer active.
Per-account, time-boxed scopes are therefore structurally delivered; what is missing is the
customer's ability to *shorten* one account's scope without disconnecting the assistant.

## Decision

**D1 — A spending mandate is its own record, one per propose-capable MCP grant.**
`McpSpendingMandate` is keyed by `grantId` (so by client, connection and account), with:
`currency` (the rail currency, CZK or EUR), `maxPerPayment`, `maxPerPeriod` with a rolling
`period` (1–31 days), a payee policy `ANY_PAYEE | LISTED_PAYEES | KNOWN_PAYEES`, up to 20 listed
payee IBANs for `LISTED_PAYEES`, an `expiresAt` no later than the grant's `validTo`, and a
`revision`. `KNOWN_PAYEES` means the party's payment contacts that are `TRUSTED` and `ACTIVE` (cooling-off
ended) in the ADR-0402 directory, read at decision time. Until ADR-0402 is delivered that set is the
ADR-0312 store, which holds entities only, so for a retail party it is empty. The grant's own `perTransactionLimit`/`dailyLimit`/`monthlyLimit` are not reused:
they are execution ceilings with ADR-0249 semantics, and an MCP grant has no execution.

**D2 — One period total; the binding check is at approval.** The period total is defined once:
the sum of the grant's APPROVED and EXECUTED proposals decided within the rolling `period` ending
now. The **binding** check runs at **approve**, under a `FOR UPDATE` lock on the grant row. It
re-reads and re-evaluates the **full** mandate: expiry, currency, payee policy, per-payment limit,
and the period total plus this amount. KNOWN payees are dynamic, so a payee that is no longer a TRUSTED and ACTIVE
payment contact (ADR-0402) is refused at approval. Create runs the **same rule as an advisory precheck**,
inside the existing per-party and grant locks, so the assistant hears early what approval would
refuse. PENDING proposals never count. `REJECTED`, `EXPIRED` and `EXECUTION_FAILED` never count.
A fact the decision needs but cannot read fails closed with a **stable, non-decision error**: a
failed payment-contact lookup at create or at approval answers `503 MANDATE_CHECK_UNAVAILABLE` and
writes nothing. At create, no proposal row and no event are written. At approve, the proposal stays
PENDING and no Approved event is written. No error path admits or approves a proposal.

**D3 — Refusals are precise about the rule and silent about the numbers.** The store answers a
closed reason code: `PER_PAYMENT_LIMIT`, `PERIOD_LIMIT`, `CURRENCY_NOT_ALLOWED`,
`PAYEE_NOT_ALLOWED`, `MANDATE_EXPIRED`, `MANDATE_REQUIRED` (all `422 PROPOSAL_MANDATE_REFUSED`), and
`MANDATE_CHECK_UNAVAILABLE` (`503`, D2). mcp-service maps each code to one fixed sentence for the
model. A code outside this set is dropped and the generic sentence is used. The sentence for
`MANDATE_CHECK_UNAVAILABLE` is "The bank could not check this payment against your limits right
now; try again later." Neither returns the limit, the remaining headroom, the period total or any
listed payee: the model learns which rule it hit, never the customer's other spending.

**D4 — Only a provable narrowing is free; everything else needs SCA.** The customer may change a
mandate from an authenticated app session without SCA only when the new mandate is the same or
stricter on **every** dimension, each proven by an explicit rule: currency unchanged; per-payment
and period total not above the old value (a missing limit is unlimited, so value → none widens and
none → value narrows); **period unchanged**, because the same total over a shorter window is more
spend per day and windows are not comparable; expiry not later; and the allowed **payee set**
provably inside the old one. Payee policies are sets, not an order. ANY is every payee, KNOWN is
the party's TRUSTED and ACTIVE payment contacts (ADR-0402), which change over time, and LISTED is the list. So ANY → any
policy qualifies, KNOWN → KNOWN qualifies, and LISTED → LISTED qualifies only as a subset.
KNOWN → LISTED qualifies only if every listed IBAN is a TRUSTED and ACTIVE payment contact at edit time; a
failed lookup requires SCA. LISTED → KNOWN and anything → ANY always need SCA. IBANs are compared
normalised on both sides. Any other change, including a dimension added later, needs a consumed
single-use SCA challenge (ADR-0086) whose dynamic linking covers the canonical hash of the new
mandate; customer-edge recomputes that hash before it spends the challenge. Removing a mandate
always needs SCA. **Creating the first mandate always needs SCA**, in both states of D6: "no
mandate" means unrestricted while the flag is off and refused while it is on, so no narrowing
argument holds for both. The app creates the default mandate inside the connect ceremony that
already performs SCA, bound to that same challenge, so the customer sees no extra prompt.

**D5 — Per-account scopes may be shortened per account; a mandate never outlives its grant.** The
customer may move one grant's `validTo` earlier, never later; a later date is a new connect. When a
grant's `validTo` shortens, a database trigger clamps the mandate's `expiresAt` to it in the same
transaction, whatever code path made the change. The check also uses `min(validTo, expiresAt)` as a
second safeguard. Expiry continues through `DelegationExpirationJob` and the existing
`DelegationExpired` v1 event. No new lifecycle event is introduced.

**D6 — Absence of a mandate is a rollout switch, not a permanent default.**
`openbank.delegation.mcp-mandate.required` (default `false`) decides whether a propose-capable
grant without a mandate is refused with `MANDATE_REQUIRED`. It flips to `true` before the customer
MCP route opens publicly (ADR-0384), after the app sets a mandate at connect; until then such a
grant is bounded by ADR-0383 D6 only.

**D7 — Executed payments carry an agent-origin reference, not the agent's data.** When
customer-edge initiates the payment of an approved proposal, the payment instruction carries
`initiationOrigin = {channel: MCP_PROPOSAL, proposalId, mcpClientId, mandateId, mandateRevision}`
and the rail propagates it on its status events to transaction and ledger consumers. It carries no
IBAN, name, amount or reference beyond what the payment already holds; disputes and fraud resolve
the rest by `proposalId` in delegation-service under its own authorization.

**D8 — Every mandate change is an outbox event.** `McpSpendingMandateChanged` (v1) carries grant,
mandate id, revision, whether it widened, whether SCA was consumed, and the payee-policy kind —
never listed IBANs or amounts. Refusals are counted by one metric with the closed `reason` label
only (no party, client or grant labels).

## Alternatives considered

- **Reuse the grant's ADR-0249 ceilings and reservation API.** One mechanism for all spend
  ceilings. Rejected: a reservation is a claim on money the grantee moves; an MCP grant moves none,
  and admitting `ACCOUNT_INITIATE_PAYMENT`-shaped semantics into an MCP grant weakens the ADR-0383 D3
  allow-list that keeps it structurally propose-only. The proposal store is already the
  authoritative, row-locked record of what this grantee has asked for.
- **Enforce the mandate in mcp-service before calling the store.** Cheaper and closer to the model.
  Rejected: mcp-service is the component an injected model drives; a limit it enforces is a limit
  the compromised side holds. The store is the only writer and the only place that sees approvals.
- **Check the mandate only at create.** Simpler. Rejected: a customer who lowers a limit after a
  proposal was created would still be able to approve past it, and two proposals created inside the
  limit could both be approved past the period total.
- **Put the mandate in the token (RAR / `authorization_details`).** Visible to every resource
  server. Rejected for enforcement: the customer must be able to lower it at once, and a token lives
  until expiry. A future RAR projection may describe it; it never decides it.

## Consequences

**Positive**
- The customer sets and lowers the assistant's spending room per account, and the bank enforces it
  server-side where the model cannot reach.
- Disputes, fraud and complaints see which assistant, connection, mandate revision and proposal led
  to an executed payment, from the payment record alone.
- No new lifecycle mechanism: grants, expiry, outbox, payment contacts (ADR-0402) and SCA challenges are reused.

**Negative**
- Two more reads under the proposal-create lock (mandate row, period total), and a grant-row lock at
  approval that serialises approvals of one grant.
- `KNOWN_PAYEES` is useful to a retail party only once ADR-0402 ships; until then the list is empty
  and refuses every proposal, which is correct but may surprise a customer.
- Payment origin propagation touches money-path rails (domestic, SEPA) and their event schemas.

**Neutral**
- ADR-0383 D6 platform limits stay; the mandate can only be stricter.
- Gate: no new CI gate. The enforcement is a single code path (the proposal store is the only
  writer of `delegation_payment_proposals`, already guarded by `mcp-customer-channel-propose-only`),
  and each clause has a unit or integration test that fails when the check is removed.

## Delivery check

- `git grep -n "McpSpendingMandate" origin/main -- openbank-delegation-service/src/main` lists the
  aggregate, its repository and the evaluation called from `PaymentProposalRepositoryImpl`.
- `McpSpendingMandateTest`, `McpSpendingMandateNarrowingPropertyTest` (jqwik, set oracle) and the
  ADR-0400 cases in `PaymentProposalApiIT` pass. Removing the mandate evaluation from the create
  path or the approve path, accepting a shorter period without SCA, or restoring an order on payee
  policies, each turns them red.
- Negative case, first mandate, in BOTH flag states: `PUT .../spending-mandate` on a grant without
  a mandate and without an SCA challenge answers `403 MANDATE_WIDENING_REQUIRES_SCA` and writes
  nothing. With `required=false` this is in `PaymentProposalApiIT`; with `required=true` it is in
  `McpSpendingMandateRequiredIT`, which also shows proposal create refused with `MANDATE_REQUIRED`.
- Negative case, binding check: removing the mandate evaluation from the APPROVE path alone turns
  red the IT where create admits and a later-lowered mandate makes approval refuse
  (`PER_PAYMENT_LIMIT`, proposal stays PENDING, no Approved event).
- Negative case, lookup failure: with the payment-contact directory unreadable, create answers
  `503 MANDATE_CHECK_UNAVAILABLE` and writes no proposal; approval answers the same and leaves the
  proposal PENDING with no Approved event (`PaymentProposalApiIT`, fault-injected). Treating the
  failure as an empty set turns both red.
- A payee that is a TRUSTED and ACTIVE payment contact when the proposal is created, and is removed before
  approval, is refused at approval with `PAYEE_NOT_ALLOWED`; the proposal stays PENDING with no
  Approved event (`PaymentProposalApiIT`).
- Shortening a grant's `valid_to` sets its mandate's `expires_at` to the same instant
  (`PaymentProposalApiIT`, trigger `trg_mcp_spending_mandate_clamp_to_grant`).
- `openbank-delegation-service/src/main/resources/openapi.yaml` declares
  `/api/v1/delegations/mcp/grants/{grantId}/spending-mandate` (GET, PUT, DELETE).
- `git grep -n "initiationOrigin" origin/main -- openbank-domestic-payment/src/main openbank-sepa-payment/src/main`
  is non-empty once D7 ships; until then this ADR stays `partial`.
- `application.yaml` of delegation-service sets `openbank.delegation.mcp-mandate.required: true`
  before the ADR-0384 route-open gate passes.

```bash
git grep -n 'class McpSpendingMandate' -- openbank-delegation-service/src/main  # customer spending-mandate aggregate
git grep -n 'initiationOrigin' -- openbank-fx-service/src/main openbank-sepa-instant-service/src/main  # required remaining-rail agent-origin marking
```

## Compliance impact

- PCI DSS: not applicable — no card data or card rail is touched.
- DORA:    ICT risk engagement — customer-chosen MCP clients are external; mandates bound their effect and the origin reference makes incidents attributable to one client.
- GDPR:    data minimisation engagement — mandate events and payment origin carry identifiers only; listed payee IBANs stay in delegation-service.
- PSD2:    SCA engagement — widening a mandate requires SCA with dynamic linking to the new mandate; every payment still requires its own SCA in the app, as ADR-0383 decides.
- CNB:     not applicable — no reporting or prudential change.

## References

- `openbank-delegation-service/src/main/kotlin/com/openbank/delegation/application/usecase/PaymentProposalService.kt`
- `openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/persistence/repository/PaymentProposalRepositoryImpl.kt`
- `openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/McpConnectCustomerResource.kt`
- `openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/DelegationExpirationJob.kt`
- `openbank-delegation-service/src/main/kotlin/com/openbank/delegation/domain/model/BusinessSigning.kt` (trusted payees)
- `openbank-customer-edge/src/main/kotlin/com/openbank/customeredge/infrastructure/rest/CustomerMcpProposal.kt`
