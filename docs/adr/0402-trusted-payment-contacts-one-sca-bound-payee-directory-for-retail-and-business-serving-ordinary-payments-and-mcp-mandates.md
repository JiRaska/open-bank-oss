---
date: 2026-12-02
decision-status: proposed
delivery-status: planned
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [payments, sca, fraud, customer-edge]
summary: "delegation-service keeps one payment-contact directory for persons and entities: VoP+SCA to add, trust only on VoP match, structural no-data or grandfathering, no in-place edits; MCP KNOWN_PAYEES and fraud read it, no MCP SCA exemption."
---

# ADR-0402 — Trusted payment contacts: one SCA-bound payee directory for retail and business, serving ordinary payments and MCP mandates

## Context

ADR-0312 gave delegation-service a `trusted_payees` table (`V25__business_signing.sql`) keyed by
`entity_party_id` and written only by an approved N-of-M `PAYEE_ADD` / `PAYEE_REMOVE` request.
It serves one purpose: a payment to a trusted payee under the entity's cap needs fewer signatures.
A natural person has no such list; nothing in `src/main` of domestic-payment, sepa-payment or
customer-edge stores a retail payee.

ADR-0400 (open, #17972) adds a customer spending mandate per MCP grant whose payee policy
`KNOWN_PAYEES` reads the party's trusted payees from the ADR-0312 store. For a retail
customer that set is empty by construction, so a retail mandate with `KNOWN_PAYEES` refuses every
proposal. That is the trigger for this ADR: the MCP channel and ordinary payments need the same
fact ("this customer knowingly saved this payee"), and today only businesses can state it.

Adjacent decisions and why none covers this:

- **ADR-0312** decides the entity's signing workflow; persons are out of its scope.
- **ADR-0400** consumes the list and states it does not create a second one.
- **ADR-0171** (VoP) warns, never blocks, and stores no result against a payee.
- **ADR-0084 / ADR-0378** (fraud) derive `isNewPayee` from payment history, which one fraudulent
  payment turns into "known".
- **ADR-0374** (admission chain) has a payee-check step but no source of payee trust.
- **ADR-0232** (delegated access) is person-to-person sharing, not payee trust.

## Decision

We will generalise the ADR-0312 store into one **payment-contact directory** in delegation-service,
owned per party, for persons and entities alike.

1. **Model.** A `PaymentContact` has an owner party and owner kind (`PERSON | ENTITY`), a
   normalised IBAN, optional BIC, the name the customer entered, the name VoP returned on a
   `CLOSE_MATCH` (if any), an optional alias, the VoP outcome, its reason code and check time (no
   full VoP response retained, per ADR-0171), a trust level
   (`SAVED | TRUSTED`), a status (`COOLING_OFF | ACTIVE | SUSPENDED | REMOVED | EXPIRED`), the
   channel it was added through, and the SCA challenge id or approval id that authorised it.
   At most one contact per (owner, IBAN) in `COOLING_OFF`, `ACTIVE` or `SUSPENDED`; `REMOVED` and
   `EXPIRED` free the slot, so re-adding creates a new contact with a fresh VoP and SCA. The
   expand migration rewrites the V25 partial unique index predicate (today `status = 'ACTIVE'`)
   to those three statuses.
2. **Adding.** A person adds a contact through app, web or API: VoP runs first and its outcome is
   shown; the add is confirmed by an SCA challenge dynamically linked to IBAN and name (ADR-0021).
   The contact starts as `SAVED`. An entity keeps the ADR-0312 N-of-M path: an approved
   `PAYEE_ADD` creates the contact directly as `TRUSTED` and `ACTIVE` (the N-of-M approval is the
   control, so no cooling-off), and removal stays an approved `PAYEE_REMOVE`. VoP runs when the
   `PAYEE_ADD` request is created and its outcome is part of the hashed payload every signer signs
   over; it runs again at the final signature, and the contact is created only if the trust rule
   below still holds. If the re-run outcome differs from the signed one, the request is rejected
   and a new `PAYEE_ADD` is needed, because signers approved a different fact; the re-run outcome
   is never stored silently. An entity has no `SAVED` level (the ADR-0312 store is a trust list
   only), so a `PAYEE_ADD` the trust rule refuses is refused outright; the entity can still pay
   that IBAN with full signatures. Step 3 and removal in step 5 apply to persons only.
3. **Trusting.** Promotion to `TRUSTED` is a separate, explicit act with its own SCA. A
   `NO_MATCH` VoP outcome blocks promotion. A promoted contact is `COOLING_OFF` for a configurable
   period (default 24 h) and behaves as `SAVED` until it ends. The customer is notified on add and
   on promotion, with a one-tap revoke.
4. **Editing.** The IBAN is never edited in place; a changed IBAN is a new contact. A changed
   name needs a fresh VoP and SCA, except adopting the VoP-returned name under step 8, which rides
   that step's SCA or signed request. Alias changes need neither.
5. **Removing** needs no SCA (narrowing is safe) and takes effect at once. Contacts unused for
   13 months expire. **Suspension** applies to both owner kinds: a fraud verdict, a later
   `NO_MATCH` (step 8) or an operator (as an approval proposal, ADR-0230) suspends a contact,
   which then counts as neither trusted nor known. A contact suspended by a fraud verdict or an
   operator keeps its (owner, IBAN) slot, does not expire, and cannot be removed by the owner, so
   remove-then-re-add cannot shed it; the owner may only hide it from lists. A contact suspended
   by a later `NO_MATCH` may be removed by the owner: a re-add runs a fresh VoP and the trust rule
   applies to its result, so it becomes trustable again only if step 8 admits that result. The prior
   suspension is not forgotten: the (owner, IBAN) suspension history is a fraud feature (step 7)
   and is shown to the owner or signers on the re-add. Reinstatement reactivates the existing row, never creates a new
   one: it needs a fresh VoP that the trust rule accepts plus the owner's SCA (person) or an
   approved `PAYEE_ADD` targeting that existing row (entity, no new request kind), and it is
   available only for a suspension caused by a later `NO_MATCH`. A fraud-verdict or operator
   suspension is a bank decision, which a coached customer must not be able to undo: it is
   lifted, or the contact released to `REMOVED`, only by an operator approval; no owner request,
   SCA or N-of-M approval can do either.
6. **MCP.** The MCP channel stays as ADR-0383 D3/D4 fix it (`query.*.readonly` and
   `propose.payment` only); an assistant cannot add, promote or remove a contact. Letting an
   assistant propose a contact for in-app SCA approval is deferred: it needs its own amendment of
   ADR-0383 D3 and D4, the OPA grant, and a gate proving it is the only new write.
   ADR-0400 `KNOWN_PAYEES` means the owner's contacts that are `TRUSTED` and `ACTIVE`. A payment approved through the MCP
   channel never receives an SCA exemption, whatever the contact's level.
7. **Fraud and admission.** Contact status, age, channel, VoP outcome, cooling-off state and the
   (owner, IBAN) suspension history are
   fraud features (as keyed pseudonyms, ADR-0378) and an input to ADR-0374's payee-check step.
8. **Trust rule (persons and entities alike).** Trust is a bank risk decision about the payee's
   identity, so it does not depend on how many people authorised it. `NO_MATCH` never yields
   `TRUSTED` (a person's promotion and an entity's `PAYEE_ADD` are both refused); the payer can
   still pay that IBAN with full SCA or full signatures, as ADR-0171 and the VoP regulation allow.
   `MATCH` is eligible. `CLOSE_MATCH` is eligible only if the contact adopts the name VoP
   returned, inside the same SCA or signed request (no separate name-change step). `NO_DATA` is
   judged by its reason code: a structural one (the payee's PSP or scheme is not reachable by VoP,
   e.g. `NO_SCHEME_CONNECTIVITY`) is eligible and the outcome stays visible on the contact; a
   transient one (rate limit, timeout, service error) is not, and the customer retries later,
   so the reason code must reach the contact path intact: delegation-service treats a VoP `429`
   or call failure as transient itself and never maps it to a stored `NO_DATA` (ADR-0171 §5
   renders such a call as `no_data` for a payment, which is right there and wrong for trust), so
   tripping a limit can never be used to skip the check. Contacts migrated from ADR-0312 carry no
   outcome; they keep `TRUSTED` as grandfathered and get their first check on the next payment.
   A later `NO_MATCH` on a payment to a `TRUSTED` contact suspends it (step 5) and notifies the
   owner.
9. **VoP** still runs on every outbound transfer to a contact wherever the admission chain binds
   payee verification (ADR-0171, ADR-0374); a stored outcome is for display only and never
   replaces that run. This ADR does not change which rails bind it.
10. **Events.** `payment-contact.*` v1 events (added, trusted, activated, updated, removed,
   expired, suspended) carry no name and the IBAN only as a keyed pseudonym.
11. **SCA exemption for trusted beneficiaries** (PSD2 RTS Article 13) is **not** part of this
    decision. Using the directory for an exemption needs its own ADR with a loss-liability and
    fraud-reporting position.

## Alternatives considered

- **Retail MCP mandates use only `LISTED_PAYEES`; drop `KNOWN_PAYEES` for persons.** Cheapest,
  no new lifecycle. Rejected because the customer then maintains payees per assistant, and the app
  still has no saved payees for ordinary payments; the same list would be built twice later.
- **Derive "known" from payment history (`payee_history`).** No UX needed. Rejected: one
  socially engineered payment makes a mule account "known" with no explicit customer act and no
  SCA on the trust itself.
- **A new payee service, or party-service as owner.** Rejected: the store, approval workflow,
  outbox and the ADR-0400 consumer already live in delegation-service; party-service owns identity,
  not payment policy. A separate table in delegation-service behind a shared port stays open as an
  implementation choice.
- **One trust flag that also grants the Article 13 exemption.** Rejected for now: it binds three
  consequences (mandate scope, exemption, business cap) to one switch the customer cannot read.

## Consequences

**Positive**
- Retail `KNOWN_PAYEES` becomes meaningful; ADR-0400 needs no second store.
- Fraud gets an explicit, SCA-backed trust signal instead of history-derived novelty.
- Customers get saved payees for ordinary payments.

**Negative**
- A customer coached by a fraudster can still add and promote a mule account; cooling-off,
  notification and the `NO_MATCH` block only reduce this.
- Cooling-off delays legitimate first use of a trusted contact.
- Migration of the ADR-0312 table touches an applied schema (expand/contract, new migration only).
  Existing rows become `ENTITY`, `TRUSTED`, `ACTIVE` with no cooling-off and a null VoP outcome,
  so entity `KNOWN_PAYEES` behaves exactly as before. The new migration also adds owner party and
  owner kind (backfilled from `entity_party_id`), widens the V25 `status` CHECK to the five
  statuses, and adds a nullable `sca_challenge_id`, and relaxes `added_by_approval_id` to nullable under a
  CHECK that exactly one of the two is present.

**Neutral**
- Gate: none yet. In-place IBAN edits are prevented by the type (IBAN immutable on the aggregate).
  The "MCP never exempt" rule is enforced by the absence of any exemption path until a separate ADR
  adds one; that ADR must bring a gate.

### Delivery check

- `git grep -l "owner_kind" openbank-delegation-service/src/main/resources/db/migration` lists a
  migration.
- `git grep -n "COOLING_OFF" openbank-delegation-service/src/main/kotlin` finds the contact status.
- `grep -n "payment-contact" openbank-delegation-service/src/main/resources/openapi.yaml` or the
  customer-edge spec lists the retail add / promote / remove routes.

Until all three print matches, `delivery-status` stays `planned`.

## Compliance impact

- PCI DSS: not applicable — no card data.
- DORA: not applicable — no ICT-risk or third-party change.
- GDPR: contact names and IBANs are personal data of third parties, processed to perform the
  customer's contract; events carry pseudonyms only; ADR-0118's retention table has no row for third-party payee contacts, so this ADR adds the
  need: a removed or expired person contact is deleted once no retained payment record references it
  (follow-up to add the row to ADR-0118). Entity contacts keep their
  ADR-0312 approval trail and are not deleted by this rule. The 13-month expiry is a product rule of this ADR, not
  a retention period.
- PSD2: adding and trusting a contact require SCA with dynamic linking; the PSD2 RTS Article 13
  exemption is explicitly deferred to a separate ADR.
- CNB: not applicable — no reporting change until the exemption ADR.

## References

- ADR-0312, ADR-0400 (#17972), ADR-0171, ADR-0084, ADR-0378, ADR-0374, ADR-0383, ADR-0021,
  ADR-0230, ADR-0118
