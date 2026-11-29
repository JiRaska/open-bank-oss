# Flaky Test Hunter Qualification Retirement Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Permanently reduce flaky-test-hunter's proposal-writer and OPA base-ref vocabulary to `main` while preserving historical qualification evidence and merge replay.

**Architecture:** Keep the existing closed `WriterBaseRef` configuration boundary, but make it a singleton. Change the writer, packaged charter, OPA fixtures, bounded-write checker, and deployment assertions as one logical authorization change; regenerate policy artifacts afterward. Keep historical merge recording explicitly separate from live authorization.

**Tech Stack:** Kotlin, Quarkus/SmallRye Config, JUnit 5, AssertJ, Python 3/PyYAML, Rego/OPA, GitHub Actions YAML, GitOps/Kubernetes, Gradle.

## Global Constraints

- Make one atomic PR; do not split the ADR, writer, and policy into independently merged PRs.
- The only live writer and OPA base ref after this change is exactly `main`.
- Preserve the existing mechanical-repair, own-test-tree, no-merge, no-approval, no-review-request, and human-disposition bounds.
- Preserve runbook 0025, dated evidence, audit payload fixtures, PR #17543, issue #16130, and the archival annotated tag unchanged.
- Keep historical qualification support in `record-agent-merge.py`; it is evidence replay, not writer authorization.
- Use `bash .github/scripts/regen-derived.sh`; never hand-edit derived governance, OPA, compliance, or admin-ui artifacts.
- Do not commit `docs/adr/README.md`, `DIGEST.md`, `CURRENT.md`, or `index.json`.
- Never edit `version.txt`, `CHANGELOG.md`, or `quarkus.application.version`.
- Sign every commit with `git commit -s -S`; the final squash commit uses `fix(flaky-test-hunter): retire qualification write target`.
- Open the PR with `Refs #16130`, not `Closes`; obtain independent review and merge with non-admin `--auto --squash` only after required checks pass.
- Treat merge-complete and deployment-complete as separate claims.

---

### Task 1: Record the retirement decision

**Files:**
- Create: `docs/adr/0390-retire-flaky-test-hunter-qualification-write-target.md` (the allocator may emit a higher number if a parallel PR claims one first; use its emitted number consistently)
- Modify: `docs/adr/0031-ai-agent-governance-and-operations.md:457-487`

**Interfaces:**
- Produces: an accepted/shipped ADR whose filename, H1, and ADR-0031 amendment use the same allocator-provided number.
- Consumes: `docs/adr/new.sh`, `docs/adr/SCHEMA.md`, and the closed tags `ai-agents`, `authz`, `testing`.

- [ ] **Step 1: Allocate and scaffold the ADR**

Run:

```bash
bash docs/adr/new.sh --slug retire-flaky-test-hunter-qualification-write-target \
  "Retire flaky-test-hunter qualification write target"
```

Expected: one new ADR file. The dry run during planning returned `0390`; if the real run emits another number, rename every `0390` reference in this task to that emitted number. Do not hand-copy a neighboring ADR.

- [ ] **Step 2: Replace the scaffold with the approved decision**

Use this complete front matter and body, changing only the number if Step 1 allocated a different one:

```markdown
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
```

Append this exact section to ADR-0031, replacing `0390` if necessary:

```markdown

## Amendment 2026-11-29: qualification write target retired

ADR-0390 retires the seeded qualification target after its completed live proof and cleanup.
`WriterBaseRef`, the charter, OPA, and deployment configuration now permit only `main`.
The 2026-11-14 amendment above remains the historical decision for the completed run; it
is not current authorization. Historical merge replay and dated evidence are preserved and
do not grant the writer any branch, commit, or PR capability.
```

- [ ] **Step 3: Generate the registry, commit only ADR sources, and validate**

Run:

```bash
bash docs/adr/gen-index.sh
git add docs/adr/0031-ai-agent-governance-and-operations.md \
  docs/adr/0390-retire-flaky-test-hunter-qualification-write-target.md
git commit -s -S -m "docs(governance): retire hunter qualification target"
bash .github/scripts/check-adr-registry.sh
```

Expected: the registry check exits 0. It may report derived-index drift as a notice because
those four files are intentionally not committed. After the check, restore only generated
ADR indexes so later tasks start clean:

```bash
git restore -- docs/adr/README.md docs/adr/DIGEST.md docs/adr/CURRENT.md docs/adr/index.json
git status --short
```

Expected: no derived ADR files remain modified.

### Task 2: Make the live writer and source policies main-only

**Files:**
- Modify: `openbank-flaky-test-hunter/src/main/kotlin/com/openbank/flakytest/infrastructure/config/FlakyTestHunterConfig.kt:26-32,65-75`
- Modify: `openbank-flaky-test-hunter/src/main/kotlin/com/openbank/flakytest/infrastructure/adapter/GitHubProposalAdapter.kt:174-205`
- Test: `openbank-flaky-test-hunter/src/test/kotlin/com/openbank/flakytest/infrastructure/adapter/GitHubProposalAdapterTest.kt:230-239,350-380`
- Test: `openbank-flaky-test-hunter/src/test/kotlin/com/openbank/flakytest/infrastructure/policy/AgentCharterGrantVerifierTest.kt:21-35`
- Modify: `openbank-libs/governance/agents.yaml:1202-1207`
- Modify: `.github/scripts/check-agent-bounded-write-surface.py:88-97,324-384`
- Modify: `.github/scripts/test-agent-pilot-source.py:95-106`
- Modify: `openbank-infra/opa/policies/agents_test.rego:382-412,514-525`
- Modify: `openbank-infra/opa/build-bundle.sh:92-103`
- Modify: `openbank-infra/gitops/components/flaky-test-hunter/flaky-test-hunter.yaml:41-50,138-144`
- Modify: `openbank-flaky-test-hunter/src/main/resources/docs/README.md:48-66`

**Interfaces:**
- Consumes: the ADR's singleton live-ref decision.
- Produces: `WriterBaseRef` with only `MAIN("main")`; charter `base_refs: [main]`; matching OPA and bounded-write source assertions.
- Preserves: `FlakyTestHunterConfig.writerBaseRef(): WriterBaseRef` and every other config/accessor signature.

- [ ] **Step 1: Write the failing Kotlin and OPA tests**

Add this test to `GitHubProposalAdapterTest` beside the existing main-target test:

```kotlin
@Test
fun `writer target vocabulary contains main only`() {
    assertThat(WriterBaseRef.values()).containsExactly(WriterBaseRef.MAIN)
}
```

Replace the qualification grant test in `AgentCharterGrantVerifierTest` with:

```kotlin
@Test
fun `the packaged grant denies the retired qualification ref`() {
    assertThat(verifier.checkPrOpenGrant("qualification/flaky-test-hunter"))
        .isEqualTo(CharterGrant.Denied(PrPathGateVocabulary.REASON_CHARTER_DENIED))
}
```

In `agents_test.rego`, leave `tier_charters` unchanged for this red test so its existing
qualification grant falsifies the new assertion. Replace
`test_allow_flaky_test_hunter_pr_open_qualification_ref` with:

```rego
test_deny_flaky_test_hunter_pr_open_retired_qualification_ref if {
	not agents.allow with data.agents as tier_charters
		with input as {"agent": "flaky-test-hunter", "tool": "gh.pr.open", "resource": "github-pr", "tier": "write_proposal", "base_ref": "qualification/flaky-test-hunter"}
	agents.decision.reason == "pr base ref not granted by charter" with data.agents as tier_charters
		with input as {"agent": "flaky-test-hunter", "tool": "gh.pr.open", "resource": "github-pr", "tier": "write_proposal", "base_ref": "qualification/flaky-test-hunter"}
}
```

In `build-bundle.sh`, replace the qualification `true` assertion with:

```bash
assert "flaky-test-hunter may not open a PR into the retired qualification branch" \
	'{"agent":"flaky-test-hunter","tool":"gh.pr.open","resource":"github-pr","tier":"write_proposal","base_ref":"qualification/flaky-test-hunter"}' false
```

- [ ] **Step 2: Run the new tests and confirm the old behavior fails**

Run:

```bash
./gradlew :openbank-flaky-test-hunter:test \
  --tests '*AgentCharterGrantVerifierTest' \
  --tests '*GitHubProposalAdapterTest'
opa test openbank-infra/opa/policies -v
```

Expected: FAIL. Kotlin reports that `QUALIFICATION` remains in `WriterBaseRef.values()` and
that the packaged charter grants the retired ref. OPA reports that the retired ref is still
allowed by `tier_charters`.

- [ ] **Step 3: Add failing bounded-write fixtures**

In `check-agent-bounded-write-surface.py`, replace the base-ref self-test fixtures with this
complete block, leaving the existing adapter/missing-enum/hardcoded-path cases in place:

```python
    good_enum = 'enum class WriterBaseRef(val ref: String) {\n MAIN("main"),\n}\n'
    qualification_enum = good_enum.replace(
        ' MAIN("main"),\n',
        ' MAIN("main"),\n QUALIFICATION("qualification/flaky-test-hunter"),\n',
    )
    good_adapter = 'send("GET", "/git/ref/heads/${baseRef.ref}", null)\nsend("GET", "/contents/$path?ref=${baseRef.ref}", null)\n'
    ref_case("the singleton main ref, taken from config, is clean", good_enum, good_adapter, False)
    ref_case("the retired qualification enum value is FLAGGED", qualification_enum, good_adapter, True)
    ref_case(
        "an extra ref value is FLAGGED",
        good_enum.replace("}\n", ' RELEASE("release/x"),\n}\n'),
        good_adapter,
        True,
    )
    ref_case("a removed enum is FLAGGED", "", good_adapter, True)
    ref_case("an enum without main is FLAGGED", 'enum class WriterBaseRef(val ref: String) { Q("release/x") }', good_adapter, True)
    ref_case("a hard-coded heads ref is FLAGGED", good_enum, 'send("GET", "/git/ref/heads/main", null)\n', True)
    ref_case("a hard-coded contents ref is FLAGGED", good_enum, 'send("GET", "/contents/$path?ref=release", null)\n', True)
```

Use this complete manifest-case list:

```python
    for label, snap, writer, want in [
        ("main/main is clean", "main", "main", False),
        ("qualification on both sides is FLAGGED", "qualification/flaky-test-hunter", "qualification", True),
        ("snapshot main, writer qualification is FLAGGED", "main", "qualification", True),
        ("snapshot qualification, writer main is FLAGGED", "qualification/flaky-test-hunter", "main", True),
        ("an unknown writer value is FLAGGED", "main", "release", True),
    ]:
```

Use this complete charter-case list:

```python
    for label, refs, want in [
        ("main-only charter refs equal to the enum are clean", ["main"], False),
        ("the retired qualification charter ref is FLAGGED", ["main", "qualification/flaky-test-hunter"], True),
        ("a charter ref the enum lacks is FLAGGED", ["main", "release/x"], True),
        ("a charter missing an enum ref is FLAGGED", [], True),
        ("a charter with no base_refs is FLAGGED", None, True),
    ]:
```

Run:

```bash
python3 .github/scripts/check-agent-bounded-write-surface.py --self-test
```

Expected: FAIL because `ALLOWED_BASE_REFS` and manifest mapping still accept qualification.

- [ ] **Step 4: Implement the singleton writer and source-policy bound**

Replace the config KDoc and enum with:

```kotlin
    /**
     * The ONE branch the bounded writer reads from and targets. A closed enum, not a free
     * string — an unknown value fails at boot, so configuration cannot name an arbitrary ref.
     */
    @WithDefault("main")
    fun writerBaseRef(): WriterBaseRef
```

```kotlin
/**
 * The only ref the phase-3 writer may read or open a pull request against. Adding a value
 * widens the write surface and requires an ADR plus an edit to the bounded-write gate.
 */
enum class WriterBaseRef(val ref: String) {
    MAIN("main"),
}
```

In `GitHubProposalAdapter.openPr`, change the body expression to:

```kotlin
        """.trimIndent()
```

Delete the complete `qualificationNotice()` function. In `GitHubProposalAdapterTest`, delete
the obsolete qualification success test and simplify the config helper to:

```kotlin
    private fun configWithToken(
        baseUrl: String,
        token: Optional<String>,
    ): FlakyTestHunterConfig = mockk {
        every { githubApiUrl() } returns baseUrl
        every { githubRepo() } returns "test-owner/test-repo"
        every { githubToken() } returns token
        every { writerBaseRef() } returns WriterBaseRef.MAIN
    }
```

Strengthen the main-target assertions to:

```kotlin
        assertThat(lastBaseRefRead).isEqualTo("main")
        assertThat(lastContentsQuery).isEqualTo("ref=main")
        val pullRequest = objectMapper.readTree(lastPullRequestBody)
        assertThat(pullRequest.path("base").asText()).isEqualTo("main")
        assertThat(pullRequest.path("body").asText()).doesNotContain("Qualification run")
```

Change the charter source to:

```yaml
          # The only ref gh.pr.open may target. Must equal WriterBaseRef;
          # check-agent-bounded-write-surface.py holds the two together.
          base_refs: [main]
```

Change the OPA fixture charter to the same singleton set:

```rego
{"tier": "write_proposal", "resources": ["github-pr"], "base_refs": ["main"]},
```

Change the checker source comment and constant to:

```python
# ADR-0390: `main` is the only live ref the writer may read from or open a PR against.
# Reintroducing any other target requires an ADR and an atomic code/charter/gate change.
ALLOWED_BASE_REFS = {"main"}
```

If the allocator emitted a number other than `0390`, use that ADR number in the comment.

- [ ] **Step 5: Make deployment and user-facing documentation main-only**

Replace `test-agent-pilot-source.py`'s writer/snapshot mapping with:

```python
        writer_ref = {e['name']: e.get('value') for e in APP['env']}['FLAKY_TEST_HUNTER_WRITER_BASE_REF']
        self.assertEqual(writer_ref, 'main')
        self.assertEqual(INIT['env'][0]['value'], 'main')
```

Replace the init-container comment with:

```yaml
          # ADR-0390: production snapshot and writer permanently target main. Any other
          # target requires a new ADR and an atomic writer/charter/OPA/gate change.
```

Replace the writer-env comment with:

```yaml
            # The singleton WriterBaseRef maps this and SNAPSHOT_REF to main.
```

Replace the service README's target-ref section with:

```markdown
### Target ref

`openbank.flaky-test-hunter.writer-base-ref` (`FLAKY_TEST_HUNTER_WRITER_BASE_REF`, default
`main`) is a closed enum containing only `main`. It names the ref the writer reads, branches
from and opens its PR against; any unknown value stops the service at boot. The GitOps init
container clones the scan snapshot from `SNAPSHOT_REF=main`, which must equal the writer ref.

Both policy layers decide the ref as well. The OPA input carries `base_ref`, and
`agents.rego` allows `gh.pr.open` only for the charter's `write_proposal` / `github-pr`
grant, whose `base_refs` is `[main]`. `AgentCharterGrantVerifier` applies the same rule in
process and both layers deny the retired `qualification/flaky-test-hunter` ref. The audit
payload continues to record `pr_base_ref` for current and historical events.

The completed seeded qualification proof is historical evidence, not a deployable option.
`check-agent-bounded-write-surface.py` holds the singleton enum, charter grant and both
GitOps refs together. Any future non-main target needs a new ADR and an atomic code/policy
change.
```

Use the allocator-provided ADR number in GitOps if it differs from `0390`.

- [ ] **Step 6: Run source-level tests and checks**

Run:

```bash
./gradlew :openbank-flaky-test-hunter:test \
  --tests '*AgentCharterGrantVerifierTest' \
  --tests '*GitHubProposalAdapterTest'
python3 .github/scripts/check-agent-bounded-write-surface.py --self-test
python3 .github/scripts/check-agent-bounded-write-surface.py
python3 .github/scripts/test-agent-pilot-source.py
opa test openbank-infra/opa/policies -v
```

Expected: all commands exit 0. Do not run `build-bundle.sh` as the final OPA proof until
Task 3 regenerates the real `agents-opa-data.yaml`.

- [ ] **Step 7: Commit the atomic source change**

```bash
git add openbank-flaky-test-hunter openbank-libs/governance/agents.yaml \
  .github/scripts/check-agent-bounded-write-surface.py \
  .github/scripts/test-agent-pilot-source.py \
  openbank-infra/opa/policies/agents_test.rego \
  openbank-infra/opa/build-bundle.sh \
  openbank-infra/gitops/components/flaky-test-hunter/flaky-test-hunter.yaml
git commit -s -S -m "fix(flaky-test-hunter): restrict proposal writer to main"
```

### Task 3: Regenerate and prove the real OPA bundles

**Files:**
- Modify generated: `openbank-libs/governance/agents-opa-data.yaml`
- Modify generated: `openbank-infra/gitops/components/**/*-opa-bundle.yaml`
- Modify generated only if changed: `docs/compliance/eu-ai-act.md`
- Modify generated only if changed: `openbank-admin-ui/ai-governance-snapshot.json`

**Interfaces:**
- Consumes: `agents.yaml` `base_refs: [main]` from Task 2.
- Produces: real bundle data and checksums that deny qualification and allow main.

- [ ] **Step 1: Regenerate every derived consumer**

Run:

```bash
bash .github/scripts/regen-derived.sh
git status --short
```

Expected: `agents-opa-data.yaml` drops the qualification list item and every affected OPA
bundle/checksum is regenerated. No derived file is hand-edited. If the script also touches
EU AI Act or admin-ui output, inspect and include only changes attributable to the charter
source.

- [ ] **Step 2: Run real-data OPA allow/deny controls and bundle gates**

Run:

```bash
bash openbank-infra/opa/build-bundle.sh
opa test openbank-infra/opa/policies -v
python3 .github/scripts/check-opa-sidecar-bundle-shape.py
python3 .github/scripts/check-opa-bundle-parses.py
python3 .github/scripts/check-opa-bundle-apply-size.py
```

Expected: all exit 0; the real-data assertions print `allow=true` for main and
`allow=false` for qualification. A green command with neither assertion printed is a failed
verification, not a pass.

- [ ] **Step 3: Commit generated policy artifacts**

```bash
git add -u -- openbank-libs/governance/agents-opa-data.yaml \
  openbank-infra/gitops/components docs/compliance/eu-ai-act.md \
  openbank-admin-ui/ai-governance-snapshot.json
git commit -s -S -m "chore(gitops): regenerate main-only agent policy bundles"
```

### Task 4: Separate historical merge evidence from live events and close the roadmap item

**Files:**
- Modify: `.github/workflows/record-agent-merge.yml:40-45`
- Modify: `.github/scripts/record-agent-merge.py:40-49`
- Test: `.github/scripts/test-record-agent-merge.py:208-226,609-625,682-714`
- Modify: `openbank-libs/governance/ai-rollout.yaml:212-226`
- Modify generated: `openbank-admin-ui/ai-governance-snapshot.json`

**Interfaces:**
- Consumes: completed PR #17543 and the dated 2026-11-29 evidence.
- Produces: `pull_request.branches: [main]`; unchanged bounded historical replay; completed
  proof moved from `auditTrail.planned` to `auditTrail.live`.

- [ ] **Step 1: Write the failing workflow-wiring assertion**

Replace the workflow branch assertion in `WorkflowWiringTest` with:

```python
        self.assertEqual(events['pull_request']['branches'], ['main'])
```

Keep `test_direct_event_accepts_main_and_hunter_qualification` and
`test_only_main_and_hunter_qualification_are_canonical_backfill_targets` unchanged: they
are the must-remain historical replay controls.

Run:

```bash
python3 .github/scripts/test-record-agent-merge.py
```

Expected: FAIL only because the workflow still lists the retired live branch.

- [ ] **Step 2: Implement main-only events with historical replay**

Change the workflow trigger to:

```yaml
on:
  pull_request:
    types: [closed]
    # Live agent PRs target main only. Historical qualification replay remains available
    # through the owner-only workflow_dispatch recorder path.
    branches: [main]
```

Replace the recorder's constant comment and declaration with:

```python
# Historical observation/backfill only: PR #17543's qualification merge remains verifiable.
# This list is not a writer grant; live hunter PRs and the event workflow target main only.
ALLOWED_BASE_REFS = ("main", "qualification/flaky-test-hunter")
```

Move the completed roadmap line into `auditTrail.live` using this exact text:

```yaml
    - First live policy-allowed mechanical repair PR #17543 from the deployed bounded writer, against the seeded qualification/flaky-test-hunter branch; human merge and audit evidence recorded 2026-11-29
```

Delete that one item from `auditTrail.planned`; leave every other live/planned item in its
existing order.

- [ ] **Step 3: Regenerate the governance snapshot and test both evidence directions**

Run:

```bash
bash .github/scripts/regen-derived.sh
python3 .github/scripts/test-record-agent-merge.py
```

Expected: the recorder suite exits 0 and runs its historical qualification direct-event and
backfill tests while the workflow assertion accepts only `main`. The generated snapshot
contains the PR #17543 entry under `live`, not `planned`.

- [ ] **Step 4: Commit evidence wiring and roadmap state**

```bash
git add .github/workflows/record-agent-merge.yml \
  .github/scripts/record-agent-merge.py \
  .github/scripts/test-record-agent-merge.py \
  openbank-libs/governance/ai-rollout.yaml \
  openbank-admin-ui/ai-governance-snapshot.json
git add -u -- openbank-libs/governance/agents-opa-data.yaml \
  openbank-infra/gitops/components docs/compliance/eu-ai-act.md
git commit -s -S -m "chore(governance): close hunter qualification evidence"
```

### Task 5: Run the complete verification and audit remaining occurrences

**Files:**
- Verify every file changed in Tasks 1–4; no unrelated source files are in scope.

**Interfaces:**
- Consumes: the complete committed branch.
- Produces: reproducible green checks, a classified remaining-occurrence list, and a clean
  three-dot diff ready for independent review.

- [ ] **Step 1: Verify commits, signatures, and diff hygiene**

Run:

```bash
git fetch origin main
git log --format='%h %G? %s' origin/main..HEAD
git diff --check origin/main...HEAD
git diff --stat origin/main...HEAD
git status --short
```

Expected: every branch commit shows `G`; diff-check exits 0; only approved files appear.
Do not continue with unsigned commits or unrelated changes.

- [ ] **Step 2: Run the clean service build, lint, and CDI wiring**

Run:

```bash
./gradlew :openbank-flaky-test-hunter:build \
  :openbank-flaky-test-hunter:quarkusBuild \
  :openbank-flaky-test-hunter:ktlintCheck \
  :openbank-flaky-test-hunter:detekt --rerun-tasks
```

Expected: `BUILD SUCCESSFUL` with all four requested tasks actually listed. Inspect every
JUnit XML and fail this step on errors, failures, or unexpected skips:

```bash
python3 - <<'PY'
import glob
import xml.etree.ElementTree as ET
files = glob.glob('openbank-flaky-test-hunter/build/test-results/**/*.xml', recursive=True)
assert files, 'no JUnit XML: verification measured nothing'
tests = failures = errors = skipped = 0
for path in files:
    root = ET.parse(path).getroot()
    tests += int(root.attrib.get('tests', 0))
    failures += int(root.attrib.get('failures', 0))
    errors += int(root.attrib.get('errors', 0))
    skipped += int(root.attrib.get('skipped', 0))
print(f'files={len(files)} tests={tests} failures={failures} errors={errors} skipped={skipped}')
assert tests > 0 and failures == 0 and errors == 0 and skipped == 0
PY
```

- [ ] **Step 3: Re-run every focused control against the committed tree**

Run:

```bash
python3 .github/scripts/check-agent-bounded-write-surface.py
python3 .github/scripts/check-agent-bounded-write-surface.py --self-test
python3 .github/scripts/test-agent-pilot-source.py
python3 .github/scripts/test-record-agent-merge.py
bash openbank-infra/opa/build-bundle.sh
opa test openbank-infra/opa/policies -v
python3 .github/scripts/check-opa-sidecar-bundle-shape.py
python3 .github/scripts/check-opa-bundle-parses.py
python3 .github/scripts/check-opa-bundle-apply-size.py
bash .github/scripts/check-duplicate-yaml-keys.sh
bash .github/scripts/check-adr-registry.sh
```

Expected: all enforced checks exit 0. If duplicate-YAML runs in advisory mode, inspect its
output as well as its exit code; any reported duplicate is a failure. The ADR checker may
restore generated indexes on failure; fix the source and rerun rather than committing stale
indexes.

- [ ] **Step 4: Classify every remaining qualification occurrence**

Use Grep with pattern `QUALIFICATION|qualification/flaky-test-hunter|WriterBaseRef` over the
worktree. Confirm each match belongs to exactly one of these classes:

- new/current ADR or ADR-0031 history;
- immutable runbook/evidence or historical merge replay;
- a negative test proving denial;
- unrelated referral/capability qualification vocabulary.

No match may be a live writer enum value, positive charter grant, positive OPA bundle item,
live workflow branch trigger, or deployment comment offering qualification as an option.
If a generated bundle still contains the literal inside a negative shell assertion, verify
it is not under `base_refs` or `agents-opa-data.yaml` before accepting it.

- [ ] **Step 5: Regenerate once more and prove a clean tree**

Run:

```bash
bash .github/scripts/regen-derived.sh
git status --short
```

Expected: no derived source drift. Restore only generated ADR indexes if the ADR checker
left them modified. Any other modified file must be inspected, tested, and committed before
review; do not hide it with `git restore`.

### Task 6: Open, independently review, merge, and verify

**Files:**
- Create outside the commit: `.agent-work/flaky-qualification-retirement-pr-body.md`

**Interfaces:**
- Consumes: a clean, verified branch from Task 5.
- Produces: one reviewed squash-merged PR and read-only verification of `origin/main`;
  deployment claims remain conditional on observed rollout.

- [ ] **Step 1: Push and open the PR with a complete body**

Write `.agent-work/flaky-qualification-retirement-pr-body.md` with:

```markdown
Refs #16130

## Summary
- retire the seeded qualification ref from the hunter writer and make `main` the singleton closed target
- align the charter, in-process verifier, OPA assertions, live merge trigger, and bounded-write gate
- regenerate all derived policy/governance artifacts and record PR #17543 as completed evidence

## Historical evidence
The archival tag, runbook 0025, dated evidence, audit payload fixtures, and bounded historical merge replay remain intact. Recorder replay is not live writer authorization.

## Test plan
- flaky-test-hunter build, tests, ktlint, detekt, and quarkusBuild with `--rerun-tasks`
- bounded-write live/self-tests, pilot-source tests, and merge-recorder tests
- real OPA bundle must-allow main / must-deny qualification controls and bundle gates
- ADR registry, duplicate-YAML, derived drift, and final three-dot diff checks

## Rollout
Production already targets `main`. Shared OPA checksum changes roll through the ordinary deployment process; merge does not itself prove rollout completion.
```

Run:

```bash
git push -u origin fix/flaky-hunter-retire-qualification
gh pr create -R JiRaska/open-bank-oss \
  --base main --head fix/flaky-hunter-retire-qualification \
  --title "fix(flaky-test-hunter): retire qualification write target" \
  --body-file .agent-work/flaky-qualification-retirement-pr-body.md
```

Expected: one PR URL. Re-read its published body with `gh pr view` and confirm it contains
`Refs #16130` and every section above.

- [ ] **Step 2: Obtain independent review and critically resolve findings**

Resume the previously authorized reviewer `agent-9` with the PR number, approved spec path,
and instruction to review only the three-dot diff for correctness, authorization regressions,
historical-evidence loss, generated drift, and missing tests. Do not use an implementation
subagent.

For every finding, verify it against the current branch before changing code. Apply valid
fixes with signed commits, rerun Task 5, and request a follow-up review. Do not merge while
a valid finding is unresolved.

- [ ] **Step 3: Wait for required checks and merge without override**

Run:

```bash
PR="$(gh pr list -R JiRaska/open-bank-oss --head fix/flaky-hunter-retire-qualification --state open --json number --jq '.[0].number')"
gh pr checks "$PR" -R JiRaska/open-bank-oss --watch
gh pr merge "$PR" -R JiRaska/open-bank-oss --auto --squash
```

Expected: required checks succeed and the PR merges through the ordinary merge train. Never
use `--admin`, cancel shared runs, or expedite ahead of other work. If review changes are
needed after auto-merge is armed, disable auto-merge before pushing them.

- [ ] **Step 4: Verify merged source and distinguish rollout**

Run:

```bash
git fetch origin main
gh pr view "$PR" -R JiRaska/open-bank-oss --json state,mergeCommit,url
git show origin/main:openbank-flaky-test-hunter/src/main/kotlin/com/openbank/flakytest/infrastructure/config/FlakyTestHunterConfig.kt
git show origin/main:openbank-libs/governance/agents.yaml
```

Expected: PR state `MERGED`; `WriterBaseRef` has only `MAIN("main")` and the hunter charter
has only `base_refs: [main]`. Confirm generated OPA data and bundles on `origin/main` also
lack a positive qualification grant.

Read production state separately:

```bash
kubectl --context openbank-sandbox -n flaky-test-hunter get deployment flaky-test-hunter \
  -o jsonpath='{.spec.template.spec.containers[?(@.name=="flaky-test-hunter")].image}{"\n"}{.spec.template.spec.initContainers[?(@.name=="bounded-test-sources")].env}{"\n"}{.spec.template.spec.containers[?(@.name=="flaky-test-hunter")].env}{"\n"}'
```

Only report deployment-complete when the running writer image contains the merged change,
the regenerated OPA bundle is live, and real OPA evaluation returns main allow plus
qualification deny. If rollout is still pending, report the merged code as complete and the
deployment as pending with the observed image/revision; never infer rollout from the merge.
