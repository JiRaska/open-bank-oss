# Threat model — openbank-pension-service

## 1. Scope & purpose

Participant side of the pension platform (ADR-0334): the `PensionContract` aggregate, its
lifecycle (`DRAFT → PENDING_ACTIVATION → ACTIVE ⇄ SUSPENDED → TERMINATING → PAID_OUT |
TRANSFERRED_OUT | CLOSED`), strategy elections, contribution schedule, beneficiaries, and the
evaluation of jurisdiction packs (state incentives, tax relief, payout and clawback rules).

Slice S1 moves **no money**: there is no contribution collection, no unit register, no payout and
no outbound call. The service is listed in `money_path_services` from the bootstrap because the
next slices add exactly those, and the review and threat-model rules must already hold when they
land. This model covers S1 and names what the money-moving slices must add.

## 2. Data flow (DFD)

```
participant ──(OIDC)──▶ customer-edge ──(bearer, X-Customer-Party-Id)──▶ pension-service ──▶ pension-db (CNPG)
                                                                   │
                                                                   └── OPA sidecar (localhost:8181)
jurisdiction-packs/*.json (classpath, reviewed in PR) ──load at startup──▶ JurisdictionPackRegistry
```

Trust boundaries: edge → service (in-cluster, NetworkPolicy admits customer-edge, admin-ui and the
platform scrapers only); service → database (single-owner CNPG cluster); repository → image (the
packs are code-reviewed data baked into the image, not runtime input).

## 3. Authn/Authz

- Every route is `@RolesAllowed(API, OPERATOR, ADMIN)` behind Keycloak OIDC; there is no
  anonymous surface.
- `pension_rest_ext.rego` grants the participant actions (`strategy`, `suspend`, `resume`,
  `inspect`, the onboarding steps, `transfer.request-out`/`.consent`/`.withdraw`) to
  `service-account-openbank-edge` only. The S1 draft routes (`create`, `submit`) and the S1
  `activate`/`terminate` shortcuts are retired: no route serves them and no rule grants them,
  keyed on `principal.id`, and grants real staff (`HUMAN`, not `service-account-*`) **read only**.
  No action is placed in `rules.yaml: authz.role_action_matrix`, because a matrix line is a grant
  to every service-account holding the role and cannot be vetoed (#3765/#3734).
- A transfer-out is withdrawable by its participant only before valuation (`AWAITING_CONSENT`
  or `REQUESTED`): SCA-signed over `pension-transfer-withdraw:<id>`, another party's transfer
  answers 404, and a concurrent valuation is ordered by the optimistic version, so a withdrawal
  can never land after units were sold. A receiving provider or staff cannot withdraw for them.
- `AUTHZ_ENFORCE=true` from the first rollout. Policy tests carry a must-deny for every allow.
- **No pension action ends in `.read` or `.list`.** Base `rest.rego` grants every such action to
  any HUMAN-classified principal holding `ROLE_OPERATOR`/`ROLE_ADMIN` (`operator-read-any`) or
  `ROLE_COMPLIANCE` (`compliance-read-any`), and the shared M2M account
  `service-account-openbank-services` is classified HUMAN and holds those roles in at least one
  realm. A per-service rule cannot veto a base allow, so the reads are named `*.inspect`
  (`pension.contract.inspect`, `.exit.inspect`, `.funding.inspect`, `.death.inspect`,
  `.onboarding.inspect`, `.transfer.inspect`, `.operator.inspect`) and reach only the edge and real
  staff through the narrow rules. Measured with `opa eval` on the bundle: before the rename the
  shared account was allowed all seven reads, after it none. `pension_rest_ext_test.rego` carries
  a must-deny per action for that account with each of the three roles.

## 4. STRIDE

Questionnaire appropriateness for investment products uses the effective published catalog
instrument mapping for each offered strategy. Submission stores the mapping revisions and classes
in the immutable assessment JSON; strategy choice stores the selected per-class decision in the
application JSON. Choice and signature reject a missing, ambiguous, or changed mapping. Historical
assessments without this evidence must be answered again before a DIP strategy can be chosen.
Legacy scale-only submissions are rejected for an appropriateness regime because they cannot
provide per-class evidence.
The pre-SCA signature check prevents spending a challenge after the mapping has changed. DPS
packs without an appropriateness test retain their existing risk-profile warning flow.

Residual: the separate post-onboarding contract strategy-election endpoint does not yet resolve
the assessment or apply this instrument gate. It must be gated before investment strategy changes
can use this evidence.

| Threat | Vector | Mitigation in S1 |
|---|---|---|
| **Spoofing** | A caller impersonates the participant to open or terminate a contract | Writes reachable only through the edge principal, which authenticates the human and stamps `X-Customer-Party-Id`; an absent header is a 400 (nullable param + `requireNotNull`, #3104). The header is trusted only from the edge **client** identity — a verified JWT whose `azp` is a configured relay client and whose `preferred_username` is that client's own `service-account-<azp>` — never from the principal name alone, which derives from a username claim (`ContractAccessGuard`; `ContractAccessGuardTest`, `PensionContractApiIT`, falsified by reverting to a name match) |
| **Spoofing / IDOR** | A customer reads or acts on another participant's contract by id | Every route resolves the caller: a caller without a staff role must carry `X-Customer-Party-Id` and is confined to that party's contracts; someone else's contract answers **404**, identical to an unknown id, so ids cannot be enumerated. Staff may read without the header; every change requires a participant caller. Covered by `PensionContractApiIT` (stranger → 404 on read and every action, owner → 200, operator → 200 read / 400 write), falsified by removing the check |
| **Tampering** | Retried requests double-create or double-apply | `Idempotency-Key` is required on every POST; create deduplicates per participant (unique index), lifecycle actions are idempotent by state |
| **Tampering** | Oversized or pathological amounts | Every caller-supplied amount bounded (≤ 1e9, ≤ 4 decimals); list/map inputs capped; codes restricted to `[A-Za-z0-9_-]{1,64}` |
| **Tampering** | Request sets lifecycle state, pack version or a backdated strategy | Status is never a request field; transitions go through `ContractStatus.canMoveTo` and an illegal edge is 409; the pack version is resolved server-side by date and pinned; strategy changes cannot take effect in the past; DB `CHECK` constraints mirror the status vocabulary and the start-date invariant |
| **Tampering** | Pack data edited to inflate incentives | Packs are repository data reviewed in PR, loaded through a strict mapper (unknown key = boot failure), validated per rule type; every pack carries a legal-review status |
| **Repudiation** | Participant disputes a strategy change | Strategy elections are append-only rows with `elected_at`; nothing overwrites a previous election. Signed client intent (SCA) arrives with the onboarding workflow slice |
| **Information disclosure** | Contract and beneficiary data leak | Confidential classification; no ingress; staff read only via the narrow rule; service accounts other than the edge excluded; beneficiaries stored only in this service's database |
| **Denial of service** | Request floods or oversized bodies | Fleet rate limit (100 concurrent), 1 MB body limit, read/idle timeouts from `application.yaml` |
| **Elevation of privilege** | A backend service-account holding `ROLE_OPERATOR` writes a contract | `operator-pension-read` excludes `service-account-*` and is read-only; the edge grant is keyed on one principal id |

## 4a. Trust boundary — pension-service → pension-fund-service (fund-administration port)

pension-fund-service (ADR-0334) owns the unit register: holdings, unit orders and fund prices.
pension-service reaches it through its `FundAdministrationPort` as the Keycloak client
`openbank-pension` (`service-account-openbank-pension`, `ROLE_API`). The server side of this
edge is declared in this PR; the client adapter in pension-service lands with the integration
slice, and this section must be re-read when it does.

**Assets:** a contract's unit holdings and order history (confidential participant data), and the
unit orders themselves — an order converts contributed money into units, so a wrong or duplicated
order mis-states a participant's savings.

**Authorization on the fund side:** `pension_fund_rest_ext.rego` (reason
`service-pension-unit-register`) admits that one principal id, and only with `ROLE_API`, to
`pension-fund.holding.inspect`, `pension-fund.order.place` and the reference reads `fund.read`,
`strategy.read`, `nav.read` — never NAV calculation/approval, fund or strategy administration.
Every staff write excludes `service-account-*` principals, and the holdings action uses a non-read
verb so neither base `operator-read-any` nor `compliance-read-any` admits it: the shared M2M
account is denied whether it holds `ROLE_OPERATOR`, `ROLE_COMPLIANCE` or `ROLE_ADMIN`. Policy tests:
`pension_fund_rest_ext_test.rego` (`test_pension_service_places_orders_but_cannot_administer`).

| Threat | Vector | Mitigation |
|---|---|---|
| **Spoofing** | Another workload calls the fund API as pension-service | Grant keyed on the exact `principal.id` plus `ROLE_API`; the Keycloak client secret is held only by pension-service; every other service-account, including the shared one, is denied (rego + tests above) |
| **Spoofing / IDOR** | A request carries a `contractId` the participant does not own | The fund side cannot judge ownership — it trusts pension-service for it. pension-service must only send a `contractId` it has resolved for the authenticated participant (the 404-confinement in §4, `PensionContractApiIT`); the port must never forward a client-supplied id unchecked |
| **Tampering / replay** | A retried or replayed order is executed twice | `Idempotency-Key` is required on `POST /api/v1/contracts/{contractId}/orders` (`ContractUnitResource`); `uq_unit_orders_idempotency UNIQUE (contract_id, idempotency_key)` (`V1__init_pension_fund.sql`); reusing a key for a different instruction is rejected (`UnitRegisterService`). The adapter persists the full subscription/redemption plan in `pension_fund_order_plans` (V14) before sending any leg, and replays its exact instructions and deterministic leg keys after response loss, restart, strategy changes or settlement. An atomic insert selects one complete plan for concurrent callers; a parent key reused with different contract, operation, amount or currency is rejected before sending |
| **Tampering** | Order amount or fund altered or out of range | Amounts normalised to money precision server-side (`Precision::money`); `fundId`/`type` required; prices come from the fund side's own published NAV, never from the caller |
| **Information disclosure** | Holdings read beyond the participant's contract | Same ownership dependency as IDOR above; the non-read holdings action avoids both generic staff-read grants |
| **Denial of service** | pension-service floods the fund API, or a slow fund API stalls pension-service | Fund side: 1 MB body limit and 100-concurrent rate limit (`application.yaml`). Client side: the adapter must carry timeouts and must not retry an order without the same idempotency key |
| **Elevation of privilege** | The pension client is used to approve a NAV or administer a fund | Those actions are outside the reason's action set and are staff-only with `service-account-*` excluded |

**Residual risks:**
- Contract ownership is enforced only in pension-service; a defect there is not caught by the fund side.
- The fund-side ingress NetworkPolicy (`pension-fund/network-policies.yaml`) admits the `pension`
  namespace since the integration slice (S8) wired the REST adapter (`PensionFundRestAdapter`, §4c);
  the rule is generated from pension-service's rest-client config by `gen-network-policies.py`.
- No mTLS client identity between the two services; caller identity rests on the OIDC client
  credential alone.

## 4b. Exits — termination, payout, death (slice S5)

New trust boundaries: the fund unit register (redeem), the payment rail (payout), the tax authority
(withholding remittance), the incentive ledger (clawback), an annuity insurer, sca-service and
account-service. All are behind ports; in S5 they are `@DefaultBean` stubs.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **Spoofing** | A caller names another participant's party to cash out their contract | `ContractAccessGuard`: the party header is trusted only from the edge relay; another party's contract is 404 |
| **Tampering** | Amounts changed between the preview and the payout | The quote is stored and signed: SCA dynamic linking over `quoteHash`; execution pays only stored quote amounts (IT asserts preview == executed) |
| **Repudiation** | Participant denies requesting the termination | SCA challenge id, signing time and quote hash are stored on the notice |
| **Information disclosure** | Enumerating notices / payouts / claims | Every exit aggregate is looked up under its contract after the ownership check; mismatch is 404 |
| **Denial of service** | A retried activity or replayed request pays twice | Deterministic idempotency keys per step, `pension_payment_instructions.idempotency_key` UNIQUE, workflow id = aggregate id, `Idempotency-Key` on every money-moving command |
| **Elevation of privilege** | One operator registers a death and pays the claimants alone | Death routes: staff roles + `operator-pension-death-claim` (no service-account, no edge); approval is four-eyes in `DeathClaim.approve` |

Residual: the SCA, own-account and beneficiary-KYC stubs FAIL CLOSED outside %dev/%test, so a
deployment refuses every exit until sca-service / account-service adapters are wired. A binding
quote moves NAV risk to the provider for the notice period (`navVariance` is recorded, never
charged to the participant). A death during a phased withdrawal stops the remaining installments;
handing the unpaid remainder to the claim is a follow-up.

The unit register these exits redeem from (pension-fund-service) is reachable over the network
only from the `pension` namespace: its generated ingress NetworkPolicy admits `pension` (and the
staff BFF in `admin-ui`) on the API ports, and customer-edge no longer declares a route to it, so
the participant-facing edge cannot reach holdings or place orders even with a valid token. What
remains is pension-service's own client: a compromised pension-service pod can read every
contract's holdings and place redemptions within OPA's grant to
`service-account-openbank-pension`. The app's participant valuation and unit transactions come
from pension-service's own participant reads (`/contracts/{id}/valuation`, `/transactions`,
ownership-checked there), relayed by the edge — never from the fund API.

## 4c. Integration (slice S8)

S8 joins S1/S2/S3/S5 into one service and adds the routes customer-edge needs. New trust boundary:
pension-fund-service (the unit register), reached over REST as pension-service's OWN Keycloak
client `openbank-pension` (client_credentials, ROLE_API only); pension-fund-service admits holdings
and orders for that identity alone, never the shared `openbank-services` account.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **Elevation of privilege** | A payment quoting a contract's reference activates a contract whose onboarding was never signed (no KID, no SCA, no cooling-off) — S3's default activation adapter applied S1's `activate` directly | Activation is the onboarding workflow's alone: a contribution only SIGNALS a SIGNED new-contract application; a pending contract with no such application parks the money (`CONTRACT_NOT_ACCEPTING`), also for operator assignment and employer lines. S1's participant `/activate` and caller-valued `/early-termination` routes are retired |
| **Tampering** | The payout account is swapped after the participant approved the amount | The SCA challenge signs the quote AND the destination (`signingHash(iban)`) for termination and payout; execution pays only the stored, signed account |
| **Tampering** | A payout-account change redirects money (account takeover) | SCA-bound to this payout and IBAN; own verified account only; never on an unsigned or single-payment payout; HELD 3 days and applied only to installments due after that; the participant is notified at once on the known channel (fails closed if the notice cannot be sent); a second change while one is pending is refused |
| **Tampering** | Concurrent operator assignments or an assignment racing a return resolve one parked payment inconsistently with its credited contract | An `OPEN` compare-and-set and contribution insert share one Postgres transaction; the losing decision returns 409. A conflicting existing credit rolls back the decision. Real HTTP/Postgres tests cover assign/assign, assign/return and rollback. Activation and subscription run after commit; this transaction does not claim durable delivery of the onboarding signal |
| **Tampering** | Check-then-act races on money-moving state (confirm vs account change, two confirms, activity vs operator) lose an update | Optimistic locking on every exit aggregate and on the contract row (`row_version`, checked on save and by Hibernate `@Version` at flush): the loser gets 409, an activity retries on a fresh read. Two parallel confirmations: exactly one wins (IT) |
| **Denial of service / repudiation** | A retried POST runs twice (second application, second order) | `Idempotency-Key` required on every POST; the first 2xx response is stored per (principal, participant, method, path, key) and replayed |
| **Information disclosure** | The simulation is mistaken for advice | Always `illustrative: true` with a disclaimer; assumed returns are configuration; nothing about the caller is read or stored |
| **Spoofing** | The fund register is called with a borrowed identity | Own client, own Vault entry (`keycloak/pension-service`), env ref `optional: false`; in-memory register exists only in dev/test builds |

Residual: two concurrent FIRST attempts with one idempotency key can both run (the store is written
after the response) — every money step beneath is idempotent on its own key/unique index. The stub
SCA does not compare the signed hash; the binding is enforced by sca-service's consume once the
real adapter replaces the stub (fails closed until then). The notification port is a stub that
refuses outside dev/test. Orders are forward-priced: a redemption returns the amount ordered, the
proceeds settle at the next NAV.

## 4d. Annuity partners (#12383)

The ANNUITY payout form buys a policy from a partner insurer chosen by the participant among
offers from every eligible partner. New trust boundary: external insurers, reached through the
`AnnuityProviderAdapter` SPI — the `reference-rest` adapter speaks the published reference
protocol to an operator-registered HTTPS endpoint with a per-partner credential from
configuration; `SimulatorAnnuityAdapter` exists only in dev/test builds.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **Elevation of privilege** | One operator registers or re-points a partner (new premium IBAN, new endpoint) and activates it alone | Four-eyes in the `AnnuityProvider` aggregate: the approver must differ from the terms editor and the activation requester (403 otherwise); any amendment returns the partner to DRAFT; only real human staff reach the registry routes (OPA `operator-pension-annuity-manage`, `ContractAccessGuard.staffActor`) |
| **Tampering** | The participant approves one offer and another insurer, offer or amount is bought | The selection SCA challenge signs `selectionHash` (payout, contract, partner, offer id, premium, monthly amount, type); the payout confirmation requires that binding selection, unexpired and for the same net premium (`requireBindingSelection`) |
| **Tampering** | A partner answers with an offer for another premium, currency or type | Normalisation is enforced in `AnnuityMarketplaceService.offerFits`, not trusted from the adapter; such offers are dropped and listed as partner failures |
| **Repudiation / tampering** | A policy is recorded for a premium that never left, or money is lost when a partner refuses | Application first; the premium leaves once (`PaymentInstructionRepository`, key `pension-annuity-<payout>-premium`); only a payment refusal that provably came before any payment cancels the application (#19354); `markActive` is refused unless the premium was sent; a refusal after payment waits for the partner's `refundRef`, then the pack decides (contract re-subscription or the signed client account) |
| **Spoofing / SSRF** | An operator-supplied endpoint targets an internal address or leaks credentials | HTTPS only outside dev/test, no user-info/query/fragment, redirects not followed; the credential is configuration keyed by partner id, never stored in the registry; no credential → no call |
| **Denial of service** | A slow partner blocks the quote round | Partners are asked in parallel, each bounded by `openbank.pension.annuity.quote-timeout`; partial results are returned |
| **Information disclosure** | A partner receives more personal data than needed to quote | The quote carries premium, date(s) of birth, jurisdiction and dates; the application a pseudonymous holder reference (party id) — identity data is exchanged under the partner agreement |

Residual: the partner licence and legal-entity reference are recorded, not verified against the
supervisor's register or party-service (operator check at activation). A partner's
pre-contractual documents are not yet attached to offers (docs/compliance/pension-annuity-distribution.md,
legal review pending). Withholding tax already remitted on a premium returned to the contract is
not reversed automatically.

The reference adapter closes non-success response bodies without collecting or draining them;
HTTP status rejection retains the existing exception contract. Coroutine cancellation, including
the quote deadline, requests cancellation of the original JDK HTTP exchange and propagates the
cancellation to the caller. It does not retry a purchase or cancellation command. Request-local
status handling does not convert a successful-status transport failure into a status rejection.
`ReferenceAnnuityResponseLifecycleTest` verifies these properties against synthetic loopback
peers, including held bodies, exchange closure and concurrent responses; it is not deployment
proof. Existing protocol tests retain request and idempotency contracts.

Successful response parsing remains compatible with the published partner protocol. This change
does not establish a maximum successful-response size, number of offers or aggregate fan-out
memory budget. Those bounds require an explicit partner-protocol envelope; the inbound request
limit is not a partner-response limit. Rollback restores the previous response lifecycle while
leaving registry authorization, credential sourcing, timeouts and financial state transitions
unchanged.

## 4f. Trust boundary — tax-reporting-service → pension-service (participant aggregates)

tax-reporting-service reads the participant-aggregates endpoint (added by #12465) to assemble the ČNB
pension returns (#12425, #12468). The edge is a real cross-namespace boundary: NetworkPolicy in
`pension` admits the `tax-reporting` namespace (derived from tax-reporting's
`PENSION_SERVICE_URL`). The call goes to the private-CA TLS listener (8443, cert-manager
`pension-service-internal-tls`, TLSv1.3) added for it; the caller trusts only the fleet CA and
verifies the hostname. Plain 8171 stays open for the existing callers until their cutover.

| STRIDE | Threat | Mitigation |
|---|---|---|
| S | Another workload in `tax-reporting`, or any service reusing the shared client, reads the aggregates | The grant that ships with the aggregates endpoint (#12465) keys on principal id service-account-openbank-tax-reporting + ROLE_API; its action is a dedicated aggregate verb, deliberately not a read verb, so `operator-read-any` does not grant it to the shared ROLE_OPERATOR account |
| T / I | Bearer token or figures read or altered in-cluster | TLS 1.3 to 8443, server cert for `pension-service.pension.svc` from `openbank-ca`, hostname verification on at the caller; the `peer-url-tls` gate fails any new plaintext URL to a TLS-capable provider. The configured TLS listener requires a trusted client certificate; API access independently requires the OIDC bearer identity. Live certificate issuance and listener readiness still require deployment verification |
| I | Participant-level data leaks to the tax side | The surface returns counts and sums only — no contract ids, party ids or balances per participant |
| E | The caller widens to writes | No write action is granted to this principal; every other rule excludes `service-account-*` |
## 4e. Reporting read model (#12425)

`GET /api/v2/pension/reporting/participant-aggregates` serves the participant aggregates
tax-reporting-service assembles the ČNB returns from (PSP 31-04 and kin). New machine caller:
tax-reporting-service's OWN client, `service-account-openbank-tax-reporting` (ROLE_API).

| STRIDE | Threat | Mitigation |
|---|---|---|
| **Information disclosure** | The read model leaks participants (ids, birth dates, amounts per person) | Every statement in `PgParticipantReportingQueries` is an aggregate (COUNT/SUM ... GROUP BY); age leaves the database already in years and is banded before it leaves the service; `ParticipantReportingApiIT` asserts none of the six seeded contract ids appears in the payload |
| **Elevation of privilege** | The shared service-account (HUMAN + ROLE_OPERATOR) or another service reads the aggregates through base `operator-read-any` | The action is `pension.reporting.aggregate` — deliberately not a `.read`/`.list` verb, which the generic rule grants to any operator-role principal; admitted only for real staff and the tax-reporting client (`pension_rest_ext.rego`), must-ALLOW/must-DENY in `opa test` and `opa eval` on the bundle; sabotage (dropping the principal-id condition) fails the must-DENY test |
| **Tampering** | A closed period answers differently on each read | Intervals are closed on dates and timestamps are bucketed by UTC day, independent of the session time zone (the IT's 1 April 00:30Z instruction lands in April); a period booked in more than one currency is refused (409), never summed |

Residual: contract status at period end is only knowable while the contract has not changed since
— later changes are reported under `CHANGED_AFTER_PERIOD_END`, not guessed; there is no status
history table.

## 5. Residual risks / assumptions

- **(Resolved in S8)** S1's caller-valued surrender preview is retired; termination is S5's quote
  over the unit register and the incentive ledger.
- **Pack activation is a deploy, not a four-eyes runtime act** in S1. ADR-0212 D4's maker-checker
  activation is a follow-up; until then the pull-request review is the second pair of eyes.
- **Concurrent creates with one key.** Two simultaneous first attempts with the same key race to
  the unique index; the loser fails at insert rather than returning the winner's contract.
- **Pack values pending legal review.** The CZ/DPS and CZ/DIP packs are reference data.
- **Money-moving slices must extend this model** before they merge: contribution collection
  (SDD/standing order), incentive claims to a state agency, payouts, transfers, and the
  fund-administration port each add a trust boundary.

## 6. Change log

- 2026-10-10 — §3: pension reads renamed `*.read` → `*.inspect` so the shared M2M account no longer reaches them through base `operator-read-any`/`compliance-read-any` (#12371).
- 2026-10-10 — §4f: tax-reporting → pension trust boundary (ČNB returns read edge over a new private-CA TLS listener on 8443, NetworkPolicy ingress from `tax-reporting`).
- 2026-10-10 — §4a: pension → pension-fund trust boundary (fund-administration port, #12355).
- 2026-10-09 — initial model with the S1 bootstrap (ADR-0334, #12350).
- 2026-10-09 — S5 exits: termination, payout, death claims (§4b).
- 2026-10-09 — S8 integration: fund REST client identity, onboarding-only activation, account-bound SCA, held account change, optimistic locking, POST replay (§4c).
- 2026-10-09 — annuity partner integration: registry with four-eyes activation, adapter SPI, SCA-bound selection, premium/compensation flow (§4d, #12383).
- 2026-10-10 — network reach of the unit register: only `pension` (plus the staff BFF) is admitted; customer-edge's direct route removed (§4b, #12359).
- 2026-10-10 — reporting read model for the ČNB returns: aggregate-only route, tax-reporting client (§4e, #12425).

## Creation and strategy decision controls

- Draft and onboarding creation require the configured provider legal-entity UUID before
  application work. A draft idempotency replay must also match that provider. Production requires
  explicit configuration. Development, tests and sandbox use a synthetic fixture identity without
  requiring production ownership evidence. This invariant does not establish tenant authorization
  or ownership of existing data. Full production isolation and its launch evidence are tracked
  in #12472.
- Fund contribution routing selects a strategy effective at the date supplied by the injected
  clock; no effective strategy refuses placement. Domain and actual-adapter tests cover the
  effective-date boundary. Durable decision snapshots across retries remain tracked in #12474.
- Before real-money production launch, reconcile the configured provider with existing data
  and prove identity, database and workflow isolation (#12472). A configuration edit does not
  relabel existing data; synthetic development fixtures are not production ownership evidence.


## Catalog transport migration

The catalog adapter reads the API v2 offering and approval projection using pension's own OIDC
client. The catalog's KEDA interceptor routes only API v1; the supported v2 target is the direct
8443 listener. Catalog currently retains at least one replica.

The expansion stage provisions a dedicated outbound `pension-service-client-tls` certificate with
client-auth usage, separate from pension's inbound server key. The production `catalog-authority`
bucket loads this identity and the private CA trust anchor from `/mnt/catalog-tls`, with TLS 1.3
and certificate/hostname verification. OIDC authorization remains required: transport identity
does not grant catalog business permissions. A missing identity or trust file must fail rather
than silently use an anonymous or trust-all client.

Cutover must follow delivery of a reviewed image containing the client TLS configuration. Only
then change the catalog URL to its direct HTTPS listener and regenerate catalog ingress policy
to admit pension. Switching the URL while the old image is pinned would fail mTLS and interrupt
onboarding. The source expansion alone does not establish that production uses mTLS.

Verification requires the actual catalog REST client to complete a client-authenticated handshake
and reject a wrong CA and hostname, plus authenticated API v2 and network-policy reachability
after deployment. Rollback of the cutover restores the prior URL and generated policy together;
it restores the former transport/routing limitations and is not a security completion claim.
The additive client identity and listener compatibility can remain during rollback. Other
plaintext integrations, including pension-fund, are separate remaining transport risks.

The same expansion sequence prepares account, party and SCA clients using their own named TLS
authorities and mount paths for the dedicated outbound pension identity. Their existing 8443
listeners and ingress policies already admit pension; this does not establish deployed reachability.
Each client must be verified through its actual REST interface with client authentication and
OIDC before cutover. Keep the current URLs until the reviewed configuration image is delivered.
The shared CA identifies transport peers; account ownership, party validation and SCA consumption
continue to enforce their existing business authorization and participant constraints.

Payment clients additionally prepare separate `sdd-authority`, `domestic-payment-authority`
and `standing-order-authority` TLS buckets using pension's dedicated client-auth identity
and explicit CA trust from their own read-only mount aliases. The provider manifests prepare
parallel required-client-auth listeners with distinct server identities. No source expansion
proves those listeners have issued certificates or are serving in the deployment. Deliver and
verify both provider listeners and the reviewed pension image before changing caller URLs
and regenerating ingress policies; existing HTTP edges remain until that reviewed cutover.
Transport identity does not authorize mandate registration, standing orders or payment creation;
OIDC, request bindings and each provider's business authorization remain independent controls.

The fund adapter additionally prepares `fund-authority` with explicit private-CA
trust and pension's client-auth identity from `/mnt/fund-tls`. Its provider already
declares a TLS 1.3 listener and exact Service DNS certificate SANs. Its production
server configuration requires client certificates and independently requires bearer
authentication for API access. Local listener tests verify both controls; they do
not establish live certificate issuance or deployment readiness. Verify TLS readiness,
caller compatibility and independent OIDC/business authorization before rollout.

## Receiving-provider identity binding

The transfer-out resource requires `ServiceAccountIdentity.isPrincipal`: a verified JWT
with a nonblank subject, `azp` bound to the requested provider client and matching
service-account `preferred_username`. A matching display principal alone grants nothing;
foreign-client, missing-subject and non-JWT identities are rejected before transfer writes.
Participant SCA consent remains required before funds can move. Rollback of this guard
restores username-only authentication and must not precede an equivalent replacement.

## Idempotency replay telemetry boundary — #12424

The idempotency replay filter increments `openbank.pension.idempotency.replays` only after finding a
stored response and accepting the existing request fingerprint. The metric's sole label is the HTTP
method. The filter accepts only POST, PUT and PATCH in its existing replay scope, so the label has
three values; principal, participant, path, key, fingerprint and request/response bodies are not
metric labels or values.

The existing scope still binds principal, customer-party header, method, path and key; a mismatching
stored fingerprint is still rejected before a replay is counted. Counting an accepted replay does
not repeat the business operation, alter authorization, weaken fingerprint checks, or add a new data
destination beyond the existing metrics registry. The counter describes stored-response reuse, not
successful new money movement. Existing concurrent-first-attempt limitations and lower-layer
financial idempotency remain as described above.

The observability adapter and service tests provide source evidence for the metric contract. This
document does not establish deployed metric availability, scraper access control, cardinality
measurements on running pods or successful hosted CI on a later documentation-only head. Rollback of
this observation removes the counter call and metric wiring while retaining the replay scope and
fingerprint checks. The separate pending staff-search assessment in #12943 is not part of this
change; a future merge must preserve both independent threat-model additions.

## Staff contract search and participant birth-date response — #12942

The staff contract-list surface accepts an optional free-text `q` covering contract and participant
identifiers, product line, participant birth date, and payment reference.
`ContractResponse.participantBirthDate` is personal data. Existing contract-read authorization still
runs before the use case; search does not introduce a new role grant. The use case ignores `q` for a
participant caller and loads only that participant's contracts. Only the staff path can invoke the
cross-contract search, while the existing status filter narrows results and the result limit remains
capped at 100.

The repository binds the search pattern and digit pattern as SQL parameters; the optional status
fragment comes only from the `ContractStatus` enum. Payment-reference matching selects contract IDs
before normal aggregate hydration. These controls address SQL injection and cross-participant
disclosure; they do not establish indexed or constant-time search. Search input, birth dates,
payment references, and returned records must remain confidential. This change adds no application
logging of those values and no new retention or external data destination; operational access-log
configuration requires its own assessment and is not proven by the source tests.

Evidence: the real HTTP integration test exercises birth-date, identifier, product and reference
matches plus status narrowing. Existing participant ownership checks remain in the read path; that
scope is also enforced independently of the UI's request-ordering guard. The UI guard suppresses
stale completions only and is not an authorization control. The deadline endpoint regression
exercises the injected CDI bean and prevents the default-argument proxy failure; it changes no
deadline rule or financial operation. These are source/test claims, not proof of deployment, access-
log redaction or runtime enforcement. Rollback: revert the search parameter/response addition and UI
changes together; no migration or stored-data rewrite is introduced.

- **2026-10-17** — **OPA PolicyDecisionPoint now comes from libs-runtime (#13136).** The per-service AuthzProducer is removed and the service opts into the shared `OpaPolicyDecisionPointProducer` with `openbank.authz.opa-pdp-producer.enabled: true` (a build-time switch). `opa.url` and `opa.path` keep their keys and defaults. The timeout key is renamed from `opa.timeout` (`PT0.5S`) to `opa.timeout-ms` (`500`); no manifest or environment sets either, so the effective OPA timeout stays 500 ms. No change to policy, actions, roles, the sidecar edge or fail-closed behaviour; the PDP object is the same `OpaSidecarPolicyDecisionPoint`. Rollback: revert the PR.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-11-14 - tax-reporting-service caller wired in the deployed manifest (#16074)

The network policy now admits the `tax-reporting` namespace, and tax-reporting-service's manifest names `PENSION_SERVICE_URL=https://pension-service.pension.svc:8443`. This is the §4e reporting read model (`pension.reporting.aggregate`), unchanged. It is now actually reachable in the deployed pod, because before #16056 the client config never bound. Transport is the 8443 listener: server TLS, verified against openbank-ca (`%prod` TLS bucket `internal-authority`, server hostname verified against `pension-service-internal-tls`); pension-service does not yet require a client certificate. Residual risk: transport does not authenticate the caller, so identity rests on the bearer token and the principal-id-pinned rego alone.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.

## 2026-12-19 — Activity continuations stay on the safe Vert.x context (#18759)

- **Denial of service / tampering:** after a call that completed on another thread, an exit, onboarding
  or transfer activity could resume off its Vert.x context, and the write that followed was refused. The
  partner had then accepted an annuity application, or the fund a redemption, that this service had not
  recorded. Continuations now return to the context, so the same attempt records the answer.
- **Tampering:** a cancelled premium payment is rethrown. It was read as a rejection by the payment rail,
  which cancels the application at the partner although the premium may have left. The application now
  stands, and the next attempt repeats the payment with its original idempotency key.
- Unchanged: a rejection by the payment rail still cancels the application. No new caller, endpoint,
  credential or privilege.

## 2026-12-19 — An annuity premium that may have been paid is never compensated (#19354)

- **Tampering / repudiation:** any `IllegalStateException` or `IllegalArgumentException` around the premium
  payment was read as a rejection, including a failed write after the payment. The application was then
  cancelled and the same money paid out again. The partner gate had the same effect when a partner was
  disabled between a payment and its retry. Two overlapping attempts could also decide differently. Now the
  instruction row is the only arbiter: "pay" (`PENDING`) and "refuse" (`REFUSED`, V18) claim the same unique
  key, the database lets one in, and every attempt follows the stored row. The payment service is never
  called for a `REFUSED` key, and nothing is cancelled or compensated for any other status. No code changes
  `PENDING` to `REFUSED`, because another attempt may be paying. What the payment service can never take
  (the currency or account of the order) is refused before the claim, so it does not leave an undecided
  payment. A missing payout account setting, or an `account-id` that is not a UUID, is a deployment
  mistake, not a refusal: the attempt fails before the claim and is retried, and the log names the settings
  without their values. A wrong account number or bank code is not recognised here: it reaches the payment
  service after the claim.
- **Denial of service:** the exit workflow does not retry an `IllegalStateException`, so a failed write after
  an annuity payment, or a partner error while cancelling a refused application, ended it. Both now have a
  type that is retried within the existing limit of 10 attempts. Workflow code and retry options are
  unchanged, so running workflows replay as before.
- **Residual:** disabling a partner does not stop a premium whose instruction is already `PENDING`. If the
  earlier attempt never reached domestic-payment, the retry makes the payment to the approved terms stored
  with the application. Holding it instead would leave a possible payment unresolved, because the outcome
  can be learned only by repeating the key.
- **Residual:** after the last attempt an `APPLIED` purchase is restarted by the operator sync (#19368) or
  by the participant repeating the confirmation with its original key. A changed payout account makes
  domestic-payment refuse the repeated premium key as a conflict, and the purchase stays `APPLIED` until
  the configuration is restored.
- **Residual:** an earlier version running during the rollout or after a rollback still compensates after a
  failed write. It also checks the partner before it reads any instruction, so a partner disabled after a new
  pod has paid can make an old pod cancel and compensate: disable no partner during the rollout, or stop the
  old pods completely first. It does not pay a `REFUSED` key. The service docs hold a read-only query, to be
  run before and after the rollout, for purchases it cancelled or may have cancelled.
- New stored data: the instruction status `REFUSED` and `refusal_reason` (no personal data). No new caller,
  endpoint, credential or privilege.

## 2026-12-22 — A transfer-out payment that may have left is never compensated (#19361)

- **Tampering / repudiation:** `settleOut` paid the receiving provider and then wrote `SETTLED`. A failed
  write, including a version conflict (`ConcurrentModificationException`, an `IllegalStateException` the
  workflow does not retry), left the transfer unsettled. `compensateOut` then reversed the redemption
  although the payment may have left. The transfer now stores `paymentIntentAt` before the counterparty
  call. Compensation stores `compensationIntentAt` on the same versioned row before it reverses
  the redemption, and reverses only while that claim is absent and the status is still compensable.
  Settlement pays only a `VALUATED` transfer that compensation has not reserved. A compensate that
  read the row before the claim loses the version check and does not reverse. The counterparty stub
  raises `IntegrationUnavailableException` before any request leaves this process. That refusal
  clears the claim only when this settlement attempt created it, and compensation may reverse.
  A claim stored by an earlier attempt stays, because that attempt may already have paid.
  Any other payment failure keeps the claim. After the
  claim, a failed payment or a failed settlement write is `TransferPaymentUnresolvedException`, which
  the workflow retries. The counterparty payment stays keyed by the transfer id, so the retry pays once.
- **Denial of service:** the workflow does not retry `IllegalStateException`. Wrapping the post-claim
  failure keeps the existing retry limit of 20 attempts. Workflow code and retry options are unchanged.
- **Residual:** if settlement is still unresolved after the last attempt, compensation refuses to reverse
  and the workflow fails with the redemption intact. An operator repeats settlement; the same transfer id
  does not pay the receiving provider twice. Rows written before `paymentIntentAt` existed read it as
  absent, so an in-flight transfer from the previous version can still be compensated after a payment
  whose write failed. Do not roll back during a transfer-out that has already called the counterparty.
- **Evidence:** `TransferOutPaymentTest` and `PensionWorkflowsTest` (`a payment whose record failed is
  retried and is not compensated`, `a failed settlement reverses the redemption`).
- New stored data: `paymentIntentAt` and `compensationIntentAt` on the transfer payload (timestamps, no personal data). No new
  caller, endpoint, credential or privilege. The only counterparty adapter is still the stub.

## 2026-12-22 — An annuity purchase left APPLIED can be restarted (#19368)

- **Denial of service:** after the payout workflow exhausted its attempts, a purchase stayed `APPLIED`
  and nothing restarted it. The operator sync now resumes `SELECTED` and `APPLIED` with the same
  application and premium keys, then restarts the payout workflow. A repeated sync pays once.
- **Denial of service:** a partner HTTP 5xx was an `IllegalStateException`, which the workflow does not
  retry, so one outage ended the purchase. It is now `PartnerUnavailableException` and is retried.
  Another partner refusal stays final.
- **Detection:** `PensionAnnuityPurchaseAppliedStuck` fires from the age of the oldest `APPLIED` row,
  not from failed workflows. A finished workflow emits nothing.
- **Evidence:** `AnnuityMarketplaceServiceTest` (`sync finishes an APPLIED purchase after placement
  stopped, and pays once`), `ExitWorkflowsTest` (`a partner outage is retried`),
  `ReferenceAnnuityResponseLifecycleTest`, and the promtool cases for the new alert.
- No new stored data, caller, endpoint, credential or privilege. The sync route already existed.
