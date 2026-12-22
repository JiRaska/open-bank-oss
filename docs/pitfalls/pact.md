# Contract tests (Pact): full write-ups

The root `CLAUDE.md` carries the short rule for each entry; this file carries the evidence, verbatim.
References such as "the next bullet" mean the root `CLAUDE.md`.

## PT-01

- **One BROKER-sourced `@Provider` test per provider.** Two verification classes with the same
  `@Provider` that both pull from the broker collide — each fetches every pact the broker holds; use
  a single test that picks the target per interaction in `@BeforeEach`. This does NOT forbid a second
  class with a different *source*: the sanctioned pair is a `@PactFolder` class (always runs, no
  infra) plus a `@PactBroker` + `@EnabledIfSystemProperty(pactbroker.url)` one (main-push only), as
  `openbank-ledger-service` carries. Do not read the older, shorter form of this rule ("one test per
  provider, gated on `pactbroker.url`") as licence to have only the broker class — see the next
  bullet for what that costs.

## PT-02

- **A consumer pact alone CANNOT catch a wrong request path — only the provider replay can.** The
  Pact mock server answers whatever path the client asks for, so pointing a client at a route that
  does not exist leaves the consumer test green; the real provider has no such route, so only
  verification goes red. Both halves were measured on #2283: renaming a response field in the client
  DTO reddens the *consumer*, changing the path reddens only the *provider*. A committed pact nobody
  replays is therefore worthless against the likeliest defect — and that is exactly how
  finrep-service shipped a call to `/api/v1/ledger/trial-balance`, a ledger path that has never
  existed, breaking every FINREP/COREP render while its unit tests passed against a mocked port
  (#2269). Never add a consumer pact without wiring (or confirming) the provider's `@PactFolder`
  replay. **`@PactFolder` specifically, and confirm it runs on a PR** — a `@PactBroker` class does
  not count: `_service-ci.yml` puts the PR lane on `ubuntu-latest` and blanks `PACT_BROKER_URL` off
  main-push (the broker has no public ingress, ADR-0056), so its
  `@EnabledIfSystemProperty(pactbroker.url)` gate skips it and the contract is replayed only *after*
  the merge. Measured 2026-07-25: **16 of 27 committed pacts** were in that state, across eight
  providers, several money-path (#2327) — and the estate reached 33 pacts the same day, so an audit
  was never going to hold it. `check-pact-provider-replay.py` now enforces it (`Validate manifests`,
  #2338): it derives the covered set from `pacts/*.json` and the `@Provider`/`@PactFolder`
  annotations, and a class that exists but cannot run — broker-sourced, gated, or excluded by its
  `build.gradle.kts` — does not count. `KNOWN_UNCOVERED` in that script is now **empty** (#2327
  closed): every committed pact is replayed on a PR. An entry added there needs a reason, and the
  check fails on a stale declaration in either direction, so a new debt cannot quietly become
  permanent. What this buys you: a NEW pact for a provider with no `@PactFolder` replay is red at PR
  time, instead of being discovered by a later audit.

## PT-04

- **A test excluded from CI is a place where two artefacts drift with nothing to notice.** The last
  ungated pact was swift's, and it stayed ungated because the module excluded its own consumer tests
  when `CI=true` — so the pact was never regenerated, and the drift gate declared it out of scope for
  exactly that reason. Under those two facts the test and its committed pact were free to disagree,
  and did: the test asked for a `SETTLED` status `SwiftStatus` has never contained, while the pact and
  the provider's `@PactVerifyProvider` both said `COMPLETED` (#2319). **The stated reason for the
  exclusion was also false** — "PactConsumerTestExt auto-publishes and the broker hangs" does not
  reproduce (17 s with a broker URL set, no publish attempt in the log), and 26 other modules forward
  the same `pactbroker.*` properties while running their consumer tests in CI. Before honouring any
  "this test can't run in CI" comment, reproduce it; the exclusion costs a gate, and the comment is
  the only thing asserting it was ever needed.

## PT-05

- **In a consumer test the expected path must be a LITERAL; only the outgoing request may be
  reflected off the client's `@Path`.** Deriving *both* sides from the annotation feels DRY and is
  vacuous — expectation and request move together, so the test stays green when the client points
  at a route that does not exist. Measured on #2290: with the assertion removed, a pact whose path
  came from the annotation passed against the broken `/api/v1/ledger/trial-balance`; with the path
  written as a literal, both interactions went red. The asymmetry IS the test.
  (`ProductCatalogPactConsumerTest` from #2283 still has the symmetric shape, and its KDoc promises
  a redness it cannot deliver at the consumer layer — the provider replay is what backstops it;
  tracked as #2328. A 2026-07-25 audit of all 27 consumer tests found it is the only one.)

## PT-08

- **A gate whose SCOPE is a hand-kept list of the thing it checks reads as *passing* when the list
  is short, never as *unchecked*.** `pact-drift-check.yml` regenerates consumer pacts and asserts
  `git diff --exit-code -- pacts/`; that diff can only see files the regeneration step rewrote, so
  a module missing from the list leaves its committed pact untouched, the diff finds nothing, and
  the gate is green about work it never did. `:openbank-interest-service` sat that way from the day
  its pact was committed, and `:openbank-fx-service` needed a hand-edit in #2284. The scope is now
  DERIVED from the `@Pact(consumer = .., provider = ..)` annotations by
  `.github/scripts/derive-pact-drift-scope.sh`, which also fails on an orphan pact, an uncommitted
  pact, and a module dropped out of scope without declaring what that strands. Generalize: never
  let a gate's coverage set be maintained separately from the artifacts it covers — enumerate the
  artifacts, and make the exclusions the thing a human has to justify.
