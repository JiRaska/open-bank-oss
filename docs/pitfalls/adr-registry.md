# ADR registry: full write-ups

The root `CLAUDE.md` carries the short rule for each entry; this file carries the evidence, verbatim.
References such as "the next bullet" mean the root `CLAUDE.md`.

## AR-01

- **A stale derived ADR file reddens EVERY open PR, and each one reads as its own failure.**
  `check-adr-registry.sh` is enforced, so when `CURRENT.md` drifted on `main` (2026-09-11: ADR-0300
  absent from its tag listings, ADR-0285 still `planned`, the standing count 279 vs 280) the
  `gates (registry-kotlin-data)` shard was red on every open PR — and `Validate manifests` was red
  too, with the single message *"One or more gate shards failed"*, i.e. one cause reported twice.
  It was found only because a test-only PR touching no ADR failed that gate. **When a gate fails on
  a PR whose diff cannot plausibly reach it, run that gate against bare `origin/main` first** — one
  worktree and one command, and it distinguishes "my branch is broken" from "main is broken" before
  any branch is touched (#9711 innocent, fixed by #9720).

## AR-02

- **Order is `gen-index.sh` → COMMIT → `check-adr-registry.sh`, never regen → check → commit.** A
  failing check restores the four derived files (`README.md`, `DIGEST.md`, `CURRENT.md`, `index.json`) to HEAD
  on exit, so committing after a failed check commits the *restored* content — and the next regen
  then disagrees with what you committed, failing the gate on content you never wrote (#3983).
  **Same trap in the sibling derived-file checks:** `check-eu-ai-act.sh` restores
  `docs/compliance/eu-ai-act.md` to HEAD on a failing run (its line 25 `git checkout -- "$DOC"`),
  so a regen you ran *before* the check is silently reverted and your later `git add` stages the
  old version (#4002). Universal order for every derived file: regenerate → stage+commit → run
  the check.

## AR-04

- **An `agents.yaml` change has THREE derived tails, not one.** Regenerate all of them or the
  enforced gates fail on main: `docs/compliance/eu-ai-act.md` (`gen-eu-ai-act.py`), the 40 OPA
  bundle ConfigMaps + pod-roll `policy-checksum` annotations (every
  `gen-*opa-bundle*.sh` under `openbank-infra/gitops/components`), and
  `openbank-admin-ui/ai-governance-snapshot.json` (`gen-ai-governance-snapshot.py`; also stale
  after a `prompts/registry.yaml` change). #3771 regenerated none and red-gated main; #4002 is the
  regeneration template.

## AR-05

- **Don't regenerate by hand — `bash .github/scripts/regen-derived.sh`** runs every generator, in
  dependency order (derived data before the bundles that embed it), for the sources your branch
  actually changed; `--all` does the lot unconditionally. It deliberately runs **no checker**, so
  the regenerate → commit → check order above is structural rather than something you have to
  remember. Its inventory is held to the generators that exist by the `regen-derived-inventory`
  gate, in both directions, so a generator added later cannot be silently left out of it.
