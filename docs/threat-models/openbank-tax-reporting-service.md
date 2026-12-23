# Threat model — openbank-tax-reporting-service

## 1. Scope & purpose

Statutory tax reporting (ADR-0180): the §38d withholding return (*vyúčtování daně vybírané
srážkou*). The service observes interest-service's withholding remittances, groups them into
monthly filing periods, lets an operator freeze a period (`OPEN → ASSEMBLED`), a second person
approve its figures (`ASSEMBLED → APPROVED`) and an operator record that the return was submitted
with its tax-office reference (`APPROVED → FILED`). It moves no money and
posts nothing to the ledger; the money was withheld and remitted by interest-service. What it
produces is a figure a bank reports to the tax authority, so the asset at stake is the
**correctness and completeness of a filed tax return**.

ČNB pension-company returns additionally read the reporting legal entity's own ledger. The ledger
instance is separate from the bank's and from pension-fund assets. This service reads frozen
period evidence; it neither posts journal entries nor substitutes bank or fund balances.

Deployed for the first time by #5760. Not in `money_path_services`.

## 2. Data flow (DFD)

```
interest-service ──outbox──▶ openbank.interest.accrual.event ──(Kafka mTLS, own group)──▶ tax-reporting-service ──▶ tax-reporting-db (CNPG)
                                                                                                │      │
                                         openbank.dlq.tax-reporting.withholding-remitted-in ◀──┘      └── OPA sidecar (localhost:8181)
operator / auditor ──(OIDC)──▶ admin-ui ──(bearer)──▶ tax-reporting-service
tax-reporting-service ──(OIDC machine bearer; production mTLS prerequisite)──▶ pension-company ledger
account-service   ──▶ openbank.accounts.account.created ────────(Kafka mTLS, own group)──▶ tax-reporting-service (CEÚ register)
account-service   ──▶ openbank.accounts.account.status-changed ─(Kafka mTLS, own group)──▶ tax-reporting-service (CEÚ register)
delegation-service ──outbox──▶ openbank.delegation.events       ──(Kafka mTLS, own group)──▶ tax-reporting-service (CEÚ register)
party-service      ──outbox──▶ openbank.party.events            ──(Kafka mTLS, own group)──▶ tax-reporting-service (CEÚ classification)
```

Trust boundaries: Kafka (mTLS, the `tax-reporting-service` KafkaUser holds Read on the account
lifecycle topics and its own consumer group, Write only on its own dead-letter topic); staff → service (in-cluster,
NetworkPolicy admits admin-ui and the platform scrapers only, no ingress); service → database
(single-owner CNPG cluster, backed up to S3 via Pod Identity); service → pension-company ledger
(a separate legal entity's financial evidence, with independently configured instance URL and
ledger authorization). This code PR does not prove deployment, credential projection or transport
reachability. Production named TLS configuration and the separate ledger deployment are supplied
by the follow-up #12500 and require rollout verification before company-books reporting is enabled.

Outbound reads for the ČNB pension returns (#12468): tax-reporting-service ──(own client
`service-account-openbank-tax-reporting`, ROLE_API)──▶ pension-service (`pension`, participant
aggregates) and pension-fund-service (`pension-fund`, fund period figures), over the providers'
private-CA TLS listeners (8443). The default TLS bucket trusts only the fleet CA
(`tax-reporting-internal-tls` ca.crt) with hostname verification on, so the bearer token never
crosses the cluster network in cleartext. The providers' NetworkPolicies admit the `tax-reporting` namespace; each side's
grant and STRIDE rows live in the provider's own model (pension §4b, pension-fund boundary 4).

## 3. Authn/Authz

- Every route is behind Keycloak OIDC (`@RolesAllowed`); there is no anonymous surface. The service
  validates inbound bearer tokens against the realm JWKS. Outbound `CompanyLedgerClient` carries
  `@OidcClientFilter`: it uses the configured tax-reporting machine client, not the staff caller's
  bearer identity. Its credential must be supplied through deployment secret configuration;
  this PR neither adds a credential nor proves that it is projected in a running deployment.
- The company ledger must authorize that machine for `ledger.read` on frozen evidence only.
  `PENSION_COMPANY_LEDGER_URL` must name the reporting company's instance, never the bank's.
  The #12500 follow-up binds this client to a named TLS bucket with CA trust, client certificate
  and hostname verification. That production transport is a prerequisite, not a verified rollout
  claim of this code PR.
- `@Authorize` on every route of `TaxFilingResource` asks the OPA sidecar.
  `tax_reporting_rest_ext.rego` grants `tax.filing.inspect` to real staff (operator, admin, auditor,
  viewer, compliance) and `tax.filing.assemble` / `tax.filing.file` to a real operator. Both rules
  exclude `service-account-*`, so the shared M2M account cannot read, freeze or file a return.
  The new read verb deliberately does not end in `.read`: it bypasses both generic read grants and
  is reachable only through the extension's rule. Main #12488 independently excludes
  service-accounts from `compliance-read-any`. Previously published tax images may still emit
  `tax.filing.read`, so the legacy verb remains excluded from `operator-read-any` and temporarily
  staff-only in the extension until those images have drained. Removing the exclusion first would
  reopen that old verb to shared service-accounts with `ROLE_OPERATOR` during rollout.
  No action sits in `rules.yaml: authz.role_action_matrix` (#3765/#3734).
- `StatutoryReturnResource` (ADR-0336 ČNB pension returns) carries `@Authorize` on every route:
  `tax.statutory-return.inspect` for the reads and `.assemble` / `.approve` / `.submit` for the
  lifecycle. The verbs are deliberately not `read`/`list`, so base `operator-read-any` and
  `compliance-read-any` (which match on those suffixes for any HUMAN-typed principal, the shared
  service-account included) can never grant them. The extension grants inspect to real staff and
  the lifecycle to a real operator, both excluding `service-account-*` and requiring a HUMAN
  principal (so no AI agent). Independently of OPA, the resource refuses a service-account token
  as maker, checker or submitter (`TaxReportingActor`: the `service-account-` username, the
  `service-account-<azp>` shape, or a `client_id` claim), and `StatutoryReturn.approve` refuses a
  checker who is the maker.
- `CorporateRegisterResource` (the operator-maintained figures feeding PSP 32-04, 50-04 and 40-01)
  follows the same pattern: `tax.corporate-register.inspect` for the reads (real staff only) and
  `.propose` / `.approve` / `.reject` for changes (a real operator only), all excluding
  `service-account-*` and requiring a HUMAN principal. The resource independently refuses a
  service-account token on both inspection routes and as maker or checker through the same
  claim-aware `TaxReportingActor`, including UUID principals and advisory OPA, and `CorporateRegisterEntry`
  refuses a checker who is the proposer.
- `AUTHZ_ENFORCE=true` from the first rollout. Every allow test has a matching must-deny.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **Spoofing** | A forged remittance event inflates or deflates a period | Kafka is mTLS-only. Only interest-service's KafkaUser holds Write on the source topic. The consumer acts only on records carrying the outbox relay's `ce-type` header |
| **Spoofing** | One person both freezes and approves or files a return | `TaxFiling` refuses approval by the assembler (403), backed by the V9 CHECK `chk_tax_filing_approver_not_assembler`, and refuses `markFiled` when the filer is the assembler. Filing without an approval is a 409 (`NOT_APPROVED`). The rego grants none of the transitions to a service-account |
| **Tampering** | A redelivered or retried remittance is counted twice | `observe` is idempotent on the remittance id (the `duplicate` outcome) |
| **Tampering** | A period's totals change after it was frozen | `ASSEMBLED` freezes the totals. Approval records the SHA-256 of the approved figures and filing compares it again (409 `ATTESTATION_MISMATCH`). An illegal transition is a 409 (`TaxConflictException`) |
| **Repudiation** | Dispute over who froze or filed a return | `assembledBy` / `approvedBy` / `filedBy` hold the authenticated subject, with timestamps, on the filing row |
| **Information disclosure** | Withholding amounts leak | Confidential classification. No ingress. Reads go to staff only. `tax.filing.inspect` is not a `.read`/`.list`, so neither generic read rule reaches it. The temporary old `.read` verb stays on the operator exclusion list; main #12488 also excludes service-accounts from compliance-read-any. Check both verbs with the generated bundle during rollout |
| **Denial of service / loss** | A database outage while remittances arrive | A failed write is retried, then rethrown. The channel's dead-letter strategy parks the record on its own DLQ topic. Acking it would silently understate the return. A dead-lettered record is still missing from that period's return until it is replayed, so it needs an operator |
| **Elevation of privilege** | A service-account holding `ROLE_OPERATOR` assembles, approves (as the four-eyes checker) or submits a ČNB statutory return | Non-read `tax.statutory-return.*` verbs, granted only to real staff by the extension; the resource also refuses a service-account token. `StatutoryReturnMachineActorIT` drives it over HTTP, `opa eval` against the generated bundle |
| **Elevation of privilege** | A backend service-account holding `ROLE_OPERATOR` assembles, approves or files | Every lifecycle rule, including `tax.filing.approve`, requires a principal that is verifiably not a machine (`not principal_is_machine`, fail closed; the id is never consulted). Tested with service-account principals |
| **Tampering / wrong legal entity** | A company return uses bank or pension-fund books, live mutable totals, incomplete periods or another currency | Separate company-ledger URL and authorization are rollout prerequisites. `CompanyBooksCalculator` sums frozen YEAR evidence for prior years and MONTH evidence for the current year, requires a balanced flag, known account types and the reporting currency, and refuses any unavailable period. `CompanyBooksCalculatorTest` and `CompanyBooksGoldenIT` cover arithmetic, missing evidence and refusal paths |

## 5. Residual risks and follow-ups

- Company-books reporting remains unavailable unless the books-opened date is configured. Before
  enabling it, verify the separate legal entity's complete frozen history, reporting currency,
  machine authorization and #12500's production mTLS settings. A wrong URL or opening date is an
  operator configuration risk; passing local stub tests does not establish live source identity.

- EPO XML rendering is not built (`UnavailableEpoRenderer`). An operator submits through the EPO
  portal or a data box and records the reference. The service reports this through
  `/export-capability` and does not imply it can render the file.
- There is no alert yet on the dead-letter topic's depth. One dead-lettered remittance means an
  understated return. That alert, and a replay procedure, belong with the first operational
  review after deploy.

- **CEÚ register projection (ADR-0367, #15292).** The service now reads account lifecycle and
  delegation events into `ceu_register_fact`, an append-only bitemporal projection holding
  identifiers only (account, party, grant ids; account number; currency). No name, birth number or
  address is stored; CEÚ person data is to be read from party-service at render time. The new
  KafkaUser grants are Read on the account lifecycle topics, the delegation topic and the party topic, and Write on their dead-letter topics only.
  Two risks carried forward: (1) **synthetic leakage** — an ADR-0252-tainted account reported to
  ČNB would be a misstatement to a central register; tainted facts are recorded with their flag and
  excluded at snapshot time with a counted drop, and a party-service `SYNTHETIC` classification
  excludes the party's accounts and ties even when the account or grant event was untainted; and the header parse is fail-to-real (an absent or
  malformed header reads as real, so leakage is bounded by canary activity, never suppression of
  real accounts); (2) **dead-lettered register events** — a parked AccountCreated is an account
  missing from the next overview until replayed, the same shape as a parked remittance above.
  A parked AccountClosed leaves a closed account visible on that overview until replayed.
  An unreadable account record with no `ce-type` is dead-lettered, not acked as ignored.

## 2026-11-14 - tax-reporting-service caller wired in the deployed manifest (#16074)

Outbound edges are now set in the deployed manifest, after `quarkus.rest-client` started binding (#16056):
- pension-fund-service, party-service and account-service are called over 8443 private-CA mTLS. The client identity is `tax-reporting-internal-tls`, through the `%prod` TLS bucket `internal-authority`, with server hostnames verified.
- pension-service is called on 8443 with server TLS, verified against openbank-ca; pension-service does not yet require a client certificate.
- balance-service is called over plaintext 8103, because no mTLS listener exists there yet. This is declared V9.1 debt, tracked in #16075.

Every call carries this service's own client token (`openbank-tax-reporting`, ROLE_API), never the shared services client. Each upstream's rego admits that principal id for the reporting reads only. Regenerated network policies admit this namespace on the five upstreams and nothing else. Residual risk: the bearer token crosses the balance hop in plaintext until #16075 lands.
