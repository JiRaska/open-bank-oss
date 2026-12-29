# Contributing to OpenBank

Thank you for your interest in contributing! OpenBank is an open-source banking platform that aims to demonstrate banking-grade engineering practices in a community-friendly project. Please read this document before opening a pull request.

## Code of Conduct

This project adheres to the [Contributor Covenant Code of Conduct](CODE_OF_CONDUCT.md). By participating, you agree to uphold its terms. Report unacceptable behaviour by contacting the maintainer privately via the [@JiRaska GitHub profile](https://github.com/JiRaska) (not via public issues or GitHub Security Advisories — those are for security vulnerabilities only).

## TL;DR

1. **No direct commits to `main`.** Every change goes through a pull request.
2. **Sign your work** (`git commit -s`) — Developer Certificate of Origin (DCO).
3. **Signed commits** (GPG or SSH) are required.
4. **No secrets, ever.** Pre-commit hooks block them; CI re-checks.
5. **Every new behaviour needs a test.** No exceptions.
6. **One authorized human** must approve ledger, transaction, payment or auth changes.
   The reviewer must be someone other than the author. For their own PR, the repository
   owner may instead record an explicit decision for the PR number and exact head SHA
   where [governance](GOVERNANCE.md) permits it. This decision is separate from GitHub
   review. The ban on self-merging protected paths still applies.

## How to Contribute

### Your first contribution (the 15-minute path)

1. **Pick a [`good-first-issue`](https://github.com/JiRaska/open-bank-oss/labels/good-first-issue).**
   The set is curated to stay at ≥5 open issues, and each carries a *newcomer context* comment:
   where the code lives, what the fix shape is, and which repo conventions the PR will be judged
   against.
2. **Spin up the dev environment (one command).** Prereqs: Docker Desktop ≥ 4.x, 16 GB RAM.
   ```bash
   cd openbank-infra && cp .env.example .env && make up-infra && make up-all && make health-all
   ```
   Full detail in [`DEPLOYMENT.md`](DEPLOYMENT.md) §2; to poke the *live* sandbox instead of
   running anything, use [`docs/QUICKSTART_SANDBOX.md`](docs/QUICKSTART_SANDBOX.md).
3. **Make the change on a branch** `<type>/<scope>-<summary>`; the commit message *is* the
   changelog (Conventional Commits, `git commit -s -S`).
4. **Run the local gate before pushing:** `./gradlew detekt ktlintCheck koverVerify build`
   (add `:<svc>:quarkusBuild` — CDI wiring failures surface only there).
5. **Open the PR** — every PR links its issue (`Closes #<n>`), CI is path-scoped, and
   `/ship-check` runs the same governance gates CI enforces.

### Reporting bugs

- Open a GitHub issue using the **Bug report** template.
- Include reproduction steps, expected vs. actual behaviour, OpenBank version (commit hash), and environment details.
- **Security vulnerabilities go to GitHub Security Advisories, not public issues** — see [SECURITY.md](SECURITY.md).

### Proposing features

- Open a GitHub issue using the **Feature request** template.
- Larger features benefit from a draft Architecture Decision Record (ADR) in `docs/adr/`. Create one with **`docs/adr/new.sh "Your decision title"`** — it allocates a collision-free number (checking your local tree, `origin/main`, and every open PR) and scaffolds the YAML front-matter defined in [`docs/adr/SCHEMA.md`](docs/adr/SCHEMA.md). Do not hand-copy an existing ADR: the header is a validated block with closed enums, a closed tag vocabulary ([`tags.txt`](docs/adr/tags.txt)), and a required `summary` — the `adr-registry` CI gate rejects anything else, including the scaffold's own placeholders. Fill in `tags` and `summary`, then run `bash docs/adr/gen-index.sh && bash .github/scripts/check-adr-registry.sh` before pushing (`README.md`, `DIGEST.md`, `CURRENT.md` and `index.json` are derived — never hand-edit them). Open a PR promptly so the number is claimed.
- To find an existing decision, read [`docs/adr/DIGEST.md`](docs/adr/DIGEST.md) — the whole decision history at one line per ADR — rather than grepping the ADRs themselves.
- Discuss design before writing significant code — saves everyone's time.

### Submitting changes

1. Fork the repository and create a feature branch from `main`.
2. Make your changes following the guidelines below.
3. Ensure tests pass locally (`./gradlew test` for JVM, `npm test` for Admin UI).
4. Sign off and sign your commits (`git commit -s -S`).
5. Push your branch and open a pull request against `main`.
6. Address review feedback. Be patient — maintainers are volunteers.

## Developer Certificate of Origin (DCO)

OpenBank uses the [Developer Certificate of Origin](https://developercertificate.org/) instead of a CLA. The DCO is a developer's certification that they have the right to submit the patch.

Every commit must be signed off:

```bash
git commit -s -m "feat(ledger): add double-entry invariant assertion"
```

This adds a `Signed-off-by: Your Name <your.email@example.com>` trailer to your commit, certifying that:

> By making a contribution to this project, I certify that the contribution was created in whole or in part by me and I have the right to submit it under the Apache License 2.0; or the contribution is based upon previous work that, to the best of my knowledge, is covered under an appropriate open source license and I have the right under that license to submit that work under the same license.

PRs containing unsigned-off commits will be blocked by CI.

## Local development setup

### Prerequisites

| Tool | Required version | Notes |
|---|---|---|
| JDK | **25 (temurin-25)** | NOT JDK 26 — the Gradle toolchain is pinned to 25. JDK 26 breaks mockk/Objenesis. Install via [SDKMAN](https://sdkman.io/) or [Homebrew](https://brew.sh/) and set `JAVA_HOME` explicitly. |
| Gradle wrapper | bundled (`./gradlew`) | No global install needed. |
| Docker Desktop | 4.x+ | Required for Testcontainers integration tests. 16 GB RAM recommended for the full fleet; 24 GB+ if building multiple services in parallel. |
| Node.js | 22+ | Only needed for `openbank-admin-ui`. |

> **JDK version matters.** Mac default JDK may be JDK 26; the Gradle toolchain is pinned to 25.
> mockk/Objenesis fails with `ObjenesisException` on JDK 26. Symptom: tests that pass in CI fail
> locally with reflection errors. Fix: `export JAVA_HOME=$(/usr/libexec/java_home -v 25)` (macOS)
> or use SDKMAN: `sdk use java 25-tem`.

### Build a single service

```bash
./gradlew :openbank-<service>-service:build
# Example:
./gradlew :openbank-ledger-service:build
```

### Prove a backend fix locally

Start from a clean checkout and a concrete symptom. Choose the smallest test that
crosses the boundary where the defect lives. Use a fixed clock for date logic and
real test PostgreSQL for persistence or Flyway changes. Run the same case before
and after the patch. Record the command, source revision, expected failure and
passing result. An environment or compilation failure is insufficient evidence of
a reproduced bug.

Two examples can be run with the existing module test tasks.

```bash
./gradlew :openbank-kyb-service:test --tests '*EuVatChecksumsTest'
./gradlew :openbank-audit-service:test --tests '*AuditLongIdentityValuesIT'
```

The first command exercises a synthetic Czech VAT identifier across local midnight
in Prague. The second runs the audit consumer against PostgreSQL and checks that
all six long values are stored exactly and the audit chain verifies. The Gradle
wrapper runs both from the current source checkout without pushing a branch.

For a small PR experiment, record elapsed wall time from the first focused command
to the first expected failure and then to the verified fix. Allow 15 minutes for
first feedback and record dependency setup separately. Keep the time from the
approved green head to merge as a separate observation.

### Measure approved PR to merge

Use authenticated `gh` and the read-only benchmark. This command reproduces the
first sample of five merged `codex/` PRs with up to ten changed files and up to
300 added plus deleted lines.

```sh
python3 .github/scripts/measure-pr-flow.py 18784 18783 18775 18721 18720
```

The clock starts at the later of exact-head owner approval and passing results
for the checks currently required on `main`, excluding the merge train status
itself. The script reports `unknown` when the required evidence is missing,
revoked, or still running at merge. Changes to required checks can make a
historical PR unmeasurable.

The sample ranged from 50.2 to 297.7 minutes, with a median of 224.3 minutes.
This period can include batching, carrier CI and scheduling. Use the settle
logs to attribute the wait before changing delivery policy. For the next five
eligible changes, measure the same interval and record first local proof time
alongside it when the PR has a timestamped evidence record.

### Run all checks (same as CI gate)

```bash
./gradlew detekt ktlintCheck koverVerify build
```

This mirrors the exact checks the CI gates enforce (ADR-0029). Run this before opening a PR.

> **Maintainers only:** the `/ship-check` Claude Code skill runs the same gates interactively and
> reports what is still missing (version bump, changelog, openapi, tests, threat model). It is not
> available to external contributors — the `./gradlew` command above is the equivalent.

### Validate CDI wiring (important for Quarkus services)

```bash
./gradlew :openbank-<service>-service:quarkusBuild
```

`ktlintCheck` and unit tests do **not** validate Quarkus CDI / ArC wiring. `quarkusBuild` (without
Docker) is the earliest point where CDI failures surface. Add it to your pre-push routine when
modifying producers, interceptors, or `@ApplicationScoped` beans.

### Scope integration-test infrastructure

`ResourceArg(name = "db", value = ...)` names a database; it does not limit the
resource to that test. For a resource owned by one test class, use
`restrictToAnnotatedClass = true` on its `@QuarkusTestResource` annotation. Check
inherited tests and profile resources first. Keep resources shared by several tests
grouped, including their messaging and TLS setup.

Resources also contribute configuration overrides, even when they start no
container. Keep overrides within the tests that need them; inspect other tests
for undeclared dependencies before narrowing their scope. If two resource
implementations use equivalent images, lifecycle and configuration, reuse the
existing shared implementation and preserve its evidence recording. Count every
container type: a new boot group can save one service while restarting another.

Verify the complete module test suite before and after changing resource scope.
Compare every test outcome, preserving repeated parameterized cases, and count
physical container starts from verbose logs. Fewer starts alone do not prove lower
CI wall time. Then run the module build for lint, coverage and CDI validation.

Resource isolation can change Quarkus restart boundaries. If a test passes alone
but fails in the complete suite, investigate the application lifecycle before
changing assertions. A dedicated empty test profile can separate boot contexts;
verify the complete suite and its memory use before adopting it. Set any measured
test heap requirement on that module's test task, keeping runtime settings separate.

### CI coverage evidence and retries

A Kover coverage-data load warning invalidates the measurement even if Gradle exits
successfully. The enforcing build rejects it; report generation publishes XML only
after successful validation and atomic replacement. A failed, skipped or interrupted
renderer leaves coverage unknown, not zero. JUnit outcomes remain available. Invalid
raw coverage is retained separately in the run/attempt-bound diagnostic artifact for
three days; do not substitute a lower coverage floor or publish full logs/environment
as diagnostic evidence. Report generation must not run the tests a second time.

Ruleset evidence belongs to one CI run and attempt. Retrying only a failed gate can
inherit a successful receiver from an older attempt, which the binding check rejects.
Retry the current-attempt receiver and its dependent checks when they cover the
failure; otherwise rerun the complete CI workflow. An inherited receiver cannot be
rerun as a current-attempt job. Never relabel an old snapshot. After an uncertain
retry request, inspect the actual run state before sending another request; a
transport timeout does not prove that GitHub rejected it. Other workflow retries
retain their own dependency rules.

### Turn CI history into a verified regression

When developer-memory recalls an earlier CI failure, use its run, commit and
fingerprint to locate the evidence. Open the referenced run, identify the same
observable symptom, then replay it against the current source with the smallest
deterministic check for that path. Record the exact revision, command and named test
or self-test case with the lesson in `dev_memory_add`, including the symptom, cause
and fix. A passing replay verifies the current guard. Confirm the named case fails on
the pre-fix revision and passes after the fix to verify the regression. Keep
run-specific details out of public fixtures. Public examples should link to public
CI artifacts and use synthetic, non-sensitive data.

Public merge-train run [49061751362](https://github.com/JiRaska/open-bank-oss/actions/runs/49061751362)
logged an up-to-date strict PR reserving `main` while reporting `in_flight`. Re-run
the scenario with `python3 .github/scripts/merge-train-stall-watch.py --self-test`.
Its `strict PR reservation replay identifies the holder and skipped build` case
uses the public log shape and asserts the holder is named. The deterministic
self-test runs without GitHub credentials or live repository state.

### Run admin-ui locally

```bash
cd openbank-admin-ui
npm install
npm run dev
# Open http://localhost:3000
```

### Repository layout

Follow the [root-layout policy](docs/repository-layout.md) when adding files or
modules. The CI gate and pre-commit hook inspect the Git index.

### Local infrastructure stack (Docker Compose)

The full local infrastructure stack (Postgres, Kafka, Keycloak, OpenBao, OPA, Valkey, observability)
is in `openbank-infra/docker-compose.yml`:

```bash
cd openbank-infra
cp .env.example .env   # adjust secrets for local dev
make up-infra          # start Postgres, Kafka, Keycloak, OpenBao, OPA, Valkey
make up-all            # build + start all application services
make health-all        # verify health endpoints
```

Alternatively, for **a single service** you usually do not need the full stack — Quarkus DevServices
starts the required containers automatically:

```bash
./gradlew :openbank-<service>-service:quarkusDev
```

### IDE setup

- **IntelliJ IDEA** — import the root `build.gradle.kts` as a Gradle project.
- Kotlin plugin 1.9+ (bundled in IntelliJ 2024+).
- [Quarkus plugin](https://plugins.jetbrains.com/plugin/13234-quarkus) — optional but recommended
  (live reload, application.yaml completion).

### Common local pitfalls

- **Two concurrent `./gradlew` instances stomp each other.** A second Gradle instance stops the
  first daemon and can corrupt `~/.gradle/caches`. If you run integration tests from the IDE and
  the CLI in parallel, isolate them:
  `GRADLE_USER_HOME=/tmp/gradle-isolated-$$ ./gradlew :openbank-foo-service:test`
- **Stale `build/quarkus-app/`** causes `ClassNotFoundException` at boot after interrupted builds.
  Delete `build/quarkus-app/` and `build/classes/` before re-building if the previous build was
  interrupted.
- **`fun foo() = runBlocking { }` drops tests silently.** JUnit 5 requires `void`-returning test
  methods. Always write `fun foo(): Unit = runBlocking { }` or use the Kotlin coroutine test runner.

- **A matched diagnostic can fail under `pipefail`.** In `printf '%s' "$output" | grep -q ...`,
  grep exits after the match; a producer still writing a large report can receive SIGPIPE,
  making the pipeline return 141 and selecting the no-match branch. For literal text, use
  `[[ "$output" == *"literal"* ]]`; for line-oriented regexes, use `grep -qE 'pattern' <<< "$output"`.
  Preserve the matching vocabulary and verdict policy. Regression fixtures must include large
  synthetic matching and nonmatching output; short fixtures cannot expose this defect.

## Workflow

```
issue → fork → branch → commit -s -S → push → PR → review → CI green → squash-merge → main
```

### Branch naming

- `feat/<scope>-<summary>` — new functionality
- `fix/<scope>-<summary>` — bug fix
- `chore/<scope>-<summary>` — non-functional change
- `docs/<scope>-<summary>` — docs only
- `refactor/<scope>-<summary>` — internal restructure
- `test/<scope>-<summary>` — test-only changes
- `security/<scope>-<summary>` — security fix (typically private until disclosed)

`<scope>` = service name without `openbank-` prefix (e.g. `ledger`, `psd2`, `sepa`).

> **Why admin-ui `e2e/` does not trigger a release** (recorded decision, #8354): release-please
> releases on commit type × touched path, and `openbank-admin-ui/e2e` sits in `exclude-paths`
> next to `src/test`. That is deliberate: e2e specs verify the *deployed* system (the browser
> synthetic lane attests the deployed build), they ship no runtime artifact, and releasing the
> npm package for a test-only change would cut a version whose bits are identical to the
> previous one. If an e2e change ever ships a behavioural fix to the harness users run locally,
> say so in the PR and use a `fix(admin-ui)` commit touching a non-excluded path. Do not
> "fix" the exclusion without reading this note.

### Commit messages (Conventional Commits)

```
<type>(<scope>): <short summary in imperative mood>

<body — what & why, not how>

<footer — refs, breaking-changes, sign-offs>
```

Types: `feat`, `fix`, `chore`, `docs`, `refactor`, `test`, `perf`, `security`, `build`, `ci`.

Example:

```
feat(ledger): add double-entry invariant assertion

Enforces Σ debits = Σ credits per journal entry at the domain layer.
Prevents inconsistent postings from being persisted.

Refs: #42
Signed-off-by: Jane Doe <jane@example.com>
```

### Signed commits

We require cryptographic signatures (GPG or SSH) in addition to DCO sign-off:

```bash
# SSH signing (recommended — simpler)
git config --global gpg.format ssh
git config --global user.signingkey ~/.ssh/id_ed25519.pub
git config --global commit.gpgsign true

# Then commit with both DCO sign-off AND cryptographic signature
git commit -s -S -m "your message"
```

See [GitHub's documentation](https://docs.github.com/en/authentication/managing-commit-signature-verification) for setup details.

## Definition of Done

A pull request is **ready to merge** only when ALL apply:

- [ ] Code follows hexagonal architecture (domain has zero framework imports).
- [ ] Unit + integration tests cover the change. Coverage does not decrease.
- [ ] `./gradlew detekt ktlintCheck koverVerify build` passes locally (when applicable).
- [ ] No new lint warnings.
- [ ] No new dependencies without security and license review (see below).
- [ ] Public API change → OpenAPI spec updated.
- [ ] DB change → Flyway migration + rollback note.
- [ ] Event change → schema versioned with backward compatibility.
- [ ] Docs updated (README, ADR if architectural).
- [ ] Commits are signed off (DCO) and cryptographically signed.
- [ ] Ledger, transaction, payment or auth code has one authorized human approval or
  a permitted owner decision on the exact head SHA.

## Security Checklist (every PR)

- [ ] No hardcoded secrets, tokens, passwords, PII, or real customer data.
- [ ] No `@SuppressWarnings`, `as Any`, `@Suppress("...")` without justification in PR description.
- [ ] No new third-party dependency without:
  - License check (allowlist: Apache-2.0, MIT, BSD-2/3, EPL-2.0, MPL-2.0, ISC). GPL and AGPL would force copyleft on the Apache-2.0 tree — open an issue first.
  - CVE check (no Critical / High open vulnerabilities).
  - Reasonable source review (no obfuscated or suspicious patterns).

### Real names in tracked files

A real person's name can appear in a tracked file two different ways, and they look identical to a
reader — only one of them is a problem. Ask two questions before naming a real person anywhere in
this repository:

1. Is this row **sourced reference data** (drawn from a public register, with an external source
   identifier attached), or an **invented fixture**?
2. Does the classification carry an **implication about the person** beyond what the source itself
   asserts?

**Sourced reference data is fine, and expected.** A sanctions/PEP screening list seeded from a
public register (OFAC, EU, UN, or a national register) legitimately names real, public figures —
that is the correct content for that kind of seed data. Each such row must carry its source
identifier (e.g. a Wikidata id) so the classification is traceable to the source rather than
invented, and so the identifier's presence gives a reviewer (or a future check) a usable signal to
tell it apart from a fixture.

**An invented fixture must not use a real person's name**, especially not in a context — like an
adverse-media / negative-news test — where the classification implies something about that person
the source data does not assert. Use an obviously fictional name instead (`Adverse Subject Zero`,
`Jan Novák`), never a real living or recently deceased person, even a public figure.

A blanket "no real names" rule would be wrong — it would forbid legitimate sourced reference data.
The source identifier is the discriminator: sourced rows carry one, invented fixtures never should
need one because they never claim to be real.

## What NOT to do

- Don't bypass CI (`[skip ci]` is forbidden on `main`).
- Don't disable tests to make CI green. Fix the test or the code.
- Don't commit `.env` files, keys, dumps, or screenshots with real data.
- Don't push directly to `main`. Branch protection will block you.
- Don't squash someone else's commits without permission.
- Don't merge your own PR if it touches CODEOWNERS-protected paths.
- Don't open PRs for security vulnerabilities — use GitHub Security Advisories.

## Local Development

See the [Local development setup](#local-development-setup) section above for prerequisites,
build commands, Docker Compose stack, and common pitfalls.

## Architecture Decision Records (ADR)

Architectural changes require an ADR in `docs/adr/`. See [`docs/adr/0001-record-architecture-decisions.md`](docs/adr/0001-record-architecture-decisions.md) for the process.

## License of Contributions

By contributing to OpenBank, you agree that your contributions will be licensed under the [Apache License 2.0](LICENSE), the same license as the project. The DCO sign-off on each commit is your acknowledgement of this.

## Questions?

- **General questions:** open a GitHub Discussion (when enabled) or an issue with the `question` label.
- **Security issues:** [SECURITY.md](SECURITY.md).
- **Code of conduct concerns:** contact the maintainer privately via the [@JiRaska GitHub profile](https://github.com/JiRaska) (not via public issues or GitHub Security Advisories).

Thank you for helping make OpenBank better!
