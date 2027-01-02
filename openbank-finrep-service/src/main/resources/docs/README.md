# OpenBank FINREP / COREP Service

Supervisory financial and prudential reporting (ADR-0097): renders EBA FINREP templates (F01.01 Assets, F01.02 Liabilities, F01.03 Equity, F02.00 Profit & Loss, F12.01 allowance movements, F12.02 transfers between impairment stages, F18.00 performing and non-performing exposures, F19.00 forborne exposures) and the COREP C 01.00 Own Funds template from openbank-ledger-service's GL trial balance.

F01 and COREP stock cells read the ledger's cumulative closing balance for the report month. F02 profit and loss reads movements from January 1 through the report month, resetting at each calendar year. A frozen F02 render requires an attested close for every month in that range; a working preview reads the live journal only through the exact requested date. A date inside a month cannot request frozen F02 evidence.

## Interface

The committed `src/main/resources/openapi.yaml` defines the API contract. Read `/q/openapi` on the running service for the exact paths, request bodies, responses, and contract version of its image.

## Build identity

The generated `00-build` page in this same documentation index reports the release version, full source commit, and API contract version packaged in the running image. The index is available at `/q/openbank/docs`.


## Balance-sheet stock and period movements

FINREP F01.01, F01.02 and F01.03, and COREP C01.00, read the cumulative ledger balance at the end of the month containing `asOf`. With `FROZEN` evidence, the source is `GET /api/v1/ledger/periods/MONTH/{asOf}/frozen-closing-balance`; `LIVE_PREVIEW` uses the corresponding `/closing-balance` endpoint.

The frozen closing balance sums hash-verified `FROZEN`/`LINES_V1` monthly evidence through the reporting month. Ledger also compares those amounts with the cumulative journal totals by account and currency. A missing, draft or legacy `HASH_ONLY` target close, a failed included-snapshot hash check, or a mismatch against the cumulative journal is refused with 409 rather than replaced by live numbers. Earlier months with postings must therefore be closed before the frozen stock report can be produced.

F02.00 follows a separate, calendar-year-to-date flow source: `GET /api/v1/ledger/periods/MONTH/{asOf}/frozen-year-to-date-trial-balance` for frozen evidence and `/year-to-date-trial-balance` for live preview. Both cover income and expense movements from January 1 of the reporting year through `asOf`, so a report never inherits a prior year's flows. The frozen route sums hash-verified monthly evidence for every month of the year and is refused when any month's evidence is missing or does not match the journal. A cumulative closing balance must not be substituted for this flow source.

FINREP responses identify the ledger source mode in `sourceEvidence`. Use `LIVE_PREVIEW` to inspect
current books and `FROZEN` for frozen reporting evidence. Follow upstream close and reconciliation failures before retrying a refused frozen report.

## COREP own-funds preview

In the EBA 4.2 C 01.00 template, row r0200 carries other reserves from GL 6030. The aggregate
regulatory deductions in GL 6040 affect the CET1 preview subtotal. The r0300 goodwill cell and the
r0160 profit or loss attributable to owners of the parent cell require separate prudential source
amounts. Both remain flagged data gaps. Capital amounts require CZK evidence before the preview
can state a value. [EBA Reporting Framework 4.2](https://www.eba.europa.eu/risk-and-data-analysis/reporting-frameworks/reporting-framework-42)

## GL classification

Every GL account with a balance must be in the `FinrepCoverage` allowlist; an unlisted code makes the return report `UNCLASSIFIED_GL_ACCOUNT` instead of silently dropping the amount. The treasury and money-market chart (ADR-0315) is classified as follows:

| GL | Meaning | Template rows |
|---|---|---|
| 1001, 1002 | Nostro accounts at correspondent banks | F01.01 r0010 and r0040 (other demand deposits). A credit balance (overdraft) per ledger line is excluded here and reported in F01.02 r0120, r0110 and r0300; F01.01 r0380 adds it back |
| 1510 | ČNB deposit facility | F01.01 r0030 (cash balances at central banks) and therefore r0010; not r0040 |
| 1500, 1501; 1520, 1521 | Placements with credit institutions and their accrued interest receivable | F01.01 r0181, r0183 (loans and advances at amortised cost) |
| 2300, 2301; 2310, 2311; 2320 | Deposits from credit institutions, their accrued interest payable, ČNB lombard borrowing | F01.02 r0110 and aggregate deposits r0120; F01.02 provides no counterparty split |
| 4200, 4201 / 5200, 5201 | Money-market interest income / expense | F02.00 r0010, r0051 / r0090, r0120 |

The ADR-0344 instrument chart (ledger V35) and the V26/V34 additions are classified as follows. `LedgerChartCoverageTest` derives the seeded leaf accounts from the ledger migrations and fails when any has neither an approved mapping nor a documented exclusion. "Only" means the amount reaches that total but no category row is emitted: the IFRS 9 category rows (F01.01 r0050/r0060/r0080/r0141/r0143/r0182, F01.02 r0010/r0020, F01.03 r0090, F02.00 gains/losses) need datapoint ids verified against the pinned workbook first, and the service emits no unverified coordinate.

| GL | Meaning | Template rows |
|---|---|---|
| 1110-1113 | Scheme settlement balances | F01.01 r0040 and r0010, as 1100-1103 |
| 1600, 1601; 1630, 1631; 1640, 1641 | Securities at amortised cost, unamortised premium/discount, accrued interest | F01.01 r0181 |
| 1610, 1611 | Securities at FVOCI | F01.01 r0380 only |
| 1620, 1621 | Securities at FVTPL | F01.01 r0380 only |
| 1700, 1701; 1670, 1671 | Derivative fair value and accrued interest | F01.01 r0380 only |
| 1650, 1651; 1660, 1661; 1680, 1681; 1685, 1686 | Treasury loans, reverse repo and their accrued interest | F01.01 r0181, r0183 |
| 1690, 1691 | Treasury cash in transit | F01.01 r0360 |
| 2400, 2401; 2410, 2411 | Derivative liabilities and accrued interest | F01.02 r0300 only |
| 2420, 2421; 2430, 2431 | Repo payable and accrued interest | F01.02 r0110, r0120 |
| 3100, 3101 | FVOCI revaluation reserve | F01.03 r0300 only; not in COREP C01.00 |
| 4004-4006 | Fee income per currency | F02.00 r0200 |
| 4220, 4221; 4240, 4241 / 5240, 5241 | Treasury loan and reverse-repo interest income / repo interest expense | F02.00 r0010, r0051 / r0090, r0120 |
| 4210, 4211; 4230, 4231 / 5230, 5231 | Securities and derivative interest income / derivative interest expense | F02.00 r0010 / r0090 only |
| 4300-4311 / 5300-5311 | Realised and unrealised treasury gains / losses | F02.00 r0355 (net) and r0670 |
| 1290–1293 | Internal inter-branch clearing, Ledger V53 (ADR-0380 D5) | Eliminates at bank level by account and currency. Omitted from F01/F02 figures. A nonzero clearing balance blocks the return with `INTER_BRANCH_CLEARING_NOT_ELIMINATED`. |
| 9000-9021 / 9100-9121 | Off-balance memo pairs (forward commitments, collateral received and pledged) | None. Excluded from every F01/F02 figure; counted as governed, not as a data gap |

Accrued interest receivable (1520/1521) is one account shared by interbank placements and the ČNB deposit facility, so the facility's accrued interest is reported with loans and advances rather than with cash. Accrued interest payable 2310/2311 is likewise included in aggregate deposits. F01.02 r0130 is debt securities issued and r0150 is hedge-accounting derivatives, not central-bank or credit-institution deposits; both are zero for the current ledger chart. The datapoint ids for these rows and F01.01 r0030 were verified against the pinned Framework 4.2 / DPM 4.2.1 annotated workbook (#13603).

## Credit quality templates F18.00 and F19.00

Both templates fill one row, r0070 (loans and advances), in CZK. Other rows need the counterparty sector or a credit assessment of treasury exposures, which no service holds.

The amounts come from `GET /api/v1/lending/reporting/exposure-quality` for the report date. Lending returns sums of its own recorded assessments: outstanding principal, IFRS 9 stage, days past due, expected credit loss, security received and granted forbearance measures. Non-performing means stage 3 was recorded. Forborne means a reschedule was granted; an assessment that recommends one does not count.

| Setting | Default | Effect |
|---|---|---|
| `OPENBANK_FINREP_LENDING_ENABLED` | `false` | While off, both templates render with no cells and the data gap `EXPOSURE_QUALITY_UNAVAILABLE`; F12.01 and F12.02 do the same with `ALLOWANCE_MOVEMENTS_UNAVAILABLE`. The ledger balance is still read, so a closing month that is not attested returns 409 for all four. |
| `LENDING_SERVICE_URL` | `http://localhost:8126` | Deployed environments use lending's mTLS listener with the finrep client certificate. |

Switch the read on only after the running lending image serves the route. With the read on, a failed call or a missing required field never produces figures. The request fails as described under [Failed reads](#failed-reads) and is counted with the reason `LENDING_UNAVAILABLE`.

The outstanding principal is compared with GL 1200 and the expected credit loss with GL 1400. A difference is reported as `LOAN_BOOK_NOT_TIED_TO_LEDGER` or `LOAN_ALLOWANCE_NOT_TIED_TO_LEDGER` with both amounts. The ledger states balances at month end only. On any other report date the comparison is left out and `LOAN_BALANCES_NOT_COMPARED_WITHIN_MONTH` says so.

Both templates always carry data gaps, so the preflight blocks their packaging:

- **Always:** counterparty sector. F18.00 also lacks credit impairment at origination, and F19.00 lacks refinancing.
- **When the data shows it:** an incomplete provisioning cycle, loans without an assessment, a demonstration risk model, a performing loan more than 90 days past due, foreign-currency loans or security, a reschedule without a recorded measure, an unknown status before forbearance, a forborne loan whose exit from forbearance cannot be judged, accrued interest, and treasury exposures.

## Loss allowance templates F12.01 and F12.02

Both read `GET /api/v1/lending/reporting/allowance-movements` for 1 January to the report date, behind the same switch. F12.01 compares the result with the ledger's allowance accounts. [Loss allowance movements](08-loss-allowance-movements.en.md) describes the columns, the comparison, the data gaps and why F 12.00 is not reported.

## Failed reads

Finrep reads figures from ledger, lending and the risk engine. A fault there is never reported as an error of the caller, and no figures are returned:

| Status | Code | Meaning |
|---|---|---|
| 409 | `LEDGER_PERIOD_NOT_ATTESTED` | The month is not closed with attested ledger evidence, or its frozen evidence failed one of ledger's own checks. This is a state of the period, not an outage. Repeating the same frozen read on ledger returns the reason; the close record does not. |
| 502 | `LEDGER_ANSWER_UNUSABLE`, `LENDING_ANSWER_UNUSABLE`, `RISK_ENGINE_ANSWER_UNUSABLE` | The service refused or failed the read, or its answer lacks or contradicts a required fact. The finrep log names the reason. |
| 503 | `LEDGER_READ_UNAVAILABLE`, `LENDING_READ_UNAVAILABLE`, `RISK_ENGINE_READ_UNAVAILABLE` | The service gave no answer, or finrep could not get a token to call it. The same request may succeed later. |

## COREP liquidity coverage previews

`GET /api/v1/corep/templates/{templateId}` serves C_72.00, C_73.00, C_74.00 and C_76.00 as internal previews. They use the total-currency `.a` coordinates in EBA 4.2 and read the combined CZK view from the same `TIED_OUT` risk-engine snapshot for `asOf`. [EBA Reporting Framework 4.2](https://www.eba.europa.eu/risk-and-data-analysis/reporting-frameworks/reporting-framework-42)

C_72.00 reports market and pre-cap Article 9 values, including Level 2 at r0220 and Level 2A at r0230. C_73.00 reports the modelled outflow total and central-bank secured funding at r0930. C_74.00 reports the 75% bucket before the inflow reduction. C_76.00 uses r0300 for total outflows, r0330 for inflows in that bucket and r0360 for their reduction.

Use `isDataGap` and `gapReason` to distinguish unavailable inputs or classifications from a measured zero. The model does not provide regulatory deposit classifications or the borrower sector for its loan factor. It also lacks the 90% and exempt inflow categories. The previews cover a subset of regulatory cells and are for internal analysis.

## Tracing

The service carries `quarkus-opentelemetry`, so each inbound request opens a server span and its database work joins that trace. The deployed manifest supplies the OTLP endpoint and sampler; with no endpoint set, export is a no-op and boot is unaffected. `FinrepTraceContractIT` pins the trace contract: the submission request span and its `INSERT finrep_submission` share one trace.

## Shared configuration defaults

This service's `application.yaml` does not declare the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Supervisory submission lifecycle

`/api/v1/finrep/submissions` tracks one submission per template, reference period and revision: DRAFT, PACKAGED, SUBMITTING (an exclusive claim held while the transport is called, so concurrent submits transmit once), SUBMITTED, then ACKNOWLEDGED or REJECTED. Opening the same revision twice returns the existing submission. Packaging re-runs the XBRL-CSV preflight and answers 409 while any blocker remains; the stored package is a hashed manifest of identity and framework versions, not an XBRL-CSV archive.

Every submit is recorded as an attempt. No supervisory transmission channel is configured, so the default transport transmits nothing and records `DRY_RUN`, which leaves the submission PACKAGED. Only a `SUBMITTED` transport outcome reaches SUBMITTED, and only a SUBMITTED return can have an acknowledgement recorded. A transport error, a cancelled request or a claim older than `openbank.finrep.submission.claim-lease` (default 15 minutes) leaves the return in OUTCOME_UNKNOWN. It may have been delivered, so it is not resubmitted; an ADMIN resolves it with `POST /api/v1/finrep/submissions/{id}/reconcile` after checking with the supervisor. Submissions and attempts live in the service's own Postgres database (`finrep-db`).

## Submission register and four-eyes approval

A submission moves DRAFT, PACKAGED, APPROVED, SUBMITTING, SUBMITTED, then ACKNOWLEDGED or REJECTED. Packaging renders the template once, runs the preflight and freezes the figures in `package_content`; `package_hash` is the SHA-256 of exactly those bytes. A second person, never the packager, approves that hash. The domain and the `ck_finrep_submission_four_eyes` constraint both enforce this. Only an APPROVED return can be submitted; any other state answers `409 NOT_APPROVED`. A row packaged before migration V2 has no frozen content and must be packaged again before approval.

`GET /api/v1/finrep/submissions/history` pages the register with a keyset cursor and the filters `templateId`, `state`, `periodFrom` and `periodTo`. `/{id}/timeline` shows who did what, including every transport attempt, and `GET /{id}/package` serves the frozen document; its SHA-256 must equal the `X-Content-SHA256` header. The register is readable by ADMIN, OPERATOR, AUDITOR, VIEWER and COMPLIANCE, and appears in the admin UI under Regulatory, Submission Register.

### Blocked packaging

When the preflight blocks a `package` call, the answer is still 409 `PREFLIGHT_BLOCKED`, but the attempt is committed first: the submission moves to `VALIDATION_FAILED` with the failed rule ids and messages (`validationFailures`), who and when. It appears in the history and the timeline. The state is not terminal. Fix the data and call `package` again on the same revision; the last failure stays on the row after a successful package.

Package, validation-failure and approval writes lock the row and compare its state, package hash and last validation failure with what the request read. If another request changed the row first, the call answers 409 `CONFLICT`; read the submission again before retrying.

## Offline XBRL-CSV structure check

The local validator checks FINREP9 or COREP OF report-package structure, XBRL-CSV data types and
taxonomy resolution. It records the package digest, validator version and pinned taxonomy digests.
The structural check skips the EBA validation-rule linkbases. Reconciliation, filing rules,
formula assertions and submission acceptance require their own evidence.

From the repository root, use a Python environment containing `arelle-release==2.47.4` and put
`7z` on PATH. Obtain the **Taxonomy package 4.2** and **Full taxonomy** downloads from the EBA.
The validator checks their SHA-256 digests and resolves schemas offline from those archives.

```sh
python openbank-finrep-service/tools/validate_xbrl_csv_structure.py \
  --module FINREP9 --report report.zip \
  --taxonomy-package taxo_package_4.2_hotfix.zip \
  --full-taxonomy Full_taxonomy_and_technical_documentation.zip
```

A successful run emits `STRUCTURE_VALIDATED`. The existing FINREP preflight still enforces data
completeness and trial-balance agreement independently. The EBA publishes synthetic sample reports
for both supported modules. [EBA Reporting Framework 4.2](https://www.eba.europa.eu/risk-and-data-analysis/reporting-frameworks/reporting-framework-42)

The coordinate check reads the official xBRL-CSV table definitions and compares the repository's
36 ledger-mapper coordinates and monetary datapoint IDs against the same hotfix archive.

```sh
python openbank-finrep-service/tools/check_finrep_datapoints.py \
  --taxonomy-package taxo_package_4.2_hotfix.zip
```

FINREP preflight rejects a frozen trial balance with no reportable rows. It also rejects nonzero
foreign-currency rows until the ledger supplies a verified CZK reporting-currency conversion.
The independent per-currency balance verdict and the reporting-currency checks both apply.

For FINREP9, save the four same-date responses from the frozen template reads. Both tools require
`sourceEvidence: FROZEN` in each response. The draft renderer
writes the 36 supported facts after reconciling assets with liabilities and equity across F01.
Supply the reporting entity explicitly. The example uses the EBA's synthetic entity.

```sh
python openbank-finrep-service/tools/render_finrep_supported_facts.py \
  --entity-id rs:DUMMYLEI123456789012.CON --output finrep-supported.zip \
  --template F01.01.json --template F01.02.json --template F01.03.json --template F02.00.json
```

`SUPPORTED_FACTS_DRAFT_WRITTEN` records the source and package digests. Validate the package with
Arelle, then use the reconciliation check to compare its exact decimal amounts with the four
source responses.

```sh
python openbank-finrep-service/tools/reconcile_finrep_facts.py --report finrep-supported.zip \
  --template F01.01.json --template F01.02.json --template F01.03.json --template F02.00.json
```

`SUPPORTED_FACTS_RECONCILED` covers those coordinates. COREP requires an independently reconciled
prudential capital source. A filing also requires coverage of the other applicable EBA tables.

## Offline scoped F01.01 comparison

The `renderFrozenFinrep` Gradle task reads a staged JSON trial balance and an
independently approved SHA-256 digest. Its arguments are the input path, digest,
approved context identifier, reporting date and a new output path. It verifies
the exact scope, date, input shape and balance verdict before mapping F01.01.
The input is bounded to eight MiB and 50,000 trial-balance lines; the output
path must not already exist.

The input scope identifies its company, domestic/FOS/branch mode, establishment
when applicable and accounting perimeter version. Produce and reconcile that
scope from immutable attributed ledger data. A date-only balance cannot establish
company or branch attribution. This command produces an offline comparison
artifact; activation of a filing flow requires its source, lifecycle and approval
controls. See issue #16356 for the isolated-worker rollout and measured limitations.
