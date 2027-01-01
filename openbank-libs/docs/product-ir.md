# Product IR v1 and v2 (ADR-0352)

`com.openbank.libs.product.ir` in openbank-libs-domain turns a deposit product's
behaviour into data: a typed IR document, validated against
`product-ir/v1.schema.json`, hashed over its canonical form and executed by one
pure interpreter. No service evaluates a revision yet; phase 2 adds signing and
the pinned-revision loader (below) and the `openbank-products` content module.

## The pieces

- `ProductIrParser` parses and validates a document. It rejects unknown keys, a
  missing or duplicate `ruleId`, values beyond the run limits in `IrLimits`, a
  decimal more precise than its canonical scale, a `REJECT` outside
  `prePosting`, and a same-cycle schedule cycle.
- `IrJson` is the strict JSON reader beneath the parser. A `\u` escape must be
  followed by exactly four hex digits (`[0-9a-fA-F]`); a signed (`\u+041`,
  `\u-001`) or non-hex (`\u00G1`) escape is rejected with `invalid \u escape`
  rather than decoded. A number may be at most 64 characters long, with at most 18
  integer digits and a scale of at most 32; the parser holds decimal strings and
  `fromTree` input to the same magnitude bound. Portfolio fixtures follow it too,
  and an account `id` or instruction `type`, when present, must be a string.
- The published schemas are immutable per `irVersion` (ADR-0352 §1), so they do
  not state the number bounds: the parser, for v1 and v2, accepts fewer documents
  than its schema does. No committed IR document is affected.
- `ProductIrCanonical` writes the canonical form: `CanonicalJson` key order, no
  whitespace, fixed-scale decimal strings, null members dropped.
  `revisionHash` is the SHA-256 of those bytes.
- `ProductInterpreter.evaluate(revision, state, event, clock)` returns
  instructions (`Post`, `Reject`, `Schedule`, `Notify`, `Reprice`), each carrying
  `ruleId`, `revisionHash` and `irVersion`. It reads only its arguments, holds
  the 64-instruction cap, refuses an unbalanced `Post`, and returns only the
  `Reject` when a posting is rejected.
- Arithmetic goes through the `ProductArithmetic` port, implemented by
  `FinanceProductArithmetic` in openbank-libs-finance. Rounding is named by
  `RoundingPolicy`; the accrual reproduces interest-service's current
  expression bit-exactly.

## Signing and loading (phase 2)

`com.openbank.libs.productrevision` in openbank-libs-runtime signs a published
revision and lets a consumer load it only after verification.

- `RevisionIdentity(productCode, revisionId, revisionNumber, irVersion,
  revisionHash)` is what a signature binds and what a consumer pins. The signed
  bytes are `signingInput()`: canonical JSON of those five fields plus the
  domain tag `openbank.product-revision-signature.v1`. A bare hash is not
  enough: two revisions with the same behaviour share a hash, and a hash says
  nothing about which revision row a contract pinned.
- `IrSignature(keyId, algorithm, signature)` is a detached signature over that
  envelope, not over the JSON bytes. `algorithm` names the
  scheme so a verifier refuses what it cannot interpret; `keyId` lets rotation
  keep older revisions verifiable.
- `IrSignerPort` signs; `IrSignatureVerifierPort` verifies. Only the catalog's
  publish of an IR-bearing revision holds a signer wired to a real key.
  Consumers get a verify-only port.
- `OpenBaoTransitIrSigner` implements both over OpenBao Transit `sign`/`verify`
  on an asymmetric key (`ed25519` or `ecdsa-p256`). The publish identity gets
  `update` on the sign path, consumers only on the verify path, and nobody gets
  `create` on keys. A 403 refreshes the token and retries once, then fails
  closed. `verify` returns `false` for a wrong signature but throws
  `IrSigningException` when OpenBao is unavailable, so "could not check" never
  reads as "checked and failed". It is a plain class, not a CDI bean; the
  owning service produces it.
- `OpenBaoTransport` refuses `http://`. For an OpenBao served under a private
  CA, `OpenBaoTransport.pemTrustSslContext(caFile)` builds an `SSLContext` that
  trusts only the CA certificates in that PEM file; hostname verification stays
  on. Each service passes it through its optional `...openbao.ca-file` setting.
- ML-DSA-87 half (ADR-0403 D5). `MlDsaIrSignature(keyId, signature)` is an
  additive second signature over the same envelope. The signature is base64 of
  the raw 4627-byte pure ML-DSA-87 signature with an empty context.
  `OpenBaoTransitMlDsaIrSigner` signs with an OpenBao Transit `mldsa-87` key
  (OpenBao 2.7.0+). It sends no `hash_algorithm` and uses no prehash. Before
  returning a half, it checks that the half is exactly 4627 bytes and that it
  verifies under the public key from configuration. `bootProbe()` signs a
  domain-separated probe the same way, which proves the key type with a
  sign-only policy. `IrMlDsa87.publicKey` accepts the raw 2592-byte key that
  Transit reports, or an SPKI. It refuses any key that is not ML-DSA-87.
  `LocalMlDsaIrSigner` holds an in-memory key pair, for dev and test only.
- `DualIrSignatureVerifier` checks the classical half as before. If an ML-DSA
  half is present, it must verify under a key from the configured trusted set,
  even when the classical half is valid. A missing half is broken in two cases.
  The first is when the classical key is in the dual-required set (the key
  marker). The second is when an earlier revision of the same product is dual
  (`IrMlDsaCutover`, the data-derived cutover). Revisions signed before the
  cutover still verify. A revision with no signature at all is
  `BROKEN_UNSIGNED`. Every verdict is its own `DualIrVerdict` value.
  `ObservedIrMlDsaCutover` is in memory and empty on every boot, so the key
  marker from configuration is the mandatory control; a consumer with a store
  should derive the cutover from it. Consumers reach it through
  `ConsumerIrSignatureVerifier` (#18533): only configured classical key ids
  verify, and `PinnedRevisionLoader` passes a copy's ML-DSA half to it, so a
  revision under a dual-required key without a valid half is refused. Every
  accepted key must be dual-required or declared classical-only, else the
  verifier refuses to build. Enforcing today: account and interest; billing is
  pending.
- `HmacIrSigner` (HMAC-SHA256) is for development and tests only. A shared
  secret cannot show who signed, so a deployment must use the Transit signer.
- `PinnedRevisionLoader.load(pin)` loads a revision by its full
  `RevisionIdentity` from a local `SignedRevisionSource` the consumer owns
  (never a live catalog call). It requires the copy's identity, and the parsed
  IR's `productCode` and `irVersion`, to equal the pin, checks that the
  canonical hash equals the pin, and verifies the signature against the pin's
  envelope before returning. Any failure throws
  `PinnedRevisionUnavailableException`, and the consumer must not post. Verified
  revisions go into an immutable cache keyed by pin.
- Each load increments `openbank_product_revision_load_total` with an `outcome`
  tag: `cache_hit`, `loaded`, `missing`, `invalid_ir`, `hash_mismatch`,
  `identity_mismatch`, `signature_invalid` or `verifier_unavailable`. A failed verification has its
  own value and never shares one with success.

Governance for the publish step: `catalog.publish-ir` is its own four-eyes
action, allowed by `rest.rego` only to a human with `ROLE_OPERATOR` or
`ROLE_ADMIN` who is not a machine principal. Maker and checker must differ,
which product-catalog enforces separately.

## Shadow comparison (phase 3)

`ProductShadowRecorder` (`openbank-libs-runtime`, package `productrevision`) is the shared
metrics surface for a service that evaluates the IR in **shadow mode**. That means
asynchronously, off the posting path. An input reaches the shadow in one of two ways:

- **Outbox row (billing, lending).** The service writes a shadow-input row in the same transaction as
  the authoritative decision, together with the frozen facts the IR needs.
- **After-commit row pickup (interest).** The service writes nothing new. A scheduler later
  enqueues the committed decision rows themselves (accruals, capitalisations) that have no queue
  row yet.

Either way, the shadow never runs inside the posting transaction, and its result never changes
what the legacy code decided.

| Metric | Meaning |
|---|---|
| `openbank_product_shadow_inputs_total` | inputs queued. billing and interest count after the authoritative transaction commits; lending counts the insert inside it, so a repayment that then rolls back leaves one count |
| `openbank_product_shadow_compared_total` | inputs where the IR result was compared with the authoritative one |
| `openbank_product_shadow_diverged_total` | comparisons that disagreed |
| `openbank_product_shadow_last_diverged_timestamp_seconds{consumer,product,rule_id}` | Unix timestamp of the most recent disagreement reported by this process for the given consumer, product and rule. The first disagreement creates the series and subsequent agreements leave it alone. |
| `openbank_product_shadow_not_comparable_total{reason}` | inputs that could not be compared. The `reason` is one value of the closed `ShadowNotComparable` set: no IR, revision unavailable, verification disabled, verification failed, verifier unavailable, rule unmapped, required input unknown, IR evaluation failed, or IR fact unsupported (the revision reads a fact the consumer has no read port for, so its `ir` decision mode would refuse it), pin unknown (the contract is older than the IR pin, so its IR is not known and not guessed), pin incomplete (the revision had an IR without a complete signed identity, a defect of the revision), out of scope (the legacy operation has no rule in the IR, whatever IR the contract is pinned to), or processing failed (the comparator itself failed until the attempts ran out). `ProductShadowComparedNothing` ignores no IR and pin unknown, which met no IR, and out of scope, which has its own alert. A consumer calls `ProductShadowRecorder.registerEagerly(...)` for any reason an alert reads, so that reason's series exists at 0 before its first occurrence |
| `openbank_product_shadow_retried_total{reason}` | attempts that will be made again. lending records it and counts not-comparable once per input, at the final outcome; billing, interest and account count not-comparable at every attempt. `ProductShadowComparedNothing` reads both |
| `openbank_product_shadow_last_evidence_lost_timestamp_seconds{cause}` | Unix time this process last lost evidence, 0 = never. `cause` is an outcome ending `_exhausted`, `facts_expired`, `persist_failed` or `lost_lease`. A consumer registers every cause it can report with `ProductShadowRecorder.registerLosses(...)`; one without this series has no alert on lost evidence |

Inputs arriving while `compared` stays flat is the "shadow compared nothing" state. An
all-not-comparable shadow reads as quiet, not as broken, so it gets its own alert
(`ProductShadowComparedNothing`), alongside `ProductShadowStalled` and
`ProductShadowDiverged`. `ProductShadowOnlyOutOfScope` (severity info, 7 days) reports a consumer whose
only decisions are ones the IR has no rule for: nothing is broken, but no evidence accrues.
billing-service is the first consumer.

`ProductShadowDiverged` alerts on a counter increase or a recorded disagreement in
the last hour. The timestamp detects the first disagreement even when the first
Prometheus scrape already sees a nonzero counter. A sampled disagreement stays
visible for the remainder of that hour after the reporting process restarts.
When the timestamp series is absent, use comparison volume and the
not-comparable reasons to establish whether the shadow has meaningful evidence.

The other windowed alerts read counters whose first event Prometheus may also see
only as a series that starts at 1. They count the value of a series that did not
exist when the window began. `ProductShadowStalled` and `ProductShadowComparedNothing`
hold only while the consumer reports, so a service stopped overnight raises neither.

### When shadow evidence is lost

| Alert | Fires when | What to do |
|---|---|---|
| `ProductShadowEvidenceLost` | an input was closed in the last hour because its attempts ran out (`cause` ends `_exhausted`) or its facts were erased at their retention age before it was compared (`facts_expired`) | The input has no verdict and is not agreement. Repair what `cause` names: catalog (`revision_unavailable`), OpenBao (`verifier_unavailable`), a verification that keeps failing (`verification_failed`, billing), any other failure (`transient_failure`, see the service log), or a worker that keeps dying (`claim_exhausted`). A consumer that reports this gauge describes on its operations page how a row that ran out of attempts can be reopened, and until when. An input closed as `facts_expired` cannot be: find out why it waited that long |
| `ProductShadowOutcomeNotWritten` | in the last hour a result could not be written (`persist_failed`) or another run took the claim over (`lost_lease`), and the process still runs 15 minutes later | The lease offers the input again, one attempt older. Check the service's database for `persist_failed`, and run duration against the 15-minute lease for `lost_lease`. If it persists, the input ends as `claim_exhausted` |

An input that finished with nothing to compare (for example `NO_FEES` in billing) counts as neither
compared nor not-comparable. `ProductShadowStalled` reads it from
`openbank_product_shadow_completed_total{outcome}` and does not fire for it.

`ProductShadowStalled` can mean a dead scheduler, or a live one whose every attempt fails for a
transient reason. In billing, interest and account such an attempt adds to no counter when the
failure is a `TRANSIENT_FAILURE`; read the outcome on the queue rows and the service log.

## Authoring surfaces and the toolkit (phase 5a)

A product reaches the catalog through one of three authoring surfaces: the `obp` CLI
(openbank-products), the MCP product tools in openbank-agent-service (`product_lint`,
`product_compile`, `product_simulate`, `product_explain`, `product_propose`), and the Studio form
(phase 6, not on main yet). The first two share one implementation, `ProductToolkit`
(`com.openbank.libs.product.toolkit`): lint, compile, simulate, explain and the DRAFT-revision
proposal plan. Every function is pure and returns a tree written with `CanonicalJson`, so the same
document yields the same bytes on every surface.

The toolkit deliberately lives here and not in openbank-products: that module depends on
openbank-libs-testing, which must never reach a service's production classpath. Simulation takes
the `ProductArithmetic` port as an argument; both surfaces pass `FinanceProductArithmetic`.

Nothing in the toolkit signs, approves or publishes, and obp never holds a real key. `obp sign` is
CLI-only and has two forms. With `--key-ref test:<name>` it signs under an offline test key derived
from a public constant, which proves nothing. With `--publish` it asks the catalog publish path for
the real signature (ADR-0352 §4): it calls `POST /api/v2/offerings/{o}/revisions/{r}/publish-ir`, the
four-eyes action `catalog.publish-ir` that only a verified human checker other than the maker may
perform, with the bearer token from `OBP_TOKEN` (never argv) and `--if-match` as the strong ETag. It
first reads the revision (`GET /api/v2/offerings/{o}/revisions/{r}`): unless its `revision`
counter equals `--if-match` and its stored `content.behaviour` hashes to the local IR's
`revisionHash`, it exits 1 and posts nothing, because a publish is immutable. The POST carries that
same `--if-match`, so the catalog refuses (412) any version other than the one hashed. After the publish it checks the returned signature again;
a mismatch there exits 3 and says the revision IS NOW PUBLISHED.
It exits 69 when the catalog cannot be asked or refuses (401/403, 404, 409, 412 stale If-Match, 422,
428). An I/O failure or timeout after the POST was sent also exits 69 with "outcome unknown: check
revision N before retrying": the catalog may have published, so read the revision before running
`sign --publish` again. There is no MCP sign or publish tool at all.

## Behavioural diff and replay (phase 4)

`ProductBehaviourDiff` (`openbank-libs-domain`, package `com.openbank.libs.product.replay`)
answers "this change moves X accounts by Y" before anyone approves a revision. It takes two
revisions, a portfolio and a date range:

```kotlin
ProductBehaviourDiff(ProductInterpreter(FinanceProductArithmetic))
    .diff(revA, revB, portfolio, ReplayRange(from, to, zone), DiffOptions(materialityThreshold))
    .canonicalJson
```

`ProductReplay` runs every account under one revision, day by day, through the pure interpreter.
On an account's first replayed day it evaluates `onOpen`, whose `Schedule` instructions register
its schedules. Every day after that it runs the customer postings (`prePosting`, the posting
itself if not rejected, then `postPosting`) and then the schedules that fall due. `MONTHLY` runs
on the last day of the month, `QUARTERLY` on a quarter's last day, `ANNUALLY` on 31 December and
`AT_MATURITY` once. `ProductStateTransition` moves the state between evaluations, exactly as in
the golden runner. An evaluation that rejects counts its `Reject` only, never a `Post` or
`Schedule` from the same batch. History older than the longest predicate window either revision reads is
dropped, because no predicate can see it. A run is bounded by `ReplayLimits.MAX_DAYS` and the
interpreter's per-evaluation cap.

It lives in the domain module, next to the interpreter, rather than in openbank-libs-testing. The
Studio approval panel runs it inside a service, and the benchmark measures it. Neither may depend on
the test-fixture library (ADR-0352 §5). It does no I/O. The only inputs are its arguments.

The output is canonical JSON with keys sorted and no whitespace. Every amount is a fixed-scale
decimal string at scale 12. The same input gives the same bytes, and a test hashes two runs to
prove it. The schema is `product-ir/behaviour-diff.v1.schema.json` (ADR-0258 trusted profile:
closed objects, closed enums, local `$ref` only):

| Member | Content |
|---|---|
| `schema` | `openbank.product-behaviour-diff.v1` |
| `revisionA`, `revisionB` | `productCode`, `revisionHash`, `irVersion` |
| `range`, `portfolio` | the calendar, the account count and the generator `seed` (a string, or null for recorded history) |
| `valid` | both runs conserved money. `false` means an interpreter defect, and `obp` and Studio must treat the whole diff as an error |
| `identical` | `valid`, and no account or aggregate bucket differs. Never true when `valid` is false |
| `aggregate.posted` | per `ruleId` × accounting class: debit, credit and net under each revision, and `deltaNet` |
| `aggregate.instructionCounts` | per `ruleId` × instruction kind: counts under each revision |
| `aggregate.outcome` | net customer-deposit movement the product caused (interest, fees, penalties) |
| `accounts` | the same rows per changed account, plus outcome, final balance and rejected postings |
| `signChanged`, `thresholdCrossed` | accounts whose outcome changed sign, or moved by at least `materialityThreshold` |
| `conservation.a`, `conservation.b` | debit and credit totals per currency of every `Post`, and whether they balance |

Rows list only buckets whose two sides differ, so identical revisions give empty lists.

### The diff input document (`obp diff --behavioural`, MCP `product_diff`)

Both authoring surfaces take the same JSON document and parse it with
`BehaviouralDiffInput.parse` (`com.openbank.libs.product.toolkit`) into exactly the arguments of
`ProductBehaviourDiff.diff`. They then print the diff's `canonicalJson` unchanged, so the CLI's
stdout is the MCP text followed by exactly one newline (gate `product-ir-authoring-parity`):

```json
{
  "range": {"from": "2026-01-01", "to": "2026-03-31", "zone": "UTC"},
  "materialityThreshold": "1.00",
  "seed": "42",
  "accounts": [
    {"id": "acc-1",
     "initialState": {"currency": "EUR", "balance": "500.00", "openedOn": "2026-01-01"},
     "postings": [{"on": "2026-01-15", "kind": "DEPOSIT", "direction": "CREDIT", "amount": "100.00"}]}
  ]
}
```

| Member | Maps to | |
|---|---|---|
| `range.from`, `range.to`, `range.zone` | `ReplayRange` | required; ISO dates, both inclusive; a zone id |
| `materialityThreshold` | `DiffOptions` | optional decimal string, default `1.00`, not negative |
| `seed` | `ReplayPortfolio.seed` | optional integer (or integer string) |
| `accounts[].id`, `initialState`, `postings` | `ReplayAccount` | required; ids unique; `initialState` is the golden scenario's state grammar, closed (unknown members rejected, nested ones too), with `currency` and `balance` required |
| `postings[].on`, `kind`, `direction`, `amount` | `ReplayPosting` | required; ISO date inside `range` and not before `initialState.openedOn` (the replay would silently skip either), `EventKind`, `CREDIT`/`DEBIT`, decimal; in date order |

The parser is strict and total: an unknown member, a missing or mistyped field, or a value a
`ReplayModel` invariant rejects is a `ProductInputException` naming the field's path
(`portfolio.accounts[1].postings[0].on: …`). obp prints it as `{"ok":false,"inputError":…}` and
exits 65; MCP returns the same line with `isError`. A diff whose `valid` is false is never shown
as a result: both surfaces report `{"ok":false,"error":…,"conservation":…}` (obp exits 1).
`openbank-products/portfolios/savings-diff.json` is the reference document.

The MCP tool runs the diff in-process on caller input, so the parser also enforces a work budget
and monetary bounds before any replay starts. Each violation is a `ProductInputException` naming
the field and the limit:

| Limit | Value |
|---|---|
| `MAX_RANGE_DAYS` | 3 660 days in `range` |
| `MAX_ACCOUNT_DAYS` | 200 000 for accounts × range days. Replay cost is about linear in this product. The cap comes from `BehaviouralDiffBudgetTiming` (libs-domain tests, off by default: `OPENBANK_PERF=1 ./gradlew :openbank-libs-domain:test --tests '*BehaviouralDiffBudgetTiming*'`). It diffs savings-fixed against a repriced copy over one year at 199 655 account-days, which took about 1.6 to 2.7 s across six timed runs in two builds on a developer laptop on 2026-12-11. A revision with more schedules costs more per day; that worst case is unmeasured |
| `MAX_POSTINGS_PER_ACCOUNT` | 1 000 per account. The document bound below caps the account count and the posting total |
| `MAX_DOCUMENT_CHARS` | 262 144 characters, counted by the parser on both surfaces. Before that, obp and MCP refuse anything over the `MAX_DOCUMENT_CEILING` of 4 × that without parsing it, both as an `inputError` (exit 65 for obp). obp measures the file in bytes and MCP the argument in characters, so the ceiling message names its unit |
| decimals | scale 0..12 and at most 18 integer digits, so `1e999999999` and `1E+5` are rejected. Posting amounts and `materialityThreshold` must not be negative. The bounds apply to every decimal in `initialState` too |

Recorded history reaches it through `RecordedPortfolio.parse` (`openbank-libs-domain`, package
`com.openbank.libs.product.toolkit`). It reads the `obp simulate` fixture grammar as a
`ReplayPortfolio` with a null `seed`, enforces caller-given budgets before any replay, and is strict where the golden
fixture grammar is lenient: a step is exactly `{at, hook: "prePosting", posting: {kind, direction,
amount}}` inside the range, the amount is strictly positive, and the kind is a customer movement
(`RecordedPortfolio.CUSTOMER_KINDS`), because `INTEREST`, `FEE` and `PENALTY` are posted by the
replay itself. Anything else is refused, never dropped or read as zero. The product catalog
serves it as the repricing backtest, `POST /api/v2/offerings/{o}/revisions/{r}/backtest`, which
diffs a revision against the currently effective published one for the Studio approval panel.

openbank-libs-testing's `SyntheticPortfolio.generate(seed, size, shape)` builds a reproducible
portfolio for it. The balances are skewed like a retail book. It adds accounts a cent either side
of each tier or threshold, month-end credits, card spending, withdrawals, savers that never
withdraw, and accounts that open inside the range, including on 29 February.

openbank-simulation's `ProductReplayScenario` replays the signed reference products for several
years. It books every instruction into an in-memory double-entry shadow ledger and checks that
the trial balance is zero at every day end. `ProductBehaviourDiffBench` measures diff throughput.
It was measured on 2026-10-29 on a developer laptop that was running other builds at the time. One
op is 1 000 accounts × one year under two revisions, which is about 732 000 `evaluate` calls. Its
three iterations took 3.3, 3.4 and 4.2 s, a mean of 3.6 s and about 5 µs per evaluation. So
10 000 accounts × 1 year takes about 36 s. In the same run, `ProductInterpreterBench` measured a
p99 of 0.048 ms per golden-set op, inside the 2 ms per-`evaluate` budget. The op allocates about
5.4 GB, recorded in `alloc-baseline.json`.

### Replay findings

The first replay of the reference products found four behaviours. Each was decided as follows:

| Finding | Decision |
|---|---|
| `term-deposit` had no balance rule in `prePosting`, so a withdrawal larger than the balance overdrew it | Defect, fixed in `openbank-products`: a `PROJECTED_BALANCE LT 0.00` reject (`INSUFFICIENT_FUNDS`), ordered before the early-withdrawal penalty so a refused withdrawal is never charged one |
| The savings monthly fee can take a dormant account below zero | Accepted in IR v1. `prePosting` guards customer postings; a scheduled `CHARGE_FEE` is a contractual charge and posts in full. Bounding it needs a new IR construct, and the v1 schema is immutable (ADR-0352 §1); tracked as #14207, folded into the IR v2 issue #14210 |
| The `PROJECTED_BALANCE` reject leaves the early-withdrawal penalty out (`balance + signed`), so a full withdrawal before maturity passed it and the 1 % penalty overdrew the deposit to -penalty | v1 interpreter defect fix, not a product change: published v1 revisions keep their `revisionHash`, and outcomes change only where the old outcome broke the no-negative-deposit invariant, i.e. `balance - amount - penalty < 0` on a `RATE` penalty. There `EARLY_WITHDRAWAL_PENALTY` of kind `RATE` now rejects with `INSUFFICIENT_FUNDS` when `balance - amount - penalty < 0`. Capping the penalty at the balance left was rejected, because a full withdrawal would then pay no penalty at all. IR v1 cannot express balance-minus-penalty, so the check lives in the action, not in a product rule. `FORFEITED_INTEREST_FRACTION` debits accrued interest, not the deposit, and needs no check. `EarlyWithdrawalPenaltyFixInvarianceTest` replays every golden scenario against outputs captured from the pre-fix interpreter: every step outside the condition is byte-identical |
| Capitalisation rounds accrued interest HALF_UP to the cent, so `accruedInterest` can carry a sub-cent negative remainder into the next period | Unchanged in this IR version. Capitalisation rounding is part of every published revision's behaviour, so changing it (to DOWN, or to sweeping the residue at maturity or close) is an IR-version decision, not a shared-arithmetic edit (#14210). Each HALF_UP capitalisation leaves `|r| <= 0.005`, carried rather than accumulated, and negative when the cent was rounded up; an `AT_MATURITY` revision keeps its last `r` on `ACCRUED_INTEREST_PAYABLE`. The replay reports this as the named limitation `v1-capitalisation-residue` and asserts the bound |

### Replay closure check under IR v2 (#14210)

`ProductReplayScenario` asserts exact zero only where IR v2 promises it. Under
`finalResidue: WRITE_OFF`, every final capitalisation must leave
`ACCRUED_INTEREST_PAYABLE` at exactly 0, compared with no tolerance. A final
capitalisation is a `MATURE` with `CAPITALISE` or `PAY_OUT`, or
`CAPITALISE_INTEREST` on `onClose`. Violations are reported as
`final-residue-exact-zero`. Three simulation-only v2 term deposits cover the
paths: capitalise with write-off, pay-out with write-off, and capitalise with
carry.

These paths still carry a residue legitimately, so the replay keeps a bound for
them and does not assert zero:

- v1 keeps HALF_UP, `|r| <= 0.005`, reported as `v1-capitalisation-residue`.
  Its arithmetic is frozen.
- v2 `finalResidue: CARRY`, and every non-final v2 capitalisation (periodic, or
  a `ROLL_OVER` maturity), keeps the bound of the rounding it posts with. Under
  `capitalisationRounding: DOWN` that is `0 <= r < 0.01`. Under HALF_UP the amount
  is rounded under `postingRounding`, so the bound comes from that policy's mode
  and scale: `|r| <= 0.005` for `LEDGER_POSTING`, and `0 <= r < 1` for the
  whole-unit, DOWN `TAX_WITHHOLDING`. It is reported as
  `v2-capitalisation-residue-carried`.
- A product with no final capitalisation keeps whatever it accrued. No
  construct sweeps it.
- `onClose` is a final capitalisation, but `ProductReplay` never evaluates
  `onClose`. That path is held by the `v2-capitalisation-down-and-final-residue`
  golden.
- The check reads the position right after the final capitalisation. A term
  deposit keeps its daily accrual schedule after maturity, with `CAPITALISE`
  and also after a `PAY_OUT` once later deposits refill it. So it accrues again
  after maturity, and nothing capitalises that later accrual.
  The replay reports this as the limitation
  `accrual-after-final-capitalisation`. Whether accrual should stop at maturity
  is an open product decision (#18762).

## IR v2 (#14210)

`irVersion: 2` is v1 plus opt-in constructs, with its own immutable schema
`product-ir/v2.schema.json`. `IrVersion.SUPPORTED` is `{1, 2}`: the at-most-two
the `product-ir-version-lifecycle` gate allows. v1 is unchanged. A v1 document
that names a v2 key is rejected as an unknown key. The v1 canonical form writes
none of them, so every v1 `revisionHash` stays byte-identical (pinned by
`ProductIrRevisionHashGoldenTest` in `openbank-products`). The interpreter also
ignores v2 fields on a revision whose `irVersion` is 1. No consumer pins a v2
revision yet.

| Construct | Values (default) | Semantics |
|---|---|---|
| `interest.capitalisationRounding` | `HALF_UP` \| `DOWN` (`HALF_UP`) | `HALF_UP` rounds the accrued interest under `postingRounding`, as v1 does. `DOWN` posts only whole accrued minor units, so posted <= accrued and the carried remainder is never negative |
| `interest.finalResidue` | `CARRY` \| `WRITE_OFF` (`CARRY`) | Applies only to the final capitalisation: `MATURE` with `CAPITALISE` or `PAY_OUT` (a `ROLL_OVER` is not final), or `CAPITALISE_INTEREST` on `onClose`. `WRITE_OFF` posts the residue `r = accrued - posted` as `ACCRUED_INTEREST_PAYABLE` against `INTEREST_EXPENSE`: debit the liability when `r > 0`, credit it when `r < 0`. Accrued interest ends at exactly 0, also when nothing could be posted. A pay-out pays the posted interest, never the residue |
| `fees[].floor` | amount >= 0 (absent) | `CHARGE_FEE` posts `min(amount, max(balance - floor, 0))`. A non-zero uncollected part is emitted as `Notify` with template `product.fee.uncollected` and variables `feeCode`, `charged`, `uncollected` (scale-free decimal strings), so it is never dropped silently. Absent: the fee posts in full, as v1 |

**Later terms of a rolled-over deposit (#20379).** `ProductState.maturesOn` is the end of the current
term. `ProductStateTransition` sets it from the `AT_MATURITY` schedule a roll-over emits, and v2 measures
an early withdrawal against it. Null means the first term. A consumer that builds the state itself must
supply it for a deposit that has rolled over. v1 ignores it: its semantics are frozen, so a v1 revision
applies the penalty in the first term only.

**Loan repayments (#20317).** Added to v2 before any v2 revision was published, so no signed
document changed meaning. A v2 document without the section keeps its canonical bytes and hash.
`repayment.allocationOrder` lists `FEES`, `PENALTY`, `INTEREST` and `PRINCIPAL` (1 to 4, each
once): the ADR-0264 vocabulary. `ALLOCATE_REPAYMENT` on `prePosting` walks that order over
`ProductState.loanDue` and emits one balanced `Post`: debit `SETTLEMENT`, credit the matching
`LOAN_*_RECEIVABLE` per settled component.

- `loanDue` holds only what is already due, before the repayment. Early settlement is a separate flow.
- Money beyond the listed due components is a `Reject` with `REPAYMENT_EXCEEDS_DUE`. This includes a
  debt on a component the order leaves out.
- Missing `loanDue` fails the evaluation. It never lets a repayment through unallocated. All four
  components must be stated; a fixture that omits or misspells one is refused.
- Amounts must be at the currency's minor-unit scale. The interpreter posts them as given.
- An outgoing posting is not a repayment and produces nothing.
- The parser requires exactly one `ALLOCATE_REPAYMENT` rule without a `when`, and no `interest`,
  `fees` or `termDeposit` section, because those post to deposit accounts.
- Amortisation, restructuring and loan interest are not in the IR yet, and no consumer uses this section.
- The publish simulation replays loans when the candidate or the baseline allocates repayments. Its
  materiality figure counts deposit balances only, so it stays 0 between two loan revisions; read the
  number of changed accounts instead.

**Running state within one evaluation (v2 only).** A v2 evaluation keeps a running
deposit balance and a running accrued interest. Each emitted `Post` updates them, so
the floor of a second `CHARGE_FEE`, or of a fee charged after a capitalisation or
penalty on the same hook, applies to the balance those instructions left. A
capitalisation after an `ACCRUE_INTEREST` on the same hook capitalises, and on the
final capitalisation writes off, accrued interest that includes that day's accrual.
The same running balance is the base of an `ACCRUE_INTEREST` (so an accrual after a
capitalisation on one hook compounds) and of the early-withdrawal overdraw check (so
a fee or penalty earlier in the evaluation counts). Where it starts depends on the
hook. `postPosting`, like every hook other than `prePosting`, receives a state that
already includes the customer posting: `ProductReplay` and the golden runner apply
the posting between `prePosting` and `postPosting`. So it starts at `state.balance`,
and the posting is not applied twice. `prePosting` is evaluated before the posting
happens, and whatever it posts lands after an accepted posting. So it starts at the
projected balance, `state.balance` plus the signed posting, which is the same value
the `PROJECTED_BALANCE` predicate reads.
A forfeited-interest-fraction penalty forfeits a share of the running accrued
interest, so an accrual earlier in the same hook is included. `ACCRUE_INTEREST` is
legal on every hook, `prePosting` included; the parser restricts only `REJECT`,
`EARLY_WITHDRAWAL_PENALTY` and `ALLOCATE_REPAYMENT` to `prePosting`. Under v2 an accrual uses the snapshot
balance plus what the evaluation itself has already posted to the deposit. It never
includes the pending customer posting of a `prePosting`, which may still be
rejected. So on `prePosting` it accrues on the balance before the posting, as v1
does, while a fee floor and the overdraw check use the projected balance.

**Consumers adopting v2.** No service evaluates `prePosting` or `postPosting` today.
The billing and interest shadow comparators and `ProductReplayScenario` evaluate
`scheduled` only. `ProductReplay` and the golden runner apply the customer posting
between the two hooks. The toolkit's portfolio replay (`ProductToolkit.simulate`,
behind `obp simulate` and the agent-service `simulate` MCP tool) takes caller-supplied
fixtures, so it enforces the contract on input: a `postPosting` step carrying a
posting must directly follow the accepted `prePosting` step of the same posting, whose
acceptance applied it to the state. A lone `postPosting` with a posting, one after a
rejected or different posting, or one whose `prePosting` fell outside the window is
refused as a `ProductInputException`, for v1 and v2 alike. A consumer that starts
evaluating a v2 revision on these hooks must pass the balance contract stated on
`ProductState`: before the posting on `prePosting`, after it on `postPosting`. It
must also have a test showing a v2 fee floor on `postPosting` reads the
post-posting balance.

**Where v2 without v2 keys can differ from v1.** The running state means a v1
revision re-tagged as v2 differs where one evaluation acts twice on the same
balance:
- a capitalisation, fee or penalty followed by an accrual, a fee or an overdraw
  check on the same hook;
- an accrual followed by a capitalisation or forfeiture on the same hook.

It also differs for a deposit that has rolled over: v1 applies the early-withdrawal
penalty in the first term only, v2 in every term. That difference is listed as
`later-term`, with its own test in `GoldenDeterminismTest`.

These differences are intentional: v1's snapshot reads and its first-term-only
maturity are the defects this version fixes. The (1, 2) row of the determinism gate's equivalence table therefore has kind
`listed-differences`, not `identical`. Every v1 golden re-tagged as v2 is still
byte-identical, because none of them does either. The first difference is listed as
`running-state`, and `GoldenDeterminismTest` demonstrates it with a v1 revision
that capitalises then accrues on one hook: it accrues 1.00 under v1 and 1.01 under
v2. A row of kind `identical` may list no differences, and a `listed-differences`
row must list at least one, each with its own test.

v1 reads the pre-evaluation snapshot, as it always has, and its goldens are
byte-identical. A v2 evaluation also refuses, with `ProductEvaluationException`, an
account whose currency differs from the revision's, because a floor is an amount in
the revision's currency. v1 is not checked, so its behaviour is unchanged. The v2
schema keeps the two interest keys optional, exactly as the parser does.

In the v2 canonical form, `capitalisationRounding` and `finalResidue` are always
written, defaults included. An absent key and its default value are therefore one
revision with one hash. `capitalisationRounding: DOWN` truncates through
`ProductArithmetic.capitaliseTruncated`. No `RoundingPolicy` names "currency
scale, DOWN", and adding one would widen the v1 schema's closed `roundingPolicy`
enum.

Cross-version equivalence (`product-ir-determinism`): for the pair (1, 2) the
table's kind is `listed-differences` (see below). `GoldenDeterminismTest` re-tags every v1 golden as v2.
With no v2 key present, each must emit the same canonical instructions once
`irVersion` and `revisionHash` are mapped back. The v2 keys have their own goldens:
`v2-fee-floor-dormant-account` and `v2-capitalisation-down-and-final-residue`.
The running-state difference below is listed and has its own test.

The monotonicity question for v2 is answered below ("Monotonicity under IR v2").
This PR does not cover the `ProductReplayScenario` switch from the `v1-capitalisation-residue` bound to an
exact-zero closure check for v2 revisions. Both are follow-ups.

## Testing

The pure golden-scenario parser and runner live with the production arithmetic
in `openbank-libs-finance`, keeping their existing JVM names. Both `obp test`
and the conformance tests use that runner and its money-conservation check.
`openbank-libs-testing` provides `ProductArb` and the fixture loader to tests.
Its golden fixtures are indexed by `product-golden/index.txt`.

## Gates

| Gate | Mode | Fails on |
|---|---|---|
| `product-ir-determinism` | enforced | a scenario missing from the index, an unsupported `irVersion`, a disabled determinism test, a supported version pair with no equivalence row or no test asserting it |
| `product-ir-run-limits` | enforced | a committed IR or scenario over the maxima of its own version's schema |
| `product-ir-authoring-parity` | enforced | a committed `ir/<name>.json` with no DSL product, canonical DSL output that differs from the committed file, or a missing, disabled or weakened parity test for the CLI, MCP or Studio JSON editor surface (a Studio form would be a new surface; none exists) |
| `product-ir-purity` | enforced | an I/O, clock, logging or metrics import under the package, or the detekt rule not active |

## Known v1 language limitation: accrual is not guaranteed monotone

IR v1 does not guarantee that a higher balance accrues at least as much
interest. These constructs are legal in v1 and can each make accrual *fall*
as the balance rises:

- a `Reject` on the same hook as an accrual, gated by a predicate that can
  switch on as the balance rises. A rejected evaluation emits the `Reject`
  alone, so the accrual is discarded above the threshold;
- a bonus gated by a balance-reading predicate that can turn false as the
  balance rises, such as `BALANCE LT x`, `not (BALANCE GTE x)`, an `EQ`/`NEQ`
  comparison, or `balanceMin(window) LT x`;
- an accrue rule whose `when` gate has the same shape.

A tier whose rate is lower than the rate of the tier below it is also
flagged, conservatively, but it cannot make accrual fall. Tiered accrual is
marginal: each band earns its own rate on the part of the balance inside it
(`DepositInterest.tieredDailyAccrual`), so a lower higher-band rate only makes
accrual grow more slowly.

v1 semantics are frozen, so none of these is rejected. Instead,
`ProductMonotonicity.findings(revision)` in `com.openbank.libs.product.ir`
flags each one statically. The check is conservative: under `or` or `not` it
flags any leaf that could fall. `ProductFormalPropertiesTest` holds the
monotone-accrual property for every revision the check passes. `obp lint` and
the MCP lint tool should report the same findings once the shared toolkit
lands (#14205).

### Monotonicity under IR v2 (#14210, answered)

IR v2 guarantees monotone accrual on the same condition as v1: a revision
accrues at least as much on a higher balance when
`ProductMonotonicity.findings(revision)` is empty. Without that, there is no
guarantee. The v2 parser accepts every falling construct. The check is advice,
not validation. As in v1, a falling tier rate cannot reduce accrual under
marginal bands; it is flagged only conservatively. A balance-gated `Reject`
on a `prePosting` hook that also accrues is flagged in every irVersion.

v2 adds one construct the check must know about. A v2 accrual is computed on
the snapshot balance plus whatever the same evaluation has already moved into
or out of the deposit. So a rule that runs earlier on the same hook and
trigger feeds its own gate into the accrual base. For v2 revisions the check
also flags:

- a `CHARGE_FEE` or early-withdrawal penalty before an accrual, when its `when`
  can switch on as the balance rises, or its fee's waiver can switch off
  (for example a fee waived by `BALANCE LT 40000.00`);
- a `CAPITALISE_INTEREST` before an accrual, when its `when` can switch off as
  the balance rises.

v1 accrues on the snapshot and is not affected.

Pinned counterexamples (stub arithmetic, `ProductIrV2MonotonicityTest`):

- a 1% bonus gated by `BALANCE LT 40000.00` accrues less at 40 000.00 than at
  39 999.99. Per day the loss is at most the gated bonus accrual on the
  balance.
- onClose `[CHARGE_FEE, ACCRUE_INTEREST]` with the fee waived below 40 000.00:
  above the threshold the fee lowers the accrual base. Per day the loss is at
  most the accrual on the fee amount.

The v2 constructs are monotone themselves:

- **Capitalisation.** Under `HALF_UP` and `DOWN`, the posted amount is
  non-decreasing in the accrued amount. `DOWN` posts at most what has accrued,
  and leaves less than one minor unit behind. A final `WRITE_OFF`
  capitalisation leaves accrued interest at exactly zero.
- **Fee floor.** Without a waiver, the post-fee balance is non-decreasing in
  the pre-fee balance and never below `min(balance, floor)`.

`ProductIrV2MonotonicityPropertyTest` (openbank-libs-finance) holds all of
this on the production arithmetic. It generates v2 revisions with:

- tiers in any rate order and bonus gates;
- every fixed-scale accrual rounding policy and day count, with generated days;
- both capitalisation rounding modes and both residue rules;
- one evaluation running capitalise, charge-fee and accrue in any order, each
  optionally gated;
- fees of any amount with a non-zero floor and an optional waiver.

Gates are `and` / `or` / `not` trees over `BALANCE` (all six operators) and
`balanceMin`. A `prePosting` evaluation adds an optionally gated `Reject`.
Balances range from overdrawn to positive (an overdrawn balance accrues
nothing, so it is monotone trivially), and the pairs include each threshold's
own edges. The test also
requires the same generator to find falling revisions, and every one of them
must be flagged, so the accrual property cannot pass vacuously.
