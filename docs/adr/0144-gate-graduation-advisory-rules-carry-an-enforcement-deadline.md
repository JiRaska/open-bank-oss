---
date: 2026-07-02
decision-status: accepted
delivery-status: shipped
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [governance, ci]
summary: "Every advisory or planned rule in rules.yaml must carry a target_enforce_date and a blocked_on field, and CI fails once that date passes while the rule still does not block, so gates cannot decay to permanently advisory."
---

# ADR-0144 — Gate graduation — advisory rules carry an enforcement deadline

**Delivery note (2026-07-02):** `.github/scripts/check-gate-graduation.sh`
is wired into `ci.yml`, enforced. Every rule with `enforced: advisory` or
`enforced: planned` in `rules.yaml` carries a `target_enforce_date` +
`blocked_on` (11 rules). `new_service_with_outbox` graduated to
`enforce` the same day (its producer, `check-outbox-dispatch-enabled.sh`,
shipped and reports 0 violations fleet-wide) — the first gate this ADR's
own mechanism caught before it could decay.

## Context

`openbank-libs/governance/rules.yaml` carries an `enforced` flag per rule
(`block` | `advisory` | `planned`), by design (ADR-0029 D7: a gate flips to
`block` only once its producing layer exists). That design is correct — but
it has no matching *exit* condition. Today the majority of rules sit at
`advisory`, including some whose producing layer has been "Shipped" for
months (e.g. `authz.enforce` is still `false` on every money-path service
per ADR-0034, even though the OPA sidecar, the `@Authorize` interceptor, and
the policy bundle are all live). An advisory rule with no deadline can stay
advisory forever without anyone deciding that on purpose — it just never
comes up again once the PR that shipped the producer merges.

The failure mode is specific: a rule can be *technically enforceable* and
*organizationally never enforced*, and nothing in the repo distinguishes
that state from "genuinely still blocked on a missing producer." An external
reviewer (or a regulator) reading `rules.yaml` today cannot tell the two
apart without cross-referencing every linked ADR's delivery status by hand.

## Decision

We will require every rule with `enforced: advisory` or `enforced: planned`
in `rules.yaml` to carry a `target_enforce_date` (ISO date) and a
`blocked_on` field naming the specific missing producer (an ADR id, a PR, or
a script path). A new CI check
(`.github/scripts/check-gate-graduation.sh`) fails the build when
`target_enforce_date` has passed and the rule is still not `block` — unless
the same PR that would otherwise fail also moves the date forward with a
one-line reason in the commit body. A rule may not be added to `rules.yaml`
without a `target_enforce_date`.

This does not change what any rule currently blocks. It changes what happens
when a producer ships and nobody flips the switch: today, nothing; after
this ADR, CI.

## Alternatives considered

- **Flip everything currently advisory to `block` immediately.** Rejected —
  several advisory rules (e.g. `api-contract` pending `oasdiff` wiring,
  `provenance` pending fleet-wide SBOM re-attestation per ADR-0030 D4) do not
  yet have a working producer; flipping them would break every open PR for a
  reason unrelated to the PR's content.
- **Leave it to periodic manual audit (e.g. quarterly governance review).**
  Rejected — this is the status quo, and it is exactly why 14 money-path
  services have sat at `authz.enforce: false` after their producer shipped.
  A rule without a forcing function decays to permanently advisory.
- **Track graduation dates in a separate tracking issue instead of in
  `rules.yaml`.** Rejected — `rules.yaml` is the declared single source of
  truth (rule #7, "derived data is never hand-edited" / "nothing computable
  is typed twice"); a parallel tracking issue would itself rot the way the
  governance manifest used to before ADR-0071.

## Consequences

**Positive**
- Advisory-vs-blocked-on-purpose becomes machine-checkable instead of
  requiring a human to read every linked ADR.
- Creates a forcing function for the highest-value backlog item this review
  surfaced: OPA enforcement on money-path services has no other trigger to
  ever happen.
- The escape hatch (move the date, state why, in the commit) is intentionally
  visible in `git log` rather than a silent config edit — anyone can audit
  how many times a deadline was pushed and why.

**Negative**
- Adds a new required CI check; a rule with a passed deadline and a
  legitimately-still-missing producer will fail CI until someone moves the
  date, which is friction by design but is still friction.
- The `blocked_on` field is free text validated only for presence, not for
  truthfulness — a rule can claim to be blocked on something that shipped
  weeks ago. The check catches *deadline* drift, not *justification* drift.

**Neutral**
- Does not change the `block` / `advisory` / `planned` vocabulary itself,
  only adds required metadata to the latter two states.

## Compliance impact

- PCI DSS: not applicable directly — indirectly strengthens evidence that
  Req. 6.2–6.3 controls (SSDLC gates) are not merely declared.
- DORA: Art. 6 (ICT risk management framework must be *effective*, not
  merely documented) — this closes the gap between "rule exists" and "rule
  runs."
- GDPR: not applicable.
- PSD2: not applicable directly.
- CNB: not applicable directly.

## References

- ADR-0029 (versioning, release and governance as code) — D7 phasing; this
  ADR adds the missing graduation half of that phasing.
- ADR-0030 (supply-chain security and SSDLC hardening) — several D-items
  cited here as still-advisory examples.
- ADR-0034 (unified OPA authorization) — Phase 5 enforcement, the concrete
  case that motivated this ADR: 14 money-path services still
  `authz.enforce: false`.
- `openbank-libs/governance/rules.yaml` — the file this ADR amends the
  schema of.

## Amendment 2026-12-02: a passing date no longer reddens main; a NEEDS DECISION PR does

**What happened.** On 2026-12-02 two `target_enforce_date: "2026-12-01"` review points
(`perf_gate`, `pr_file_overlap`) lapsed and the guard failed every open PR and `main`.
The warning layers added after #7941 and #11690 all worked: governance-horizon-watch
@-mentioned the owner on #9020 on each of the eight days before the date. The dates
were moved by hand only after the freeze (#17896). This was the third freeze of this
kind (#7897, #11690, #17896), so another notification would not have changed anything.

**Change to the Decision.** The sentence "CI fails the build when `target_enforce_date`
has passed" now reads:

- A rule whose date has passed, or falls within 7 days, **fails only a pull request
  whose diff touches that rule's block** in `rules.yaml`. That PR must decide: graduate
  the rule, or move the date with a one-line reason. Every other PR and every push to
  `main` gets a `::warning` instead. A date passing is not a change any PR made.
- The forcing function moves to `governance-horizon-watch` (`propose` job). At T-7, and
  for any date already passed, it opens **one** pull request per (rule, date) that moves
  the date by **at most +30 days**, marked `NEEDS DECISION`. Automation never arms or
  merges that PR. The owner either merges it, with a real reason, or closes it and
  graduates the rule. It changes only the date line and never `enforced:`. Dedupe is by
  branch `governance/date-move/<rule>-<date>`, checked against PRs in any state, so a
  closed proposal is treated as a decision and is not reopened.
- A **missing or malformed** date is content, not a deadline. It still fails every PR,
  and malformed now also fails the horizon report and the proposer.

**What this gives up.** A rule nobody touches can stay advisory past its date, for as
long as the owner leaves its proposal open. The warning on every PR and the open
proposal PR keep that state visible. Before this amendment, the same situation stopped
every unrelated PR, and the response was to move the date anyway, after the freeze
instead of before it.
