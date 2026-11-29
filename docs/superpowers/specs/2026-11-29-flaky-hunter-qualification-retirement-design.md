# Flaky Test Hunter qualification write-target retirement — design

Date: 2026-11-29
Status: Approved by owner on 2026-11-29; implementation not started
Tracking: Refs #16130

## Purpose

Permanently remove `qualification/flaky-test-hunter` as a live read/write target of the
flaky-test-hunter proposal writer and as an allowed OPA PR base ref. The qualification
exercise has completed, its branch and ruleset have been removed, and production already
uses `main`. The remaining qualification values are therefore unnecessary live capability,
not prerequisites for another run.

The change reduces authorization surface. It does not add a writer feature, broaden the
set of repairable findings, or alter human review and merge requirements.

## Chosen approach

Use one atomic retirement change spanning the decision record, Kotlin writer, charter,
OPA assertions, bounded-write gate, GitOps documentation, and derived artifacts.

Two alternatives were rejected:

- **OPA-only denial:** leaves a dead `QUALIFICATION` enum value and conflicts with the
  enforced equality between `WriterBaseRef` and the charter's `base_refs`.
- **Documentation-only deprecation:** does not remove either the code path or the policy
  grant and therefore does not reduce the actual write surface.

Splitting the ADR, writer, and policy into separate PRs was also rejected. The bounded-write
check deliberately requires code and charter equality, so an intermediate state would be
red or would require weakening that control.

## Decision records

Create a new ADR with `docs/adr/new.sh`, using the approved decision that `main` is the only
live base ref for flaky-test-hunter PR proposals. The ADR records why the qualification
capability is retired, the preservation of historical evidence, and the requirement that
any future non-`main` target needs a new reviewed architectural decision.

Append a short dated amendment to ADR-0031 pointing to the new ADR. Do not rewrite the
2026-11-14 amendment: it accurately records the decision under which the qualification
run occurred. Do not supersede ADR-0031 as a whole.

Do not commit derived `docs/adr/README.md`, `DIGEST.md`, `CURRENT.md`, or `index.json` in
the implementation PR. Generate and validate them locally according to the registry rules.

## Writer and in-process policy

Keep `WriterBaseRef` as a closed SmallRye configuration enum, but reduce it to:

```kotlin
enum class WriterBaseRef(val ref: String) {
    MAIN("main"),
}
```

Keeping the enum preserves fail-closed startup behavior for unknown configuration and
avoids replacing the current bound with a free-form string. Remove the qualification
KDoc and `GitHubProposalAdapter.qualificationNotice()`; PR bodies no longer need a branch
that can never be selected.

Retain the existing snapshot/writer parity check and the existing PR path, mechanical
repair, no-merge, no-approval, and no-review-request bounds. The writer still reads the
source and base SHA from its configured ref, and the GitOps deployment still supplies
`FLAKY_TEST_HUNTER_WRITER_BASE_REF=main` and `SNAPSHOT_REF=main`.

Update `AgentCharterGrantVerifierTest` so the packaged charter grants `main` and denies
`qualification/flaky-test-hunter` with `charter_denied`. Remove the obsolete qualification
success test from `GitHubProposalAdapterTest`; keep and strengthen the `main` success test
so it checks the source query, base-SHA path, PR base, and absence of qualification prose.

Audit publisher and outbox tests that use `pr_base_ref=qualification/flaky-test-hunter`
as a serialized historical payload remain unchanged. They test durable transport of an
audit value, not writer authorization.

## Charter and OPA

Change the flaky-test-hunter `write_proposal` / `github-pr` grant in
`openbank-libs/governance/agents.yaml` to `base_refs: [main]`.

Regenerate `agents-opa-data.yaml` and every affected OPA bundle and pod-roll checksum with
`bash .github/scripts/regen-derived.sh`; never edit derived output directly.

Update the OPA fixture charter to the same singleton set. Replace the qualification allow
assertions in `agents_test.rego` and `openbank-infra/opa/build-bundle.sh` with explicit deny
assertions. Preserve the existing must-allow `main` controls and the existing denials for
an arbitrary ref, a missing ref, a wrong resource, and merge/approve operations.

The in-process verifier and OPA therefore reach the same decision for the retired ref.
The audit recorder is not an authorization layer and is treated separately below.

## Bounded-write and deployment checks

Reduce `ALLOWED_BASE_REFS` in `check-agent-bounded-write-surface.py` to `{"main"}` and update
its KDoc. Its self-tests must prove all of the following:

- a singleton `main` enum with matching charter and manifest is clean;
- reintroducing the qualification enum value is flagged;
- a qualification charter grant is flagged both as an extra enum ref and as an equality
  mismatch when the enum omits it;
- qualification snapshot/writer manifest values are flagged;
- unknown refs, direct literal GitHub ref paths, missing `main`, and snapshot/writer
  disagreement remain flagged.

Simplify `test-agent-pilot-source.py` so the only accepted writer value is `main` and the
snapshot must also be `main`; do not retain a lookup that advertises qualification as a
valid deployment choice.

Update the live comments in `flaky-test-hunter.yaml` and the service documentation to say
that both refs are permanently `main`. The manifest values themselves need no functional
edit because they already have that value.

## Merge evidence and rollout status

Change `record-agent-merge.yml`'s `pull_request.branches` trigger to `[main]`; no future
qualification branch should acquire a live event path.

Keep `qualification/flaky-test-hunter` in `record-agent-merge.py`'s bounded accepted-base
set and retain its direct-event/backfill tests. This is deliberate: the recorder observes
and verifies historical human merge evidence, including owner-driven canonical backfill,
and does not authorize the hunter to create a branch, commit, or PR. Add a comment making
that historical-only role explicit so it cannot be mistaken for a remaining writer grant.

Move the completed first live policy-allowed mechanical repair entry in
`ai-rollout.yaml` from `auditTrail.planned` to `auditTrail.live`, naming PR #17543 and the
2026-11-29 evidence. This prevents the governance snapshot from presenting a completed
qualification against a retired target as pending work. No other roadmap item changes.

Regenerate the admin-ui governance snapshot and EU AI Act document as required by the
source changes. Do not make unrelated admin-ui or compliance edits.

## Preserved historical artifacts

Do not edit or delete:

- the 2026-11-29 phase-3 evidence and qualification cleanup evidence;
- runbook 0025, including its statement that its own phase did not retire capability;
- merged qualification PR #17543, issue #16130, or the archival annotated tag;
- audit payload fixtures whose qualification value represents historical evidence.

A repository-wide word match is not a deletion list. After implementation, every remaining
qualification occurrence must be classified as historical evidence, historical merge
recording, or unrelated domain vocabulary; no live writer or OPA grant may remain.

## Failure behavior and rollback

Unknown writer configuration continues to fail service startup. A policy mismatch fails
the bounded-write gate. OPA and the in-process verifier deny the retired ref. No fallback
may translate a missing or unknown base ref to an arbitrary branch.

Rollback is a reviewed revert of the retirement PR. It would restore code and policy
capability but would not recreate the deleted qualification branch or ruleset; recreating
those objects is outside this design and would require the new ADR process. Normal
production operation needs no rollback because it already targets only `main`.

## Verification

Use test-first changes for the retired writer value, charter denial, OPA denial, and gate
fixtures. Run at minimum:

- flaky-test-hunter unit/integration build and `:openbank-flaky-test-hunter:quarkusBuild`;
- bounded-write live check and `--self-test`;
- agent pilot-source tests;
- merge-recorder tests, including historical qualification replay and `main`-only wiring;
- real OPA bundle build/tests with must-allow `main` and must-deny qualification controls;
- derived-data drift checks after regeneration and commit;
- ADR registry validation without committing derived ADR indexes;
- duplicate-YAML, lint, manifest, and other path-scoped ship checks.

Inspect test counts and skipped tests rather than treating a green task name as proof that
every test ran. After any interface change, use a clean or `--rerun-tasks` module build.
Review the final three-dot diff and regenerate again if governance sources changed during
conflict resolution.

## Delivery and acceptance

Use a releasing `fix(flaky-test-hunter): ...` squash commit because shipped service code
changes. Open one PR with `Refs #16130`, obtain independent review, wait for required CI,
and merge through the ordinary non-admin auto-merge path.

The change is code-complete when the PR is merged and `origin/main` contains the singleton
writer/charter sets and generated bundles. Deployment-complete is a separate claim: only
make it after the built writer image and regenerated OPA bundles are observed running and
the live OPA decision denies qualification while allowing `main`.
