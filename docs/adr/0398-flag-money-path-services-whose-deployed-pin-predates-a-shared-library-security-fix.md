---
date: 2026-12-02
decision-status: accepted
delivery-status: partial
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [ci, gitops, security, supply-chain]
summary: "A CI gate flags a money-path service whose GitOps image pin provably predates a registered security fix to a shared runtime library it links; services under a deploy_hold are reported, never failed."
followup: "#17755 — the advisory gate and its self-test ship in this PR; graduation to enforced and closing the held money-path backlog (openbank-transaction-service, deploy_holds #13231/#13888) is deferred to those owner-gated maintenance rollouts (target_enforce_date 2027-06-02)"
---

# ADR-0398 — Flag money-path services whose deployed pin predates a shared-library security fix

## Context

A security fix to a shared runtime library (`openbank-libs-runtime`, `openbank-libs-domain`)
reaches a service only when that service is rebuilt: every service links the libs via
`implementation(project(":openbank-libs-*"))`, so an image built from current `main` contains
the fix, but a service **not rebuilt since the fix** keeps running the vulnerable bytes in its
pod. Nothing makes that condition legible.

It was live on 2026-12-01. Commit `fc348c7585` (#17755, `MalformedAcceptHeaderSanitizer` in
`openbank-libs-runtime`) closed a pre-authentication `500` on malformed `Accept` headers at the
Vert.x layer fleet-wide. Yet `openbank-transaction-service` — a money-path service — was pinned
in GitOps at `sandbox-9e765663` (release #12989, 2026-10-16, which `fc348c7585` is not an
ancestor of) and still returned `500` to that request. Transaction is pinned there by an
**owner-controlled deploy hold** (`rules.yaml: deploy_holds`, issues #13231 and #13888): its
redeploy is gated on a V22 maintenance rollout and a Temporal versioned-worker migration, so the
security fix cannot reach it until the owner runs those rollouts.

ADR-0362 made "no-stale" an enforced invariant — a GitOps pin only moves forward from live main.
ADR-0236 added a daily "deployed == main" drift watch that escalates pins older than 7 days.
auto-deploy's reconcile (ADR-0368, every 3h) *does* detect libs-induced staleness since #11597
(its equivalence check `pact-version-tree-equivalent.sh` walks every shared-lib compile input).
None of these closes the gap this ADR addresses:

- ADR-0362's no-stale is enforced and forward-only; it has no concept of a service that is
  *deliberately* held back, and a held money-path service running a known-insecure shared library
  is exactly the case it cannot express.
- ADR-0236's watch is age-based and generic (any drift > 7 days), not security-specific, and it
  cannot distinguish a routine lag from one that leaves a known security fix undeployed.
- reconcile is a best-effort runtime self-heal with no PR-visible signal: it *excludes*
  deploy-held services (a held service cannot consume a reconcile slot), caps 12 services per
  tick, rotates, and silently re-defers a service the can-i-deploy gate keeps blocking.

So a money-path pod can run a shared library's pre-security-fix bytes indefinitely, with the one
case most likely to persist — a deploy-held service — being precisely the one every existing
mechanism steps around.

## Decision

We add an **advisory** CI gate, `security-libs-rollout-lag`
(`.github/scripts/check-security-libs-rollout-lag.py`, declared in
`.github/gates/gates.yaml` and registered in `rules.yaml: change_requirements.security_libs_rollout_lag`).

For each service in `rules.yaml: money_path_services`, the gate resolves its desired GitOps
image pin to a source commit — the pin tag `sandbox-<shortsha>` **encodes** the build commit, so
this is `git rev-parse`, never a registry lookup — and, for each registered security fix touching
a shared library the service links, flags a service whose pin provably predates that fix:

    LAG  iff  the service links the fix's library (project(":<lib>") in its build.gradle.kts)
          AND the fix commit is an ancestor of origin/main
          AND the fix landed more than `sla_hours` ago           (reconcile's grace window)
          AND the pin resolves to a real commit
          AND the pin commit is a strict ancestor of the fix commit

A diverged or unresolved pin is reported as **UNKNOWN**. The verdict applies to the
configuration declared in GitOps. Complete ancestry is required before comparing commits.

The registered security fixes are a list of **facts** in `rules.yaml` (`security_fixes[]`: a
commit, the libs it touches, the issue), appended when an advisory or fix lands. A service under
a `deploy_hold` that lags is reported as **HELD**, never failed — the hold is the dated,
owner-reviewed accounting for why it is not being redeployed — so the finding surfaces to the
owner to fold the fix into the hold's release conditions without blocking any PR.

The gate is **advisory** because a fleet deploy-state condition is not caused by, nor fixable in,
the PR under review; enforcing it would block the whole queue for an unrelated change. It prints
`::warning` and exits 0 unless passed `--enforce`.

## Alternatives considered

- **Enforced gate that blocks the merge queue** — rejected. The lagging pin is a property of
  fleet deploy state, not of the diff under review, so every PR would be blocked by a condition no
  author caused or can fix. The repo's own doctrine (a gate that cries wolf on correct code is
  worth less than nothing) and the queue-DoS pattern both rule this out; a graduation to enforced
  is deferred (`target_enforce_date`) to when the held backlog is provably empty.
- **Extend ADR-0236's daily drift-watch to tag security fixes** — rejected for the primary
  control. The watch is a scheduled job raising an issue, with no per-PR visibility, and it is
  age-based; bolting security-fix semantics onto it would not give the PR-time signal that makes
  the condition legible during normal work. A watch-side escalation remains a reasonable future
  addition, not a substitute.
- **Rely on reconcile alone** — rejected. Reconcile is the mechanism, not the signal: it excludes
  held services by design and has no legible output, which is the exact gap (transaction has
  lagged since 2026-10-16 with nothing saying so).
- **Fail held services too** — rejected. A held service's lag is already accounted for by an
  owner-reviewed `deploy_hold`; failing it would either duplicate that accounting or pressure an
  override of a deliberate hold. Reporting it (HELD) preserves the visibility without the pressure.

## Consequences

**Positive**
- Each GitOps image pin with a proven missing library fix is visible during PR review,
  with the fix commit and issue that justify the finding.
- The verdict is a pure function of the git tree (pin tag → commit, `merge-base --is-ancestor`),
  so it is decidable offline with no registry access and no wall-clock in the core logic.
- Deploy-held services are surfaced to the owner (the one case every existing mechanism skips)
  without blocking the queue or pressuring a hold override.

**Negative**
- The registered-fix list is hand-appended, so a security fix not yet registered is not covered.
  This is accepted: the gate's **scope** (money-path services) is derived, and it fails closed on
  a stale fix entry (a commit not on main, or not touching a declared lib), so the fact list can
  only be wrong by omission — which is noticed when the next advisory is filed.
- While advisory, a non-held lag past the SLA window is a `::warning` that persists until
  reconcile or a maintenance rollout closes it; per ADR-0254 the entry carries a dated `verified:`
  note so the warning cannot decay into unexamined background noise.

**Neutral**
- The `sla_hours` grace window (48h) suppresses findings while reconcile's normal rotation is
  still working, so the gate reflects a genuine rollout failure, not a transient.

### Delivery check
- `python3 .github/scripts/run-gates.py --only security-libs-rollout-lag` → `PASS`, self-test
  included; the entry in `.github/gates/gates.yaml` reads `mode: advisory`.
- `python3 .github/scripts/check-security-libs-rollout-lag.py --self-test` → `self-test: PASS`
  (a lagging non-held input is flagged `LAG`, an up-to-date one is `OK`, a held one is `HELD`, a
  placeholder pin is `UNKNOWN`, the SLA window suppresses the lag, an off-main fix fails closed).
- `grep -n 'ci_producer: ".github/scripts/check-security-libs-rollout-lag.py"' openbank-libs/governance/rules.yaml`
  prints the registration with `enforced: advisory` and a `target_enforce_date`.

## Compliance impact

- PCI DSS: not applicable — no cardholder data; the gate reads git/GitOps metadata only.
- DORA:    not applicable — related to ICT change-control hygiene, but this ADR cites no DORA
  article; it is an internal engineering control, not a claimed regulatory measure.
- GDPR:    not applicable — no personal data processed.
- PSD2:    not applicable — no payment-initiation or account-access surface touched.
- CNB:     not applicable — no supervisory return or reporting obligation touched.

## References

- #17755 (`fc348c7585`) — the shared-library security fix whose rollout lag motivated this ADR.
- `rules.yaml: deploy_holds` — issues #13231, #13888 (openbank-transaction-service hold).
- ADR-0362 — CI/CD no-downgrade / no-stale enforced invariants.
- ADR-0236 — Deployed == main drift watch.
- ADR-0368 — Deploy every Services CI service from its completed main-push run (reconcile lane).
- ADR-0254 — CI gate estate integrity (advisory-finding staleness `verified:` discipline).
- ADR-0122 — openbank-libs split into domain and runtime modules.
