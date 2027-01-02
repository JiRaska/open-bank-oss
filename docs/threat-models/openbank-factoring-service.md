# Factoring service — PoC threat model

## Scope and assets

Synthetic factoring facilities, debtor limits, receivables, cash allocations and an append-only event trail. CZK only. This PoC calls the sandbox ledger and Transaction `record-only`; it does not call a payment rail. `FUNDED` requires both durable remote references and does not mean money was delivered. All journals are explicitly synthetic and use isolated test pocket UUIDs.

## Trust boundaries and controls

- Quarkus OIDC verifies Keycloak bearer tokens in `%prod`. Tokens must carry audience `openbank-factoring-service` (`quarkus.oidc.token.audience`); the admin-ui client receives that audience from the staff realm mapper `factoring-audience`. Staff roles provide the coarse gate; the OPA sidecar provides per-action authorization and denies machine identities on every write. OPA errors are 503 and policy denials 403, never fail-open.
- Verification and approval require different authenticated subjects. Database advisory locks plus optimistic locking protect concurrent funding; a database reservation binds every idempotency key to its request fingerprint.
- Flyway owns the schema. Hibernate neither changes nor validates it at startup (`strategy: none`); the PostgreSQL tests are what catches a mismatch. Append-only events are enforced by a database trigger.
- A durable accounting operation stores the immutable ledger identity before any remote call. A Temporal `FactoringReceivableWorkflow` receives post-commit state and accounting signals; only its activities call the ledger and Transaction services. PostgreSQL remains authoritative for business state and commands, while Temporal stores orchestration history and journal IDs. Remote calls run outside factoring database transactions; a saved journal id prevents a second journal after a record-only outage. Stable keys make exact replay safe, but the two remote services and factoring do not share an atomic transaction. A database dispatcher re-signals PENDING/POSTED operations after restarts or a lost signal, at growing intervals up to ten minutes per operation and pod, and a workflow run ends after 1,000 signals once its inbox is empty, so a long outage does not reach the number of signals Temporal accepts per run; this is recovery, not a transactional outbox. A blocking-JPA `pg_try_advisory_xact_lock` serializes dispatch across replicas and is released on commit/rollback; the reactive `PostgresClusterLock` is deliberately not used. Business-terminal state does not close the Temporal inbox and signal-with-start uses `USE_EXISTING` for a running workflow.
- A posted journal cannot be taken back, so nothing is posted that could fail to complete. A collection, credit note or recourse is accepted only for a FUNDED receivable with no other unfinished operation, checked under the receivable's row lock. The receivable changes only when its journal exists. A business conflict at completion is final (`FAILED`, visible to an operator) and is not retried forever.
- Completion, failure and posting lock the operation row and read it again, so two overlapping attempts apply one journal once and a late attempt cannot reopen a finished operation.
- For receivables funded and closed by this version, every balance closes. The journals of funding, collection, credit note, recourse and reserve release leave the receivable and the reserve at zero; the tests replay the real journals and check this. A credit note above the remaining reserve is refused.
- A refused record-only call keeps the posted journal id, and the operator retry finishes that same journal under the same idempotency key. Recourse is off by default (`openbank.factoring.recourse.enabled`) and refused before any journal: enable it only once the transaction service's factoring bindings allow a DEBIT on the seller account.
- Invoice identity ignores case and treats every separator alike, with a database uniqueness constraint: `INV-1`, `inv 1` and `INV/1` are one invoice. It does not catch a separator added or left out between digits: `2024 001` and `2024001` are two invoices, because joining digits would also make `1/23` equal to `12/3`. The person who verifies the invoice has to notice that case.
- Audit events name the authenticated person who acted, never the seller.
- The read overviews (portfolio totals, receivables, accounting operations, facilities, debtor limits, receipts) show the whole book to OPERATOR, CREDIT_RISK, ADMIN and VIEWER, pages of at most 100 rows. They change nothing. Search text is bound as a parameter and its wildcards are escaped.
- The admin UI console sends the signed-in person's own token, so verifier and approver stay two real people. Hiding a button is a convenience; the role policy and the verifier check in the service decide. Operators can propose buyer limits for independent review. Supplier facility creation remains outside this console.
- Only a human `ROLE_OPERATOR` or `ROLE_ADMIN` may retry a deterministic `FAILED` operation. The idempotent command preserves operation, transaction, journal and idempotency identities, writes `ACCOUNTING_RETRY_REQUESTED` with the actor and emits no direct accounting HTTP call. PENDING/POSTED/RECORDED retry attempts conflict; replaying RECORDED funding/allocation emits no new Temporal signal.
- Dedicated `openbank-factoring` client credentials are held only in a Kubernetes Secret. The caller may create/read ledger journals and record CREDIT/DEBIT projections, never reverse journals. Synthetic classification requires a verified allowlisted service-account identity, not an untrusted header alone.
- The AI intake endpoint returns an offline abstention. It neither reads documents nor changes domain state; a future model output is untrusted input requiring provenance, malware scanning and human acceptance.
- Kubernetes uses non-root containers, read-only root filesystems, explicit resources, health probes and a ClusterIP without public Ingress. The generated ingress NetworkPolicy admits same-namespace pods, namespace `admin-ui` on TCP 8160, namespace `observability` on TCP 8085, and namespace `security-scanner` on TCP 8085.

## Customer-edge read boundary

The estimate adds an invoice identifier to the facility and seller predicates.
It uses the original face value, that facility's current rates and the seller's
outstanding exposure in the facility. The only customer-visible outcome of inadequate
seller capacity is an unavailable calculation. The estimate never queries shared
debtor headroom or other sellers' facilities. Eligibility and debtor capacity remain
separate funding checks. No approval, accounting event or posting results from this
calculation. A verified relationship is still required even for a guessed ID.
The arithmetic boundary is exercised by `CustomerEstimateTest`.

The internal `GET /api/v1/factoring/customer/receivables` route is separate from
the staff portfolio. The only intended machine caller is customer-edge. It needs
a verified service token for this audience, the named client check in
`ServiceAccountIdentity` and a dedicated `factoring.customerReceivables` OPA
decision, granted to `service-account-openbank-edge` alone. The mandate provider,
`ConfiguredFactoringReadMandate`, reads bank-issued grants from a deployment Secret. Each
grant binds one person, one company, one facility and one KYB case, and KYB re-attests
that company and case on every read. No grants exist by default. A malformed or ambiguous
list refuses the read. Whoever can write that Secret can expose a seller's invoices, so
treat it as an access-control change. Even when
OPA enforcement is disabled for a local test, forged staff names and headers
alone cannot authorize this read.

A human could change a company header to probe someone else's invoices, or
an operator could enter a seller label that looks like a party UUID. The service
requires distinct canonical actor and business IDs and an independent active
mandate for that pair and this read action. The mandate must resolve a bank-verified
facility and seller. A buyer relationship, debtor registration number, seller
label or profile ID alone confers no right to read an invoice. Both invoice and
facility must match the verified seller and the facility ID before sorting and
pagination. This also keeps another seller's rows out of the next-page signal.

Only a small customer projection leaves the service. It excludes debtor identifiers,
operator identities, accounting references and events. A new workflow state must
be classified for disclosure before it can enter that projection. The read cannot
approve, fund, assign or change a receivable. Both grant Secrets and the edge's
machine audience remain activation dependencies. The edge calls the HTTPS listener on
8443. Tests: `CustomerReceivablesResourceTest`, `ConfiguredFactoringReadMandateTest` and
`CustomerReceivablesQueryIT`.
The [edge threat model](openbank-customer-edge.md) covers the customer's session.

## Buyer limit decisions and company exposure

`POST /debtor-limits` records a pending proposal and returns HTTP 202. The prior direct-write API is retired.
Use separate bearer sessions for the operator and credit officer. Each needs a verified subject and
a single `person_id`. The checker also needs a second factor recognised by the shared staff identity
reader. A missing identity or second factor blocks the action. Both account and natural person must
differ, even for an administrator. The 24-hour proposal stores the exact target and the approved
baseline version. Approval rechecks expiry, baseline and the shared exposure under the same debtor
lock as funding. An old amount restored after a second change still has a newer version. The review
record retains the reason and identities. The queue returns up to 100 open proposals. Creation of
supplier facilities is a separate command with its existing authority.

The company view uses the staff member's existing directory and factoring permissions. For each
read, factoring checks the requested party UUID against the trusted issuer service's active
customer master and current KYB attestation. A merger, revocation or expiry invalidates the
relationship. The buyer lookup uses only the attested `CZ_ICO`. The supplier lookup requires its
own attested facility ID bound to the exact KYB case and revision. A newer revision
requires onboarding to re-attest the facility before it reappears. A seller label, partial registration number, client assertion or local
mapping alone cannot establish either relationship.

The issuer supplies evidence only. Staff roles and the existing factoring policy still control
access. The integration grants no new portfolio, decision or write permissions to staff, the
console or the issuer. A denied caller receives 403. A valid response with no verified link
returns 200 with both relationships null. A single verified link exposes only its own side.
Missing data means unknown exposure. Malformed issuer data or an unreachable issuer returns 503
without exposure. Never fall back to stale links. Buyer usage spans the whole portfolio, so staff
restricted to one supplier need a scoped aggregate before receiving factoring access.

Apply V9 before V10 (V4–V8 are reserved for customer intake, signing and booking; see the
migration order note under the assignment review boundary) and deploy the issuer claim mapping, OPA bundle and new service together with
the console. Drain old writers before accepting proposals. On rollback disable limit commands,
retain the decision trail and revision counters, and keep the original direct writer offline.
Reconcile outstanding proposals against the last effective revision before restoring writes.
If the issuer check is unavailable during rollback, disable the company projection. Retain the evidence links for audit.

## Assignment review boundary (V12)

A decision covers one retained document, facility, ceremony and ordered signer list. An independent
staff policy must authorize each operation. The proposing person, their other accounts and the
signers cannot serve as checker. Revalidate representation and the exact evidence revision before
returning a decision. A changed party link or a withdrawal ends eligibility. The register records
a decision for delegation only. Funding and client submission require separate controls.

The database appends a `factoring_events` row in the same transaction as each proposal, decision
and withdrawal. A withdrawal needs an account, a person and a coded reason. `TRUNCATE` is refused on
both tables. These triggers do not restrain the table owner or a superuser, who can disable them.

**Open: the signer conflict check is not effective.** Signer ids are customer party UUIDs. A staff
`person_id` is an identity-provider attribute (`staff-0001` in the realm template), and no mapping
links the two. An employee who is also a named signer is therefore not detected. The issuer requires
a UUID `person_id`, so the template's staff values are refused today. Do not enable a writer until a
verified staff-to-party link or another conflict control exists.

The JDBC integration test uses synthetic staff, case and representation data, a test-only OPA
extension and a disposable PostgreSQL database. There is no request handler or deployed assignment
rule in this change. Before enabling a writer, independently verify authenticated staff and case
sources, live representation, directory freshness, database privileges, retention and audit access.
Apply V10 first. V4–V8 are reserved and unused, and V11 is unused. Flyway refuses a version below
the applied maximum, so a change that arrives with a reserved version must be renumbered above the
current maximum. To roll back,
stop the writer and retain the review history and withdrawals. Never infer a grant from a missing row.

## STRIDE

| Category | Threat | Control |
|---|---|---|
| Spoofing | A machine or another client acts as staff | Verified bearer token with audience `openbank-factoring-service`, staff roles; OPA policy denies machine identities on writes (`factoring_rest_ext.rego`) |
| Tampering | Two attempts or a changed amount alter the books | Row locks, request fingerprint per key, stable journal identity |
| Repudiation | Someone denies an approval or recourse | Append-only events with the authenticated person |
| Information disclosure | Receivable data leaks | Staff roles, no public ingress, synthetic data only; the manifest calls ledger and transaction-service over mTLS |
| Denial of service | Failing postings fill the dispatcher | Final refusals leave the queue; 20 stuck retries can still delay others |
| Elevation of privilege | One person funds their own invoice | A different person must approve than verified |

Tokens are checked for audience `openbank-factoring-service`. `application.yaml` declares `quarkus.oidc.token.audience`, and the staff realm mapper `factoring-audience` issues that audience.

## Residual risks / non-production limits

Temporal workflow changes require replay/versioning review. Signals are not atomically committed with domain rows; retries and the dispatcher provide eventual delivery instead. No real invoice verification, payout, bank-statement ingestion, sanctions screening, persistent AI proposal store, legal/accounting approval, multi-currency support or calibrated credit policy. Ledger receivable account 1200 is a sandbox proxy, not an approved factoring chart of accounts. Closed accounting dates require an explicit operator retry after the business calendar is corrected; this PoC never silently changes the accounting date. Receivables settled before this version never had their reserve released and get no backfill; their synthetic reserve stays in deposit control. A refused operation blocks its receivable until an operator resolves it; there is no cancel. Failed allocations conservatively retain their cash reservation. Sandbox CNPG is a single instance and has no claimed backup until IAM and an actual S3 object are verified. The manifests are in Git, but Argo CD does not apply them yet.

## Reserve payable and seller balances (#20341)

A retained reserve is a liability to the seller that has not yet been released. Crediting a
customer deposit-control account without its customer dimension prevents reconciliation.
Adding the seller dimension to the reserve would overstate the seller's spendable balance.
Funding therefore credits the seller only for the advance. The held amount is credited to
a separate CZK liability GL. A credit note, recourse and reserve release debit that GL.
Only the actual customer delta carries a customer account and is passed to record-only.

Before enabling dispatch, Accounting must approve a posting, non-deposit CZK liability
and bind its id as `OPENBANK_FACTORING_LEDGER_RESERVE_PAYABLE`. The client rejects a missing
or aliased GL when building a request. The chart and posting permissions remain bank-owned.
Prior to changing this binding, reconcile pending, posted and failed operations against the
original instruction and posting intent. Do not retry an uncertain post with new line facts.
Keep dispatch paused under operator control during the approved migration window. A rollback
must preserve the bank's original journal identities and control-account reconciliation.

A receivable funded before the change has its reserve on deposit control. Debiting the payable for
it would create a negative liability and leave the original reserve in place. The service records
per receivable whether it posted the funding with the payable, defaulting to no. Without it, a
credit note or recourse is refused, and a queued operation that would debit the reserve stops
before the ledger call. Only an approved reclassification may change that record. The image is under
a deploy hold until the chart binding and this treatment are approved.

