---
date: 2026-12-02
decision-status: proposed
delivery-status: partial
followup: "#17926 — runtime unbuilt: register feed, stay/redirect, lending ground, engagement AdverseState; only the design packs and their gate are delivered"
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [accounts, lending, compliance, architecture]
summary: "Insolvency is a LegalCase of type INSOLVENCY fed by a monitored public register; effects are revisioned restrictions, authorities and creditor rules; per-country packs share the legal-process envelope with statute-cited requirements."
---

# ADR-0396 — Insolvency as a legal case type, register monitoring and per-country insolvency packs

## Context

ADR-0380 decided that cross-border expansion runs through one common foundation plus
approved country packs; a pack is configuration and evidence, not a licence. ADR-0395
*"Jurisdictional legal processes and protected funds"* (in review, issue #16324) decides
the shared Legal Orders domain: a `LegalCase` with types such as ENFORCEMENT, INFO_REQUEST
and ESTATE, effects fenced by `LegalEffectRevisionGuard`, and legal-process packs under
`openbank-libs/governance/legal-process/<CC>.json`. It does not cover insolvency, and
ADR-0215 (loan termination) only lists `INSOLVENCY` as a termination ground with nothing
behind it. This ADR adds insolvency to that domain rather than beside it, because
insolvency differs from a delivered order in five ways (issue #17926):

1. **The trigger is publication, not service.** In CZ the effects of commencement and of
   most decisions arise when published in the public insolvency register; SK declares
   bankruptcy by publication in its insolvency register; DE publishes centrally with a
   deemed-service rule. The bank must *monitor* a register and may learn late.
2. **Disposition rights move** — restricted debtor, preliminary administrator, or full
   transfer to an administrator, by procedure and phase.
3. **Enforcement is stayed or stopped** — attachments created under ADR-0395 become
   non-executable (CZ) or are stopped (SK, DE).
4. **Procedures differ** — bankruptcy, reorganisation/restructuring, natural-person debt
   relief, preliminary measures, moratoria.
5. **The bank may be a creditor** — claim filing deadlines, set-off limits, interest stop.

Review of the enforcement branch found its first CZ pack cited mostly its own ADR. Here
every requirement cites a concrete statutory provision.

## Decision

1. **One case model.** The Legal Orders domain is ADR-0395; the shared case shell is
   ADR-0397. Insolvency is a `LegalCase` of type `INSOLVENCY` in that domain, not a second
   case root. It carries debtor `PartyId`, register and
   court reference, procedure type and phase (pack vocabulary), administrator reference
   (own revision), register-record evidence with digest, and distinct `publishedAt` /
   `knownAt` / `appliedAt`. The publication-to-application gap is reported exposure.
   ADR-0317's case libraries and ADR-0117 disputes were checked: disputes are
   customer-initiated complaints with SLA clocks, not compelled legal effects, so they
   are not reused as the root.
2. **Register monitoring port** `InsolvencyRegisterFeed`, one adapter per pack: poll or
   subscribe, match to Party by pack-declared identifiers, manual review (ADR-0227
   `ApprovalItem`) on any ambiguity. A feed older than the pack's freshness bound answers
   `UNAVAILABLE`, never "no case"; feed liveness is a metric with an alert (ADR-0253).
3. **Effects split by what they are.** All are fenced by `LegalEffectRevisionGuard`
   (no second revision model; it may later generalise into a libs-domain revision guard):
   - **Restrictions** — debtor disposition restriction, enforcement stay, commencement
     limits — are instances of the **one shared restriction type** (source `LEGAL`,
     `legalKind: INSOLVENCY`; scope, amount, revision, hold/release) projected by the
     single restriction projection planned in ADR-0397, which ledger, balance and payments
     will read alongside ADR-0374 `HELD` and ADR-0247 fraud holds (cards read Balance
     only). Nothing of that projection is built yet. No new block flag.
   - **Authority changes** — administrator disposition — are Party representation
     (court-appointed, scoped by the case), not a restriction (ADR-0397 references
     this Party representation from the case and restriction rather than owning a
     disposition holder): a restriction can only
     remove rights, while the administrator *gains* them. Admission checks it as acting
     authority, distinct from ADR-0232 delegation and ADR-0284 mandates.
   - **Routing** — payments owed to the debtor go only to the administrator — is a payout
     rule on the account, enforced at admission, because a hold would block the very
     payment the law requires.
   - **Creditor rules** — set-off limit, interest stop, claim filing — are Lending
     behaviour keyed by the case id, not restrictions on the customer.
4. **Interaction with enforcement**: a stay restriction references the ADR-0395
   attachment effects it suspends; the attachment stays recorded and non-executable.
   Lifting the stay restores it only if the legal-process side still holds it at a
   current revision.
5. **Lending** termination ground `INSOLVENCY` in `cz-consumer-credit-v1.json` will reference
   the `LegalCase` id once delivered; Lending never records its own insolvency status. This supplies the
   upstream signal #6646 needs.
6. **Approvals and decisions**: manual steps use libs-domain `ApprovalStore` /
   `PendingApproval` surfaced as ADR-0227 `ApprovalItem`s; every applied effect emits an
   ADR-0322 `DecisionRecord` carrying the pack id, revision and canonical hash.
7. **Packs** at `openbank-libs/governance/insolvency/<CC>.json` use the **same envelope,
   JSON Schema and validator** as the legal-process packs (ADR-0258 trusted-schema profile,
   ADR-0354 signed four-eyes activation; `revision`, `state` ∈ design/approved/active,
   `effective_from`/`effective_to`, `sources[]`, `requirements[]`). Insolvency adds no
   envelope fields (schema `urn:openbank:schema:jurisdiction-pack:1`, hash manifest per
   directory). Each requirement cites at least one `kind: legislation` source and a
   `s.`-form provision, carries a `verified`/`derived`/`unverified` label, and maps to
   obligation ids (`regulatory-obligations.yaml`) and control ids
   (`compliance-controls.yaml`, ADR-0379). Deadlines are typed `{rule, amount, anchor,
   calendar, zone}`; working-day rules name a `libs-domain` calendar, never a local one.
   Two generalisations of the shared schema and validator are required and proposed, not
   forked: the requirement `owner` enum gains `lending`, and the validator takes the pack
   directory and its requirement coverage per domain instead of hard-coding legal process.
   A DE court-set filing period (two weeks to three months) has no deadline rule yet and
   stays `deadline: null` until a `court-set` rule is agreed.
8. **Identifiers**: the shared case shell is ADR-0397's; insolvency keeps its own effects
   inside it. Like `openbank-libs-legal`, insolvency code uses
   `com.openbank.libs.domain.identifiers.CaseId`. The case aggregates that still import
   `com.openbank.libs.domain.case.CaseId` are an inconsistency to resolve once, for every
   case type, not per domain.
9. **Activation** of a country is an attestation in `governance/attestations.yaml` backed
   by execution evidence (ADR-0253), not `state: active` alone. CZ is a design pack; SK
   and DE are design packs with fewer requirements.

Ownership: Party — identity, administrator representation; Account — regime, payout
routing, contract termination; Balance and the restriction projection — holds and stays;
Ledger — booked money and the ADR-0395 posting permit (not delivered yet); Lending — claims, set-off, interest; Legal
Orders (ADR-0395) — the case, register evidence and effect issuance.

## Alternatives considered

- **Insolvency as a separate case root and its own pack shape.** That was the first draft
  of this ADR. Rejected: two case roots and two pack validators for one legal domain
  would diverge, and overlapping enforcement plus insolvency on one account needs one
  projection.
- **Every insolvency effect as a restriction.** Simplest single mechanism. Rejected for
  administrator disposition (grants rights) and payout routing (requires a payment); both
  are forced into a restriction only by inventing exceptions inside it.
- **A single `INSOLVENT` flag on Party.** Rejected: cannot express phase, partial
  disposition, independent release or the publication/knowledge gap.

## Consequences

**Positive**
- One case model, one restriction projection and one pack validator for all compelled
  legal effects.
- Statute-cited packs make legal review a diff against primary sources.

**Negative**
- Register matching produces a manual-review queue that needs staffing.
- Delivery depends on ADR-0395's library and pack schema landing on `main` first.
- The obligation register is reporting-centred; insolvency duties need new obligation
  rows (proposed in the packs, not yet added) and the matching controls do not exist.

**Neutral**
- Gate: the legal-process pack validator, extended to `governance/insolvency/`, fails on a
  requirement without a `kind: legislation` source, an unknown obligation or control id,
  or an untyped deadline. Until it lands this ADR is `planned`.

### Delivery check

```bash
ls openbank-libs/governance/insolvency/{CZ,SK,DE}.json            # three design packs
git grep -l 'InsolvencyRegisterFeed' -- '*/src/main/**'           # empty until delivered
git grep -n 'insolvency' .github/gates/gates.yaml                 # empty until the validator covers these packs
# depends on #17949: insolvency/manifest.json schema sha256 must equal the merged
# jurisdiction-pack-v1 schema, and `lending` must be in its owner enum
```

## Compliance impact

- PCI DSS: not applicable — no cardholder data in the case model.
- DORA: not applicable beyond ordinary ICT risk; the register feed is a monitored
  third-party data source.
- GDPR: case data and register matches are personal data about insolvency; reads are
  audited and retention follows the pack's statutory source.
- PSD2: not applicable — payment admission is reused unchanged.
- CNB: banking-secrecy disclosure to an administrator follows the basis cited in the CZ
  pack, flagged unverified there.

## References

- Issue #17926; enforcement #16324; lending signal #6646
- ADR-0380, ADR-0395, ADR-0397, ADR-0215, ADR-0117, ADR-0227, ADR-0232, ADR-0247, ADR-0253,
  ADR-0258, ADR-0284, ADR-0317, ADR-0322, ADR-0354, ADR-0374, ADR-0379
- `openbank-libs/governance/insolvency/{CZ,SK,DE}.json`
