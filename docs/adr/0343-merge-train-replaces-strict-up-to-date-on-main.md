---
date: 2026-10-18
decision-status: accepted
delivery-status: shipped
authors: [Jiri Raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [ci, governance, release-versioning]
summary: "A bot-driven merge train (batched squash of armed green PRs over main, verified by the normal CI, merged in order) replaces strict up-to-date on main-protection; the `merge-train` commit status becomes the required context."
---

# ADR-0343 — Merge train replaces strict up-to-date on main

## Context

`main` is protected by the `main-protection` ruleset with `strict_required_status_checks_policy: true`:
a PR merges only when its required contexts were computed on a head that already contains the
current tip of `main`. That is the correct fix for the defect class measured in ADR-0272 and
documented at length in `CLAUDE.md`: two green PRs that textually merge cleanly and are jointly
invalid, through a registry list, a ratchet baseline, a derived file or an `openapi.yaml`
`info.version`. ADR-0272 measured it over 24.3 h (2026-08-21T13:50Z .. 2026-08-22T14:10Z, queries
pinned in that ADR): **~197 merges/day**, 20 of 197 `main` CI runs red, and **19 of those 20 were
PRs that were themselves green** — the merge was the defect, not the PR. GitHub's merge queue, the
native answer, was rejected there on availability alone: it needs an organisation-owned repository
and this one is user-owned.

Strict up-to-date closes the race by construction and has a throughput ceiling by construction.
A PR can merge only after a CI run on a head that includes the current `main`; every merge
invalidates every other candidate; so at most one merge lands per CI latency, serially:

```
throughput_max = 1 / CI_latency = 1 / 40 min  ≈ 36 merges/day
```

against a measured demand of ~197/day. The repo already pays the symptoms of that ceiling:
`auto-update-armed-prs.yml` exists only to press "Update branch" for armed PRs (one admission per
pass, a debounce, a per-PR budget, a full-fleet serialisation lane — all of it scheduling around
the same serial bottleneck), a branch update restarts the PR's whole CI and adds ~150 jobs to a
shared runner queue for a full-fleet PR, and #8837 went green five times without landing. Strict
mode converts a correctness problem into a throughput problem and then the throughput problem
back into CI load.

What a merge queue actually provides is cheaper than what strict provides: not "every PR was
tested on the exact final `main`", but "every merge was tested **in the order and combination it
lands in**". A batch of N PRs tested once on top of `main` and then merged in that order gives the
same guarantee at 1/N of the CI cost, and the bisect on a red batch bounds the damage to one more
CI round per halving rather than one per PR. That is what this ADR builds, as a bot, because the
platform will not provide it for this repository.

## Decision

We will run a **merge train**: a scheduled bot workflow that batches armed, green PRs, verifies
the batch as one tree with the ordinary CI, and merges the verified PRs in train order. The
`merge-train` commit status it posts becomes a required context on `main-protection`, **pinned to
the gitops App**, and the strict up-to-date policy is turned off. Concretely:

1. **Driver.** `.github/workflows/merge-train.yml` runs every 10 minutes and on
   `workflow_dispatch`, under the concurrency group `merge-train` with `cancel-in-progress: false`.
   It is **three jobs, each on its own runner** (see *Security*): `settle` (App token) judges the
   train whose CI has finished; `build` (no secrets) builds the next train; `publish` (App token)
   verifies it by re-derivation and hands it to CI. All logic is
   `.github/scripts/merge-train.py` (python3 stdlib + `git`), which also carries `--shadow`,
   `--self-test` and `--check-declaration`. One train is in flight at a time.
2. **Candidates.** Open, non-draft, same-repository PRs with auto-merge armed, every required
   context of `main-protection` (other than `merge-train` itself) `success` at the head, no
   `agent-pr-guard` refusal, and no App-posted `merge-train` failure on that head (a culprit waits
   for a push). `codex/` branches require an explicit owner decision on the exact PR head (see Owner-approved agent PRs below). A PR touching **anything under `.github/` that
   can change what executes** — every workflow and action file, every script of any extension
   (and any extension-less file), `gates.yaml` (its run commands), pip requirement pins, agent
   prompts, the regen inventory — or **any file the generator runner would execute** never
   qualifies; it takes the owner's manual lane. Under `.github/` only `*.md` and `*.txt` outside
   those places ride a train: prose, and gate-input data such as `*-baseline.txt` (see
   *Security — gate inputs* for why that adds no exposure). "Would execute" is derived from
   `origin/main`'s `regen-derived.sh` itself — its `find <root> -name '<pattern>'` enumeration at
   any depth, the programs its inventory invokes, and the libraries `gen-index.sh` sources — never
   from a fixed-depth glob, which a deeper file walks past. A PR's file list is
   `git diff --name-only <base>...<verified head>`, never the PR files API, which stops at 3000
   entries. Oldest first; the required set is read live from the ruleset.
3. **Fast lane.** `settle` computes it every tick from live data: a candidate whose changed files
   are disjoint from what `main` changed since its merge-base and from every other candidate, and
   touch no protected path (`openbank-libs/**`, `build-logic/**`, `openbank-infra/gitops/**`,
   `docs/adr/**`, `.github/**`, `*/src/main/resources/openapi.yaml`, any regen-inventory source
   read from `origin/main`), gets `merge-train` = success directly. Its own CI already answered
   the only question a train could ask. Nothing about the fast lane is stored between jobs.
4. **Train (`build`).** Over live `origin/main`: `git merge --squash` of each member's verified
   head sha in order; a member that conflicts or is empty is dropped. The generator paths are
   overlaid from `origin/main` — the generators only: a trainable data file under an overlay root
   (a baseline, an ADR) keeps the member's content — then `regen-derived.sh --all` and `gen-index.sh` run under an
   allowlisted environment and any diff becomes one regeneration commit. A batch of several members
   that would carry one (while `main` alone regenerates clean) can never land, so `build` bisects the
   batch's prefixes locally and ships the longest clean prefix, or the first member alone when it is
   the one that drifts; the rest are deferred. This only selects members. Naming still needs a green
   one-member carrier in `settle`. The train goes to
   `publish` as one git bundle; it is untrusted.
5. **Verification (`publish`).** `build` hands over its declared batch (`members.txt`: number and
   head sha per member) with the bundle; publish admits it only if every entry is a live train
   candidate at exactly its live head and the batch respects the size cap, so the manifest can
   only select among PRs that already qualify. (Re-planning the batch live instead rejected a
   legitimate bundle whenever any candidate changed state between the two jobs — shadow run
   39139647341, where one PR went green mid-build and shifted the batch.) Every member squash is rebuilt with
   `git merge-tree --write-tree` onto publish's **own** chain and must equal the bundle's commit
   tree for that step; publish's own drop list must match. The bundle's single extra commit, if
   any, may touch only the `DERIVED_OUTPUTS` declared in `origin/main`'s `regen-derived.sh`, and
   may add no symlink or gitlink; the final tree may carry no symlink or gitlink `main` lacks.
   Publish then commits its own chain (`git commit-tree` over the verified trees), pushes it to
   `train/<run_id>-<attempt>`, records `tree=<sha>` as an App status on that commit, and opens a
   draft carrier PR labelled `merge-train` so `ci.yml` and `services-ci.yml` run on it.
   `issue-hygiene` is not waited for: it judges a PR body, not a tree.
6. **Green (`settle`, a later tick).** On the carrier's exact head: an App-created record whose
   tree equals the commit's tree, a chain of publish's own commits whose base is live `main`, and
   every required context green. Then, per member in order: the live head must still be the
   recorded head; `merge-train` = success is posted on it and it is squash-merged with the head sha
   pinned. Between merges `main` must have advanced only by the train's own merge; a foreign
   merge stops the run and the rest wait for the next tick.
7. **Red.** A red train of N > 1 members halves across ticks: each member gets an App
   `merge-train` = pending `bisect size N/2` status, and the next batch is capped by the size on
   its oldest member — so the left half runs first, then the right. A red train of one member is
   the culprit: `merge-train` = failure and a fixed-text comment. A train `publish` cannot verify
   for a member-attributable reason (symlink, regeneration outside the inventory) halves the same
   way and, at one member, sends that PR to the manual lane. Two PRs green alone and red together
   resolve themselves: the first merges, the second is red alone over the new `main`.
8. **Ruleset.** `merge-train` is added to the required contexts **with the App's
   `integration_id`**, and `strict_required_status_checks_policy` is set to `false`. Without the
   pin, any workflow granted `statuses: write` — including one a PR edits — could post
   `merge-train` on its own head. This PR changes no ruleset; the owner runs the commands in
   *Rollout*. `check-ruleset-context-parity.py` accepts a required context declared as the
   `STATUS_CONTEXT` of a tracked script, so the gate does not red every PR the moment
   `merge-train` becomes required.

### Security — the invariant

> **The token never shares a runner with PR data; privileged jobs act only on trees they
> re-derived with execution-free git; regeneration content is proven by main's own freshness
> gates on the exact tree.**

**Threat.** Every member of a train is PR-authored, and the derived-file generators execute over
the train tree. Whoever can steer what runs next to the App token can post `merge-train` and merge
— a review bypass for every PR, reachable by anyone who can arm auto-merge. Four designs were
reviewed before this one: generators sharing a job with the token (the self-test's probe leaked
it); a split whose privileged job validated the build's output field by field (each review found
the next unvalidated field — branch names, a stale base, an unbound record, interpolated text, a
regeneration commit judged by its shape); and a single job that rebuilt everything itself but
still shared a runner, `HOME` and `.git` between the generators and the token, where trusted
generator code steered by hostile data (a symlink, a file written outside the worktree) could
reach the later step. Each fix narrowed the gap; only separating runners closes it.

**The security boundary — a stated assumption, not an emergent property.** The `build` job holds
no secret, runs on an ephemeral runner, and **nothing it produces is trusted**. `publish`
re-derives every member commit with `git merge-tree`, bounds the regeneration commit to `main`'s
inventory and refuses symlinks and gitlinks; CI then proves the regeneration content with
`main`'s freshness gates on the exact tree; `settle` merges only what that CI passed on a tree
`publish` recorded. **Arbitrary code execution inside `build` therefore buys an attacker nothing
beyond a red or wasted train.** This is the line of defence. Everything that hardens `build`
itself — the untrainable filter, the quarantine, `PYTHONSAFEPATH`, the scrubbed environment — is
defence in depth: it exists to keep `build` honest so trains are not wasted, and a gap in it is a
reliability defect, not a security one. Reviews should test the boundary, and the self-test does:
it plays a fully compromised `build` that emits, in turn, a regeneration commit rewriting a
non-derived file, swapped PR content under a member's own commit, an extra commit, a symlink, a
smuggled second parent, a train over an older `main`, and a regeneration commit with wrong
content inside the inventory. `publish` rejects the first six; the seventh is published, goes red
on the freshness gate, and `settle` merges nothing. The residual cost of a compromised `build` is
named honestly: a red or refused train blames its member (a `merge-train` failure status or a
manual-lane comment) until that member's author pushes again.

**How the three clauses are held.**
- *No shared runner.* `build` is the only job that runs code over PR data, and it holds no
  secret: read-only `GITHUB_TOKEN`, `persist-credentials: false`, generators taken from
  `origin/main` and run under an allowlisted environment (no token, no `RUNNER_TEMP`, no
  `GITHUB_*`), with `PYTHONSAFEPATH=1` so neither a script's directory nor the cwd is ever on
  `sys.path` — `main`'s payments bundle scripts run `python3 -` from their own directory, where a
  PR-added `re.py` would otherwise shadow `re`. Before any generator runs, `build` removes from the
  working tree every file that is not on `main` *except* the files `main`'s inventory declares as
  generator inputs (a new ADR, a new `version.txt`); those are never untrainable, and
  `PYTHONSAFEPATH` keeps them unimportable. Hiding every added file instead was measured and
  rejected: the generators then miss the PR's own inputs, the derived files come out wrong, and
  `main`'s freshness gate reds the train and blames an innocent member. Every git path list is
  read with `-z` and split on NUL; every gating diff goes through one helper that passes
  `--no-renames` and returns both paths of any rename or copy (with rename detection on, git names
  only the NEW path, so renaming `regen-derived.sh` to `docs/x.md` would hide that a gate script
  was deleted); and any path containing a control character is refused
  outright — git quotes such names in its default output, so string checks silently miss them
  while `find` and `fnmatch` still match them. (All of this is defence in depth; see the boundary
  above.) `publish` and `settle` mint the App token on fresh runners, check out `main`, run
  this script as it exists on `origin/main` under `python3 -I -S`, set
  `GIT_CONFIG_NOSYSTEM=1`, `GIT_CONFIG_GLOBAL=/dev/null` and `core.hooksPath=/dev/null` on every
  git call, and never check out, install or execute anything from a train. The
  `merge-train-declaration` gate holds this per job.
- *Re-derived trees only.* `publish` treats the bundle as a claim: it admits build's declared batch
  only entry by entry against live candidacy,
  rebuilds each member squash with `git merge-tree --write-tree` (which writes objects, not files)
  over its own commits, and accepts the bundle only where the trees are identical; it then pushes
  **its own** commits, never the bundle's, to a branch name derived from the run
  (`^train/[0-9]+-[0-9]+$` and `git check-ref-format`, the only refs it ever pushes or deletes).
  `settle` reads publish's record back from the commit it is on — an App-created status, so its
  creator is checked — requires the commit's tree to equal it, and walks publish's own commits to
  find the members and the base. Statuses go on verified head shas and merges pin them.
  Comments are fixed text.
- *Regeneration content proven by main's gates.* The one thing publish cannot re-derive without
  running code is what the generators wrote. Publish bounds it — only paths in `DERIVED_OUTPUTS`
  read from `origin/main`, no symlink or gitlink — and CI proves it. Every entry of
  `DERIVED_OUTPUTS` has a checker that recomputes it from its sources and compares, inside a
  required context: the enforced gates `adr-registry-integrity-check`,
  `eu-ai-act-inventory-drift`, `ai-governance-snapshot-drift`, `card-capability-matrix-drift`,
  `slo-dashboard-drift` and `release-registration-consistency` (the `gates (…)` shards), and
  `opa-policy.yml`, which runs the three OPA data generators with `--check` and regenerates every
  bundle ConfigMap to diff it against the committed one. Those gates, `run-gates.py` and the
  workflows that run them are `main`'s in every train, **because no member may touch anything
  under `.github/` that executes or decides what executes** — workflows, actions, scripts,
  `gates.yaml`, requirement pins, agent prompts. A Rollout manifest that a bundle script restamps in place is deliberately *not* a
  derived output: the rest of that file is not derived and no gate re-derives it, so a train
  whose regeneration touches one is refused and takes the manual lane.

**Security — gate inputs (baselines, allowlists) may ride a train.** A `*-baseline.txt` or an
allowlist under `.github/` is data that main's gate scripts read; it executes nothing. A PR that
loosens one gets no new exposure from a train: (1) the owner reviews it at arm time behind the
same local hook as today, and arming is the human gate the train relies on; (2) the train's CI
runs `main`'s gate scripts over that baseline exactly as the PR's own CI already did, and the
member only qualifies because that CI was green; (3) in `build` the generators are `main`'s, run
over the baseline as data in an environment with no secret, exactly as they run over
`rules.yaml`. What stays out is anything under `.github/` whose content is *interpreted as
instructions*: requirement pins (they choose what pip installs), agent prompts (they instruct an
agent that holds tools), and every non-`.md`/`.txt` file, extension-less ones included, because a
path rule cannot tell data from code there. Measured on the shadow run 39145205203: 8 of 25
listed PRs were in the manual lane under the whole-directory rule; under this rule 7 are, because
the other seven each also touch a gate script, `gates.yaml` or a workflow.

**What is deliberately NOT required: a review decision.** The train does not check
`reviewDecision == APPROVED`. `main-protection` has no review rule, and the repository has a single
human maintainer (documented in the governance notes): the human gate here is the *arm* step —
auto-merge is enabled by the owner, behind a local hook that refuses to arm money-path and
governance PRs without his own review — together with `agent-pr-guard`, which the train reads off
the member's head and treats as a refusal. Adding an approval requirement would require the sole
human to approve his own PRs, which GitHub forbids, and would stall the train entirely.

**Manual lane = the strict lane.** PRs touching an executable or execution-deciding path under
`.github/`, a generator, `gates.yaml` or the derived-output inventory never ride a train: the build
job would execute them. In phase 1 they are not stranded either — the first phase-1 run showed why
they would be: an owner-token status cannot satisfy a context pinned to the App, and the ruleset has
no bypass actors. So `settle` gives them a *strict lane*, which restores per PR exactly the
guarantee strict up-to-date gave every PR: CI green on a tree that already contains main.
For each armed, non-draft PR that `qualifies()` refuses ONLY for the manual-lane reason, settle
(App token, git and the API only, executing no PR code):
1. if `git merge-base --is-ancestor <live main> <head>` holds and every required context other
   than `merge-train` is green on that head, posts `merge-train` success
   (`strict lane: green on an up-to-date head over main <sha12>`) and squash-merges pinned to that
   head — after re-reading live main, and never while a train carrier is in flight (a strict-lane
   merge would move the carrier's base; the carrier's own "main moved since publish" check also
   rejects it if one ever does), and at most one per tick, since a merge makes every other
   strict-lane head behind;
2. if the head is up to date and its required CI is still running — including not yet reported, the
   normal state for the first minutes after update-branch — (or has just gone green), *reserves*
   main: settle reports in-flight, so no train is built under it; no other strict-lane PR is updated;
   **and nothing else may move main** — the fast lane posts no status (GitHub auto-merge acts on it)
   and a carrier that finished green is held, not merged. Main moves only when the reserved PR
   settles: merged, failed, or timed out. Holding only other strict-lane updates was not enough: on
   2026-10-20 #13456 was updated at 23:18Z, fast-lane #13490 merged at 23:29Z while its CI ran, it
   was updated again at 23:53Z, and fast-lane #13492 merged one minute later — re-updated on every
   cycle, so it could starve forever. The reservation is read before any carrier is settled, and an
   update-branch starts it in the same tick, before the fast lane is posted;
3. if it is green but behind, calls update-branch (pinned to the judged head) for the oldest such PR
   only — one per tick, none while another is reserved — so CI is never flooded. Its CI then runs
   and a later tick merges it. A reservation is bounded by `RESERVATION_TIMEOUT_S`, twice the p95 of
   green pull-request CI (measured: p50 17 min, p95 32 min, so 64 min), counted from the head's
   committer time, which update-branch sets (a committer time in the future, which only an author can
   write, counts as timed out): past it the reservation is released, the fast lane and
   trains resume, and the PR goes to the back of the strict queue, so a hung CI cannot freeze main.
   The cost is bounded too: fast-lane and train merges wait at most one strict-lane CI cycle. A
   file-disjoint fast lane during the reservation was rejected: any merge makes the reserved head
   behind, and since strict up-to-date is what this lane restores, re-proving it without a new update
   would mean a second definition of "up to date". With strict off `auto-update-armed-prs.yml` exits before enumerating
   PRs, so the train owns this update.
Refusals other than the manual-lane one keep a PR out of this lane: red, pending, disarmed, draft,
fork, a `codex/` head without owner approval, a `merge-train` failure, `agent-pr-guard`, a path with a control character, and a
symlink or gitlink. **The human gate is unchanged:** only ARMED PRs are considered, and arming
money-path, governance and workflow PRs is already human-only through the owner's local hook — the
strict lane adds no new way for an unarmed or agent-armed workflow change to reach main.

**Stale-red refresh.** When `main` itself breaks, every armed PR whose CI runs meanwhile goes red on
that context — and stays red after main is fixed, because neither the train nor the strict lane
touches a red PR (on the first day of phase 1 a broken deploy-hold gate left seven PRs to be
updated by hand). So `settle` refreshes a red PR whose red is *main's*, not its own. An armed,
non-draft, same-repo PR that `agent-pr-guard` did not refuse is refreshed only when all hold:
1. a required context other than `merge-train` is FAILURE on its head;
2. its head is behind live main (`merge-base --is-ancestor` fails);
3. every such failing context is attributable to main: at `mb = merge-base(head, live main)` — or
   the nearest first-parent ancestor of `mb` with a completed result — main's own CI reported that
   same context as FAILURE, and on the live tip (or its nearest ancestor with a completed result,
   i.e. the latest completed main run) it is now green.

Then settle calls update-branch for it (`stale-red refresh: <context> was red on main <mb12>, green
on <tip12>`, reported under `refreshed`), oldest first, at most two per tick, never in shadow.
**It cannot loop.** After the refresh the PR's merge-base *is* the fixed main, on which the context is
green, so if the PR is still red, condition 3 fails — the red is now its own and it is left alone;
and a PR that is not behind fails condition 2 outright. A PR red on its own merits (the context was
green on main at its base) is never refreshed at all. Like the strict lane it uses the App token,
git queries and the API only, and executes no PR code; it adds no merge, only the update a human
would otherwise click.

**Main-red awareness.** The strict lane served manual-lane PRs oldest-first and updated the oldest
green-but-behind one onto live main whatever main's state. With main red on a required context,
that update could only manufacture main-caused red: the old PR went red on main's gate, the next
oldest was updated onto the same red tip, and the PR carrying the fix — newer, so last in line —
was never served (2026-10-20: `gates (gitops-api)` red on main, the fix waited while settle reported
`updated: [<older PR>]` and then nothing). So at the start of settle, `main_red` is the set of
required contexts (merge-train aside) that are FAILURE in main's latest completed CI at the live
tip (the tip, or its nearest first-parent ancestor with a completed result — a fix that has merged
keeps main red until its own push run reports). Then, in the strict lane only:
1. a PR whose failing required contexts are all in `main_red` is **waiting**
   (`strict: waiting for main (<ctx> red on main <sha12>)`, reported under `waiting`): it cannot
   go green until main is fixed, so it is never served and never reserves main;
2. **no update-branch is issued onto a red main** to any PR: a behind PR simply waits, and the
   stale-red refresh (which already requires the context green on the tip) updates it once main
   is green;
3. **the fix is preferred**: a strict-lane PR green on every required context, whose merge-base
   (or nearest ancestor with a result) was red on a `main_red` context, demonstrably carries the
   fix. It is ranked first and merges **without being up to date**
   (`strict lane: fix for <ctx> red on main <sha12>, green over its red base`). Every other
   condition still applies — armed, not draft, same repo, no excluded prefix, `agent-pr-guard` not
   refusing, no symlink/gitlink or control-character path, no train in flight, never in shadow —
   and live main is re-read immediately before the merge. The fix holds the strict-lane
   reservation (it is the holder, ahead of any up-to-date PR), so neither the fast lane nor a train
   moves main under it in the tick it merges; a waiting PR (1) is never the holder.

*Trade-off of (3).* The fix is merged over a main it has not been tested against: commits that
landed between its base and the tip are unverified in combination with it. That is accepted
because (a) main is already red, so the strict guarantee it gives up is one main has already
lost; (b) the PR's own CI ran the failing gate green over a base on which main's CI had it red,
which is the strongest available evidence that it is the remedy; (c) the alternative — updating
it onto the red tip and waiting a CI cycle — is exactly what deadlocked, since any older PR takes
the lane first. Being red-based is required, not merely green: a PR whose CI ran over a still-
green base proves nothing about the breakage and is not treated as a fix. A fix that is wrong in
combination shows up on main's own next push run, as any red main does. When main is green none
of this applies and the strict lane behaves exactly as before.

*Every lane, not only the strict lane (#13400).* Rule 3 originally applied only to manual-lane PRs,
and a red main also reached the other two lanes: a train built over the red tip came back red on the
main-red context whatever its members did, and settle named its single member the culprit for a
check main itself was failing. So, while `main_red` is non-empty:
4. **a fix is served first in every lane**: a train/fast-lane candidate that passes the same
   `fix_contexts` test as rule 3 leaves the train and the fast lane and is served by the strict
   lane as a fix — first, alone, without update-branch, live main re-read before the merge, the
   merge pinned to its head (`sha`, i.e. `--match-head-commit`);
   *amended (2026-10-21): a fix behind main is no longer merged without update — it is update-branched and holds the reservation, and only its combined head merges, with the fix set green and every other required context green or red on main too.*
5. **no train is planned over a red main**: it could only come back red on the main-red context,
   so building it would spend a CI run to learn nothing; the fast lane is unchanged;
6. **no culprit for a main-red context**: a carrier red only on contexts in `main_red` is
   inconclusive (closed, no status, no comment, no bisect); a carrier also red on a context main is
   green on still blames, and the culprit status names only those contexts.
And every open PR leaves a decision line in the settle log, armed or not: a disarmed or draft PR was
filtered out in silence, so a log with no line for it could not say whether it was ever seen.

### What the train is NOT

It is not a replacement for a PR's own CI: a PR that is red on its own head never qualifies. It is
not a scheduler for CI capacity: one train per 10 minutes, at most 16 members (raised from 8, #14302), bounds its cost to
one CI run per batch plus one per halving for a culprit. And it is not four-eyes: `agent-pr-guard`,
the money-path approval rules and the security checklist gate are evaluated on the member PR
exactly as today, and a refusal there removes the PR from the candidate set.

### Amendment (2026-10-20) — carriers are judged by their members; cancelled is inconclusive

The first live hour of phase 1 marked two innocent members as culprits, one per defect (#13400).

**Rule 1 — a body gate judges a carrier's MEMBERS.** A gate that reads the live PR body judged the
carrier's bot boilerplate, so `security-checklist-money-path` failed every train holding a
money-path member (#12506: carriers #13424/#13451 red on that alone, while #12506's own body had
all six boxes ticked). The attestation is a human's, on the member; copying ticks onto the carrier
would turn it into bot text, so that is never done. Instead the gate recognises a **verified
carrier** — ALL of: head branch `^train/[0-9]+-[0-9]+$` in this repository, author exactly
`openbank-gitops-bot[bot]` of type `Bot`, label `merge-train`, all read from the live PR object —
derives the members from the carrier's own commits (`PR-Number: #N` trailers on the train's member
commits over `base..head`; any other commit fails closed) and requires each member's LIVE body to
pass the same rule against that member's own diff (its train commit). A human-opened `train/…` PR is
an ordinary PR. The single regeneration commit is not a member's diff: it is bounded to
DERIVED_OUTPUTS and proven by main's freshness gates on the same tree. The carrier identity lives in
`.github/scripts/merge_train_carrier.py`, held equal to `merge-train.py` by the checklist self-test.

Per gate that reads the PR body or PR metadata:

| Gate | Carrier problem? | Decision |
|---|---|---|
| `security-checklist-money-path` | yes (the #12506 defect) | members judged on their own bodies and diffs |
| `coverage-floor-ratchet` | yes, latent: a member's `coverage-floor-lowered:` trailer is in its body, never on the carrier | trailer text also read from the verified carrier's member bodies |
| `issue-hygiene` | no | already exempt for `[bot]` authors, and the train already excludes it (`TREE_INDEPENDENT_CONTEXTS`); each member is judged on its own PR |
| `security-regression-test` | no verdict problem: the carrier body closes nothing, so the rule never applies | members are judged on their own PRs; see rule 2 for its trigger fix |
| `release-scope-mismatch-gate` | title-based and advisory (exit 0) | unchanged |
| `agent-pr-guard` | no: it reads the event author, branch and diff; the carrier's `train/` branch is outside every agent prefix | unchanged |
| `api-contract` (migration assertion) | yes, latent: the `## Idempotency caller migration` section lives in the member body | section read from the verified carrier's member bodies too (each line names its service) |

**Rule 2 — a cancelled job is INCONCLUSIVE, never red.** #13137 was named culprit because carrier
#13452's `security-regression-test` was cancelled by concurrency ("a higher priority waiting
request") with no step run. In `settle`, a required context that is `cancelled` or `stale`, or
`skipped` next to a cancellation on the same head, is inconclusive: it never bisects and never
blames. If nothing failed and something is inconclusive, settle re-runs the cancelled jobs of that
carrier **once** (App `merge-train/rerun` status as the marker) and the carrier is in flight again;
still inconclusive after that, or a refused rerun, closes the carrier with no verdict and the next
tick rebuilds. A real failure next to a cancellation still blames, and the culprit status names only
the really failing contexts (`culprit: <contexts> red on a train over main <sha>`). The two competing
runs had one cause: `security-regression-test` triggered on `labeled`, and a carrier is opened and
then labelled `merge-train`, so the `labeled` run cancelled the `opened` one. That workflow never
reads PR labels (its scope is the closed issue's `security` label), so `labeled`/`unlabeled` were
dropped — cheaper and more correct than reordering the carrier's opening, which cannot attach a
label in the same API call.

**Clearing the wrong marks.** Culprit statuses written before this amendment start with
`isolated as the cause of a red train`. Such a status is no longer final: the member re-qualifies,
rides one more train, and that train overwrites the status either way — `success` when the old mark
was an artifact (#12506, #13137), a `culprit: …` failure when it was real. No new status is written
with the legacy text, so the mechanism retires itself; nobody needs to push an empty commit.

### Amendment (2026-10-21) — a gate's budget overrun or NOT EVALUATED is inconclusive (#13400)

Carrier #13501 (CI run 39526539131), the first carrier judged in carrier mode, named #13137 culprit
for two gates that passed on content — `security-checklist-money-path` printed "every member of the
carrier passes on its own body" in 33.7 s and `coverage-floor-ratchet` "none lowered" in 44.9 s —
and went red only on their 20 s `budget_seconds`. Measured over the last 10 carrier and 12 ordinary
PR runs, the same gates took 0.2–5.9 s everywhere else; the nine other carriers ran before carrier
mode existed, so this one run was the whole carrier-mode sample. The cost was not the API: each gate
called `git fetch --deepen=128 origin` in the depth-2 checkout, which deepens every one of the
remote's ~665 branch refs — 29.4 s from a depth-2 clone, against 1.7 s for
`git fetch --no-tags --deepen=128 origin <head sha>`, which yields the same walkable chain. Every
gate repeated it, because the checkout stays shallow after a deepen.

**Rule 3 — carrier facts are resolved once per job, under one deadline.**
`merge_train_carrier.resolve()` reads the live PR, the member chain (deepening only the head's
history, and not at all when the chain is already walkable) and every member body (one GraphQL
query), within 15 s, and writes the result to run-gates' per-job cache directory keyed by PR number,
head sha and base; every later gate in the job reads that file. `coverage-floor-ratchet` asks only
once it has found a lowering, so a carrier that lowers nothing costs it no fetch at all.

**Rule 4 — an unreadable subject is NOT EVALUATED, never PASS and never a finding.** A timed-out or
failed read (the PR object on a `train/…` head, the chain, a member body that the verdict needs)
makes the gate print `GATE_VERDICT=NOT_EVALUATED` and exit non-zero: red, so an unjudged train never
merges, but not a statement about any member. Previously an unreadable member body was judged as
empty and blamed the member.

**Rule 5 — settle reads the gate runner's verdict, not the log.** `run-gates.py --json` records a
`failure_kind` per gate (`content`, `budget`, `not_evaluated`, `timeout`, `unfalsified`, `setup`);
a budget overrun is `budget` only when the gate passed on content. In `settle`, a carrier whose
failing required contexts come from one CI run whose every failed job is a gate shard (or the
`Validate manifests` aggregate), and whose every failed gate in those shards' `gate-results-<slug>`
artifacts is `budget` or `not_evaluated`, is INCONCLUSIVE exactly as under Rule 2: re-run once, then
closed with no verdict. A missing or unreadable artifact, a record without `failure_kind`, any other
failed job, or any content failure keeps the verdict conclusive. Budgets were not raised: with the
fetch fixed, carrier mode is not legitimately slower than an ordinary run.

### Amendment (2026-10-21) — extra gates: a red security scan blocks serving

The train judged only the ruleset-required contexts, so a PR with a red `Security scan / Trivy`
was served while sessions disarmed it by hand (`--disable-auto`): two automations enforcing
opposite policies, and nothing merged. **This replaces manual disarming.** The policy now has one
declaration, `merge_train.extra_gates` in `openbank-libs/governance/rules.yaml` (today: `Trivy`,
the `Security scan` job that runs on every `pull_request` with no path filter), read from live main
by every lane — train candidates, fast lane, strict lane, fix-first — and by carrier judgement. On a
PR head: red = not served (`skip  extra gate red: <name>`, one fixed comment per head, the PR stays
armed); running = wait; never reported = wait too (fail closed, #13400). An absent check is not
applicable only when every run of the pinned workflow for that head COMPLETED with conclusion
`success` (or the check itself concluded skipped or neutral); a pinned run that concluded
`failure` makes the absent gate red, and one that concluded cancelled, timed_out, startup_failure
or action_required leaves it pending — inconclusive, never served. And when the PR's diff (for a
carrier: any member's diff) touches the gate's own pinned workflow file, an absent or
not-applicable gate is red ("the PR changes the extra gate's own workflow"): a PR that removes or
renames the job cannot thereby skip it. A carrier red on an
extra gate is a verdict like any required context, unless main is red on that gate too: then it
counts as main red — PRs wait and the carrier closes with no verdict, nobody blamed.
Each gate is pinned to its producer (`{workflow: .github/workflows/security.yml, check: Trivy}`): only
`github-actions` check runs from that workflow count, and any red one of them is red, so a same-name
run from another app or workflow can neither turn it green nor mask a red. The declaration fails
closed: missing or unparseable on main means `::error::` and no PR is served, no carrier judged, and
`--check-declaration` (which runs on every PR, and re-self-tests on a `rules.yaml` change) fails.

### Amendment (2026-10-21) — lane fairness: the strict lane yields one turn to the train

The strict-lane reservation holds main for one manual-lane PR, and while any reservation runs no
train is built. With a strict queue that never empties this starved the train lane completely:
over 12.5 h of `merge-train.yml` (2026-10-20T23:38Z .. 2026-10-21T12:28Z, 40 runs) 11 carriers were
published, **0 train members merged**, and 13 strict-lane PRs merged. Every strict merge was
followed in the next tick by an update-branch for the next strict PR, and that update-branch was
issued even while a carrier was open, so a carrier that went green was held for the new
reservation and then voided by its merge (carrier #13529: held for #13526, then "main moved since
publish"). The strict lane now does not START a reservation (update-branch) when:

1. **a train carrier is open** — the carrier is the train's turn in flight, bounded by its own CI
   and settlement; or
2. **main's head is a strict-lane merge** (its PR head carries the App's `strict lane:` status)
   **and train candidates wait** — the train gets the next turn, bounded by `TRAIN_TURN_S`
   (30 min, two ticks at the measured p90 cron gap) from that merge, so a train that cannot be
   built never freezes the strict lane.

The result is alternation: one strict-lane PR, then one train, then one strict-lane PR. Neither
lane can starve the other — the strict turn returns as soon as a train merges, its carrier closes,
or the turn expires. A reservation already running, a green up-to-date strict PR, and the main-red
fix path are unchanged.

### Amendment (2026-11-14) — the train's turn survives fast-lane and bot merges

Observed 2026-11-14, 15:40-19:30Z, with green strict-lane PRs queued all afternoon. Strict carriers ran back to back, and train candidates such as #16141 and #15662 waited for hours. Main was red for most of 18:00-19:00Z, when correctly no train was built. The train logs show what happened once it was green again:
- 18:55Z: strict #16173 merged. Main's head was a strict merge, so the train had its turn.
- 19:10Z: settle answered "train's turn after a strict-lane merge (4 train candidate(s) waiting)". The build in that tick then aborted on an exhausted API quota.
- Between the two ticks, fast-lane #16034 merged on top of #16173.
- 19:15Z: main's head was no longer a strict merge, so rule 2 of the 2026-10-21 amendment saw no turn. Settle built strict carrier #16176 over the four waiting candidates.

Rule 2 read only main's HEAD. Any merge that is neither strict nor train ended the train's turn, whether a fast-lane PR the train releases itself or a deploy bot. With a steady strict supply, the turn was lost whenever such a merge landed inside it.

Rule 2 now reads main's first-parent chain, newest first, up to `TRAIN_TURN_DEPTH` (6) commits, with one PR read per commit:
- a train merge (`verified on train`) ends the walk: the train had its turn, so none is owed;
- a strict-lane merge (`strict lane:`) opens the turn, bounded by `TRAIN_TURN_S` from that merge's committer time;
- any other merge is stepped over.
- the walk stops, with no API read, at the first commit older than `TRAIN_TURN_S`, because no turn can still be open from it;
- a PR or status read that fails (non-200) counts as "other" and is stepped over, not a tick abort. A quota abort still ends the tick as everywhere else;
- each merged commit's lane is memoised by sha, because it never changes.

If the walk exceeds `TRAIN_TURN_DEPTH` without finding a strict or train merge, no turn is owed. This is the old behaviour, and the strict lane proceeds.

**Bound.** With main green and train candidates waiting, the strict lane starts no reservation and no strict carrier for `TRAIN_TURN_S` (30 min) after each strict merge, unless a train merges first. Fast-lane and bot merges no longer shorten that window. So between two strict starts the train has a full window to publish. Once a carrier is open, rule 1 holds the strict lane for at most `CARRIER_PRIORITY_S`.

The strict lane's wait is bounded too: at most `TRAIN_TURN_S` plus `CARRIER_PRIORITY_S` after its previous merge, so neither lane can starve the other. A train that cannot be built does not freeze the strict lane, because the window still expires. With no train candidates, the strict lane is unchanged.

A tick lost inside the window, to quota or to a runner, still costs that tick, but it no longer costs the turn. The main-red rule is unchanged: no turn while main is red, so a fix is served at once. The batch-preservation and no-race rules of #15882 are untouched, because this changes only *whether* the strict lane may start.

### Amendment (2026-10-21) — event-driven trigger, cron as heartbeat (#13400)

The train now also runs on `push` to main, `workflow_run: completed` of every required-context producer (Services CI, CI, Secret scan, OPA policy, Security scan, Issue hygiene) and `pull_request_target: [auto_merge_enabled]`, because the `*/10` cron fired 127 of ~235 expected ticks over 39 h (median gap 17 min); triggers carry no authority — no job reads the event payload, every checkout is `ref: main`, the `merge-train` concurrency group coalesces a burst into one pending run, and `--check-declaration` enforces the first two.

### Amendment (2026-10-21) — silent drops are told once per head (#13400)

A candidate build drops because `git merge-tree` conflicts with main, and a strict-lane PR whose update-branch is refused, now get one `merge-train` failure (`conflicts with main <sha12>` / `update-branch refused over main <sha12>`), one comment listing the conflicting paths and a `merge-train/notice` marker per head — posted by publish (re-deriving the conflict itself from build's data-only `drops.txt`) or settle, read by `qualifies` as information rather than a verdict, so no merge decision changes and a push clears it.

### Amendment (2026-10-22) — a reservation ends on a stall, not on a fixed age (#13400)

The fixed `RESERVATION_TIMEOUT_S` (64 min from the head's committer time) is replaced: a reservation is released when the holder's CI is idle — no check run on the head started or completed for `RESERVATION_STALL_S` (15 min, 3 x the longest gap between consecutive job completions measured on #13204's four heads), with the idle clock starting at the committer time so a CI that never starts is a stall too — or when it passes `RESERVATION_CEILING_S` (4 h from the committer time), and a future-dated head still holds nothing (#13485). Progress is read from GitHub's check-run timestamps, never from the author-supplied commit date. Measured 2026-10-22: #13204's Services CI took 87.1, 70.4 and 67.8 min per head; the 64 min bound released it 2 min 50 s before its CI went green, the next strict-lane PR merged 6 s later, and the next update-branch restarted the clock — a livelock the fixed bound cannot escape for any CI slower than it.

### Amendment (2026-10-23) — a green holder is done, not stalled (#13400)

The stall rule applies only while the holder's required contexts are pending; a green, current holder merges on that tick and keeps only the future-stamp guard and the 4 h ceiling, which it reaches only if its merge is refused for hours (#13608 was released ~15 min after going green).

### Amendment (2026-10-22) — bounded strict deferral: one carrier during a running reservation (#13400)

While a strict reservation's CI is running and that head has never yielded, settle lets the train build and publish one carrier from green candidates; publish records the yield as the App's `merge-train/strict-deferral` status on the strict head, a green carrier merges past it only under that record, the update-branch that follows inherits it through the first parent, and a green strict head is never pre-empted — so the strict PR still merges within two CI cycles.

### Amendment (2026-10-25) — a verified green carrier merges first (#13400)

This replaces "a green strict head is never pre-empted" in the deferral amendment above. A carrier that is verified green — every required context green on its exact head over live main, extra gates satisfied, the record and chain checks passed — merges in that settle tick before any strict-lane PR is served, and before any `merge-train` success is posted on a strict head; a success the App left on the holder's head is withdrawn first, so GitHub auto-merge cannot act on it while main moves. Measured 2026-10-24 08:00Z to 2026-10-25 11:50Z: 25 merges and 21 carriers; ten full-CI carriers ran 51-91 min (median about 61), and two green carriers (#13790, #13853) were held for a green strict head and voided by its merge in the same tick. A strict PR waits for a still-running carrier only while that carrier is younger than `CARRIER_PRIORITY_S` (120 min, 2 x the median, above the longest measured run); pre-empting running carriers instead, with strict merges arriving about hourly, would void nearly every carrier. Bound: a strict PR waits at most `CARRIER_PRIORITY_S` for a running carrier plus one tick for a green one, and is pre-empted at most once per reservation (its update inherits the deferral record), so it still merges within two of its own CI cycles after its reservation starts.

### Amendment (2026-10-26) — the carrier overlaps the strict CI from the update tick; a conflicting strict PR holds nothing (#13400)

Measured from the 25 non-cancelled settle runs between 2026-10-26 14:25Z and 18:20Z (merge-train.yml run logs): carrier #13939 ran 15:01-16:06 and merged 5, carrier #13946 ran 17:14-18:17 and merged 3, and no carrier existed for the 68 min in between. The deferral above did open twice in that gap (16:18 and 16:38, `in_flight: False`), but both carriers died on GitHub API errors (a 503 in publish, a 403 installation rate limit in build). Every update-branch tick (16:10, 16:44, 16:50, 16:56) reported `in_flight` and built nothing, because the reservation started in that tick and the deferral could only open on the next. Two changes:

- **Overlap from the update tick.** When settle issues exactly one strict update-branch, no carrier is open, train candidates wait, main is green, and the head it updated from never yielded (`deferral_used`), the same tick builds a carrier over that same main. Publish records the yield on the updated head as before, and a re-update inherits it through the first parent. The bound is unchanged: one yield per reservation, so the strict PR still merges within two of its own CI cycles.
- **A pre-empted head is re-updated at once.** A strict head that yielded (it carries `merge-train/strict-deferral`) and is behind main because its carrier merged first is update-branched in that tick, while its now-useless CI is still running. Before this, it was re-updated only after that CI finished, and in the meantime further carriers could be built over it, so the one-yield bound did not hold.
- **A strict PR that conflicts with main holds nothing.** Whether it conflicts is decided locally with `git merge-tree`, with no API call. The PR is not update-branched, holds no reservation, and is told once per head (a `merge-train` failure starting `conflicts with main`, the `merge-train/notice` marker, and one comment listing the paths). The next strict PR is served in the same tick. #13739 had been re-requested on every tick since 07:12Z. A refusal that merge-tree did not predict keeps the existing `update-branch refused` notice.

- **A GitHub API outage ends the tick cleanly, without a verdict.** All of the train's API calls go through one helper, `api()`, and the policy lives only there. A GET is retried with bounded exponential backoff on 502/503/504, a connection reset or timeout, and a secondary rate limit that comes with `Retry-After`. Backoff is 2 s doubling up to 60 s, 5 attempts per call, and at most 300 s of sleep per process, well inside the 30-45 min step timeouts. A write is never retried, because its effect may already have landed. Primary quota exhaustion (403/429 with `x-ratelimit-remaining: 0`) is not retried. The tick aborts at once and logs the reset time. 401, a 403 without a rate-limit signal, and 4xx validation errors are returned unchanged, so every caller stays fail-closed. An abort exits the mode cleanly: build reports no train, settle reports in flight, and no status, comment, bisect or halving touches any member. Only owner-approval exits non-zero.
- **Quota, and never a cached verdict.** Only planning reads are memoised: settle's view of main and the armed PRs, and build's batch plan. Those reads are the check-runs and statuses of a commit, a sha's workflow runs, the ruleset and the open-PR list, and every write clears the memo. Publish plans from live reads, extra-gate runs included. A write that acts on a verdict re-reads it live in the `GitHub` class itself, where the memo neither serves nor stores (`deciding()`), so no call site can skip the re-read. A merge re-reads the ruleset (the merge guard) and every required context on the exact head. A `merge-train` success status re-reads the head's required contexts. A strict update-branch already refused for the same head over the same main is not requested again. On the self-test fixture (#13739 shape) a steady-state settle tick makes 17 API calls, against 21 before.

A strict head that goes green while a carrier is still running keeps waiting, bounded by `CARRIER_PRIORITY_S` (120 min from the carrier's creation). Measured that day: carriers merged 5 and 3 (mean 4) in about 63-65 min, a strict PR merges one, and #13934/#13903 went green at 17:48/17:54 and waited about 25-30 min for #13946. Voiding the carrier would trade about 4 merges plus one full carrier CI for one merge that is roughly 30 min earlier, so waiting gives more merges per hour. The worst-case strict wait is `CARRIER_PRIORITY_S` minus the carrier's age when the strict head went green, plus one more CI cycle after the carrier merges.

### Amendment (2026-11-05) — a holder that deferred to a carrier does not pre-empt it when both go green

The code carried one exception to "a verified green carrier merges first" that this ADR never recorded: a reservation holder that is itself green on an up-to-date head merges first, and the green carrier waits one tick (`merge-train/carrier-yielded`), on the argument that a deploy or release PR would otherwise lose ~1.5 h of full CI while a carrier is cheap to rebuild. Measured 2026-11-05 00:00-10:50Z from the merge-train.yml settle logs: 9 carriers published, 0 train merges, 22 strict PRs queued. Every carrier was built under a running reservation (the bounded deferral above), so the holder's CI always started before the carrier's and went green first; the carrier waited its tick, the holder merged, the carrier was rejected on the next tick as "main moved since publish", and the rebuilt carrier was built under the next reservation and lost the same way (#14860 to #14831 at 07:47Z, #14871 to #14562 at 10:35Z). A rebuild is not cheap: it is one full carrier CI, and with strict PRs queued the next reservation is always there to void it.

The exception now applies only to a holder that did NOT defer to the carrier — no `merge-train/strict-deferral` on its head. A holder that deferred keeps the promise the deferral amendment makes: the one carrier built under its CI may merge past it. The holder is then behind main, is update-branched at once (the pre-empted-head rule above), and inherits the record through the first parent, so no further carrier is built under it and it merges within two of its own CI cycles — the bound this ADR already states. The holder-first exception stays for the case it was measured on: a green holder that a green carrier did not ride, where the carrier's rebuild costs it nothing it had been promised.

### Amendment (2026-12-11) — a verified green carrier always merges before a green holder

The holder-first exception in the amendment above is withdrawn for every carrier size (`STRICT_FIRST_MAX_MEMBERS = 0`, #18657). On 2026-12-11 a one-member carrier went green after about 2 h of CI. An up-to-date green holder that had not deferred to it merged first. The carrier was then rejected next tick as "main moved since publish" and rebuilt. With runners saturated, a one-member carrier costs about as much as the holder's re-run. The exception also had no per-carrier bound: each newly reserved holder could void the same carrier again. A verified green carrier now merges first. A green holder that did not defer, urgent holders included, is pre-empted at most once: the pre-emption is recorded as its `merge-train/strict-deferral`, it is update-branched, and no further carrier is built under it. That is the ADR-0343 bound already stated above. `merge-train/carrier-yielded` is no longer posted. The carrier still merges only over the exact main it was verified on.

### Amendment (2026-12-12) — fast lane may yield once per reservation chain

A running strict reservation held every fast-lane PR for its whole CI run, often 60 to 90 minutes. On 2026-12-12 about 15 green fast-lane PRs stalled that way twice, first behind one strict holder and then behind the next. The fast lane may now post its statuses ONCE per reservation chain, as that chain's one deferral. All of these must hold in the tick: the holder's CI is running; the holder is not urgent; the train is not in shadow; main is not red; fast-lane PRs are waiting; the strict lane neither update-branched nor merged anything this tick; no strict carrier and no train carrier is open; and no deferral or stacking carrier window opened this tick, so in a mixed queue the carrier keeps the deferral. The reservation must also still be able to yield (`holder_may_yield`). `merge-train/strict-deferral` is written on the holder head BEFORE any fast status is posted; if that write fails, the hold stands and nothing is posted. The fast merge puts the holder behind main, so it is update-branched at once (the pre-empted-head rule). Its new head inherits the record through the first parent, so no second fast yield and no carrier is allowed under that chain. Cost: the holder re-runs CI once per chain.

### Amendment (2026-12-12) — fleet-wide/scoped split: majority decides, bounded by a starvation cap

Fleet-wide and scoped members never share a train (`MERGE_TRAIN_FLEET_SPLIT`). The split kept the class of the oldest applied member. One libs PR could therefore ride alone for 2 h or more while 6 to 8 green scoped PRs waited; on 2026-12-12 one train carried a single fleet-wide PR and deferred seven scoped ones. The class with more applied members now rides, and a tie goes to the fleet-wide class. A dropped candidate never counts. A fleet-wide member armed longer than `FLEET_SPLIT_STARVATION_S` (90 min) wins regardless, so a stream of scoped PRs cannot defer it forever. Armed time is the auto-merge timeline time the strict-lane aging rule already reads; PR creation time is the fallback when it cannot be read. The other class is still deferred, never dropped, and the decision and its reason are logged. Bisect and culprit logic are unchanged.

### Amendment (2026-12-24) — a fleet-wide carrier gets time to land, and gives way when it cannot (#20446)

On 2026-12-24 no ordinary train carrier landed after 00:57Z. #19064 is fleet-wide and past the starvation cap, so every build picked it and deferred 11 to 15 green scoped PRs. The CI of its carriers #20366 and #20400 ended all-green after 246 and 249 minutes, but main had already moved under both. #20366 lost main to a strict merge as soon as `CARRIER_PRIORITY_S` (120 min) had passed, then kept the train in flight for two more hours until its CI ended. #20400 lost main to #20397, a break-glass merge, and was closed 3 h 40 min before its CI ended. #20414 lost it to a strict merge at 163 minutes.

Three rules change:

- **Longer hold.** A running fleet-wide carrier holds the strict lane for `FLEET_CARRIER_PRIORITY_S` (300 min: the longest measured run plus 20 %). While main is red or an urgent PR is admitted, the 120 min bound applies as before. Publish ends the title of a fleet-wide carrier with ` (fleet-wide)`; settle and build read the class back from there. The class affects scheduling only, never what is built or verified.
- **An outrun carrier closes at once.** If live main is provably not in the history of an unstacked, still running carrier, the carrier can only end as "main moved since publish". It is closed in that settle tick with no verdict, and the next train is built over live main. If the proof cannot be read, the carrier stays open.
- **The classes alternate.** When both classes have candidates and the previous published ordinary carrier was fleet-wide, whether it landed or not, the scoped members ride next. If none of them applies, the fleet-wide members ride instead. This precedes the majority rule and the starvation cap of the 2026-12-12 amendment. If the previous carrier cannot be read, those two rules decide alone.

Resulting bounds count published carriers, not hours. After a fleet-wide carrier the next published carrier is scoped if any scoped member applies. A fleet-wide member past its cap rides at the latest after one scoped carrier, unless older scoped members are still being bisected. A carrier that is voided, red or bisected spends its class's turn, so a member can need several turns to land. A strict PR waits at most 300 minutes for a running fleet-wide carrier and, as before, is pre-empted at most once. `BISECT_TTL_S` rises from 4 h to 9 h, so that a fleet-wide turn between two scoped halving steps does not expire the size; a stale size that nothing re-judges can therefore cap a carrier at one member for 9 h instead of 4 h.

Costs. Strict merges can pause for up to five hours per fleet-wide carrier; fleet-wide PRs armed together share one. Any admitted urgent PR, even one still in CI, lowers the hold to 120 min for every strict PR. Closing a carrier did not cancel its CI, so the next carrier shared runners with it until that run ended; the 2026-12-25 amendment below ends that. The owner's expedite, hotfix and break-glass paths can still move main under a fleet-wide carrier, which is then closed and rebuilt after one scoped turn. The carrier still merges only over the exact main it was verified on.

### Amendment (2026-12-25) — closing a carrier cancels its CI (#20517)

Carrier #20400 was closed at 16:49Z on 2026-12-24 and its Services CI ran until 20:29Z. Nothing reads that result, because a closed carrier is never judged again. `close_carrier`, the one function every settle path closes a carrier through, now also cancels the carrier's unfinished runs.

- **Scope.** Only after GitHub's answer says the PR is closed, and only `pull_request` runs that match both its head sha and its own `train/…` branch. A carrier that is still open, `main` and every other PR are out of reach even if they share a sha.
- **Failure.** A refused cancel, an unreadable run list, an outage or a missing token is a notice. The carrier stays closed, the tick goes on, and the CI runs to its end as before. There is no second attempt.
- **New permission.** The GitOps App is documented as lacking Actions access (`auto-deploy.yml`) and is not given any. The `settle` job's own `GITHUB_TOKEN` gets `actions: write`, valid for that job only. `CANCEL_RUNS_TOKEN` carries it to the script, which uses it only to list and cancel these runs. GitHub has no narrower scope: the same grant also covers the rest of the Actions write API, such as re-running, dispatching and deleting runs, disabling a workflow, and deleting artifacts, logs and caches. `settle` still executes nothing from a PR. The declaration gate refuses the grant in `build`, in `publish` or workflow-wide.

Cost: a carrier closed as red no longer finishes its remaining jobs, so its page shows cancelled jobs next to the failure that decided it.

### Amendment (2026-11-05) — the strict carrier: green strict-lane PRs ride one execution-free batch

**Context.** The strict lane serialises on main by construction: one update-branch, one full CI on the
combined head, one merge, then the next PR — a slot of about 2.4 h measured from reservation start to
merge (update-branch, CI restarted from zero, the stall and ceiling bounds). A strict PR's OWN CI, by
contrast, takes 3-25 min (a workflow or gate-script change does not rebuild the fleet). Measured over
the design window: 0.41 strict merges/h with 37 strict-lane PRs queued, so the queue was growing by
construction, and the train and fast lanes, which do not serialise, were starved of their turns by the
reservations in between (ADR-0360). Re-measured 2026-11-04T14:52Z..2026-11-05T14:52Z with the query
under *Measurement*: 32 merges to main, 14 of them strict (0.58/h), 9 train, 9 fast; 36 armed PRs open,
16 of them touching an executable `.github/` path.

**Decision.** Settle batches green, behind-main strict-lane PRs into ONE strict carrier over live main
and judges it exactly like one strict PR:

- **Built execution-free, by settle, with git only.** Each member's verified head is applied with
  `git merge-tree --write-tree` onto settle's own chain over live main and committed with
  `git commit-tree` and the train's member message (`merge-train: member #N`, `PR-Number`, `PR-Head`),
  so `parse_own_chain` and `merge_train_carrier` read it as they read a train. There is no build job, no
  generator run, no regeneration commit and no checkout of anything from a PR. The chain is pushed to
  `train/strict-<run_id>-<attempt>`, its tree recorded as the App's `merge-train/record` status, and a
  draft carrier PR labelled `merge-train` opened, so the ordinary PR CI runs on the combined head.
- **Judged like one strict PR.** On a later tick, the carrier's exact head must carry the record, be a
  chain of settle's own member commits only, and start at live main. Every required context and every
  declared extra gate green: the members merge individually, in order, each pinned to its verified head
  (`--match-head-commit`), with the `merge-train` status `strict lane: verified on strict carrier #N over
  main <sha>`; source intent and head are re-read before each merge, and a foreign merge stops the run.
  Red of N > 1: `bisect size N/2` on every member, nobody blamed; red of one (a member mid-bisect may
  ride alone): the culprit, with the fixed comment. Inconclusive (cancelled, a gate over budget or not
  evaluated): re-run once, then closed with no verdict. Red only on a context main is red on: no verdict.
  Main moved: rejected and rebuilt in the same tick. Pending holds the strict reservation (no
  update-branch, no fast merge, no train build) until the carrier head's CI stalls or passes the ceiling
  (`reservation_expired` on the head settle committed); then it closes with no verdict, nobody is blamed,
  and each member head leaves the carrier lane (`merge-train/strict-released`) for the update-branch
  path — so a member that removed the producer of a required context pends forever on the carrier and
  then meets the existing stall/ceiling/cooldown bounds, never a merge.
- **What never rides a strict carrier.** A member that needs regeneration — it touches a regen-inventory
  input or a declared derived output — because two members each regenerated for their own change are
  jointly stale: red together, green alone, forever. A member whose tree adds a symlink or gitlink, or
  whose path carries a control character (neither enters the strict list, and the builder refuses the
  tree as well). A member that conflicts with main (told once, as in the strict lane) or with the members
  ahead of it (dropped from this carrier without a notice; the next one takes it). A main-red fix (served
  alone). A member changing anything under `.github/workflows`, read from the merged trees and not the PR's
  file list: GitHub refuses a push of such a commit from an App token without the `workflows` permission,
  so it can only take the update-branch path. A refused push of any kind leaves the tick running and no
  carrier open. The cap is `STRICT_BATCH_CAP` (default 8).
- **No carrier overtakes the first in line.** The strict list is in serving order (expedited, then oldest).
  When its first eligible member can only take the update-branch path (a workflow change, a regeneration, a
  head released from a timed-out carrier), no carrier is built that tick and that member is served; behind
  members already applied it is simply skipped. Otherwise carriers would pass it until the eligible set
  ran out, and `merge-priority:expedite` would mean nothing for a workflow PR.
- **A judge member rides alone — the inverse rule, fail closed.** A strict member may be batched only
  when EVERY file it touches is under `.github/scripts/` AND is named by no workflow, action or
  `gates.yaml` entry on main — by full path or by bare basename (a script run as `"$DIR/name.sh"`),
  derived by two execution-free `git grep`s over main (`referenced_scripts`, memoised per base sha; a
  grep error is a sentinel that batches nothing). Everything else is a JUDGE path and rides ALONE: a
  strict carrier of one, verified exactly as today's update-branch head is, so it can never turn a
  co-member green — every workflow and action (editing `ci.yml` or a reusable workflow can neuter a
  required check), `gates.yaml`, `rules.yaml`, `CODEOWNERS`, the privileged and train code, and every
  script anything invokes (`run-gates.py`, which runs every gate, `agent-admission.py`, a dependency
  provisioner). Oldest first: a judge member that is the oldest eligible one is the whole carrier,
  otherwise it waits. **Measured honestly 2026-11-05 on `origin/main`:** 540 script paths and 780 bare
  basenames are referenced; **96 of 637** files under `.github/scripts/` are unreferenced and so
  batchable; of the live queue (33 armed, 12 strict-lane) **0 are batchable** — every queued strict PR
  touches a workflow, a gate declaration or an invoked script and rides alone. Under this rule the
  carrier's gain on today's queue is therefore nil; what it buys is the mechanism (and a one-member
  carrier judged over live main instead of an update-branch commit) and the batching of the
  unreferenced-script tail when it queues. Widening the batchable set is a separate decision, to be
  taken against this measurement, not assumed.
- **Residual, documented.** `gates.yaml` entries whose `selftest:` is a `unittest discover`-style
  glob run every matching test on the COMBINED head, including a batched unreferenced test: the same
  trust as a batched `check-*.py` (ADR amendment 2026-10-24) — judged with the code it judges, and
  able only to make a verdict redder. And when a member touches `gates.yaml`, the merged file's `- id:` set (a
  line scan, no YAML parse under `python3 -I -S`) must equal the union of main's and every member's; a
  gate id lost in the merge would retire a gate for the members riding with it, so that member is
  skipped (it takes today's update-branch path, where main's own gates judge it) and the rest ride.
- **Members merge sequentially, pinned; a stop lands a verified prefix.** Each member is squash-merged in
  carrier order with its head pinned; source intent, head and "main is still where the last merge left
  it" are re-read before each one. A stop mid-loop (a member pushed or disarmed, a foreign merge, a
  refused merge) leaves main at a PREFIX of the carrier — every merged member was verified in that prefix
  by the carrier's CI (the carrier tree at step k contains exactly members 1..k) — and the rest are
  rebatched over the new main. The carrier was built with `merge-tree` over the member heads and main
  moves by GitHub's squash of the same heads; the two are assumed to agree, and after the last member
  settle checks it: main's tree must equal the carrier's tree, else it is told and no further strict
  carrier is built that tick (the next tick reads main afresh). A mismatch blames nobody — every merged
  member was verified — it only withdraws the base assumption for the next batch.
- **Lane semantics unchanged.** The member status starts with `strict lane:`, so `last_merge_was_strict`
  still opens the train's and the fast lane's turns after it (TRAIN_TURN_S, FAST_TURN_S). No carrier of
  either kind is built while a strict carrier is open; the strict carrier is not built while a holder,
  a train carrier, a main-red context, an owed turn or a green current strict PR exists. Settle and
  publish keep running `origin/main`'s script. `--check-declaration` now requires settle to carry the
  cap and to name the carrier from its own run id and attempt.

**Security.** The invariant is unchanged: the App token never shares a runner with PR data being
processed by code, and the privileged job acts only on trees it derived with execution-free git. A
strict carrier is derived by exactly the operations publish already uses to re-derive a train
(merge-tree, commit-tree) and, having no regeneration commit, needs none of the generator argument. The
members are judged on the combined head by the same CI, pinned by the same chain and record, and merged
by the same pinned merge as before. What changes is only the observation window between merges: before,
each strict PR was observed alone on a head that contained main; now up to `STRICT_BATCH_CAP` are
observed together — and no member that can change what judges them (a judge path) is ever among them:
it rides alone. A member's effect on a co-member's verdict is therefore content only, resolved by bisect,
with the gates.yaml id-union guard as defence in depth. A member that could not be judged in isolation before (symlink, control
character, a code path in the generator runner) still cannot ride.

**Rollback.** `MERGE_TRAIN_STRICT_BATCH_CAP: "1"` in `merge-train.yml` (or `--strict-batch-cap 1`): no
strict carrier is built and the strict lane behaves exactly as before this amendment; an open strict
carrier is still judged and closed by the next settle.

**Measurement.** Strict merges per hour, pinned:
`gh pr list -R JiRaska/open-bank-oss --state merged --search "merged:>=<ISO-Z> base:main" --limit 200
--json number,headRefOid` and, per head, `gh api repos/JiRaska/open-bank-oss/commits/<head>/statuses
--jq '[.[]|select(.context=="merge-train")][0].description'` counted by prefix (`strict lane:`,
`verified on train`, `fast lane`), divided by the window in hours (24 h above). Queue: `gh pr list
--state open --base main --json number,autoMergeRequest,isDraft,files`, armed and non-draft, with a file
under `.github/{workflows,actions,scripts,gates}/` (the `files` field caps at 100 per PR, so this is a
lower bound). Success is strict merges/h rising above the 0.41-0.58/h baseline with the queue falling,
and `strict_batch` sizes in the settle logs above 1; a strict carrier closed `expired` or `rejected`
more often than merged is the signal to read the logs before touching the cap.

### Amendment (2026-10-24) — reviewed gate code rides a train, never with a regeneration commit (#13400)

`.github/scripts/check-*.py` and `.github/scripts/check-*.sh` leave the strict lane (allow-list `GATE_CODE_GLOBS`; any other `.github/` path stays strict). `.github/gates/gates.yaml` was in that list and left it again (#13837): it declares every gate's `run`, `selftest`, `mode`, `when` and `budget_seconds`, so a PR could retire a privileged gate by editing its declaration rather than its script. Separating a privileged entry's edit from an ordinary one needs a YAML parse, which the privileged jobs cannot do under `python3 -I -S` without a hand-rolled parser, so every `gates.yaml` change takes the strict lane. A carrier's CI runs the combined head, so a gate change is judged with the code it judges, as in the strict lane, and bisect isolates a culprit. The one strict-lane property a train lacked is that main's gates prove the regeneration commit, so a train carrying gate code carries no regeneration commit: build keeps the oldest member's class and defers the other without a notice, and publish rejects the mix. Check scripts that prove a derived output, run in the pinned extra gate's workflow, or judge a carrier or the merge contract stay strict (`PRIVILEGED_GATE_CODE`, re-derived from the tree by the self-test). Gate code next to a symlink or gitlink never rides; generators see main's copy of gate code during regeneration; and scanner suppression files (`.gitleaksignore`, `.gitleaks.toml`, `.trivyignore`, `.semgrep*`) take the strict lane.

### Amendment (2026-11-09) — speculative stacking: the train carrier runs over a running strict holder

Only one thing verified over main at a time: a train carrier or a strict holder. Measured 2026-11-09: a train carrier's CI takes about 45-50 min (full-fleet build), a strict holder's update-branch plus full CI about 90 min, and the two serialized — at 16:18Z seven strict PRs waited behind one reservation while a 2-member carrier ran, and nothing merged from 15:31 to 16:18Z. The bounded deferral overlaps them, but by letting the carrier pre-empt the holder; green carrier #15368 was instead voided by strict #15295's merge and rebuilt (#15369, about 45 min lost). A parallel lane during a reservation was rejected once (#14493) as an inactive path with no measured need, and because a fast merge during a reservation forces the holder to redo its CI. Stacking answers both: it is the common case, and nothing merges before the holder.

While a strict holder H is reserved and its CI runs on an up-to-date head h (h contains live main, required contexts pending, none failed, never released, main not red), settle opens a stacking window instead of the deferral window. Build is unchanged: it builds over main with main's generators. Publish re-derives and verifies that chain over main exactly as before, then re-applies its own commits onto h with `git merge-tree --write-tree --merge-base` (no execution, no regeneration commit, no member already in h, no new symlink or gitlink), pushes that chain, and records `merge-train/stacked-carrier` on h naming the carrier branch. Publish re-validates the window from live data and never trusts settle's values; if stacking is refused it records the refusal on h and falls back to the bounded deferral over main, unless h already yielded once.

Settle judges a stacked carrier before its own CI verdict is read. While H has no verdict the carrier waits — green or red, it is never merged, blamed or bisected, and it does not hold the strict lane, so H still merges. If H fails, its head moves, it closes, is disarmed or made a draft, its reservation is released, or the carrier outlives the reservation ceiling, the carrier is closed with no verdict and nobody is blamed. Once H has merged (`merged_at`), the carrier is accepted only if `tree(main) == tree(h)` (the squash of an up-to-date head), read with git on live main. Its CI then verified main-after-H, so its members merge in order, pinned to their heads, without a rebuild. Before anything merges, each member's squash is predicted execution-free (`git merge-tree --write-tree` of its head over the tree before it) and must equal the corresponding verified stacked tree, or the carrier is closed with no verdict and nothing merges; the prediction is repeated over the exact main each merge lands on, and after each squash main's tree is compared again, stopping with an alert status on main if it ever differs. A stacked carrier is accepted green or not at all: a red one is closed with no verdict even after H merged, because its members were regenerated over main and never over h, so the next tick rebuilds over main and only that carrier may blame or bisect. A tree mismatch rejects it as "main moved". If the next holder is already running over main-after-H when the carrier merges, the merge pre-empts it, so it is recorded as that holder's one deferral; a holder that already yielded once makes the carrier rejected instead. Publish marks the carrier's own head as stacked, so a carrier settle cannot read is held, never judged as an ordinary carrier. Bounds: one stacked carrier per holder head (the marker in any state), only one carrier of any kind open, none in shadow mode, none over a holder behind main or while main is red, and the ADR-0343 "pre-empted at most once" bound is unchanged because stacking never pre-empts. Switch: `MERGE_TRAIN_SPECULATIVE_STACK`, on by default; `"false"` restores the bounded deferral exactly.

Addendum (2026-11-05, #14888): test code under `.github/` — a Python file whose BASENAME is test-shaped (`test-*.py`, `test_*.py`, `*_test.py`), never under workflows, actions or agent prompts — rides a train as gate code, under every gate-code rule above. The basename is the whole rule: there is deliberately no directory-wide `tests/` rule, because a non-test helper under such a directory (`conftest.py`, `__init__.py`, a helper module) can be imported by a privileged gate script or run by the extra-gate workflow and must stay strict (security review). A gate's `selftest:` runs a test on the combined head exactly as it runs a check script, and a test can only make a verdict redder. A test that ANY workflow or `gates.yaml` on main runs by name stays strict — it executes with that workflow's or gate's permissions — and that set is DERIVED, not hand-kept: one execution-free `git grep` over main's `.github/workflows/` and `gates.yaml` (`referenced_tests`, 67 paths on 2026-11-05; unreadable = every test-shaped path strict), consulted by `Untrainable` in settle and build. Tests that exercise the train, a carrier, the merge policy or the ruleset, or that a privileged script names or imports, are pinned in `PRIVILEGED_GATE_CODE` as well; the self-test's drift guard reads every workflow, `gates.yaml`, the test scripts and the privileged scripts' own references, and fails when any of that kind would ride.

### Amendment (2026-11-13) — PROPOSED: the expedite lane, a second carrier that does not wait for the one in flight

**Status: proposed.** The implementation is a separate PR (tracked in #15979) and stays off behind its switch until this text is accepted.

Measured 2026-11-08..13. `merge-priority:expedite` reorders candidates (`serving_order`) but cannot overtake a carrier that is already open, because the bound "only one carrier of any kind open" (speculative-stacking amendment above) holds for every lane. On the 16 merged expedite PRs, label-to-merge was p50 70 min, p90 227 min, max 340 min, against p50 74 min for a random sample of 30 non-expedite train merges (queries: `gh pr list --state merged --search "merged:>=2026-11-08"`, then `repos/{repo}/issues/{n}/timeline` per PR). The median did not move. Carriers themselves are not the cost: 183 carriers in the same window lived p50 14 min, p90 40 min. In 133 sampled settle ticks (every sixth successful `merge-train.yml` run), 87 reported `in_flight: True` and built nothing, one bisected, and one named a culprit. #15302 shows the shape: it was `CANDIDATE armed + all required green` on every tick from 06:36Z to 09:01Z on 2026-11-09, behind another carrier that went stale on `main moved since publish` and then a rejected publish. It merged at 09:25Z, 24 min after its own carrier was published.

Decision (proposed):

- **One expedite carrier, beside the ordinary one.** When an armed, green candidate carries the label and exactly one ordinary, unstacked train carrier is running, settle may let build and publish open a second carrier over live main. That carrier holds that PR as its only member and does not already ride the running one. It is an ordinary `train/<run>-<attempt>` carrier, judged by every rule above (members, extra gates, fresh owner approval on the exact head). It is marked only by the App's `merge-train/expedite-carrier` status on its head, because the branch shape is pinned in `merge_train_carrier.py`, `check-security-checklist.py` and `security.yml`. Never more than one expedite carrier is open, and never more than two carriers in total. Publish re-validates every one of these conditions from live data and never trusts settle's window.
- **It merges first, and the other carrier pays.** Settle judges expedite carriers first, so a green one merges in that tick before the carrier it overtook. That carrier is then over a stale main, is closed as `main moved` with no verdict and nobody blamed (existing rule), and is rebuilt on the next tick. The lane never opens beside a strict reservation, a strict carrier or a stacked carrier, so a strict holder is never pre-empted by it, and the pre-empted-at-most-once bound is untouched.
- **Red is the PR's own.** A one-member carrier needs no bisect. When it is red, the member is the culprit, it drops back to the ordinary lane, and the label is ignored for that head.
- **Bounded waste, because the label is a policy and not an identity.** Agents run under the owner's token (`EXPEDITE_LABEL` comment), so the train cannot tell who applied the label. The bounds are mechanical instead: at most `MERGE_TRAIN_EXPEDITE_DAILY_CAP` expedite carriers per UTC day (proposed 6; the window above had 16 expedite merges in 5 days), counted from the carrier marker on closed PRs, and beyond that the label falls back to ordering only. Each overtaken carrier costs one CI run. At the cap that is at most 6 extra carrier runs a day, against roughly 37 carriers a day today.
- **Red main is unchanged.** A red main already serves its fixes first and alone (`train: none while main ... is red`), and the expedite lane does not run while main is red.
- **Switch.** `MERGE_TRAIN_EXPEDITE_LANE` (off by default) and `MERGE_TRAIN_EXPEDITE_DAILY_CAP`. Before the lane is enabled, the self-test covers: no window with the lane off; a third carrier refused while an expedite carrier is open; the overtaken carrier closed as `main moved` without blame and then rebuilt; the cap; an unreadable daily count failing closed; a PR that already rides the running carrier; and no window beside a running strict reservation.

What it does not fix: throughput. One carrier at a time remains the ceiling of the ordinary lane, and the stacked-carrier switch stays off until its carrier resolver knows the holder base (#15772). Expected effect, to measure after enabling: expedite label-to-merge p50 under 30 min with the same query.

### Amendment (2026-11-14) — a main-red fix pre-empts a strict reservation that is still in CI

Observed twice on 2026-11-13/14: main went red on `Validate manifests`, a green PR fixing it was classified `fix ... served first, alone`, and in the same tick was held behind `main reserved for strict-lane #<n>` — a `.github`/gates PR that happened to be armed, holding main while its own CI ran (30-60 min, restarted whenever main moved). Since the 2026-11-13 change that gives no train a turn while main is red, nothing else moved either. #15991 waited behind #16005 and #16009 (~13:40-15:56Z); #16096 waited behind #15976 (~09:43Z).

Decision: while main is red and at least one green strict-lane PR is a fix (`strict_fixes`, the same test that ranks fixes first), a reservation whose holder is not a fix and whose CI is still PENDING does not hold main (`strict_reservation`). The pre-empting set is every green fix plus every fix whose combined head is in CI (`fix_head_state` marks it; `strict_fixes` lists only green PRs, so without this a lone fix would hand main back the moment its own CI started), and that set also ranks first for the reservation. A green fix the App has already told conflicts with, or was refused update-branch over, THIS main pre-empts nothing, since it would free main for nobody. The fix is then update-branched and becomes the holder on its combined head, as before. Precedence on a red main is therefore: a GREEN holder (it merges this tick, never interrupted) > a fix > a non-fix reservation still in CI. The pre-empted PR is not released and gets no `strict-released` marker: its CI keeps running, it simply holds nothing while the fix is served, and once main is green it competes for main as any strict PR does (behind main after the fix merges, so update-branched again). What qualifies as a fix is unchanged here; narrowing that test (a fix must have run the failing job on its head, #16013 / #16006) applies to pre-emption automatically, because pre-emption reads the same `strict_fixes` set. A strict carrier already open is unaffected.

### Amendment (2026-11-14) — a pure gates.yaml append rides a train

#13837 put every `gates.yaml` change in the strict lane. Its reason was that one edit can retire or weaken a privileged gate without touching that gate's script, and settle cannot tell such an edit apart because it has no YAML parser. That reason does not apply to an append. Measured on 40 merged non-bot PRs from 2026-11-10..13: 15 took the strict lane, where the wait from arm to merge was p50 5.3 h against 1.4 h on the train. 8 of those 15 changed `gates.yaml`, nearly all to add a gate next to its new `check-*.py`, which is gate code that already rides.

A member qualifies when its `gates.yaml` (merge-base against verified head) is the old file plus whole new entries only. This is decided by text, with `gates_append_problem`:
- every existing `  - id:` block is byte-identical and in the same order;
- the text before the first entry is unchanged;
- every new id is unused, both on main and in the file;
- every line of a new entry is indented under it, so no top-level key can be added;
- no new line defines a YAML anchor, which could redefine an alias that a later entry already reads.
- the new entry uses only keys the file already uses, never `env:`, never a second `id:`, and a plain, unquoted id;
- its only executable fields, `run:` and `selftest:`, contain nothing but one plain call per line, `python3 <script>.py` or `bash <script>.sh`, with plain arguments. Each script is a canonical path under `.github/scripts/` that is trainable gate or test code, never privileged gate code. A free shell line would run inside the judging shard beside the existing gates and could rewrite a privileged gate's script on the shared tree before that gate runs. That finding came from the review of #16109.

Anything else returns a reason, and the member stays in the strict lane as before.

The rule is checked three times: in settle on the member's own diff, at build over the train built so far (so two appends in one train stack), and again at publish, where anything beyond a pure append is a member fault. An appended member counts as gate code, so it never shares a train with a regeneration commit. `.github/` stays protected from the fast lane.

### Amendment (2026-11-15) — disjoint judge members share a strict carrier; verdict configuration still rides alone

Observed 2026-11-14/15 overnight: six strict-lane PRs were queued at once, and the train log showed each strict carrier holding a single member (for example `strict carrier #16251: CI running — it holds the strict reservation` while `#16186 strict behind main, not updated: a strict carrier is open over main`). The strict carrier from the 2026-11-05 amendment batches only *non-judge* members. Under the inverse rule of `judge_path`, any path outside an unreferenced `.github/scripts/` file makes a PR a judge member, so a PR that also touches service code or docs rode alone, one PR per ~30-40 min carrier with fast-lane trains held behind it.

Judge members are now split in two.

- **A configuration judge rides alone, exactly as before.** This is any judge path outside the shareable allow-list (`config_judge_path`). The allow-list holds only Kotlin/Java sources and tests (`src/main` or `src/test`) of a **leaf service module**, as computed by `shareable_modules`:
  - an `openbank-*` module that no `*.gradle.kts` outside settings depends on via `project(":…")`;
  - whose name marks no library, analysis, rule, governance, contract, infra or test module.

  A module is also excluded when it is either end of a cross-module test read. The test is an `../openbank-<m>` or `"openbank-<m>/` reference under `*/src/test/` on the base tree. For example, campaign-service's `HasActiveConsentScopeProducerPinTest` reads consent-service's source. Such a test judges another module's code, so a member relaxing it and a member changing the pinned source are module-disjoint and still one judges the other. Self-test (25) covers this case.

  The scan fails closed. A cross-module read is *any* `openbank-<m>` token in a test that names another existing module. A test that climbs out of its module (`parentFile`, a `..` segment, `rootDir`/`rootProject`/`projectDir`, `user.dir`) makes its module non-shareable even though the target can't be read off the line: the reader then rides alone, and a reader riding alone is never batched with what it reads. A member whose *own* changed tests reach outside their module rides alone too (`member_test_reaches_out`, checked on the member's head), because the base-tree scan cannot see a read the member itself adds. The cost is measured: on main at the time of writing, 4 modules remain shareable. Self-tests (26) and (27) cover this. Both scans cover every test-shaped source set (`src/*[Tt]est*`: `test`, `integrationTest`, `testFixtures`, …). They match `.parent` portably: `\b` silently matches nothing in BSD `git grep -E`. A line the scan cannot parse makes every module non-shareable. Self-test (28) covers a member-added `.parent.parent` climb. Only production sources (`src/main/kotlin|java`) are shareable at all: every test-shaped file, fixture or resource is configuration and rides alone, so an incomplete climb pattern can only miss a *production* read. The scans use `git grep -z` and parse the NUL-separated path, so a file name containing `:` cannot shift the fields; the climb scan is case-insensitive.

  These therefore never qualify: `build-logic`, `buildSrc`, every `openbank-libs*` module, `openbank-libs-detekt-rules` (checkers written in Kotlin), consumed client and service modules, every `docs/` file, every `.github/` path, any hidden or `..` segment, and any module a member adds. Members of a carrier holding a judge member must also be **module-disjoint** (`disjoint_key`: the top-level module, or the full path under `.github/`). Diff-scoped gates read a carrier's *union* diff, so a companion file — a threat model, an ADR, a test in the same module — in one member must not satisfy a gate for another member's code. Allow-listed code is not inert to gates. Gates read it, and some judge it by what else the diff contains. Safety rests on two things: no allow-listed file *defines* a rule (no rule module, no build logic, no doc a gate reads as evidence), and no two members share a module, so no gate can pair one member's file with another member's code. The first two revisions of this amendment used a deny-list and then admitted docs and lib modules. Both re-reviews of #16290 showed the masking that followed: a relaxing detekt rule, and a companion threat model.
- **The train's own code also rides alone.** That set is derived by `train_code_paths`, never hand-listed: every `.github/scripts` or `.github/workflows` file named `merge-train*` / `merge_train*`, plus every `.github/scripts` module that `merge-train.py` imports, read from main's tree.
- **Every other judge member may share a carrier.** That means a member that is judge only because it also changes service code, docs or other paths no gate reads as configuration. Two conditions apply:
  - every member's changed path set must be pairwise disjoint from every other member's. The set is read from the trees: merge-base to verified head, `--no-renames`. A set git cannot read shares nothing.
  - the carrier holds at most `MERGE_TRAIN_STRICT_JUDGE_BATCH_CAP` members (default 4). `1` restores "every judge member rides alone".
- **Workflow members** still take update-branch, because the App cannot push `.github/workflows/`. Every existing refusal still applies to every member.

**Why configuration judges must ride alone.** Batching them is *not* equivalent to serial processing. The strict lane serves oldest first, so an older member B is judged under main's configuration before a newer J lands.
- *Relaxing:* if J relaxes the checker that fails B, then a carrier [B, J] is green, both merge, and nothing bisects a green carrier. B's defect is masked. Serially, B would have been named first.
- *Tightening:* if J tightens a check that B passes alone, then [B, J] is red while each half is green alone.

Both cases are self-tests: (20) relaxing and (21) tightening. Both fail against the builder of #16290's first revision, and the new builder refuses to batch either pair. File disjointness cannot prevent either case, because J changes a *different* file from the one the verdict concerns.

**Why disjoint files are sufficient for the rest.** A member in the shared class changes nothing that configures a verdict. So every member in such a carrier is judged under the same configuration it would meet serially: main's own configuration, plus nothing any co-member changes. The one thing that differs from serial processing is that co-members' *code* is present together. Module-disjoint path sets guarantee three things about that:
- the combined tree is exactly the union of the reviewed diffs, and no file mixes two members' hunks;
- the carrier's verdict is the verdict of main's final state after its last merge, which the post-merge tree-equality check already enforces;
- a red carrier bisects into sub-batches that still share nothing.

A carrier red only in combination (each half green alone) is resolved by the existing machinery: the first half merges, then the second half is rebuilt over the new main, which now holds the first, and re-verified there. Red again, its member is named. Nothing red reaches main; self-test (18b). As with fast trains and non-judge strict carriers, the intermediate trees between members' merges are not verified individually.

Unchanged: the #15882 invariants (no member-move batch loss, no fast-path race against a carrier), the main-red rules (#16020, #16105) and the #16180 lane-fairness turn. They decide *whether* a strict carrier is built in a tick, and this amendment changes only *which members* it holds.

Self-tests:
- (2): referenced checkers ride alone at the default cap.
- (16): three disjoint shared-class judges form one carrier and all merge. This fails on the pre-amendment builder.
- (16b): the cap of 4 holds.
- (17): judge members that share a path are never batched.
- (17b): a judge member sharing a path with a non-judge member ahead of it waits, and the carrier of the non-judge members is asserted to exist.
- (18): a red member is isolated and the others merge.
- (18b): red only in combination.
- (19): the fast lane is served once the carrier has merged.
- (20) and (21): the relaxing and tightening checker pairs; (22) a relaxing detekt rule; (23) a companion threat model; (24) companions in one module.
- `config_judge_path` (including `.gitleaksignore`, `.semgrep.yml`, `application.yaml`, a root dotfile and a `..` path) and `train_code_paths` are pinned against both the synthetic tree and the real one.

### Amendment (2026-11-19) — an owner-applied urgent label takes the strict reservation

Observed 2026-11-19: #16835, a workflow change routing PR builds to a new runner pool, was green on every required check and up to date with `main`, and could not merge for hours. `main-protection` requires the `merge-train` status, which only the train posts. The strict lane serves one PR at a time, expedited first and then oldest, and reserves `main` for the current holder (#16760). About 15 strict PRs were queued. `merge-priority:expedite` only reorders that queue, and its carrier lane does not apply to strict members. Only a fix for a red `main` pre-empted.

Decision: a label `merge-priority:urgent`.

- **Who may apply it: policy plus a local hook, not identity.** The train admits the label only when the latest `labeled` event for it (issue events API) has the repository owner as actor. That check is kept, and it fails closed on unreadable events, but it cannot separate the owner from an agent: agents here act through the owner's own `gh` token, so an agent-applied label reads as the owner's. The control that can separate them is local: a PreToolUse hook, kept in the operator's private agent configuration and effective only once registered there, denies any command that writes this label (`gh pr|issue edit --add-label`, `gh pr|issue create --label`, `gh api …/labels`, `curl` to the labels API, `gh label create|edit`). A command built to dodge its patterns, or a session without the hook, is not stopped. The daily cap is what bounds the damage then.
- **Capped from authoritative events.** At most `MERGE_TRAIN_URGENT_DAILY_CAP` (default 2) distinct PRs may receive an owner `labeled merge-priority:urgent` event within the current UTC day. These are enumerated from the repository issue-event stream, never from search. Removing the label afterwards does not uncount a grant, re-applying it to the same PR counts once, and there is no index lag. A grant lasts its UTC day: a PR labelled yesterday must be relabelled, and that relabel spends today's cap. An enumeration that fails or does not reach back to the start of the day admits nothing.
- **Pre-emption.** An admitted, green urgent PR that merges cleanly with live `main` (`git merge-tree`, checked before pre-empting, so a conflicting urgent PR never spends a holder's yield) takes the reservation at the next tick. A non-urgent holder whose CI is still running yields, and the App marks its head `merge-train/urgent-preempted`. A head yields at most once. While the urgent PR's up-to-date head is in CI, a marked head neither holds nor times out, so it is never blamed. Afterwards it keeps its oldest-first place among the non-urgent PRs. A green holder merges in its tick and is never interrupted.
- **Bounded priority.** An urgent PR outranks the train's and the fast lane's turns only in a tick in which the strict lane can actually serve it: green, servable over this `main`, and, when up to date, with no carrier in flight (`urgent_pick`). In that case it is served by update-branch rather than batched into a strict carrier. The first such tick stamps its head `merge-train/urgent-since`. If the head is still outranking the other lanes `URGENT_PATIENCE_S` (60 min) later, because source intent changed, the merge was refused or a carrier stayed in flight, its urgent priority is dropped for that head (`merge-train/urgent-dropped`, plus one comment). It then continues as an ordinary strict PR. 60 min is two `TRAIN_TURN_S` and covers one carrier finishing; a green urgent PR that progresses leaves that state within one or two ticks.
- **Safety unchanged.** The urgent PR merges only through the ordinary strict-lane merge: green required checks on a head containing exact `main`, with the status and the merge pinned to that head.
- **Ordering with main red.** Every fix (the relevant fix first, then the others) precedes every urgent PR. A non-fix urgent PR pre-empts nothing and is not updated onto a red `main`. An urgent PR that is itself a fix leads the fixes of its rank.

Self-tests (`urgent_strict_self_test`). Each guard was removed in turn (19 mutants: main-red guard, `urgent_yield` and its call, the fast-lane and carrier skips, the marker call and post, both fail-closed reads of each events API, the merge-tree check, the starvation drop, the carrier-in-flight test, the cap, the day rule, the owner actor, removed-label counting, once per head, and the not-blamed skip) and every mutant fails at least one case. The hook has its own suite (9 write forms denied, 4 read forms allowed), and an inert hook fails 9 of its cases.

### Amendment (2026-11-21) — strict-lane aging, and stacking read as a guarded variable

Observed 2026-11-21: back-to-back fast carriers kept `in_flight` true. The strict lane yields to an in-flight carrier, so it yielded every tick, and green, armed strict PRs starved for 30 minutes and more.

Decision: a strict candidate that has been continuously green and armed, and unserved, for `MERGE_TRAIN_STRICT_AGING_S` is aged. That is the default 1800 s, deliberately on. `0` turns aging off and is the rollback; any other value must be in [600, 14400]. When an aged candidate exists and no strict carrier or reservation exists, two things happen:

- **The turn is taken back.** If the strict lane is yielding because the train's or the fast lane's turn after a strict merge is still open, the aged PR takes that turn back. The strict lane then serves it in the same tick, by update-branch or a strict carrier. Holding the carrier while the strict lane yields would leave both lanes idle until the turn expired.
- **No new carriers.** Otherwise settle publishes no NEW fast or expedite carrier. The aged-candidate check runs only in ticks that would publish one or are yielding a turn, so a quiet tick spends no API reads on it.

- **Nothing in flight is touched.** Carriers already running are judged as usual and never cancelled. The strict lane takes the reservation on the tick after they settle.
- **Measured from live data.** The wait runs from the later of the head's green time (its last required check completing) and its armed time (latest `auto_merge_enabled`). Both are re-derived from the live API every tick, with no stored state.
- **Fails open.** If either time cannot be read (any API error included), there is no hold, and the miss is logged. A required context that reports skipped or neutral has no green time either, so it also gives no hold.
- **Bounded per head.** One head holds carriers for at most `MERGE_TRAIN_STRICT_AGING_MAX_HOLD_S` past its threshold (default 3600, validated in [600, 14400]). After that it is released and logged, so one unservable head cannot stall the fast lane. There is also a global budget: the hold, counted from the later of its earliest start (released heads included) and the last train-carrier merge, lasts at most the same `MERGE_TRAIN_STRICT_AGING_MAX_HOLD_S` in total. A rotation of aged heads therefore cannot starve the fast lane either.
- **Exemptions.** Nothing is held while `main` is red, so the red-main fix and deploy-fix lanes are never delayed. Urgent PRs, which pre-empt on their own, are not aged.
- **Ordering.** The hold is decided before the expedite window, so a held tick never opens a window. The summary records `strict-aging hold: #N waited Xs`.
- **Direction.** This is the opposite of #16736. It stops new carriers and never lets a carrier jump a strict PR.

Same change: `MERGE_TRAIN_SPECULATIVE_STACK` is read from a repo variable (`vars.X || 'false'`). It is GUARDED per ADR-0389: only `true`/`false` are accepted, and anything else becomes `false` with a `::warning::`. Settle logs the effective value every tick, plus a prominent notice whenever it is `true`, because the last time it was on it made the money-path checklist gate fail closed (#15772).

Self-tests: unit cases for the threshold boundary, lifting once a reservation is taken, failing open, the hold budget, red `main` and the expedite window. End-to-end settle ticks go through `build_parser` and `settle_from_args` with the real validated knob values: an aged strict PR holds and a young one does not, and with the knobs unset settle behaves exactly as before. Removing the hold, the budget or the red-`main` exemption makes cases fail.
### Amendment (2026-11-21) — an owner hotfix lane through native auto-merge

Context: even with `merge-priority:urgent`, an owner-blessed fix waits for the strict lane or a carrier cycle. Nothing about the ruleset requires that wait: `main-protection` requires the required checks plus `merge-train`, and GitHub's strict up-to-date rule already pins any merge to a head containing exact `main` (#17006).

Decision: a label `merge-priority:hotfix`. Settle posts `merge-train` success on the PR's CURRENT head itself, and GitHub's native auto-merge merges it. No carrier is built, and the ruleset and its bypass list are unchanged. Nothing in the lane uses an override.

- **Who.** The lane admits the label only when the latest `labeled` timeline event for it has the repository owner as actor. This is the same check `merge-priority:urgent` uses (`urgent_refusal`), with the same caveat: agents act through the owner's token, so the local hook and the daily cap are what bound an agent-applied label.
- **Per head, from server-side evidence.** The label event's `created_at` must be later than the time the current head arrived on the PR branch. That arrival time is the earliest check suite GitHub created for that sha on that branch. Commit dates are author-controlled and timeline order is not a trust boundary, so neither is used. If the arrival time cannot be determined, the PR is ineligible. A push after the label makes the PR ineligible until it is relabelled, with one exception: the train's own update-branch merge. That exception holds only when GitHub resolves the merge's author to the branch-updater (or GitOps) App, the commit is web-flow-committed and verified, its first parent is the previous head, its second parent is on live `main`, and its tree equals `git merge-tree` of the two. The lane walks back through at most five such merges.
- **Binding.** The first grant binds the label event to the head it was made on, recorded in the App's grant comment. On every later tick the current head must be that sha, or be reachable from it only through the train's verified update merges. Any `head_ref_force_pushed` or `head_ref_restored` after the label refuses, including a push back to the granted sha. So does any commit after the label that is not such an update merge. When the head leaves the bound sha, the grant is withdrawn on both shas. Suites count only when they come from this repository's own branch; a fork branch with the same name is ignored. Revocation does not depend on how far an eligibility check got. Every tick, and even with the cap at 0, the train runs a sweep over every open PR: draft, disarmed and unfetchable PRs included. In that sweep, every head the App has ever recorded a grant for loses it unless it is that PR's current head and was granted again in the same tick. The marker is set to failure and `merge-train` to pending. Removing the label is covered by the same sweep. Accepted residual: if someone pushes away from a granted sha and back again within one tick, native auto-merge may act on the still-standing success before the sweep runs. Only a sha the owner granted can merge that way. Withdrawing at the end of every granting tick would close the gap, but the lane would then never merge, because auto-merge needs time.
- **Gate parity.** The lane bypasses only batching. A hotfix must be admitted by settle's own per-head verdict on that exact head in that tick: `live_candidates` (path refusal, admission on the live body, `qualifies` with the member contexts and extra gates, special paths) or the strict lane's green. The required checks are then re-read with the merge guard. A head granted earlier that fails any condition later has its grant withdrawn: the marker is set to failure and `merge-train` to pending.
- **Conditions, re-checked every tick.** The PR is open and not a draft, with native auto-merge armed (the train never arms). Every required check is green on that head, the head contains live `main`, and the grant falls within `MERGE_TRAIN_HOTFIX_DAILY_CAP`. The cap is a repo variable, default 2, validated as an int in [0, 20] like the other knobs, and counts distinct owner-labelled PRs per UTC day from repository issue events. `0` turns the lane off and is the rollback. While `main` is red, only `fix`/`security` titles are eligible.
- **Exclusion.** A hotfix touching `.github/**` gets no success while a strict carrier or an urgent reservation is in flight: a native merge moving `main` would invalidate a verdict judged over exact `main`, possibly on the rules being judged. A hotfix outside `.github/**` may merge beside an ordinary carrier, which is then rebuilt with no verdict (as with expedite).
- **Isolation.** A granted head carries the App marker `merge-train/hotfix-granted`. It is dropped from batching, the fast lane and the strict lane in that tick and in every later one, until the head changes.
- **Audit and self-disable.** Every grant is logged in the settle summary with the PR, head, actor and label event id, and is recorded in one App comment holding the head and the judged `main`. The next tick verifies each PR granted today or yesterday (UTC), so a grant just before midnight is still audited. It checks that the merged head equals the marked head and that the merge commit's first parent equals the judged `main`. On a mismatch the App posts one incident comment and disables the lane for the rest of the UTC day. Unreadable verification inputs disable it for that tick.

Self-tests (`hotfix_lane_self_test`, plus end-to-end settle ticks through `build_parser` and `settle_from_args` with the real validated knob values) cover the grant path and these must-FAIL cases: a backdated commit pushed after the label, an undeterminable arrival time, an update merge with extra content or by another actor, a body refused at admission, a path refused by the train, a red guard, a check green at grant and red one tick later (the grant is withdrawn), a label applied by a non-owner, a later relabel by a non-owner, a label followed by a push or a force-push, a timeline that does not reach the head, a timeline API error, an exhausted cap, cap 0, a failed grant enumeration, yesterday's label, `.github` during a strict carrier or an urgent reservation, red `main` with a `feat` type, a head behind `main`, non-green checks, unarmed or draft PRs, and post-merge parent or head mismatches and unreadable verification inputs, each of which disables the lane. Removing the owner-actor check makes the non-owner cases fail.


## Rollout

**Phase 0 — shadow (this PR, default).** `MERGE_TRAIN_SHADOW=true` in the workflow `env`. The
train builds, verifies and posts `merge-train` statuses, but **never merges**; because nothing
merges, a green train is rebuilt on the next tick, so shadow measures verdicts and bisect
behaviour, not throughput; strict stays on and
nothing requires the context yet. Expected observation: the status appears on armed green PRs,
the train carrier PRs come and go, culprits get comments. Two weeks of shadow is the measurement
that decides phase 1: how many trains went red, how many members were bisected out, and whether
any merge the shadow train would have made disagrees with what strict mode eventually let land.

**Phase 1 — flip.** Requires: (a) shadow has shown the status landing on every armed green PR,
(b) `ruleset-context-parity` is green with `merge-train` present in the required set,
(c) the owner runs the commands below, (d) the workflow `env` is set to
`MERGE_TRAIN_SHADOW=false` in a follow-up PR. Phase 1 is gated at runtime on the ruleset: with the flag
off, `settle` still merges nothing (it behaves as shadow and logs why) until the live ruleset requires
`merge-train` pinned to the App (`GITOPS_APP_ID`) and strict is off, so the order of (c) and (d) does
not matter. `auto-update-armed-prs.yml` then exits before PR
enumeration on its own (it already does when strict is off) and can be retired in a later ADR.

```sh
# 1. find the ruleset id
RS=$(gh api repos/JiRaska/open-bank-oss/rulesets --jq '.[] | select(.name=="main-protection") | .id')
# 2. read the current rules, add merge-train PINNED to the App, turn strict off
#    APP_ID = the gitops App's id (the value of the GITOPS_APP_ID secret)
gh api "repos/JiRaska/open-bank-oss/rulesets/$RS" > /tmp/rs.json
APP_ID=<gitops-app-id> python3 - <<'PY'
import json, os
rs = json.load(open('/tmp/rs.json'))
for r in rs['rules']:
    if r['type'] == 'required_status_checks':
        p = r['parameters']
        p['required_status_checks'] = [c for c in p['required_status_checks'] if c['context'] != 'merge-train']
        # Pin the context to the gitops App, so no other actor's status can satisfy it.
        p['required_status_checks'].append({'context': 'merge-train', 'integration_id': int(os.environ['APP_ID'])})
        p['strict_required_status_checks_policy'] = False
json.dump({'rules': rs['rules']}, open('/tmp/rs-patch.json', 'w'))
PY
gh api -X PUT "repos/JiRaska/open-bank-oss/rulesets/$RS" --input /tmp/rs-patch.json
# 3. verify by reading it back — the PUT answers 200 whether or not the rule changed
gh api repos/JiRaska/open-bank-oss/rules/branches/main \
  --jq '.[] | select(.type=="required_status_checks") | .parameters | {strict: .strict_required_status_checks_policy, ctx: [.required_status_checks[] | {context, integration_id}]}'
```

**Rollback.** The ruleset revert alone stops all merging by the train (the runtime guard sees the pin
or strict change on the next tick); the env flag need not change. Re-enable strict and remove the context, in that order (removing the context
first, with strict still off, is the one state with no protection at all); optionally set
`MERGE_TRAIN_SHADOW=true` or disable the workflow. Same PUT with
`strict_required_status_checks_policy: true` and the `merge-train` entry filtered out. Every PR
that merged through the train is an ordinary squash merge with its own CI history; nothing to
undo in git.

## Alternatives considered

- **GitHub merge queue** — the native implementation of exactly this design. Rejected in
  ADR-0272 on availability: organisation-owned repositories only. Re-adopt the day the repo moves
  to an organisation; the `merge_group` readiness check in `ruleset-context-parity` already
  exists for that.
- **Keep strict and scale `auto-update-armed-prs`** — the status quo. Its ceiling is structural
  (one merge per CI latency) and every mitigation in it is scheduling around that ceiling at the
  cost of CI re-runs. Rejected on the arithmetic above, not on its implementation.
- **Turn strict off and keep detection** — ADR-0048's original choice for the `info.version`
  race. At ~197 merges/day it yields ~20 red `main` runs a day, each of which blocks every open PR
  on a gate (`check-adr-registry.sh`, the registry shard) until someone fixes `main`. Rejected by
  the ADR-0272 measurement.
- **Rebase-and-retest each PR serially by bot** — the same ceiling as strict with more moving
  parts. Rejected.
- **Verify the train with a push to a `train/*` branch instead of a draft PR** — cheaper (no PR
  object), but `ci.yml`/`services-ci.yml` run on `push` only for `main`, and adding `train/**`
  there would double every path filter and concurrency key. The draft PR reuses the existing lane
  byte for byte. Revisit if carrier PRs become noise in the PR list.

## Consequences

**Positive**
- Throughput bound rises from `1/CI_latency` to `batch/CI_latency` (16× at the default), with the
  same "tested in the combination it lands in" guarantee that strict provides for one PR.
- The derived-file class — the measured majority of green-PR breaks — is regenerated once per
  batch, on the exact tree that lands, instead of once per PR on a tree that will not.
- Branch updates and their CI re-runs stop: a member is never rebased, its head and its CI
  history stay what the author pushed.
- A culprit is identified by bisection and told which contexts failed on which train, which is
  more than a red `main` after the fact ever says.

**Negative**
- Latency per PR rises for the uncontended case: a lone green PR waits for the next tick and one
  train CI run instead of merging on its own green (the fast lane removes most of this for PRs
  that touch nothing shared).
- A foreign merge during a train — a human merging by hand, release-please, a deploy-bot PR —
  defers the train's remaining members unless its files are disjoint. The train is only correct
  if it is the only thing merging armed work; that is a process rule, and in phase 1 the
  required context enforces it for every PR, since nothing else posts `merge-train`.
- One more bot with the App token that can merge PRs. Its blast radius is bounded by the same
  ruleset as any other merger (`agent-pr-guard`, signatures) — it only ever squashes PRs that
  were already armed — and by the invariant above: the token never shares a runner with PR data.
- Bisection spans ticks: a red batch of 16 costs up to four more carrier CI runs (halves of 8, 4, 2,
  1) to isolate one culprit, each a tick or more apart. That is slower than bisecting within one
  run, and is the price of `settle` never consuming state a build produced.
- PRs that touch a generator path (`.github/scripts/**` in particular, which gate work does
  routinely) take the strict lane in phase 1: serial, one update-and-CI cycle per PR, with main
  reserved while it runs — strict mode's throughput for roughly a third of PRs, the train's for the rest.
- Carrier PRs: up to one every 10 minutes, closed on completion. They carry the `merge-train`
  label so every PR-list query can filter them out.

**Neutral**
- `check-ruleset-context-parity.py` gains a second source of satisfiable contexts (a declared
  `STATUS_CONTEXT` in a tracked script). That is a widening of the gate and is derived from the
  script, not from a list in the checker.
- `auto-update-armed-prs.yml` becomes inert at phase 1 (it already exits when strict is off) and
  is retired separately; the strict lane in `settle` takes over the one update it still owed
  (manual-lane PRs).

## Compliance impact

- PCI DSS: not applicable — CI merge mechanics; no cardholder-data path changes.
- DORA:    not applicable — every merge remains a reviewed PR with its own CI record, plus a
  train record; the change-management evidence a PR carries does not change.
- GDPR:    not applicable — no personal data.
- PSD2:    not applicable.
- CNB:     not applicable.

## References

- ADR-0272 — merge queue for main (rejected on availability; the measurement this ADR builds on)
- ADR-0048 — API contract versioning (the `info.version` race, "detection over prevention")
- ADR-0254 — ruleset context parity gate
- `.github/workflows/auto-update-armed-prs.yml` — the strict-mode workaround this supersedes
- `.github/workflows/merge-train.yml`, `.github/scripts/merge-train.py`


## Owner-approved agent PRs

A `codex/` prefix remains excluded unless the User repository owner records an explicit decision
for that PR and its full current head SHA. The separate **Merge train owner approval** workflow
runs only from `main`, checks both the original and triggering actor against the owner before
minting an App token, and rejects reruns. Its isolated main script rechecks the live repository
owner, numeric actor identity, PR number, SHA, same-repository head/base, target `main`, open state
and non-draft state before granting approval. Revocation also works after drafting or closing.
Neither PR code nor artifacts are executed with that token. Organization ownership fails closed;
this mechanism currently targets this user-owned repository.

The writer posts only `merge-train/owner-approval`, through the existing GitOps App, with a
canonical PR-bound description on the supplied SHA. It never posts the required `merge-train`
verdict, approves a GitHub review, arms auto-merge or merges. The train accepts only the latest
App-authored decision on that SHA; another producer, PR number, failure/revocation or missing
record does not authorize a merge. A push (including strict-lane update-branch) expires approval
because it changes the head SHA. Approval is rechecked before the merge API call.

This changes only the prefix exclusion. A PR must still be explicitly armed, non-draft and
same-repository, pass every required and extra gate, and obey all conflict, unsafe-path,
strict-lane, current-main and App-pinned producer checks. Approval is a decision record, never
substitute CI evidence. An executable workflow/governance change still uses the strict lane,
including its update-branch and fresh CI cycle.

After reviewing the actual head, the owner may run:

```sh
gh workflow run merge-train-owner-approval.yml --repo JiRaska/open-bank-oss --ref main \
  -f pr=PR_NUMBER -f head=FULL_CURRENT_SHA -f decision=approve
```

Use `decision=revoke` to withdraw that exact decision. A rerun cannot replay an old approval;
submit a new dispatch. A successful decision triggers the ordinary train reader; it does not
make other gates green. If strict lane updates the PR, inspect the combined head and CI and
submit a new decision for the new SHA. The workflow exists only after this governance change
lands through the existing owner-authorized non-agent-prefix strict lane; it cannot authorize
its own installation from an untrusted branch.

### Amendment (2026-10-29) — an approval survives an update that brought in only main (#13400)

**Superseded by the exact-head amendment below.** The following records the former behavior;
it does not authorize approval inheritance.

Measured 2026-10-29: #13613 was approved on `cac63b1b`, the strict lane update-branched it to
`71899487`, and it waited on "needs owner approval" again. Every update the train makes is a merge
of `main` into the PR, so with about ten `codex/` PRs queued the owner re-approved after every
tick and the lane could never drain them. The approval now binds to the delta the owner reviewed,
not to the head SHA.

An owner decision on head H covers a later head H' exactly when H is reached from H' by walking
first parents through **pure main-update merges**: each commit on the walk has two parents, its
second parent is reachable from live `main`, and its tree equals the tree that
`git merge-tree --write-tree <first> <second>` computes from those parents with no conflict. The
walk stops at the first commit that is anything else, and H must be on it. So:

- a push after the update (a non-merge commit), a merge of any branch that is not `main`, a
  hand-resolved conflict (merge-tree reports a conflict) and a merge commit carrying an extra edit
  (its tree differs from the computed one) all void the approval;
- a force-push that drops H from the ancestry voids it, since H is no longer on the walk;
- author and committer identity are not consulted. The tree comparison is the guard: everything in
  H' is either the reviewed delta at H or content of `main`, combined the one way git combines it.

Revocation keeps its meaning: the decision that counts is the NEWEST App-authored
`merge-train/owner-approval` status across every head on the walk (status ids order globally), so
a revoke on H posted after the update still revokes H'. The walk is local git in the train's own
checkout, capped at 16 merges (a longer run needs a fresh approval), and it is a property of
immutable commits; the decisions on it are read live, and the final re-check before a merge or a
`merge-train` success (`live_source_intent`, inside `deciding()`) re-reads them. A process that
has not derived the walk falls back to the exact head, which fails closed. An unchanged head still
costs one statuses read; an updated head costs one more per merge on the walk. Plain git and the
standard library only, so the privileged `python3 -I -S` job is unchanged.

The CI result on H' is unaffected by this: every required and extra gate must still be green on
H' itself. The owner reviews the PR's delta once; CI proves the combination with current `main`.

### Amendment (2026-11-08) — every changed head requires fresh owner approval

Owner authorization binds the repository, PR and full current head SHA, as declared by
`merge_train.owner_approval.bind` and `stale_on_push: true`. This supersedes approval inheritance
in the 2026-10-29 amendment, including for conflict-free updates that bring in only `main`.
Tree equivalence proves what changed; it is not owner authorization for the new head.

After any head change, admission and the final source-intent read require a fresh canonical
App-created owner approval on that exact head. Prior-head approval cannot grant admission or
override a current-head decision. The existing bounded main-update topology remains useful only
to preserve later active revocations: a later revoke on that proven chain still withdraws intent,
while a fresh current-head approval may supersede an older revoke. As before, each head contributes
its latest authenticated decision; superseded revocations are not historical vetoes. Decisions are read live; producer
authenticity, required and extra checks, lane routing and the exact-head merge API pin are unchanged.

After a strict-lane update, review the combined head and its fresh CI before recording a new
owner decision. A closed PR cannot receive a retroactive approval, and this change does not
alter historical merge execution or recorder evidence.

### Amendment (2026-12-19) — a verified train update may carry the owner approval (#19393)

The exact-head rule stays the default. The owner approved one exception: when the new head
is the train's own update of an approved head, the earlier decision may carry.

Approval on head H covers a later head H' only when every first-parent step from H' back to
H is a merge that meets all of these conditions:

- the commit has exactly two parents, and GitHub resolves its author to the branch-updater
  App or the GitOps App, its committer to `web-flow`, and its signature as verified;
- the first parent is the previous head on that walk, so the approved head H is that parent;
- the second parent is reachable from live `main`;
- the commit tree equals the tree `git merge-tree --write-tree` computes from those two
  parents.

The walk stops at the first commit that fails any condition. A foreign commit on top, a
wrong first parent, a second parent that is not on `main`, a tree that differs from the
recomputed merge, a hand-resolved conflict, missing or unreadable commit metadata, and a
revoked approval all refuse the carry. A current-head decision is never overridden by an
ancestor. A later revoke on the proven chain still withdraws the carried approval.

`owner_approval_valid` still admits a `codex/` head only when the App status presented to
it is the canonical approval for that PR. The carry happens before that check, by presenting
the earlier decision only after the walk and the commit metadata both prove the update.
The merge recorder accepts the same carried approval, and still verifies the owner workflow
that wrote it. Until this amendment is on `main`, the 2026-11-08 exact-head rule remains in force.

## Amendment: owner break-glass for the `merge-train` status (#17006)

**When.** Only when the merge train itself cannot post `merge-train` — the train is broken, and
the PR that would fix it is therefore unmergeable too. It is not a fast lane and not a way past a
red check.

**Who.** The repository owner, dispatching `.github/workflows/merge-train-break-glass.yml` from
`main`, through the `merge-train-break-glass` environment. Before the workflow is usable the owner
must create that environment (required reviewers exactly the owner, deployment branches exactly
`main`) and store environment-scoped secrets `BREAK_GLASS_APP_ID` / `BREAK_GLASS_APP_PRIVATE_KEY`
for the App the ruleset pins `merge-train` to (or a dedicated App, with the ruleset pin moved to
it by the owner). Token isolation requires an environment-scoped dedicated credential; see owner
setup. The job checks the environment protection with the workflow's own token BEFORE minting any
App credential, never reads the repo-level `GITOPS_APP_*` secrets, and fails closed if either
the protection or the environment secrets are missing. The environment gates the RUN; it is not
claimed to protect any other credential. The ruleset, its required contexts and its (empty)
bypass list are unchanged; no `--admin` is involved.

**What it checks.** `break_glass_check.py` re-derives live, on the PR's current head: owner actor;
PR open, not draft, base `main`, native auto-merge armed; head not behind `main`; every OTHER
context required on `main` (read from the rules API, pinned to its integration) `success`; and no
removal or weakening of a `deploy_holds` entry, no change to `money_path_services`, no file under
a money-path service directory, and no edit to the break-glass workflow or validator themselves
(no self-widening). A required context without an integration pin, or one produced as a commit
status rather than a check run, refuses. `.github/`
paths are allowed on purpose — fixing the train is the use case. A deploy hold or the money-path
list are controls the train does not own, so lifting them waits for a working train. It then posts
`merge-train=success` with the same App the ruleset pins the context to; native auto-merge does
the rest. Any later push invalidates the status, as for the train's own.

**Audit and post-use review.** Every use writes the job summary first, then a comment on the PR, and a
comment on the standing `merge-train break-glass log` issue (label `governance`). Each entry is
reviewed after the fact: was the train genuinely unable to post, and did the fix land. If any
audit write fails after the status is posted, the run fails and posts a
`merge-train/break-glass-audit-incomplete` failure status on the same head.
