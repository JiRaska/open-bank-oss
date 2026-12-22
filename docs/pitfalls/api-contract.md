# API contract (ADR-0048): full write-ups

The root `CLAUDE.md` carries the short rule for each entry; this file carries the evidence, verbatim.
References such as "the next bullet" mean the root `CLAUDE.md`.

## AC-01

- **Two racing spec PRs can both claim the same `info.version`.** After any competing
  `openapi.yaml` change merges — including when you resolve a merge conflict against `main` —
  re-check `info.version` against the *current* `main` and re-bump; whoever lands second takes
  the next version. A matching version line merging "cleanly" is the trap: git sees identical
  text, not a taken version.
  **Guard against the right mechanism — this bullet named a stale one until 2026-08-13.** The
  original cause was the gate classifying against the PR's *creation-time* base
  (`github.event.pull_request.base.sha`), which froze at PR creation and could not see a
  competing bump (#481 vs #524 on the ledger spec). That was **fixed by #534**: `ci.yml`'s
  `resolve PR diff base` step now resolves the merge-base as it is right now, and says so in
  its own comment. What remains is a *different* and narrower race — a PR whose last CI run
  predates a competing spec merge, and which then merges with no later run, is invisible to any
  run-time base, because the classification is only as fresh as the run. No base resolution can
  close that; only a merge queue or up-to-date-branch enforcement would, and the repo has
  deliberately chosen detection over prevention. So the re-check above is still required — but
  a branch that has been sitting is the risk, not a branch that was created early.

## AC-02

- **`oasdiff` compares a spec to its own PREVIOUS version, never to the implementation — so a spec
  enum that was wrong from the first commit is wrong forever, and every gate stays green.** The
  version axis is watched from both ends and the *truth* axis from neither.
  `openbank-kyc-service` published `checkType` as
  `[IDENTITY, SANCTIONS, PEP, ADVERSE_MEDIA, SOURCE_OF_FUNDS]` against a domain
  `CheckType { IDENTITY, ADDRESS, PEP_SCREENING, SANCTIONS_SCREENING, ADVERSE_MEDIA }`: three
  names misspelled, `ADDRESS` (a check `createCase` creates on every case) unpublished, and
  `SOURCE_OF_FUNDS` a value that has never existed in the code. Its `UpdateCheckRequest` was
  fiction in the same way — `required: [result]` with `result` carrying the status enum, against a
  DTO of `(status: String, result: String?)`. So no client generated from that document could call
  the endpoint at all, and nothing anywhere said so (#5895). It is not one service:
  `check-openapi-enum-vs-domain.py` (gate `openapi-enum-domain-drift`, pairs a spec enum with the
  Kotlin enum it serves by value overlap) found **27 more across 16 services** (#5962), several
  advertising values the code lacks — which a generated client will send and the service will 400.
  **Two consequences worth carrying.** Correcting one is *breaking* to `oasdiff` (removed enum
  values) while being unbreakable in fact — the server is byte-identical — so it takes the
  `correction` class in `check-api-contract.py`: MINOR, no URL major. That reclassification is
  **mechanical, not declared**, and it only applies while the PR touches *nothing else* in that
  service, so **put the drift test outside the service directory** or the gate demands a MAJOR it
  also forbids. And when a downstream spec republishes the same vocabulary, it is evidence about
  which side is canonical: `openbank-customer-edge` already carried the domain spelling verbatim,
  which settled all five kyc names before any judgement call was needed.

## AC-03

- **The same trap fires from an ALREADY-MERGED PR, which is the direction that gets missed.**
  Anticipating it is not the same as checking for it: the instinct is "am I racing anyone?", and that
  scans *open* PRs — but the number is just as easily consumed by something that landed while your
  branch was open and is now invisible in the PR list. Measured on #3055, where the numbering had
  been guarded carefully between two stacked PRs and the gate still went
  `1.2.0 -> 1.2.0` because #3037 had merged. Read the version off live `main`, never off your
  branch's base, and re-read it after every rebase:
  `git fetch origin main && git show origin/main:<svc>/src/main/resources/openapi.yaml | grep -m1 '^  version:'`.
  In a stack each PR takes the next number in order — and a child's diff against `main` spans the
  whole stack, so point its PR base at the parent branch or the gate sees a multi-minor jump.
