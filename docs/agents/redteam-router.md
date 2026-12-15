---
id: redteam-router
plane: control
adr: ADR-0404
---

# redteam-router

## Mission

Routes a confirmed red-team finding (ADR-0386) git-native. It emits each finding as a
`security-finding` proposal onto the HITL approval inbox (ADR-0031/0227), carrying the
reproducing evidence that confirmed it, and then stops: it never stores the finding and
never disposes one. A human triages and accepts on the inbox; on accept, the ADR-0404 router
workflow files the finding to a public GitHub issue when it is a mitigated/robustness class,
or to a private GitHub Security Advisory when it is exploitable. The split is fail-closed —
anything not explicitly mitigated goes private — because this is a public repository and an
exploitable finding on a public issue is a disclosure. Closure of a finding needs a
reproducing regression test that passes on the live system, never a merge alone.

## Why this agent exists

The red-team programme (ADR-0386, on the ADR-0279 roadmap) produces findings; ADR-0386 decides
the offensive engine and the "every exploit becomes a regression test" loop, but is silent on
what happens to a finding between confirmed and closed. The 2026-12 live run against the
sandbox was the worked example — an unauthenticated malformed-`Accept` pre-auth 500 across
money-path edges (the public issue #17597 class), re-verified by effect, remediated and tracked
entirely by hand. That does not scale, leaves no provenance, and has nothing preventing an
exploitable finding from being filed as a public issue or a "fixed" finding from being closed
without a live re-probe. This agent is the producer/triage end of the git-native pipeline that
ADR-0404 decides; it reuses the same HITL inbox and GitHub backlog the other control-plane
agents use, rather than a second findings store in the admin UI.

## Human oversight

- Every output is a proposal into the HITL inbox; a human disposes it, and the approver must
  differ from the author (segregation of duties, ADR-0227).
- The charter is propose-only: it cannot open, approve or merge a pull request, cannot write to
  a control, and touches no money path. The public/private routing decision it feeds is itself
  pinned by an enforced gate (`redteam-finding-routing`), so the fail-closed split cannot be
  edited away in prose.

## Known gaps

- No in-repo LLM loop drives this charter yet. The fail-closed routing contract, the enforced
  gate and the router workflow ship with ADR-0404; the agent-service `security-finding` emitter
  that turns a confirmed finding into an inbox proposal is the deploy-gated build tail. Until it
  lands, the router workflow is exercised by its fixtures and by `workflow_dispatch`, not by a
  live agent — so the charter's prompt is registered `pending` in `prompts/registry.yaml`.
- Live creation of a private Security Advisory depends on the workflow token carrying
  security-advisory write. Where it does not, the router fails closed: it opens nothing public
  and records the payload to the job summary for a maintainer to file by hand.
- The exposure classification (mitigated vs exploitable) is a human judgement recorded on the
  proposal; the gate enforces that the routing of that judgement is fail-closed, not that the
  judgement itself is correct. A finding left unclassified routes private by default.
