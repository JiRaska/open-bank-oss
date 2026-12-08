---
date: 2026-11-29
decision-status: accepted
delivery-status: shipped
authors: [Jiri Raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [ai-agents, authz, testing]
summary: "Flaky-test-hunter reads and opens proposal PRs only against main; the completed seeded qualification target is retired while its audit evidence remains preserved."
---

# ADR-0390 — Retire flaky-test-hunter qualification write target

## Context

ADR-0031's 2026-11-14 amendment authorized a protected, seeded
`qualification/flaky-test-hunter` branch for one live phase-3 writer proof. PR #17543
completed that proof and the 2026-11-29 evidence records the human merge, audit trail,
archival tag, branch deletion, ruleset deletion, and return of production configuration to
`main`.

The Kotlin enum, packaged charter, OPA data, merge-event workflow, and deployment comments
still carried the qualification target. Leaving those values active would retain an
unnecessary authorization path and would advertise a deployment choice whose protected
branch no longer exists.

## Decision

Flaky-test-hunter has exactly one live repository base ref: `main`. `WriterBaseRef` remains
a closed configuration enum and contains only `MAIN("main")`; unknown values still fail at
startup. The charter's `write_proposal` / `github-pr` grant and OPA data contain only
`base_refs: [main]`. Snapshot and writer refs remain equal and both are `main` in GitOps.

The qualification PR notice and live qualification event trigger are removed. OPA and the
in-process charter verifier explicitly deny the retired ref. The bounded-write gate rejects
its reintroduction in code, charter, or deployment configuration.

The merge recorder retains bounded qualification replay solely to verify historical human
merge evidence. This is not a grant to create branches, commits, or PRs. Dated evidence,
runbook 0025, audit payload fixtures, PR #17543, issue #16130, and the archival annotated
tag are immutable historical records.

Any future non-`main` writer target requires a new ADR and an atomic reviewed change to the
writer, charter, OPA, bounded-write gate, and deployment parity checks.

## Alternatives considered

- **OPA-only denial:** rejected because it leaves a dead Kotlin value and violates the
  enforced equality between the enum and charter grant.
- **Documentation-only deprecation:** rejected because it leaves actual code and policy
  authorization unchanged.
- **Split ADR, writer, and policy PRs:** rejected because the intermediate states either
  fail the equality gate or weaken the control that keeps code and policy aligned.

## Consequences

**Positive**

- The live base-ref authorization surface is reduced to one production ref.
- Code, in-process policy, OPA, deployment, and merge-event wiring make the same claim.
- Historical proof remains replayable without being mistaken for live permission.

**Negative**

- A future isolated writer qualification needs a new reviewed decision and new protected
  repository objects; it cannot be enabled by configuration alone.
- Regenerated shared OPA data changes bundle checksums and rolls affected workloads through
  the ordinary deployment process.

**Neutral**

- Production already uses `main`, so this decision removes latent capability rather than
  changing the current operational target.

## Compliance impact

- PCI DSS: not applicable — no cardholder-data flow or storage changes.
- DORA: supports least-privilege ICT access by removing an obsolete write capability; no new operational obligation is introduced.
- GDPR: not applicable — no personal-data processing changes.
- PSD2: not applicable — no payment or account-access flow changes.
- CNB: not applicable — no regulated reporting changes.
- EU AI Act: preserves the existing human merge approval and audit evidence; repository authorization changes, not the AI system's intended purpose or risk classification.
