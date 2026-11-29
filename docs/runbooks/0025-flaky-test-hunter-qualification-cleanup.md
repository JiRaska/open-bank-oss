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
6. Delete the ruleset and branch in immediate succession. On any ambiguous or failed delete,
   read back both objects. Recreate the ruleset only when the branch remains and its original
   ruleset is absent; verify the restored policy and new ID, then stop.
7. Never use an administrative merge or ruleset bypass. The explicit owner-only ruleset removal
   is the controlled operation; a bypass would hide that boundary.
8. A failed precondition or command stops the run. A network error is not evidence of absence.

## Owner-only execution

Run from a checkout containing this merged runbook. Review and run the following **as one
continuous Bash script in one shell**; splitting it would discard its variables, traps, and
fail-closed settings. It names the canonical Git remote, production kubectl context, and exact
expected objects rather than accepting arbitrary input.

```bash
set -euo pipefail
REPO='JiRaska/open-bank-oss'
QUAL_BRANCH='qualification/flaky-test-hunter'
QUAL_HEAD='91e987ddd2453d7a918900c7a6a5cb0d44919af6'
ARCHIVE_TAG='qualification/flaky-test-hunter-final-2026-11-29'
RULESET_ID='27308825'
CANONICAL_ORIGIN='https://github.com/JiRaska/open-bank-oss.git'
KUBE_CONTEXT='openbank-sandbox'
SNAPSHOT='docs/runbooks/evidence/ai-phase3/2026-11-29-qualification-cleanup-snapshot.json'
RULESETS="repos/$REPO/rulesets"
RULESET_PAGES="$RULESETS?includes_parents=false&per_page=100"

# The Git archive and gh deletes must target the same canonical repository.
test "$(git remote get-url origin)" = "$CANONICAL_ORIGIN"
test "$(kubectl config current-context)" = "$KUBE_CONTEXT"

MERGED_SNAPSHOT="$(mktemp)"
LIVE_RULESET="$(mktemp)"
RECOVERY_PAYLOAD="$(mktemp)"
trap 'rm -f "$MERGED_SNAPSHOT" "$LIVE_RULESET" "$RECOVERY_PAYLOAD"' EXIT

production_refs_are_main() {
  test "$(kubectl --context "$KUBE_CONTEXT" -n flaky-test-hunter get deploy flaky-test-hunter -o jsonpath='{.spec.template.spec.initContainers[?(@.name=="bounded-test-sources")].env[?(@.name=="SNAPSHOT_REF")].value}')" = 'main'
  test "$(kubectl --context "$KUBE_CONTEXT" -n flaky-test-hunter get deploy flaky-test-hunter -o jsonpath='{.spec.template.spec.containers[?(@.name=="flaky-test-hunter")].env[?(@.name=="FLAKY_TEST_HUNTER_WRITER_BASE_REF")].value}')" = 'main'
}

ruleset_matches_payload() {
  jq -e --slurpfile expected "$RECOVERY_PAYLOAD" '
    {name, target, enforcement, conditions, rules, bypass_actors} ==
    ($expected[0] | {name, target, enforcement, conditions, rules, bypass_actors})
  ' "$1" >/dev/null
}

branch_count() {
  gh api "repos/$REPO/git/matching-refs/heads/$QUAL_BRANCH" |
    jq --arg ref "refs/heads/$QUAL_BRANCH" '[.[] | select(.ref == $ref)] | length'
}

original_ruleset_count() {
  gh api --paginate --slurp "$RULESET_PAGES" |
    jq --argjson id "$RULESET_ID" '[.[][] | select(.id == $id)] | length'
}

recovery_ruleset_ids() {
  gh api --paginate --slurp "$RULESET_PAGES" |
    jq -c --arg name 'qualification-flaky-test-hunter' \
      '[.[][] | select(.name == $name and .target == "branch")] | map(.id) | unique'
}

reconcile_delete_error() {
  local operation="$1" branches rulesets ids recovered_id
  printf 'Reconciling ambiguous failure during %s.\n' "$operation" >&2

  if ! branches="$(branch_count)"; then
    printf 'Cannot read the branch; verify protection and restore the ruleset manually now.\n' >&2
    exit 1
  fi
  if ! rulesets="$(original_ruleset_count)"; then
    printf 'Cannot read rulesets; verify protection and restore the ruleset manually now.\n' >&2
    exit 1
  fi

  # A lost response can follow a successful delete. Never recreate a ruleset for an absent branch.
  if test "$branches" = '0' && test "$rulesets" = '0'; then
    printf 'Readback confirms that both deletes completed; continuing to final verification.\n' >&2
    return 0
  fi
  if test "$branches" = '0'; then
    printf 'Branch is absent but the original ruleset remains; stop and requalify the orphan ruleset.\n' >&2
    exit 1
  fi
  if test "$branches" != '1'; then
    printf 'Unexpected branch readback; stop and investigate without further writes.\n' >&2
    exit 1
  fi
  if test "$rulesets" != '0'; then
    printf 'Branch and original ruleset both remain; stop without another delete.\n' >&2
    exit 1
  fi

  # The branch remains and its ruleset is absent: restore the already prepared approved payload.
  gh api -X POST "$RULESETS" --input "$RECOVERY_PAYLOAD" --silent ||
    printf 'Recovery POST returned an error; reading back before deciding.\n' >&2

  if ! ids="$(recovery_ruleset_ids)"; then
    printf 'Recovery is unconfirmed; restore and verify the ruleset manually now.\n' >&2
    exit 1
  fi
  if test "$(jq 'length' <<<"$ids")" != '1'; then
    printf 'Expected one restored ruleset, got %s; verify protection manually now.\n' "$ids" >&2
    exit 1
  fi
  recovered_id="$(jq -r '.[0]' <<<"$ids")"
  if ! gh api "$RULESETS/$recovered_id" > "$LIVE_RULESET" ||
     ! ruleset_matches_payload "$LIVE_RULESET"; then
    printf 'Restored ruleset %s does not verify; restore the approved policy manually now.\n' "$recovered_id" >&2
    exit 1
  fi

  printf 'Restored and verified ruleset %s; stop and refresh this plan before retrying.\n' "$recovered_id" >&2
  exit 1
}

# Re-read the approved evidence, not a mutable working-tree copy.
git fetch origin main
git cat-file -e "origin/main:docs/runbooks/0025-flaky-test-hunter-qualification-cleanup.md"
git show "origin/main:$SNAPSHOT" > "$MERGED_SNAPSHOT"
jq -e --arg head "$QUAL_HEAD" --arg tag "$ARCHIVE_TAG" '
  .execution_status == "proposed_not_executed" and
  .live_cleanup_performed == false and
  .branch.head == $head and
  .archive.required_peeled_commit == $head and
  .archive.annotated_tag == $tag
' "$MERGED_SNAPSHOT" >/dev/null
jq -e '.ruleset_recovery_payload' "$MERGED_SNAPSHOT" > "$RECOVERY_PAYLOAD"

# Every precondition must hold before the archive or critical window.
test "$(gh issue view 16130 -R "$REPO" --json state --jq '.state')" = 'CLOSED'
test "$(gh api "repos/$REPO/actions/runs/46234760045" --jq '.conclusion')" = 'success'
test "$(gh pr view 17543 -R "$REPO" --json state --jq '.state')" = 'MERGED'
test "$(gh pr view 17543 -R "$REPO" --json mergeCommit --jq '.mergeCommit.oid')" = "$QUAL_HEAD"
test "$(gh api "repos/$REPO/branches/qualification%2Fflaky-test-hunter" --jq '.commit.sha')" = "$QUAL_HEAD"
test "$(gh pr list -R "$REPO" --state open --base "$QUAL_BRANCH" --json number --jq 'length')" = '0'
gh api "$RULESETS/$RULESET_ID" > "$LIVE_RULESET"
ruleset_matches_payload "$LIVE_RULESET"
production_refs_are_main

# Archive first. A refs/tags/<tag>^{} lookup resolves the peeled commit, not the tag object.
if test -z "$(git ls-remote origin "refs/tags/$ARCHIVE_TAG")"; then
  git tag -a "$ARCHIVE_TAG" "$QUAL_HEAD" \
    -m 'Archive completed ADR-0031 D9 qualification (#16130)'
  git push origin "refs/tags/$ARCHIVE_TAG"
fi
test "$(git ls-remote origin "refs/tags/$ARCHIVE_TAG^{}" | cut -f1)" = "$QUAL_HEAD"

# Prepare and validate every recovery input before entering the critical window.
test -s "$RECOVERY_PAYLOAD"
ruleset_matches_payload "$LIVE_RULESET"
if ! gh api -X DELETE "$RULESETS/$RULESET_ID"; then
  reconcile_delete_error 'ruleset deletion'
else
  if ! gh api -X DELETE "repos/$REPO/git/refs/heads/$QUAL_BRANCH"; then
    reconcile_delete_error 'branch deletion'
  fi
fi

# Read back exact absence across every ruleset page, archive integrity, and production refs.
test "$(branch_count)" = '0'
test "$(original_ruleset_count)" = '0'
test "$(git ls-remote origin "refs/tags/$ARCHIVE_TAG^{}" | cut -f1)" = "$QUAL_HEAD"
test "$(gh pr view 17543 -R "$REPO" --json state --jq '.state')" = 'MERGED'
production_refs_are_main
printf 'Qualification cleanup and all readbacks completed.\n'
```

If a tag already exists but does not peel to `QUAL_HEAD`, stop. Do not overwrite or force-update
it. If tag creation or push fails, neither live cleanup object has been changed.

A delete error is not automatically a failed delete: its response can be lost after the server
applied it. The handler therefore reads back both objects. It continues only when both are
provably absent; it stops without another write when the original protection remains; and it
restores protection only when the branch remains but its ruleset is absent. Recovery POST is
also read back because its response can be ambiguous. If state reading or recovery verification
itself fails, treat the branch as potentially unprotected and immediately restore the merged
snapshot's `ruleset_recovery_payload` through the GitHub UI or API before investigating.

After a verified recovery, do not retry deletion in the same run. Record the restored ruleset's
new ID and refresh this plan before another attempt.

Finally, add a dated after-action JSON record through a separate docs PR. Record the archive
tag and peeled commit, both absence readbacks, the production context and ref readback, the
executing actor, any ambiguous-response reconciliation, and timestamps. Do not rewrite the
pre-cleanup snapshot into an after-action record.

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
