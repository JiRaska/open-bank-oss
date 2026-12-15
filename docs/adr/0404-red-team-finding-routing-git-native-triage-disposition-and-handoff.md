---
date: 2026-12-11
decision-status: proposed
delivery-status: partial
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
followup: "none — the enforced gate (redteam-finding-routing), producer charter and router workflow ship with this ADR; the agent-service security-finding emitter and live advisory creation remain, gated on deploy"
tags: [security, security-ops, ai-agents, ci]
summary: "Amends ADR-0386. A red-team finding rides the existing HITL inbox, not a new admin-UI store; on accept it routes git-native — public issue if mitigated, private advisory if exploitable — closable only on a reproducing test passing live."
---

# ADR-0404 — Red-team finding routing: git-native triage, disposition and handoff

> **Amends [ADR-0386](0386-continuous-autonomous-red-team-on-ephemeral-targets-every-exploit-becomes-a-permanent-regression-test.md).** ADR-0386 decides the offensive *engine* and its closed loop
> (derived probes first, chartered agents where derivation cannot reach, live runs on
> ephemeral targets, every confirmed finding a deterministic regression test). It is silent
> on what happens to a finding *between* "confirmed" and "regression test": where it lands,
> who prioritises it, and how it is handed to the backlog. This ADR decides that half.

## Context

The red-team programme (ADR-0386, on the ADR-0279 Security Excellence roadmap) now produces
real findings. The 2026-12 live run against the sandbox is the worked example: an
unauthenticated malformed-`Accept` pre-auth 500 across money-path edges (the already-public
issue #17597 class), plus a lower-severity finding held privately. Those findings were
re-verified by effect, remediated and tracked entirely by hand. That does not scale and
leaves no provenance, no priority clock, and no proof that a "fixed" finding is actually fixed
in the running system.

Two forces shape the routing, and they pull against a naive "build a findings dashboard":

1. **We already have the surfaces.** The agent plane in admin-ui owns a human-in-the-loop
   proposal/approval path: agent-service owns the proposal store and admin-ui lists pending
   proposals and records a human disposition (ADR-0031 D4), consolidated into one canonical
   `ApprovalItem` contract and one supervisor inbox with SCA for money-path, never a chat
   (ADR-0227). Agents collaborate over an `agent.proposal.v1` outbox topic (ADR-0202). The
   git backlog is already the system of record for *what needs doing* — GitHub Issues with
   templates and labels-as-code (ADR-0052), with an existing agent→deduped-issue precedent
   (ADR-0236). A vulnerability lifecycle with VEX and SLAs already exists (ADR-0030), as does
   an adversarial replay gate and AI-incident escalation (ADR-0235), and deploy-proof gates
   (ADR-0398 rollout-lag, ADR-0236 drift). Nothing here needs a new store.

2. **This is a public repository.** A red-team finding that is still exploitable is exactly
   the material that must never reach a public GitHub issue. Coordinated vulnerability
   disclosure (ADR-0278, CRA Art. 14) and the project's own rule — security holes go to
   private Security Advisories, not public issues — make the public-vs-private routing a
   safety-critical decision, not a convenience.

The explicit design intent from the maintainer: **do not make red-team output a second
admin-UI findings store to curate.** The admin-UI agent plane is the *producer and triage
point*; prioritisation and hand-off happen through git. A finding's durable home is a git
issue or a private advisory, never a UI table.

## Decision

We will route red-team findings on the rails we already have, git-native, in four stages. No
new findings database, no new admin-UI system-of-record.

1. **Produce.** A chartered red-team agent principal (ADR-0031 charter in `agents.yaml`,
   net-new) emits each confirmed finding as an `agent.proposal.v1` of kind `security-finding`,
   carrying its reproducing evidence (the probe, the observed effect) — the same
   evidence-of-effect discipline as ADR-0253. Findings enter the existing proposal store; they
   do **not** get a bespoke table.

2. **Triage and prioritise.** The finding surfaces in the unified approval inbox (ADR-0227) as
   the producer/triage surface only. Severity and an SLA clock come from the existing
   vulnerability lifecycle (ADR-0030); an ADR-0348 typed-decision model MAY suggest a priority,
   shadow-first, but never disposes. The inbox is where a human comments and dispositions
   (accept / reject / defer, with reason, SCA for money-path) — it is not where the finding
   lives afterwards.

3. **Hand off, git-native, with a public/private split.** On **accept**, the finding is routed
   automatically:
   - a **mitigated / robustness class** finding (no live exploit, e.g. the content-neg 500)
     becomes a **GitHub issue** (ADR-0052 template + labels-as-code: `security`,
     `severity:*`), linked by finding id; the priority and SLA live on the issue/project, not
     in the UI;
   - an **exploitable / unmitigated class** finding becomes a **private GitHub Security
     Advisory** (ADR-0278 coordinated disclosure), never a public issue.
   The routing decision is itself gated (see Consequences) — prose is not a control, and a
   mis-routed exploitable finding is a public leak.

4. **Close only on proof.** A `security-finding` is not closable until a **reproducing
   adversarial regression test** exists and has gone red→green on the real system (ADR-0386's
   "every exploit becomes a permanent regression test", wired through the ADR-0235 adversarial
   replay gate), **and** deploy-proof confirms the fix is live (ADR-0398 rollout-lag /
   ADR-0236 drift). "Merged" is not "fixed"; "fixed" is the re-probe flipping, exactly as the
   2026-12 edges were verified 500→401/404.

The net-new surface is deliberately thin: (a) the red-team agent charter; (b) a
finding→`ApprovalItem` adapter; (c) the accept→issue/advisory router with the public/private
split; (d) the "no close without a reproducing test" rule. Everything else is wiring of
shipped machinery.

## Alternatives considered

- **Option A — a dedicated red-team findings store and dashboard in admin-ui.** A new table and
  page owning finding state, triage and priority. Rejected: it duplicates the ADR-0227 inbox
  and the ADR-0052 backlog, creates a second system-of-record to keep in sync, and — the
  decisive reason — the maintainer's explicit intent is that prioritisation and hand-off happen
  through git, with the UI as producer/triage only, not a curated findings table.
- **Option B — git-native routing on the existing HITL inbox + issues/advisories (chosen).** No
  new store; the finding is a proposal, disposed in the inbox, then handed to a git issue or a
  private advisory and prioritised there. Pros: reuses every shipped surface, gives provenance
  and a closure proof, and keeps exploitable detail off the public repo by construction. Cons:
  depends on the net-new router and charter, and on the public/private classifier being correct
  — which is why that split is gated, not documented.
- **Option C — keep hand-carrying findings into issues (status quo, the ADR-0080 manual
  precedent).** Rejected: it does not scale past a handful of findings, carries no provenance
  from the producing agent, and has no mechanism preventing an exploitable finding from being
  filed as a public issue or a "fixed" finding from being closed without a live re-probe.

## Consequences

**Positive**
- Red-team output flows on shipped rails (ADR-0031/0227 inbox, ADR-0052 issues, ADR-0030
  lifecycle, ADR-0235/0386 closure) with no new system-of-record.
- Prioritisation and hand-off are git-native and auditable; the admin-UI agent plane stays a
  producer/triage point, as intended.
- Exploitable findings are kept off the public repo by a gate, not by discipline.
- A finding cannot be marked fixed without a reproducing test that passes live — the gap the
  2026-12 run exposed (merged ≠ deployed ≠ fixed).

**Negative**
- Net-new code: the red-team charter, the finding→ApprovalItem adapter, and the
  accept→issue/advisory router. Each is a place the public/private split can go wrong.
- The public/private classifier is a safety-critical judgement; a false "mitigated" is a public
  leak. It must fail closed to private.

**Neutral**
- Reuses the existing severity/SLA vocabulary (ADR-0030) and labels (`security`, `severity:*`);
  no new label taxonomy.
- The typed-decision prioritiser (ADR-0348) is optional and shadow-first; the loop works
  without it.

### Delivery check

A new enforced gate, `check-redteam-finding-routing` (`rules.yaml` + `.github/scripts/`),
asserts, in both directions:
- every accepted `security-finding` proposal has either a linked GitHub issue **or** a private
  advisory reference;
- no **public** issue labelled `security` with `severity:critical`/`severity:high` carries an
  unmitigated red-team finding body (fail-closed classifier);
- a closed `security-finding` cites a reproducing adversarial test (reuse the
  `check-adversarial-contract-tests.py` artifact).
Falsification command (what an auditor runs instead of trusting the status): list open
`security`-labelled issues and confirm each high/critical one carries a mitigation-shipped
marker; and confirm the gate id is `mode: enforced` with a `target_enforce_date` (ADR-0144).
The gate ships with this ADR (`mode: enforced`), so `delivery-status` is `partial`: the
fail-closed contract, the producer charter and the router workflow are in the tree and gated;
the agent-service `security-finding` emitter and live advisory creation are the build tail,
gated on deploy.

## Compliance impact

- PCI DSS: not applicable — no cardholder data in the finding-routing path.
- DORA:    Art. 24-27 (threat-led penetration testing, digital operational resilience testing)
           — the routing is how a TLPT finding reaches remediation and evidence; this ADR does
           not itself add a DORA control, it wires the hand-off.
- GDPR:    not applicable — findings carry no personal data; the evidence is probe/response
           metadata, not customer records.
- PSD2:    not applicable — no payment-initiation or account-information surface is changed.
- CNB:     not applicable — no supervisory return or reporting obligation is created here.
- CRA (EU 2024/2847): Art. 14 coordinated vulnerability disclosure — the private-advisory
  routing branch is the disclosure path for an exploitable finding (ADR-0278).

## References

- [ADR-0386](0386-continuous-autonomous-red-team-on-ephemeral-targets-every-exploit-becomes-a-permanent-regression-test.md) — the engine and regression-test loop this ADR amends.
- [ADR-0279](0279-security-excellence-roadmap-offensive-testing-security-observability.md) — Security Excellence roadmap (offensive testing parent).
- [ADR-0080](0080-pentest-remediation-p0-p2.md) — the manual pentest-remediation precedent.
- [ADR-0031](0031-ai-agent-governance-and-operations.md) / [ADR-0227](0227-unified-approval-inbox.md) — HITL proposal store and the unified approval inbox.
- [ADR-0202](0202-agent-to-agent-collaboration-over-proposal-events-mcp-and-temporal.md) — `agent.proposal.v1` outbox topic.
- [ADR-0052](0052-github-issues-as-the-actionable-backlog.md) — GitHub Issues as the actionable backlog.
- [ADR-0030](0030-supply-chain-security-and-ssdlc-hardening.md) — vulnerability lifecycle, VEX, SLAs.
- [ADR-0235](0235-continuous-ai-assurance.md) — adversarial replay gate and AI-incident escalation.
- [ADR-0253](0253-evidence-of-effect-a-control-must-be-able-to-show-it-carried-work.md) — evidence-of-effect discipline.
- [ADR-0348](0348-typed-decision-models-a-third-inference-class-for-calibrated-schema-bound-triage-decisions.md) — optional typed-decision prioritiser.
- [ADR-0398](0398-flag-money-path-services-whose-deployed-pin-predates-a-shared-library-security-fix.md) / [ADR-0236](0236-deployed-main-drift-watch.md) — deploy-proof gates.
- [ADR-0278](0278-cyber-resilience-act-readiness-secure-sdlc-sbom-and-vulnerability-reporting-duties.md) — CRA coordinated vulnerability disclosure.
