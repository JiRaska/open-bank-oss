# Operations

## Build & run

```bash
# Build (locally) — fast-jar (never uber-jar)
./gradlew :openbank-interest-service:quarkusBuild

# Run dev mode (live reload; OIDC disabled in %dev)
./gradlew :openbank-interest-service:quarkusDev

# Local gate before a PR
./gradlew detekt ktlintCheck koverVerify build
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

Image build is host-side fast-jar (`-Dquarkus.package.jar.type=fast-jar`); Dockerfile.deploy COPYs `quarkus-app/` onto the golden runtime. Generic build: `openbank-infra/scripts/build-push-service.sh interest-service`.

## Tax profile fail-safe

A failed tax profile read falls back to the CZ-resident-individual profile and increments
`openbank_interest_tax_profile_resolution_fail_safe_total`. The counter is registered at startup and
reads `0` on a cold pod. The `InterestTaxProfileFailSafe` alert fires on any increase; see the runbook
`docs/runbooks/interest-tax-profile-fail-safe.md`.

An error status or a timeout from account-service or party-service arrives off the request's Vert.x
context. The tax-profile, account-directory and ledger-posting calls resume on the caller's context
(`resumeOnCallerContext`), so capitalization continues with the fail-safe profile instead of failing
with `HR000068`. A new outbound call that is followed by a database step needs the same.

## Endpoints & ports

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/interest/...` | 8125 | business REST API |
| `/api/v1/interest/withholding/remittances/...` | 8125 | withholding remittance API |
| `/api/v1/info` | 8125 | ServiceInfoResource (build + version metadata) |
| `/api/docs` | 8125 | Swagger UI |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8085 | OpenAPI spec |
| `/q/health` | 8085 | liveness + readiness |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

> Management endpoints are served on the separate management port **8085** (`quarkus.management.enabled`, root-path `/q`). The app HTTP port is **8125**.

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod via Vault (ADR-0017)** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — **override in prod via Vault** |
| (datasource reactive URL) | `postgresql://localhost:5432/openbank_interest` | DB connection |
| (OIDC auth-server-url) | `http://localhost:8080/realms/openbank` | OIDC issuer |
| (Redis hosts) | `redis://localhost:6379` | Valkey (wired; no idempotency-key flow in v1) |
| (OTEL endpoint) | `http://localhost:4317` | OpenTelemetry OTLP |

Scheduled jobs (config keys under `openbank.interest`):

| Key | Default | Purpose |
|---|---|---|
| `accrual-cron` | `0 0 1 * * ?` | daily accrual tick (01:00) |
| `capitalization-cron` | `0 0 2 1 * ?` | monthly capitalization tick (02:00 on the 1st) |
| `day-count-convention` | `ACT_365` | default day-count when not set on the config |
| `openbank.outbox.poll-interval` | `5s` | outbox dispatcher tick |

The placeholder secrets are dev-only; production must inject real values via Vault (ADR-0017).

Outbound service-to-service calls (ledger, transaction-service, account-service, party-service and, since #8481, the product-catalog read) authenticate through the named `ledger` oidc-client: Keycloak client `openbank-interest` with its own secret `OIDC_LEDGER_CLIENT_SECRET`, never the shared `openbank-services` principal. The product-catalog read is granted `catalog.read` (published read only) for `service-account-openbank-interest` by `account_rest_ext.rego`; the shared `OIDC_CLIENT_SECRET` client stays configured as the default but no rest-client selects it.

### Rejected catalog rates

`openbank_interest_catalog_rate_rejected_total` counts published deposit revisions whose rate
Interest did not take over; other products are not counted. The alert `InterestCatalogRateRejected`
fires for two days. An earlier rate of the product, if any, stays in force, and a product without
one earns nothing. The reason is in `catalog_interest_event_receipts.reason` with outcome
`REJECTED`. A rejected revision is not read again. Publish a corrected one, with these exceptions:

- The reason names an operator-managed rate: deactivate it before publishing, or the correction is
  rejected too. `DELETE /api/v1/interest/rates/{id}` removes the rate at once and for every date, so
  the product earns nothing until the correction starts. Do it after the last accrual at the old
  rate and just before the correction takes effect.
- The deposit has a tiered rate: Interest does not support it and rejects every such revision.

The catalog accepts a correction only with a later start than the rejected revision. The days in
between keep the earlier rate, or no rate.

### Catalog cursor authentication responses

Interest exposes `openbank_interest_catalog_cursor_auth_responses_total` on its management
`/q/metrics` endpoint (port 8085). The counter records received HTTP `401` and `403` responses
to `GET /api/v2/events` with the fixed label `status="401"` or `status="403"`.
Use the Interest scrape target and compare the increase by status over the same interval as
the catalog snapshot scheduler's failures. The suffix of the request path is matched, so a
base URL with a path prefix is counted too.

Both series are registered at startup and read `0` on a cold pod. Alert on growth, for example
`increase(openbank_interest_catalog_cursor_auth_responses_total{status=~"401|403"}[15m]) > 0`,
never on the series being absent: absence means the scrape target is missing, not that the
Catalog accepted the token.

Failures before dispatch, such as token acquisition errors, do not increment the counter.
A received status identifies the response to that request. It does not identify the IAM cause
or establish that catalog synchronization succeeded.

## Health checks

- **Liveness:** `/q/health/live` (port 8085) — JVM + ArC running.
- **Readiness:** `/q/health/ready` (port 8085) — reactive DB pool + Kafka producer.

Flyway runs `migrate-at-start` with `connect-retries: 10` (2s interval) so the pod waits for the DB on cold start.

## Recording capitalized interest for statements (ADR-0392)

`openbank.interest.record-only-enabled` defaults to `false`. When enabled, a capitalization with
a posted journal and a positive net credit writes an internal `interest.record-only.command.v1`
outbox row in the same database transaction as the capitalization and withholding records.
This flag controls creation of those outbox commands only; setting it to `false` does not stop
capitalization or claim recovery.
The dispatcher uses the existing interest producer credentials to ask transaction-service to
record the net credit against the posted journal. Transaction-service verifies the journal and
uses its stable transaction ID to make repeated deliveries idempotent. Interest stores the
synthetic classification returned in a successful Ledger receipt. The dispatcher restores that
marker for the outgoing HTTP request.

During any mixed-version rollout, quiesce synthetic capitalization ingress and claim recovery.
Drain outstanding claims while booking is quiesced, then keep synthetic ingress and recovery
quiesced until every Interest replica runs this version. Verify the scheduled recovery resumes
a synthetic claim with its original classification. New capitalization claims freeze the
authenticated request classification before the Ledger call. Synthetic replays use Ledger's
synthetic-only posting route. Keep production Ledger trust for Interest disabled. Before
sandbox activation, verify every Interest replica and sandbox-only Ledger trust. Claims with
absent or inconsistent frozen classification are blocked before any Ledger call and counted in
`openbank_interest_capitalization_claims_provenance_blocked_total`.
Reconcile such claims using independently verified original classification and existing Ledger evidence.
Ledger rejects a replay whose classification differs from the original journal. Keep the flag off for this
rollout until the synthetic recovery path is verified. Upgrade every Interest replica before
allowing synthetic capitalization. Earlier binaries cannot read the frozen classification.

Keep the flag off until all replicas that post capitalization journals write the authenticated interest
origin. Reconcile all outstanding capitalization claims from before that cutover against Ledger
by their original idempotency key and complete their recovery before enabling command creation.
Confirm that no pre-cutover claims remain and retain an inventory of recovered, already-booked
journals for statement reconciliation. A replay returns the original journal and cannot add
missing origin. Where a recovered booking needs a statement entry, reconcile it through an
approved exception with evidence of journal ownership and the existing booking.

After activation, verify a qualifying capitalization in the sandbox by matching its ledger journal
to the recorded transaction and checking that the statement reconciles. Transient dispatch
failures back off and retry. Terminal conflicts go to `DEAD` and need operator investigation.

Set the flag to `false` to stop creating commands. Existing commands remain eligible for
dispatch. Check for pending and failed commands before rolling back dispatcher support.

Before downgrading any Interest replica across migration V24, quiesce manual capitalization,
scheduled capitalization and claim recovery. Reconcile outstanding claims marked synthetic while
the current version can still read their classification. Include claims whose Ledger journal
was never posted. An older binary ignores the saved marker and could book an ordinary journal
for one of those claims. Keep the column and the reconciliation evidence through rollback.

## FinOps workload tier (ADR-0057)

`interest-service` is a **money-path service** (listed in `rules.yaml: money_path_services`)
because capitalization and withholding remittance post to the ledger. Its workload has several
trigger shapes:

- **Async outbox dispatcher** (Kafka publisher) — a **T2** (event → 0) candidate (KEDA on consumer-group lag / outbox backlog).
- **Periodic scheduler** (accrual/capitalization cron) — a **T3** (periodic, no listener) shape; the schedule must wake the workload.
- **HTTP read/admin surface** — a **T1** (HTTP → 0) candidate, cold-start tolerant within SLO.

Per ADR-0057 the tier is **derived from measured behaviour**, not hand-assigned. These trigger shapes do not change the service's money-path classification or authorize scale-to-zero. The outbox dispatcher pins the Deployment to `replicas: 1` (single-writer guarantee, ADR-0050), and the cron jobs must fire on schedule. Reconcile the money-path and dispatcher/scheduler invariants before changing the declared tier.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.5% (admin/batch surface) | Prometheus `up{service="interest-service"}` |
| Latency p95 GET | < 150 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latency p95 capitalize | < 500 ms | includes tax-profile resolve + DB writes + outbox insert |
| Outbox lag | < 30 s | pending-age on `interest_outbox` |
| Error rate | < 0.5% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

(Targets are documentation defaults; confirm against the platform SLO register — TBD.)

## Runbooks

### Outbox lag growing

1. Count pending: `SELECT count(*) FROM interest_outbox WHERE status='PENDING'`.
2. Check Kafka reachability and the topic `openbank.interest.accrual.event`.
3. Check dispatcher logs: `kubectl logs -l app=interest-service | grep InterestOutboxDispatcher`.
4. The publisher has a circuit breaker (`failureRatio 0.5`, `delay 5000ms`); repeated failures bound a row toward the DEAD transition (ADR-0050 N5). Inspect `last_error` / `attempt_count`.

### Capitalization fails with "No active rate config"

Cause: no `interest_rate_configs` row active for the product on `toDate`. Action: create/activate a rate config via `POST /api/v1/interest/rates` covering the period.

### Withholding looks wrong (tax 0 when expected, or vice versa)

1. Confirm the interest currency — only **CZK** is withheld in v1; non-CZK is `DEFERRED_FX` (tax 0).
2. Confirm the beneficiary profile — v1 always resolves to the fail-safe CZ-resident-individual default (15 %); legal-entity / treaty / exempt paths require the party tax resolution fast-follow.
3. Inspect the `withholding_tax` row: `treatment`, `rate`, `taxable_base`, `tax_amount`.

### Remittance assembled but cash not moved

By design: `interest-service` moves no cash. The `interest.withholding.remitted.v1` event delegates the odvod to the downstream tax/reporting consumer, which flips the batch to `SETTLED`. Check the consumer, not this service.

## Catalog revision pins (ADR-0341)

With catalog sync on, an account accrues from the published revision it was **pinned** to, never from
"the currently effective" rate. A row in `account_rate_revision_pins` commits together with the account's first
successful catalog-sourced accrual. Rate resolution, first pin and the accrual write share one
transaction owned by a dedicated accrual unit-of-work port; failed accrual persistence must roll
the pin back. The transaction adapter is required by CDI, with no production pass-through fallback. A natural-key conflict is resolved
by reading the committed winner only after the failed transaction has rolled back. V20 backfilled a pin for every existing account from its latest non-reversed
accrual under a catalog-sourced config; operator-managed accounts get no pin and keep operator semantics.

Accrual rate lookup filters the requested currency. The read-only effective-rate lookup without
a currency keeps its currency-agnostic behavior. Optional filtering is constructed before binding
parameters, so a null-test placeholder cannot fail PostgreSQL type inference. Account override,
product fallback and effective-date ordering are unchanged.

**Fail-closed behaviour.** An account is refused (`POST /accrue` answers `409`) when a pin row exists but its
revision does not resolve to a cached rate config, or when the account has catalog accrual history but no
pin. The catalog rate is never used: the account accrues nothing. In the daily run the account counts as
**failed**, logs a WARN and increments `openbank.interest.accrual.catalog.revision.unresolved`; the run is
therefore incomplete, the close-job record is REFUSED, and the ledger **holds the accounting day** rather than
closing it without that interest. The alert `InterestAccrualCatalogRevisionUnresolved` fires on the counter.
Repair the cache (or the missing pin) and re-run for the same business date; the accrual is idempotent per
account and day. A catalog-sourced effective rate met for an unpinned account fails closed the same way and
is counted once, by `openbank.interest.accrual.catalog.rate.unpinned`, which should stay at zero.

## Tech-stack matrix

Auto-surfaced in `/api/v1/info` (from `libs.versions.toml`):

| Component | Version |
|---|---|
| Kotlin | 2.x (platform pin) |
| Quarkus | 3.x LTS |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime) |
| PostgreSQL | 16 (reactive `pg-client` + JDBC for Flyway) |
| Kafka client | SmallRye Reactive Messaging |

## Deploy / release

- Per-service path-scoped CI: test (unit + Testcontainers PostgreSQL/Valkey per JVM, in-memory Kafka), `quarkusBuild` fast-jar, SBOM, image build/push, ArgoCD picks up the tag.
- **Release axis** (release-please) is driven by `version.txt` + Conventional Commits; **API-contract axis** is `openapi.yaml: info.version` (ADR-0048). Do not force them equal.
- GitOps: for image-tag merge conflicts take `--ours` (the freshly-built tag); for RBAC/config take `--theirs` or resolve manually.

## Day-close participation (ADR-0342)

Interest reports to the ledger as participant `interest`. The business date of every accrual and capitalization run is the ledger's accounting day (`Europe/Prague`, via `AccountingClock`), not the UTC calendar date, so a run between 00:00 and 02:00 Prague time is recorded under the day the ledger is actually closing. A capitalization run in which any pair was refused (closed-day 409) or failed for another reason is recorded as not complete and reported `REFUSED` with the counts and fixed failure categories; only a fully capitalized run is reported `RAN`. The same holds for accrual: an account whose accrual threw, or whose balance account-service could not supply, makes the run `REFUSED`, and so does a stranded capitalization claim that recovery could not complete. A `REFUSED` or failed day is not retried by itself; the only ways out are re-running the job for the SAME Prague business date (manual `POST /accrue/all` and `/capitalize` default to that date and are idempotent per account and date) or an operator waiver on the ledger's day-end page. `openbank_workflow_last_success_age_seconds{workflow="interest-close-participation"}` is refreshed only when the ledger accepted the tick's reports, so an unreachable ledger or a persistent 403/404 lets the staleness alert fire. Ordinary reporting failures are recovered without refreshing liveness; coroutine cancellation and fatal `Error` propagate from `reportRecentDays()` instead and likewise record no success.

Automatic day-close evidence and its new aggregate warnings contain only business dates, counts and fixed failure categories (including the account-listing flag). Customer/account/product identifiers and raw upstream exception or refusal text are not copied into this new report flow. This is not a claim that all older interest-service logs are anonymized. Ledger waiver reasons and the operator identity remain intentional audit personal data; do not put customer details in a waiver reason. Shadow remains the default and this does not authorize activation.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Withholding remittance booking

The withholding-tax remittance consumer books its debit through the shared `TransactionClient` facade of the generated `openbank-client-transaction` module (ADR-0319). Only a readable COMPLETED transaction settles the batch; any other 2xx state (FAILED, in progress, unreadable) is thrown as completion-uncertain and retried with the same idempotency key. A 409 is an idempotent success. A 400/422 refusal throws `WithholdingRemittanceBookingFailedException` so the connector dead-letters the event. Any other answer or a dropped connection is thrown and retried with the same idempotency key. A due date that is not an ISO date is rejected once, before any retry, and dead-lettered. No configuration changed.

Before retry logging, completion-uncertain exceptions retain only their controlled status and discard body-binding causes that can contain provider payloads. Retry counts and original idempotency keys remain unchanged. Other exception logging and the shared response-close logger remain outside this bounded guarantee.

## Product-IR shadow comparator (ADR-0352 phase 3)

`openbank.interest.product-ir.decision-mode` selects which path decides. `shadow` (default): `InterestService`'s arithmetic decides and posts every accrual and capitalisation; the shadow only measures. `ir`, the ADR-0352 §9 switch: for an account pinned to a catalog revision (ADR-0341) whose accrual runs under that revision's config, the signature-verified IR decides the accrual amount and the capitalised gross (`InterestIrDecisionService`); operator overrides and unpinned accounts stay on the legacy arithmetic, and withholding tax stays legacy (IR v1 cannot express it). The verified revisions are preloaded by `ProductShadowScheduler` off the posting path, on their own tick (`interest-product-ir-preload`, every `openbank.interest.product-shadow.every`, first run at boot) so a preload failure never stops shadow intake; the accrual transaction never calls the catalog or OpenBao. The preload also preflights each revision with a probe accrual and capitalisation: a revision the IR cannot decide structurally (loyalty bonus, multi-band tier, missing accrue rule, missing capitalise rule unless the fixed rate is zero, unsupported rule shape or rounding, a rate or day count that is not the pinned rate config's, currency mismatch, evaluation error) is recorded as not eligible and counted once as `openbank_interest_product_ir_preload_refusals_total{reason}`, the reason naming the construct (e.g. `PRODUCT_IR_RULE_UNMAPPED:bonus`). A pinned decision the IR refuses is never decided by the legacy path and nothing is posted; every refusal counts `openbank_interest_product_ir_refusals_total{reason}` and alerts (`InterestProductIrRefused`). A **deterministic** refusal (not-eligible revision, unmapped construct, terms mismatch, evaluation error) counts the account or pair as `irRefused` in the run outcome, kept apart from transient failures, and the run is **not complete**: the close evidence reports it as refused (`PRODUCT_IR_REFUSED`), the ledger holds the day, and workflow liveness records no success. A retry cannot clear it. The preload eligibility probe and `InterestProductIrRefused` fire before the first refused run; set `decision-mode` back to `shadow` (or fix the revision) and re-run the business date. The preload covers every pinned revision and every applied revision a new account can still be pinned to, because the first accrual writes the pin in its own transaction and a refusal rolls it back. An account whose first accrual comes before the revision was preloaded is refused as `PRODUCT_IR_NOT_PRELOADED`; a re-run after the next preload succeeds. A revision published without an IR is not eligible (`PRODUCT_IR_NO_IR`) and that is final. A new revision with an IR helps only accounts not pinned yet; accounts already pinned to the old one keep it for life (ADR-0341), so they can only be decided in `shadow`. Check for such pins before switching to `ir`. A **transient** refusal (`PRODUCT_IR_NOT_PRELOADED`, `PRODUCT_IR_IDENTITY_MISMATCH`) fails the account like any other accrual failure; the day is held until a re-run succeeds. Identity: interest holds no productId-to-productCode mapping, so the guard is the pin's record: the pinned revision's rate config must belong to the product being decided, and one product code is never accepted for two interest products. A capitalisation is the IR's only when every accrual in the set was accrued under the pinned revision's config; any operator-override accrual in it keeps the whole set legacy. The decided gross is frozen with the claim (`claimed_gross_amount`, V23) and replayed on a retry, never re-decided; a claim from before V23 retries at the legacy rounding and never consults the IR. Decisions count `openbank_interest_product_ir_decisions_total{kind}`. `ir` with verification `disabled` or with the shadow scheduler off refuses to boot. `ProductShadowScheduler` runs every `openbank.interest.product-shadow.every` (default 5 minutes, on by default) and emits the `interest-product-shadow` workflow-liveness gauge (ADR-0237). Each run first enqueues committed accruals and capitalisations from the last `lookback-days` (default 35) that have no queue row yet. It then re-decides each one with the product IR of the account's ADR-0341 pinned revision. The IR and its signature are read from product-catalog once per revision and kept as a local immutable copy; the posting path never calls the catalog for them.

What is compared, bit-exactly and with no tolerance: the scale-6 daily accrual against the IR's accrual `Post`, and the currency-scale GROSS capitalisation against the IR's capitalisation `Post`. Withholding tax (ADR-0033) is not compared, because IR v1 has no construct for it. These are never compared and are counted as `rule_unmapped`: an accrual made at an account-specific operator override rather than the pinned rate, a TIERED IR with more than one band (the legacy path applies one rate to the whole balance), and a loyalty bonus. A capitalisation under a revision with no capitalise rule is comparable only when the period accrued exactly zero: it is held to zero under the rule label `_no-capitalise-rule`. Any accrued amount stays `rule_unmapped`, and in `ir` mode it is refused; so is every one the IR answers with zero although the accrued total rounds to money. An accrue or capitalise rule is `rule_unmapped`, and not eligible for `ir`, when it has a `when` condition, when it shares its trigger with any rule other than a notification or a schedule, or when the product uses other than the `INTEREST_ACCRUAL` and `LEDGER_POSTING` roundings or `capitalisationRounding: DOWN`. Each of these could pay too little interest without an error. An `AGREED` row is therefore not proof that the revision is eligible for `ir`: that check runs only in `ir` mode, so after switching and before the next accrual run, confirm on every pod that `openbank_interest_product_ir_preload_completed_timestamp_seconds` is recent, no older than a few `openbank.interest.product-shadow.every` periods (0 means that no preload has settled every pinned or open revision yet) and that `openbank_interest_product_ir_preload_ineligible_revisions` is 0. The signed rate and day count are compared with the pinned rate config here and again at every decision (`PRODUCT_IR_TERMS_MISMATCH:rate` or `:day-count`), because once `ir` decides, the shadow compares the IR with its own amounts and cannot see such a difference. If the first stays at 0 or falls behind, or the second is not 0, switch back to `shadow`. An account with no pin (an operator-managed rate) is counted as `no_ir`, outcome `NO_PIN`.

Signature verification is set by `openbank.interest.product-shadow.verification.mode`: `disabled` (the default; nothing is compared, and every IR-bearing input counts as `verification_disabled`), `openbao` (Transit `verify` on key `product-ir-publish`, with an interest role that holds `verify` only) or `hmac` (dev and test only; a production launch refuses to boot with it). In `openbao` mode the client logs in with kubernetes-auth role `interest-ir-verify` (ServiceAccount `interest/interest-service`) and reaches OpenBao's TLS listener `https://openbao.vault.svc:8203`, trusting only the private CA in the mounted `ca.crt` (`openbank.interest.product-shadow.verification.openbao.ca-file`). Provisioning: runbook 0027, *Product IR signing*. Every IR `Post` is checked for money conservation before it is compared. Metrics are the shared `openbank_product_shadow_*` series with `consumer="interest"`. The alerts are the shared `ProductShadowStalled`, `ProductShadowComparedNothing` and `ProductShadowDiverged`. The service may switch to the IR only after divergence has been zero across a full monthly cadence at both scales (ADR-0352 §9–§10).

ADR-0403 D5 (#18533): `openbank.interest.product-shadow.verification.accepted-key-ids` lists every classical key id a revision may be signed under (absent: `key-id` only); a signature under any other id fails verification. `dual-required-key-ids` names the key marker (the dual format's fresh `product-ir-publish-v2`): a revision signed under it must carry an ML-DSA-87 half that verifies locally under a key from `ml-dsa-trusted-keys` (`keyId:base64`, the public key of OpenBao Transit key `product-ir-publish-ml-dsa`), otherwise it is `verification_failed`. The only ids that may verify without the half are the ones in `legacy-key-ids` (default `product-ir-publish`); never list the v2 key there. The service refuses to boot, in every mode, when an accepted id (`key-id` included) is neither dual-required nor legacy, when an id is both, when a dual-required id has no trusted key, or when trusted keys are configured and no id is dual-required. Once a dual revision of a product is stored locally, a later revision of it without the half is refused, also after a restart. The half is kept with the local copy (columns `ml_dsa_key_id`, `ml_dsa_signature`). Configure all three in every consumer before product-catalog switches to the `dual` format.

**Do not return product-catalog from `dual` to `classical`.** Every later revision of a product that already has a dual one is then signed without a half and is refused here, permanently and by design. Roll a bad dual revision forward with another dual one. Dropping the V25 columns on a rollback is just as final: the local copy is immutable and is read before the catalog, so a dual-required revision without its stored half is refused and never fetched again.

### What the shadow retries

Only an evaluation the interpreter refuses (`ProductEvaluationException`) is a verdict on the IR and closes an input as `IR_EVALUATION_FAILED` on its first attempt. An outage is not: a failed OpenBao login is `VERIFIER_UNAVAILABLE`, and any other unexpected failure (for example a database error) is stored on the row as `TRANSIENT_FAILURE`; both are retried. An input gets 12 attempts with a back-off that grows by 10 minutes, about 11 hours in all, and then ends under its reason with the suffix `_EXHAUSTED`. A claim whose worker died or could not write the row expires after 15 minutes and counts as an attempt; a row that only ever lost its workers ends as `CLAIM_EXHAUSTED`. The worker renews its claim before each input and writes only while it still holds it, so a late worker cannot change a row another one has taken over or finished.

A transient failure is not a `not_comparable` reason. Watch `openbank_product_shadow_completed_total{outcome}` for outcomes ending `_EXHAUSTED`: that evidence was lost to an outage longer than the retry window. `openbank_product_shadow_persist_failed_total` counts queue rows that could not be written and `openbank_product_shadow_lost_lease_total` claims another worker took over, all with `consumer="interest"`. Comparison metrics are counted only after the row is written. `ProductShadowEvidenceLost` fires when an input ends `_EXHAUSTED`, `ProductShadowOutcomeNotWritten` when a row could not be written or a claim was lost and the process still runs 15 minutes later. `ProductShadowStalled` can also mean that every attempt fails as `TRANSIENT_FAILURE`, not only that the scheduler is dead.

A claim covers a whole batch, and when it expires every row still in it is charged an attempt, including rows the worker never reached. About 12 expired claims in a row, roughly 3 hours of a worker that keeps crashing, can therefore close rows as `CLAIM_EXHAUSTED` that were never processed. Attempts already used by retries count towards the same 12. Such an outcome says nothing about the IR or about that row; look for the crash first.

Rows ending in `_EXHAUSTED` can be compared again without a time limit, as long as the accrual or capitalisation they point at exists: the queue row holds no facts of its own, and the comparator reads the source row and the account's pin again. A row whose source is gone ends as `SOURCE_MISSING`. Intake does not queue the source again by itself, because its queue row already exists. There is no endpoint for this. It is a reviewed database change, made after the crash is fixed and while no worker is processing the queue: set `status = 'PENDING'`, `attempts = 0`, `next_attempt_at = now()` and clear `claimed_at`, `completed_at` and `outcome`, only on rows whose outcome ends in `_EXHAUSTED`.

## Daily close source evidence

Accrual and capitalization are separate due jobs. A missing completed receipt emits REFUSED,
including when that revokes an earlier RAN. Empty sweeps do not claim an exercised money job.
The reporter refreshes completed days from the earlier of the configured recovery boundary or
the start of the previous calendar month. Retries of unchanged persisted work retain their source
identity and do not move the ledger work watermark. A later changed receipt invalidates a frozen
monthly proof; it cannot repair an already incomplete close. Keep the deployment hold and staged
shadow observation until the full live month and source-scan performance have been reviewed.

Persisted job ownership survives a cron change: setting capitalization to `off` cannot turn an existing refused run into SKIPPED. Its refusal continues to hold close; a completed retry retains its exercised-job evidence even while the cron remains off.


Observed due-job obligations are now retained separately from actual run receipts. Disabling or moving a scheduler after a missing-work refusal cannot remove that obligation, including after restart. Only a real completed run or an attributable ledger waiver can resolve it. Observations do not fabricate completed jobs or reconstruct schedules that were never observed. Rollback retains both obligation and run tables.

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

## Accrual and capitalization liveness

The `interest-accrual` and `interest-capitalization` workflow-liveness gauges (ADR-0237) record
success only for a COMPLETE run, via `WorkflowLivenessRecorder.recordRun`:

- accrual: no account failed, no balance was unavailable, and the account listing was read;
- capitalization: no pair failed and no posting was refused because the accounting day was closed.

So a run that skipped every account (for example, every balance read answered 403) leaves
`openbank_workflow_last_success_age_seconds` climbing, and `WorkflowLivenessStale` fires at 2x the
interval. Skipped and failed units are counted in
`openbank_workflow_units_total{workflow,outcome="failed",reason}`, with reasons
`accrual_failed`, `balance_unavailable`, `listing_failed`, `capitalization_failed` and
`refused_closed_day`. Capitalization refusals did not affect liveness before this change.

`InterestAccrualBalanceUnavailable` alerts on any increase of the accrual's `balance_unavailable`
count over 2 days. The service registers that series at zero at boot, so the first failure after a
restart is visible to Prometheus.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.
