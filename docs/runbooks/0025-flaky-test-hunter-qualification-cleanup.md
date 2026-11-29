<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->

# Runbook 0025 — Flaky Test Hunter qualification branch cleanup

**Status:** proposal only. No archive tag, ruleset deletion, or branch deletion has been
executed. Execution is owner-only and requires explicit approval after this runbook and its
snapshot are merged to `main`.

**Issue:** #16130. **Decision boundary:** ADR-0031, amendment 2026-11-14.

## Purpose and scope

Remove the two ephemeral GitHub artifacts left by the completed ADR-0031 D9 qualification:

- branch `qualification/flaky-test-hunter`;
- repository ruleset `27308825` (`qualification-flaky-test-hunter`), which targets only that
  branch and currently prevents its deletion.

Preserve the qualification commit as an annotated tag before removing either artifact. The
merged PR, issue, audit record, recorder readback, and dated repository evidence remain the
primary evidence; the tag is an additional, directly resolvable Git ref, not a replacement for
those records.

This phase does **not** retire the qualification capability. `WriterBaseRef` remains the closed
`main` / `qualification` enum, and the charter and OPA `base_refs` remain unchanged. Removing
that capability would require a separate ADR PR covering the writer, adapter notices and tests,
charters, derived OPA data and bundles, bounded-write checker fixtures, merge recorder, and
source-pilot tests. The completed live-repair entry still listed as planned in
`openbank-libs/governance/ai-rollout.yaml` is likewise a separate reconciliation task.

## Evidence already established

| Evidence | Established result |
|---|---|
| Qualification issue | #16130 closed at `2026-11-29T07:31:15Z` |
| Qualification PR | #17543 merged as `91e987ddd2453d7a918900c7a6a5cb0d44919af6` |
| Independent merge readback | GitHub Actions run `46234760045`, conclusion `success` |
| Production return | PR #17546 merged as `84a9eb8fc86f31ce8503bfca777bf8447d6ab987` |
| Deployed refs | `SNAPSHOT_REF=main` and `FLAKY_TEST_HUNTER_WRITER_BASE_REF=main` |
| Runtime identity | ArgoCD `Healthy/Synced`; Deployment generation 108 observed; both containers Ready |
| Dated record | `docs/runbooks/evidence/ai-phase3/2026-11-29.md` |

The read-only pre-cleanup snapshot is
`docs/runbooks/evidence/ai-phase3/2026-11-29-qualification-cleanup-snapshot.json`.
It records branch head `91e987ddd2453d7a918900c7a6a5cb0d44919af6`, zero open PRs targeting
the branch, and the active single-ref ruleset. Its `ruleset_recovery_payload` is both the
sanitized policy export and the exact payload for fail-closed recovery. Raw signatures,
personal email addresses, and credential data are deliberately excluded.

## Safety invariants

1. This runbook and the snapshot must be on `origin/main` before any write.
2. The branch head must still be exactly the merged qualification commit. Any other head means
   new or unexpected work; stop and requalify rather than archiving by assumption.
3. There must be no open PR whose base is the qualification branch. Deleting a base branch can
   irreversibly close its open PR stack.
4. Production must read `main` for both source snapshot and writer before and after cleanup.
5. The archive tag must peel to the exact qualification commit before the ruleset is touched.
6. Delete the ruleset and branch in immediate succession. If branch deletion fails, recreate the
   ruleset from the archived payload before doing anything else, then stop and record its new ID.
7. Never use an administrative merge or ruleset bypass. The explicit owner-only ruleset removal
   is the controlled operation; a bypass would hide that boundary.
8. A failed precondition or command stops the run. A network error is not evidence of absence.

## Owner-only execution

Run from a checkout containing this merged runbook. The following blocks intentionally name the
repository and exact expected objects rather than accepting arbitrary branch or ruleset input.

### 1. Re-read every precondition

```bash
set -euo pipefail
REPO='JiRaska/open-bank-oss'
QUAL_BRANCH='qualification/flaky-test-hunter'
QUAL_HEAD='91e987ddd2453d7a918900c7a6a5cb0d44919af6'
ARCHIVE_TAG='qualification/flaky-test-hunter-final-2026-11-29'
RULESET_ID='27308825'
SNAPSHOT='docs/runbooks/evidence/ai-phase3/2026-11-29-qualification-cleanup-snapshot.json'

git fetch origin main
git cat-file -e "origin/main:docs/runbooks/0025-flaky-test-hunter-qualification-cleanup.md"
git cat-file -e "origin/main:${SNAPSHOT}"

test "$(gh issue view 16130 -R "$REPO" --json state --jq '.state')" = 'CLOSED'
test "$(gh api "repos/$REPO/actions/runs/46234760045" --jq '.conclusion')" = 'success'
test "$(gh pr view 17543 -R "$REPO" --json state --jq '.state')" = 'MERGED'
test "$(gh pr view 17543 -R "$REPO" --json mergeCommit --jq '.mergeCommit.oid')" = "$QUAL_HEAD"
test "$(gh api "repos/$REPO/branches/qualification%2Fflaky-test-hunter" --jq '.commit.sha')" = "$QUAL_HEAD"
test "$(gh pr list -R "$REPO" --state open --base "$QUAL_BRANCH" --json number --jq 'length')" = '0'
test "$(gh api "repos/$REPO/rulesets/$RULESET_ID" --jq '.name')" = 'qualification-flaky-test-hunter'
test "$(gh api "repos/$REPO/rulesets/$RULESET_ID" --jq '.enforcement')" = 'active'
test "$(gh api "repos/$REPO/rulesets/$RULESET_ID" --jq '.conditions.ref_name.include | join(",")')" = "refs/heads/$QUAL_BRANCH"

test "$(kubectl -n flaky-test-hunter get deploy flaky-test-hunter -o jsonpath='{.spec.template.spec.initContainers[?(@.name=="bounded-test-sources")].env[?(@.name=="SNAPSHOT_REF")].value}')" = 'main'
test "$(kubectl -n flaky-test-hunter get deploy flaky-test-hunter -o jsonpath='{.spec.template.spec.containers[?(@.name=="flaky-test-hunter")].env[?(@.name=="FLAKY_TEST_HUNTER_WRITER_BASE_REF")].value}')" = 'main'
```

### 2. Archive and independently resolve the tag

An annotated remote tag has a peeled `^{} ` ref (without the space below) that identifies the
commit. Checking only `.object.sha` on the tag ref would read the tag object, not the commit.

```bash
if test -z "$(git ls-remote origin "refs/tags/$ARCHIVE_TAG")"; then
  git tag -a "$ARCHIVE_TAG" "$QUAL_HEAD" \
    -m 'Archive completed ADR-0031 D9 qualification (#16130)'
  git push origin "refs/tags/$ARCHIVE_TAG"
fi

test "$(git ls-remote origin "refs/tags/$ARCHIVE_TAG^{}" | cut -f1)" = "$QUAL_HEAD"
```

If a tag already exists but does not peel to `QUAL_HEAD`, stop. Do not overwrite or force-update
it. If tag creation or push fails, neither live cleanup object has been changed.

### 3. Remove the ruleset and branch, with fail-closed recovery

```bash
gh api -X DELETE "repos/$REPO/rulesets/$RULESET_ID"

if ! gh api -X DELETE "repos/$REPO/git/refs/heads/$QUAL_BRANCH"; then
  RECOVERY_PAYLOAD="$(mktemp)"
  jq '.ruleset_recovery_payload' "$SNAPSHOT" > "$RECOVERY_PAYLOAD"
  gh api -X POST "repos/$REPO/rulesets" --input "$RECOVERY_PAYLOAD"
  rm -f "$RECOVERY_PAYLOAD"
  exit 1
fi
```

If recovery runs, do not retry deletion in the same run. Verify that the restored ruleset is
active and targets only `refs/heads/qualification/flaky-test-hunter`, record its newly assigned
ID, and refresh this plan before another attempt.

### 4. Read back absence, archive integrity, and production refs

```bash
test "$(gh api "repos/$REPO/git/matching-refs/heads/$QUAL_BRANCH" --jq 'length')" = '0'
test "$(gh api "repos/$REPO/rulesets?includes_parents=false&per_page=100" --jq "[.[] | select(.id == $RULESET_ID)] | length")" = '0'
test "$(git ls-remote origin "refs/tags/$ARCHIVE_TAG^{}" | cut -f1)" = "$QUAL_HEAD"
test "$(gh pr view 17543 -R "$REPO" --json state --jq '.state')" = 'MERGED'

test "$(kubectl -n flaky-test-hunter get deploy flaky-test-hunter -o jsonpath='{.spec.template.spec.initContainers[?(@.name=="bounded-test-sources")].env[?(@.name=="SNAPSHOT_REF")].value}')" = 'main'
test "$(kubectl -n flaky-test-hunter get deploy flaky-test-hunter -o jsonpath='{.spec.template.spec.containers[?(@.name=="flaky-test-hunter")].env[?(@.name=="FLAKY_TEST_HUNTER_WRITER_BASE_REF")].value}')" = 'main'
```

Finally, add a dated after-action JSON record through a separate docs PR. Record the archive
tag and peeled commit, both absence readbacks, the production ref readback, the executing actor,
and timestamps. Do not rewrite the pre-cleanup snapshot into an after-action record.

## Rollback and retention

- Before ruleset deletion: no live cleanup write has occurred; leave the branch and ruleset in
  place and investigate the failed archive or precondition.
- After ruleset deletion but failed branch deletion: restore the archived ruleset immediately as
  specified above. Do not leave the qualification branch unprotected while investigating.
- After successful deletion: restore only by explicitly recreating the branch from the archive
  tag and recreating the ruleset from the archived payload. That is a new controlled operation,
  not an automatic retry.
- Retain the archive tag, merged PR #17543, issue #16130, and dated evidence. This cleanup grants
  no additional writer, review, merge, approval, or money-path capability.
