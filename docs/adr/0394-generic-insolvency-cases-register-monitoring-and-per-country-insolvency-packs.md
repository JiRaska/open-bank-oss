---
date: 2026-12-02
decision-status: proposed
delivery-status: planned
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [accounts, lending, compliance, architecture]
summary: "Insolvency is a jurisdiction-neutral case fed by a monitored public register; its account and credit effects are independently revisioned legal effects that stay enforcement, and per-country packs declare statute-cited rules as data."
---

# ADR-0394 — Generic insolvency cases, register monitoring and per-country insolvency packs

## Context

ADR-0380 decided that cross-border expansion runs through one common foundation plus
approved country packs, and that a pack is configuration and evidence, not a licence. The
legal-process ADR *"Jurisdictional legal processes, protected funds and legal capacity"*
(proposed on the unmerged enforcement branch, issue #16324; its number is being
reallocated, so it is cited by title) decided how court and executor orders — disclosure,
attachment, protected funds, court-defined capacity — become versioned legal effects
through the existing Balance/Ledger/admission owners. Neither covers insolvency: the
legal-process ADR never mentions it, and ADR-0215 (loan termination) treats early exit
of one loan, not the debtor's collective proceeding. This ADR is needed because
insolvency differs from a delivered order in five ways the enforcement model cannot
express (issue #17926):

1. **The trigger is publication, not service.** In CZ the effects of commencement and of
   most court decisions arise when they are published in the public insolvency register
   (ISIR). The bank is generally not served; it must *monitor* a register and match its
   customer base, and it may learn of a case later than its legal effect began.
2. **Disposition rights move.** Depending on procedure and phase, control over the
   debtor's estate stays with the debtor under restrictions, passes partly to a
   preliminary administrator, or passes wholly to an insolvency administrator.
3. **Enforcement is stayed.** An attachment created under the legal-process model may
   remain recorded but become non-executable; the two domains must meet through explicit
   effects, never a shared flag.
4. **Procedures differ.** Bankruptcy/liquidation, reorganisation, debt relief for natural
   persons, preliminary measures and moratoria have different account effects and
   lifecycles, and differ again between CZ, SK and DE.
5. **The bank may be a creditor.** Lending, overdraft and card exposures create claim
   filing deadlines, set-off restrictions and a stop on post-decision interest.

The enforcement branch's CZ pack cites almost only its own ADR as source; review found
that insufficient. This ADR therefore requires every pack requirement to cite a concrete
statutory provision.

## Decision

We will model insolvency as a separate bounded context sharing the legal-effect revision
protocol with legal process, not as a new enforcement instrument type.

1. **`InsolvencyCase`** (owned by the legal-process context, insolvency module): debtor
   `PartyId`, register and court reference, procedure type and phase (pack-defined
   vocabulary), administrator reference with its own revision, source evidence (register
   record snapshot + digest), and three distinct timestamps — `publishedAt` (legal
   effect), `knownAt` (bank learned), `appliedAt` (projection committed). The gap between
   `publishedAt` and `appliedAt` is a reported exposure, never silently closed.
2. **Register monitoring port** `InsolvencyRegisterFeed`: poll or subscribe per pack;
   identity matching against Party (pack-declared identifiers, e.g. birth number or
   company ID) with mandatory manual review on any ambiguity. A feed older than the pack's
   freshness bound answers `UNAVAILABLE`, never "no case". Feed liveness is a metric with
   an alert (ADR-0253: the control must show it carried work).
3. **Effects are `LegalEffectRevision`s** (`openbank-libs-legal`), one per (case,
   subject, effect kind), independently revisioned and released: `RESTRICT_DEBTOR_DISPOSITION`,
   `GRANT_ADMINISTRATOR_DISPOSITION`, `STAY_ENFORCEMENT`, `REDIRECT_PERFORMANCE`
   (pay only to the administrator), `STOP_SET_OFF`, `STOP_INTEREST_AND_FEES`,
   `TERMINATE_CREDIT_LINE`. Releasing one never releases another; case termination
   releases by revision, and an old revision cannot resurrect a released effect.
4. **Interaction with enforcement** is one-directional and explicit: `STAY_ENFORCEMENT`
   references the attachment effects it suspends; Balance keeps the attachment recorded
   but treats it as non-executable while the stay is active. Lifting the stay restores
   the attachment only if the legal-process side still holds it at a current revision.
5. **Administrator disposition** is a Party representation (court-appointed, scope from
   the case), not a delegation (ADR-0232) and not a legal-entity mandate (ADR-0284).
   Admission checks it like any other acting authority.
6. **Creditor workflow** (Lending owns its exposures; cards/overdraft via their owners):
   claim snapshot at the pack-defined cut-off, filing deadline tracking, evidence of what
   was filed, set-off and interest stop applied via the effects above. This supplies the
   upstream INSOLVENCY signal #6646 is waiting for.
7. **Admission:** every value sink (ledger fence, balance holds, cards, payments) consults
   the same effect projection as legal process; a missing or stale projection fails
   closed for subjects with an open match.
8. **Country packs** live at `openbank-libs/governance/insolvency/<CC>.json`, shaped like
   the legal-process packs (requirements with `owner`, `source_ids`, `expected`,
   `delivery`, `applies_when`). Every requirement cites at least one `kind: legislation`
   source with a provision-level `locator`; a locator not checked against the current
   consolidated text carries `"verified": false`. CZ is a design pack; SK and DE are
   skeletons. `state` stays `design` and `effective_from` stays null until legal sign-off
   and execution evidence exist — no country is production-ready because its pack exists.

Ownership: Party — debtor identity, administrator representation; Account — account
regime and contract termination; Balance — holds, stays, redirects; Ledger — booked money
and the posting fence; Lending — creditor claims, set-off, interest stop; legal-process
(insolvency module) — cases, register evidence, effect issuance.

## Alternatives considered

- **Insolvency as another instrument type inside the enforcement model.** Reuses inbox and
  review code. Rejected: the enforcement model is keyed on served instruments and
  issuer competence; it has no notion of register publication, administrator succession
  or the bank as creditor, and a stay would become a flag on the attachment it suspends.
- **A single `INSOLVENT` flag on Party consulted by each service.** Cheapest. Rejected:
  it cannot express phase, partial disposition, which effects were released, or the
  publication/knowledge gap, and each service would interpret the flag differently.
- **Per-country insolvency services.** Rejected by ADR-0380's foundation-plus-packs
  decision; it forks the effect protocol per country.

## Consequences

**Positive**
- One effect projection for enforcement and insolvency; overlapping cases on one account
  are resolved by explicit stay effects, testable as data.
- Lending's suppression signal (#6646) gets a real source.
- Statute-cited packs make legal review a diff against primary sources.

**Negative**
- Register matching produces a manual-review queue that needs staffing.
- The design depends on the unmerged legal-process branch for `LegalEffectRevision`;
  delivery cannot start until that library lands on `main`.

**Neutral**
- Gate: none in this ADR. The legal-process pack validator (on the enforcement branch)
  is to be generalised to `governance/insolvency/` in the first delivery PR, failing on a
  requirement without a `kind: legislation` source or on `state != design`. Until then
  this ADR is `planned`.

### Delivery check

```bash
ls openbank-libs/governance/insolvency/{CZ,SK,DE}.json   # three design packs
git grep -l 'InsolvencyRegisterFeed' -- '*/src/main/**'  # empty until delivered
```

`planned` is honest while the second command prints nothing.

## Compliance impact

- PCI DSS: not applicable — no cardholder data is processed by the case model.
- DORA: not applicable to this decision beyond ordinary ICT risk; the register feed is a
  third-party data source monitored for liveness.
- GDPR: case data and register matches are personal data about insolvency; access is
  audited and retention follows the pack's statutory source.
- PSD2: not applicable — payment admission is reused unchanged.
- CNB: banking-secrecy disclosure to an administrator follows the statutory basis cited
  in the CZ pack; no CNB reporting change.

## References

- Issue #17926; enforcement work #16324; lending signal #6646
- ADR-0380, ADR-0215, ADR-0232, ADR-0284, ADR-0253
- Legal-process ADR "Jurisdictional legal processes, protected funds and legal capacity"
- `openbank-libs/governance/insolvency/{CZ,SK,DE}.json`
