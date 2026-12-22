# Multi-agent / parallel work: full write-ups

The root `CLAUDE.md` carries the short rule for each entry; this file carries the evidence, verbatim.
References such as "the next bullet" mean the root `CLAUDE.md`.

## MA-01

- **A review fix pushed to a PR branch AFTER auto-merge fires is silently lost — the squash already
  happened.** `gh pr merge --auto` squash-merges the moment checks go green, which can be before a
  requested review fix lands; a push after that point updates a branch whose PR is already closed,
  and nothing errors on the push. Check `gh pr view --json state` before pushing a fix, and if the
  PR already merged, cherry-pick the lost commit into a new PR instead of assuming the push landed
  (#10927, recovered as #10990).

## MA-05

- **A PR-queue drain has a CEILING, and "queue empty" is the wrong success measure.** Measured
  2026-08-01: 21 PRs merged in one session and the queue still went 2 -> 8, because parallel
  agents open roughly one PR every two minutes. What survives a drain is structural, not
  incidental — money-path scopes, `governance(...)`/`security(...)` types, auth changes and whole
  new services all need a human by rule, and the rest is usually someone else's live worktree.
  Stop when nothing SAFELY mergeable remains and say what is left and why; a drain that keeps
  going until the list is empty is one that started merging things it should not have.

## MA-07

- **Parallel agents land on the SAME artifact routinely — "what else touched this file today" is
  as load-bearing a question as "are the checks green".** Three instances on 2026-08-01 alone:
  `check-probe-port-listener.py` vs `check-probe-port-has-listener.py` (#2984/#3009),
  `security.yml` (#3103/#3079), `api-fuzz-authenticated.yml` (#3024/#3079). None was visible to
  CI — #3009 was fully green — and each was found only by comparing CONTENT:
  `git diff origin/main origin/<branch> -- <file>`, or a shasum of the file on both sides.
  The three outcomes differ, so measure before deciding: identical content (#3103's `security.yml`
  matched `main` byte for byte, so merging was a no-op), a true duplicate (#3009, close one),
  or genuine divergence (#3024 differed by 101 lines — an authoring decision, not a merge).
  Note the file list `gh pr view --json files` shows is computed against the MERGE-BASE, so after
  a competing PR squash-merges it still lists the overlap as a diff even when the content already
  agrees. Read the content, not the diff.

## MA-08

- **`git checkout <ref> -- <file>` is a WHOLE-FILE take, and it reads in the diff exactly like an
  ordinary conflict resolution.** Resolving a conflict that way took `main`'s version of one page
  entire and dropped 112 lines — including the feature the branch existed for. The PR stayed titled
  "protect document template drafts" while protecting nothing, and nothing in the diff said so: the
  file simply equalled main's. Same class three times in one queue (#9685); the other two were
  smaller but identical in shape — one side's implementation taken wholesale, the other side's
  tests left asserting behaviour that no longer exists.
  **Two rules, and the second is the one that actually caught them.** Prefer a union merge to a
  whole-file take when both sides changed the file; where the whole-file take really is right
  (main carries an equivalent implementation), *say so in the commit message*, because that
  sentence is the only thing distinguishing a considered decision from an accident. Then, after
  resolving ANY merge, run the WHOLE module suite — not the tests you touched. In the worst of the
  three, the single edited test was green while the suite was already red on a file never opened;
  in another the assertion was e2e, so a local green proved nothing at all.
  **Deliberately NOT a gate, and the measurement is why.** The mechanical signature is exact (a
  file where the merge's blob equals main's while the branch had changed it), but across 69 open
  PRs it fired 577 times over 21 PRs — mostly lockfiles and migrations legitimately superseded.
  Narrowed to "a symbol the branch declared that exists nowhere in the merged tree" it gives 3 rows,
  of which **1 is real**: symbol-level detection cannot tell a deletion from a rename, which is
  inherent rather than a tuning problem. Same conclusion as `entity-column-names`: a gate that
  cries wolf about correct code is worth less than nothing. Run it as a one-off audit after a bulk
  conflict-resolution session instead.

## MA-09

- **A merge git calls CLEAN can still DELETE content — it reports no conflict when two sides add
  neighbouring entries to the same list, and keeps only one.** Not a conflict resolved badly:
  nothing to resolve, nothing printed, exit 0. Twice on 2026-08-02, both while merging `main` into
  a branch. `.release-please-manifest.json` went **56 entries -> 55** because #3007 added
  `openbank-tax-reporting-service` next to the branch's `openbank-delegation-service` and git kept
  one; that would have put a service with a `version.txt` on `main` that release-please does not
  know, breaking its first release. Caught only by the `release-registration consistency` gate
  (rule 3, ADR-0029: `version.txt`, `release-please-config.json` and the manifest must stay in
  lockstep) — no test and no review would have seen a line quietly not being there. The same day
  #3241's two files differed by 77 and 81 lines yet were **identical once comments were stripped**
  (40/40 and 44/44 code lines), the harmless end of the same phenomenon. **After any merge, diff the
  RESULT against what you merged into and check the scope is what you expected** —
  `git diff --name-only origin/main` and, for a structured file, count the entries before and
  after. One command; it is knowing to run it that costs. Most exposed: JSON/YAML maps every
  service registers itself in — the release manifest, `gates.yaml`, `rules.yaml` lists,
  `event-contract-baseline.txt`.

## MA-10

- **The UNION resolution has the opposite failure to a whole-file take, and it compiles or parses
  often enough to reach CI.** Resolving an append-only conflict by keeping both sides is right for
  a change log and wrong the moment the other side EDITED your text rather than appending next to
  it. Three in one merge on 2026-09-20, all from the same mechanical resolver: a threat-model
  paragraph `main` had rewritten came back as both versions spliced into one garbled sentence; an
  add/add on a test file emitted **two** `companion object` blocks, which at least failed to
  compile; and an `application.yaml` gained a second `rest-client:` key under the same mapping —
  which parses, is legal YAML, and silently drops everything but the last of the duplicated key
  (the SmallRye/SnakeYAML trap above), so the union deleted the very TLS bucket the PR existed to
  add. Union REMOVALS freely (a line either side deleted stays deleted, which is what a shrinking
  baseline wants); union ADDITIONS only after checking the other side did not edit the same lines.
  Then diff the merged result against what you merged into — `git diff origin/main --name-only` —
  and open every file whose presence you cannot explain: the domestic-payment file was in that list
  for no reason this PR could account for, and that is what exposed all three.

## MA-11

- **A diff-scoped gate must be re-run AFTER the commit, because its subject is the commit.** Same
  merge: `check-threat-model-diff.py --base origin/main` was run against a working tree, read exit
  0, and was believed — then the commit landed and CI failed it. Nothing had regressed; the tree
  the green described no longer existed, because the fix that ran between them (reverting a
  threat-model file to `main`'s content) is exactly what removed it from the diff the gate reads.
  A file that becomes IDENTICAL to main leaves the changed set, so its paired change — here a
  shared `payments-services.yaml` hunk — is suddenly unaccompanied. Generalises to every gate
  keyed on "changed files": the working tree is not the diff.

## MA-12

- **An advisory gate prints its finding and exits 0, so `echo $?` reads clean on a real defect.**
  `check-duplicate-yaml-keys.sh` DID report the duplicated `rest-client:` key above, on stdout,
  while returning 0 and a trailing `ADVISORY mode — not failing the build`. Checking the status
  instead of the output turned a caught defect into an uncaught one. For any advisory gate, grep
  the OUTPUT for findings; the exit code answers a different question.

## MA-13

- **A finding from a CI run goes stale in MINUTES while a parallel agent is active — re-check
  before acting on it.** Three times in one session a ktlint/test failure was already fixed by the
  time the fix was written: the branch had moved (`db25c9ac8` -> `629aff176`,
  `a9381b256` -> `13335a859`) and the reported line no longer existed. Reporting a defect that is
  already gone sends the reader hunting for nothing. Diff the file at the CURRENT head, not the
  head the run used.

## MA-14

- **A version bump computed against a STALE base can collide with a release-please version that
  already shipped — read the version on fresh `origin/main`, never on the local base.** A branch in
  a shallow worktree saw the release manifest at admin-ui `0.91.3`, so the manual bump went to
  `0.91.4` — a version #3721 had already released the day before (tag `admin-ui-v0.91.4` existed).
  It survived only because the numbers happened to agree on merge; release-please then correctly
  proposed `0.91.5` (#3753) for the unreleased fixes, and a slightly different timeline yields a
  skipped number or a released version with no tag. The version-sync gate checks
  `version.txt == package.json`, not "is this number still free". Before `/bump`: `git fetch` (a
  shallow worktree's `origin/main` ref does not move on its own), then read `version.txt` and the
  manifest AS OF `origin/main` — same rule as acting on CI findings: the current head, not the
  base you branched from.

## MA-16

- **A GitHub-hosted job wedged at RUN level reads as "queued" forever — patience fixes nothing;
  cancel the run and retrigger.** A PR sat with 16 checks pending for 2.5 h: every queued job on
  `ubuntu-latest`, GitHub status "operational", the self-hosted fleet verifiably healthy (27 runs
  in_progress on main). Diagnostic order that avoids the wrong rabbit hole: `gh run list --branch
  <b>` (RUN queued ≠ any job started), the jobs' `labels` (ubuntu-latest ⇒ the self-hosted pool
  is irrelevant — do not debug runners), then repo-wide `actions/runs?status=in_progress` to see
  whether anything moves at all. The three wedged runs were cancelled and an empty commit pushed;
  the fresh runs started in seconds and finished green in two minutes. Related, and silent: **a
  push whose delivery GitHub dropped never acquires runs retroactively** — `head_sha` stays at
  `total_count: 0` forever, so if a merge "should have" triggered CI and did not, it never will
  on its own; retrigger or push again instead of waiting.
