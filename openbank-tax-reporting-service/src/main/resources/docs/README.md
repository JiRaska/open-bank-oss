# Tax Reporting Service API

§38d Vyúčtování daně vybírané srážkou podle zvláštní sazby daně — the platform's system of record for the monthly withholding-tax return (ADR-0180).

## Interface

The committed `src/main/resources/openapi.yaml` defines the API contract. Read `/q/openapi` on the running service for the exact paths, request bodies, responses, and contract version of its image.

The filing API lists monthly periods, their remittances, and overdue returns. An operator assembles a period before a different operator records it as filed. The export-capability endpoint reports whether EPO XML rendering is available; when it is unavailable, assembling a return does not submit it. Filing still requires an external submission and a recorded reference.

In JSON, `totalTaxAmount` of a filing and of an observed remittance is a number. The values of a CRS/FATCA return line (`fields` in the `/lines` response) are strings, amounts included, so that they keep the scale stored with the line.

## Access and operations

Bearer tokens are validated against the identity provider. Reads and state changes also require the corresponding OPA decisions; assembling and recording a filing require a human operator. A service account with an operator role cannot perform those state changes. Reading filings, overdue periods, remittance trails and the export capability is authorised as `tax.filing.inspect`, a non-read verb, so the fleet-wide read grants for operator and compliance roles do not admit it: only human staff reach these per-taxpayer returns, never a service account. The application uses a PostgreSQL datasource and applies its Flyway migrations at startup. Its management port serves health and metrics separately from the filing API.

Withholding-remitted events feed the monthly totals. Events with an unexpected type are ignored. Target events that cannot be decoded are counted as malformed and sent to the configured dead-letter topic with their original Kafka key, value, and headers. If a valid remittance cannot be recorded, the write is retried and a persistent failure is also sent there. Both the malformed count and dead-letter backlog need investigation before filing: an affected remittance is absent from the period total until corrected or replayed. The source consumer starts at the latest offset and is not a historical backfill mechanism. A successful application rollout by itself does not prove that a return is complete or submitted.

## Withholding filing lifecycle (§38d)

A monthly filing moves `ASSEMBLED`, `APPROVED`, `FILED`. `POST /api/v1/tax/filings/{period}/approve` records the approver, the time and the SHA-256 hash of the approved figures. The assembler cannot approve (403), and a database CHECK enforces the same rule.

Since API 1.7.0, recording an `ASSEMBLED` filing as filed answers 409 `NOT_APPROVED`. Filing also compares the figures with the approved hash and answers 409 `ATTESTATION_MISMATCH` if they differ. The assembler still cannot record the filing. Filings that were `FILED` before the approval step existed stay valid and carry no approval.

## Catalogue-defined statutory returns

`/api/v1/statutory-returns/catalogues` exposes the versioned jurisdiction catalogue. The ČNB PSP/PEF definitions specify reporting scope, period, deadline, required figures, and arithmetic checks for pension-fund and pension-company returns. An operator can assemble a completed period, a different operator can approve its content hash, and a submitted return records the external submission reference. Corrections create another revision. `/breaches` includes due returns that were never assembled when a reporting start and the reporting entities are configured, and treats an overdue outstanding correction as a breach even if an earlier revision was submitted. Without the reporting start or fund roster it returns unavailable rather than zero. `/deadline-status` answers in that state too: it lists the missed deadlines that can be established and names every return it could not judge, so an undeclared fund roster does not hide a missed company deadline. The returns summed from the pension company's own books (PSP10-12-PS, PSP20-12-PS, PEF12-04-PS) are expected only from the day those books open (`openbank.statutory-returns.company-books.opened`); every other return is expected from the reporting start. A working-day feed without its own start (CEÚ) is not live, so it is neither overdue nor listed as unjudged. The hourly deadline sweep publishes the overdue count and a workflow liveness signal only after the complete check succeeds.

The hourly deadline check (`statutory-return-deadline-check`) needs a declared reporting start (`openbank.statutory-returns.reporting-start`) and, while any catalogue holds fund-scoped returns, a fund roster (`openbank.statutory-returns.fund-ids`). Until both are declared it skips every tick and sets `openbank_workflow_unconfigured{workflow="statutory-return-deadline-check"}` to 1. It records no workflow success and publishes no breach count. The low-severity `WorkflowUnconfigured` alert reports that state, and `WorkflowLivenessStale` stays reserved for a scheduler that runs and fails, or does not run.

Every `@Authorize` route is decided by the OPA sidecar through the libs-runtime PolicyDecisionPoint producer, which this service enables with `openbank.authz.opa-pdp-producer.enabled`. Without that producer no decision point exists and the interceptor fails closed, so every protected route would answer HTTP 503 rather than an OPA decision.

Statutory-return access requires a staff identity as well as the route's role and OPA decision. Inspection uses `tax.statutory-return.inspect`; the policy grants it to permitted staff and refuses service-account principals. Assembly, approval, and submission require `ROLE_OPERATOR` and their respective lifecycle decisions. The application also rejects a service-account actor on all three lifecycle routes, including when OPA enforcement is disabled: an operator role alone does not make a machine a maker, checker, or submitter. This guard checks the principal name and token claims, so a service-account token with a UUID principal name is still refused with HTTP 403. A human operator remains subject to the data-availability checks and the separate maker/checker requirement. Corporate-register inspection has its own OPA action; proposing, approving, and rejecting entries are operator actions. The application independently refuses service-account actors on both reads and writes, including a UUID principal identified by token claims and when OPA is advisory.

`/capability` is authoritative for the current deployment. Pension figures are read from pension-fund-service's period figures (fund balance sheet, year-to-date P&L, unit roll-forward, portfolio, entitlements, participant counts) and pension-service's participant aggregates (contributions by source, payouts, pensioners), using this service's own machine client. In production, the pension-ledger REST client uses mutual TLS: it presents its client certificate and verifies the ledger server against the configured private CA. Fund PSP 20-12 uses separate non-negative revaluation gains, revaluation losses and management fees, alongside signed other investment result and profit/loss. Fund PEF 13-04 uses classified closing loans; unknown positions or unavailable result lines make assembly unavailable rather than zero. The pension company's own balance sheet and P&L use its separate ledger's frozen closes; a returned close for a different requested period makes assembly unavailable. Capital, organisation and dividend facts require approved, effective corporate-register entries. PSP 34-12 PS uses the company's own treasury portfolio at the period end, with the configured reporting currency; it does not substitute a fund portfolio or the bank's treasury. The response must identify the configured company and provide a source statement for every safekeeping account; treasury aggregates holdings of the same ISIN across those accounts. Tax-reporting validates and carries the source-statement metadata while assembling the report. It also requires a declared quantity basis (unit, face amount, or amortised value) and refuses to total one instrument class when its positions use mixed bases. The statutory-return record persists datapoints and their content hash, not the statement identifiers or quantity basis. Source mappings do not prove that an instance is deployed or populated; missing period data still refuses assembly. The regulator wire renderer is unavailable, and this service does not claim to have transmitted a regulator file; verified cell-level rendering is tracked separately. The configured reporting entity IDs and reporting start must be supplied before never-assembled pension returns can be monitored.

The corporate register is available at `/api/v1/corporate-register` for the reporting company. Entries name their source document and are versioned and effective-dated. Only approved entries feed a return; the proposer cannot decide their own entry, and decided entries are append-only. Missing approved values produce an unavailable return response rather than zero.

Before assembling PSP 32-04, PSP 50-04, or PSP 40-01, staff can check `GET /api/v1/corporate-register/effective` with the reporting `entityId`, `periodStart`, and `periodEnd`. The response includes only approved facts effective for that period; a missing fact is omitted, not returned as zero. `GET /api/v1/corporate-register?entityId=…` shows the full audit trail, including proposed and rejected entries. Capital and organisation counts use the latest approved entry effective on or before period end; a dividend entry must be effective within the reported period. If a required fact is absent, an operator must propose it with its source-document evidence and a different operator must approve it before assembly can use it. Until then, assembly returns HTTP 503 for unavailable source data.

For fund PSP 20-12, the return uses the provider's year-to-date revaluation gains, revaluation losses, management fees, other investment result, and profit/loss figures. Revaluation gains, revaluation losses, and management fees are non-negative amounts; other investment result and profit/loss are signed. The catalogue checks the reported profit/loss against its component lines. If the provider cannot supply the required lines, assembly returns unavailable with the provider's reason.

Fund PEF 13-04 uses the closing portfolio's `loansOutstanding`. The provider reports it as unknown while any closing position is `UNCLASSIFIED`, because that position may be a loan; tax-reporting then refuses assembly with HTTP 503 and identifies the number of unclassified positions and the four-eyes classification path. A period from before position recording is also unavailable. Missing loan data is never converted to zero; zero is reported only when the provider has a known closing portfolio and no classified loans.

## Statutory-return register

`GET /api/v1/statutory-returns/history` pages every assembled revision newest first with a keyset cursor and the filters `catalogueId`, `returnCode`, `entityId`, `status`, `periodFrom` and `periodTo`. `/{id}/revisions` shows the correction chain of one return and period, and `/{id}/timeline` the audit trail: assembled, approved, submitted, then acknowledged or rejected, with the actor of each step.

`GET /{id}/artefact` serves the attested canonical content. Its SHA-256 equals `contentHash`, which is also sent as `X-Content-SHA256`. A mismatch means the stored content changed after approval; treat it as an integrity incident and do not refile. The register is readable by ADMIN, OPERATOR, AUDITOR, VIEWER and COMPLIANCE through `tax.statutory-return.inspect`, and appears in the admin UI under Regulatory, Submission Register.

## Outbound transport

In production the calls to pension-service and pension-fund-service go to their private-CA TLS listeners (8443), which require a client certificate. Both REST clients use the `internal-authority` TLS bucket: client identity `tax-reporting-internal-tls` and the `openbank-ca` trust store mounted at `/mnt/internal-tls`, TLS 1.3, with hostname verification. The certificate is transport authentication only; each call still carries this service's own OIDC bearer token, and the providers authorize it by that identity.

## Build identity

The generated `00-build` page in this same documentation index reports the release version, full source commit, and API contract version packaged in the running image. The index is available at `/q/openbank/docs`.

## Shared configuration defaults

This service's `application.yaml` does not declare the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Test coverage floor

The module enforces a Kover LINE floor of **78 %** over its own sources (`build.gradle.kts`,
`kover { verify { … minValue = 78 } }`; the fleet filter excludes `com.openbank.libs.*`). It was
set on 2026-10-17 from a measured 80.94 % (1452/1794 lines) minus two points, ADR-0020 style, and
only ever moves up: lowering it needs a `coverage-floor-lowered: #<issue>` trailer on the PR (gate
`coverage-floor-ratchet`). Before this the module had no `verify {}` rule, so `koverVerify` passed
on any number.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

### Custodian portfolio contract

PSP 34-12 PS consumes the same closed `instrumentClass` reporting vocabulary as treasury:
`GOVERNMENT_BOND`, `CORPORATE_BOND`, `EQUITY`, `FUND_UNITS`, `MONEY_MARKET`, `DEPOSIT`.
Unknown classes refuse assembly. Treasury requires explicit portfolio-local ISIN classification
for government/corporate debt; a CFI code alone is not issuer evidence. The contract fixture is
checked against the producer's actual response serialization and the consumer's DTO/assembler.
This does not establish official regulator taxonomy or deployment of the company instance.

## Pension-fund API v2 client transition

Pension fund period figures are read from `GET /api/v2/reporting/funds/{fundId}/period-figures`. Query periods, machine identity, authentication configuration and returned figures are unchanged. The separate pension participant-aggregate client remains on `/api/v2/pension/reporting`; other tax providers and this service's own public API do not change versions. Consumer Pact and real reporting fixtures explicitly use the v2 fund path.

A separately approved client rollout requires v2 capability across every active fund backend. The provider's deprecated v1 alias permits existing callers during transition, but source fixtures do not prove live capability or regulator delivery. Roll back clients before a v1-only provider, and preserve the provider's revision pins and widened fee precision. No provisioning, submission or deployment is authorized by this change.

## Outbound client configuration

The machine-identity OIDC client (`quarkus.oidc-client`) and the outbound REST clients (`quarkus.rest-client`) are configured under `quarkus:` in `application.yaml`. They used to sit under the top-level `kafka:` key, where Quarkus never read them. Once the treasury portfolio client required the OIDC client at startup, the service could not boot. The base URLs of the five read-model upstreams (pension, pension fund, party, account, balance) must be supplied by the deployment environment. Their local defaults point at localhost.

## Inbound OIDC has no client-id

The inbound `quarkus.oidc` block names no `client-id`. A client-id makes Quarkus introspect any token it cannot verify against the JWKS as that client, and without a `credentials.secret` Keycloak answers `401 invalid_client`. This service validates signed JWTs locally against the JWKS, so no client identity is needed (the outbound `oidc-client` is separate and unchanged). Guard: CI gate `oidc-inbound-introspection-secret`.
