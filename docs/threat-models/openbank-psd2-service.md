<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-psd2-service

- **Date:** 2026-06-15
- **Status:** Lightweight STRIDE/DFD (ADR-0030 D2). **Money-path-adjacent** TPP boundary.
- **Service ADR:** ADR-0090 (Berlin Group XS2A base + ČOBS profile); platform controls per ADR-0029/0030/0034.

## 1. Scope & purpose

The PSD2/XS2A facade exposed to **external Third Party Providers** (TPPs): AIS (account information,
P1) and PIS (payment initiation, P2). It is the bank's *only* internet-facing API for third parties,
so it is the primary external attack surface. It does **not** hold the ledger or move money itself —
a payment the PSU approved is sent to `domestic-payment`, `sepa-payment` or `sepa-instant` (#15016); consent
checks go to `consent-service`. This service is therefore *money-path-adjacent*: it authorises and shapes
requests, but the irreversible action lives downstream.

## 2. Data flow (DFD)

```
[External TPP] --(eIDAS QWAC mTLS)--> (REST /v1/consents, /v1/accounts, /v1/payments) --> [openbank-psd2-service]
                                                                                                          |
                                            EidasMtlsFilter (QWAC + AISP/PISP role via tpp-registry)      |
                                                                                                          +--> [consent-service]   (create, validate, activate, reject, revoke)
                                                                                                          +--> [sca-service]       (ask the PSU, spend the approval)
                                                                                                          +--> [transaction-service] (history search, AIS)
                                                                                                          +--> [account-service] (accounts, balances)
```

- **External entities:** TPPs (AISP/PISP), the eIDAS trust chain, downstream consent/transaction/account services.
- **Trust boundaries:** Internet↔service (eIDAS QWAC mTLS + TPP-registry authorisation); service↔internal services (OIDC/OPA where configured; the deployed consent and TPP-registry URLs use HTTP, without mesh mTLS, #1914).
- **Assets:** consents, account/transaction data, **payment instructions** (debtor/creditor/amount), TPP identity.

## 3. Authn/Authz

- **TPP authentication:** eIDAS **QWAC** (mTLS) terminated by this service's own listener, which
  verifies the certificate against its trust store. `EidasMtlsFilter` takes the PSD2
  `organizationIdentifier` from that certificate, reads no identity header, and calls `tpp-registry` to confirm the TPP is authorised for the role.
- **Role gate:** path `/payments` ⇒ **PISP**, confirmation of funds and its consent ⇒ **PIISP**, everything else ⇒ **AISP** (deny-by-default; registry
  circuit-open ⇒ 503, never fail-open).
- **Consent gate:** AIS data calls require a valid `Consent-ID`; a payment needs the PSU's own
  approval of its exact amount and payee, and a `Consent-ID` that is sent along must allow it (fail-closed).
- The sandbox (`/open-banking/sandbox/`) is intentionally open for conformance testing; it never
  reaches real money or customer data.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | Forged/lifted TPP identity | Identity only from the client certificate the listener verified (`QwacTppIdentitySource`), so a proxy must pass TLS through; tpp-registry authorisation per request; role-scoped. `TppCertificateIdentityIT` sends spoofed identity headers over HTTP and TLS and asserts that nothing is read |
| **T**ampering | Alter amount/creditor in a payment in flight | TLS in transit; server-validated instruction; idempotency key (`X-Request-ID` / bespoke `Idempotency-Key`) bound to a request fingerprint — same key + different payment/consent is 409, not a replay (#10916); downstream transaction-service is authoritative; **QSEAL `Digest`+`Signature` verification** (`QsealSignatureFilter` / `QsealVerifier`, P4) binds the body and signing string per message |
| **R**epudiation | TPP denies initiating a payment | AuditEvent + `X-Request-ID` correlation + SCA evidence (sca-service, ADR-0021); **QSEAL signature** over the request gives per-message non-repudiation (P4, advisory→enforce) |
| **I**nfo disclosure | Account/transaction harvesting across consents | Per-`Consent-ID` scoping; AISP role; the consent must name this TPP as grantee, the account must be in its IBAN list and belong to the consenting party, and consent-service validates the scope for that IBAN; amounts rendered without added precision |
| **I**nfo disclosure | Error bodies / metrics leak PII | Berlin `tppMessages` carry codes not PII; `/q/metrics` cluster-internal, low-cardinality (ADR-0077/0079) — no IBAN/amount/payment-id labels |
| **D**oS | Initiation/AIS flooding from a TPP | Idempotency replay; four AIS accesses per consent and resource in 24 h (100 with the PSU stated present), counted atomically in PostgreSQL; ingress rate limit; registry circuit breaker |
| **E**oP | AISP initiates a payment, or consent reused beyond scope | Distinct PISP role on `/payments`; consent validated for the specific action+debtor before initiation |

## 5. Residual risks / assumptions

- **`X-Request-ID` idempotency required** — a replay must not pay twice. `payment_initiation` is unique per
  TPP, product and request id and holds the hash of the frozen payment; Redis only replays the response.
  Losing Redis loses no protection. The payment service gets `psd2-payment:<payment id>` as its own key.
- **SCA** (sca-service, ADR-0021) gates every payment: decoupled, dynamically linked, spent once.
- **QSEAL is advisory by default** (`openbank.psd2.qseal.enforce=false`): sandboxes have no real
  QSEAL chain, so a missing/invalid signature is logged but allowed. Production flips `enforce=true`
  to reject unsigned/forged writes. The verifier is real JCA (digest + RSA/EC signature over the
  canonical signing string), unit-tested in `QsealVerifierTest`.
- **Payment-information `GET` + full QSEAL trust validation (cert-chain to an eIDAS root, revocation)
  remain residual** — current verification trusts the presented `TPP-Signature-Certificate` and checks
  the signature, not the chain/OCSP. Chain validation is future work.
- The bespoke `/open-banking/v2` surface is **deprecated** (RFC 8594 `Deprecation`/`Sunset` headers via
  `BespokeDeprecationFilter`) and kept until the sunset date — admin-ui health probes still target it;
  it shares the same `EidasMtlsFilter` gate. Hard removal is gated on the sunset (tracked in #1118).

## 6. Change log

- **2027-01-01** - **Deletion after the retention period (#15016).** A daily job can delete payment orders, account accesses and approval requests after five years. No new endpoint, caller or destination.
  - **T**ampering / **R**epudiation: deleting evidence too early or by mistake. The job is off by default and deletes only with two exact values; any other value counts at most. A period under five years stops the start. Orders that are not final are never deleted. The append-only audit trail of an order stays.
  - **D**oS: a run deletes in batches with an upper limit and skips rows that another pod holds.
  - Residual: `payment_initiation_audit` has no deletion date; it holds ids, no names, accounts or amounts. An order that never reaches a final state keeps its personal data until somebody resolves it; a metric counts these orders by the time they came in. The job does not check for a legal hold, so deletion must stay off while one covers these records.

- **2026-12-24** — **Confirmation of funds for card issuers (PSD2 Art. 65, #15016).** New surface `/v1/funds-confirmations` and `/v2/consents/confirmation-of-funds`, behind the same certificate check with the role PIISP.
  - **I**nfo disclosure: the answer is yes or no. Repeated questions with different amounts narrow a balance down, so one consent gets at most 30 questions in 24 hours and at most three times "no" to a smaller amount than before (both configurable). After that no amount is answered, neither with yes nor with no, and the `429` does not say which limit applied. This slows a search down and does not end it: a balance that stays the same can be narrowed further the next day. The alert `Psd2FundsConfirmationLimitReached` reports a consent that uses up a limit. A slower search that stays below both limits every day does not raise it. The 24 hours start with the first question, so questions around the end of one window can use the limits of two. Each question is counted before the balance is read and not given back when the read fails. Amounts are not kept as a history, because with the answers they would describe the balance over time: `funds_check_window` holds the counts and the smallest refused amount of the current window, and a job deletes them after it. `ais_access` records who asked and when. The balance itself is neither returned nor logged.
  - **E**oP: the consent has its own scope, `FUNDS_CONFIRMATION`. It opens no account information, and an account information consent does not open this. The PSU approves it like any other consent.
  - Fail closed: no available balance from account-service is `503`, never "no".
  - It has its own switch, `openbank.psd2.funds-confirmation.enabled`, off unless the value is exactly `true`. It stays off until the app explains this kind of consent on the approval screen.
  - An account that cannot be debited answers `false`, without a reason.
  - Residual: nothing is reserved, so the answer can be out of date when the card payment arrives; Art. 65(4) forbids blocking the funds. The limits count per consent, so a consent that the PSU approves anew starts a new count. The answer uses the available balance, which leaves out reserved money and credits not yet effective, and does not count an arranged overdraft.
- **2026-12-24** — **Payment initiation reaches the real payment services (#15016).** psd2 calls them, party-service and sca-service as `service-account-openbank-psd2`; it holds no staff role.
  - **S**poofing: the payer is the owner of the debtor account in account-service and their name comes from party-service. The TPP states neither.
  - **E**oP: only an account that account-service says may be debited, of an active individual, pays, checked before the PSU is asked, again before the approval is spent, and before any retry. When account-service cannot establish that, the answer is `503` and nothing is sent. A retry first asks the payment service whether the earlier attempt created the payment; if it did, that payment is reported whatever became of the account. The owner approves, never a delegate; a business, which may need several signatures, is refused. psd2 reads a payment's status only for the TPP that initiated it, and passes on nothing but the status.
  - **T**ampering: the payment is frozen before the PSU is asked. The challenge carries its amount, payee and SHA-256, and the same frozen row is what the payment service receives.
  - **R**epudiation: `payment_initiation` keeps the TPP, its request id, the order and the challenge the PSU answered. `payment_initiation_audit` records TPP, consent, challenge and result of every step in the same transaction and is append-only. The same steps go to audit-service over `openbank.psd2.payment.events`, written in the same statement as the change. They carry the hash of the order, never payer, payee or amount.
  - After an attempt with an unknown result a payment is refused only when the payment service holds none for it and the attempt is older than ten minutes, longer than any request or idempotency reservation lives. Until then it reads `PDNG`. An order is sent for at most one hour after the approval was recorded, whatever delayed it; later it is only looked up.
  - **I**nfo disclosure: another TPP's payment, another product's and an unknown one are the same `404`. A debtor account that is unknown, closed or has no active owner gives one `400`. As with a consent, a `201` tells an authorised TPP that the account exists, and the PSU is asked.
  - **E**oP: a TPP can make the bank ask a PSU, not pay. No order leaves before the approval is spent, and an approval is spent once. A TPP that asked one payer for ten payments they did not approve within 24 hours cannot ask again (`429`); the count is taken in PostgreSQL before the payer is asked. The approval names amount and payee, not yet the TPP.
  - Double payment: one worker at a time holds a payment (a claim that lapses), and every attempt uses one idempotency key. A refusal that follows an unknown attempt is not trusted, because the first attempt may have paid.
  - Payment initiation has its own switch, `openbank.psd2.payment-initiation.enabled`, off unless the value is exactly `true`. While off, a new payment is `503`, no payer is asked and no approval is spent, and nothing is sent, including retries; the result of an earlier attempt is still read. Customer payment limits have to apply to these payments before it is switched on. The SEPA products need `openbank.psd2.payment-initiation.sepa-enabled` as well. A `creditorAgent` is refused, not ignored.
  - Fail closed: `ACSC` is reported only when the payment service says the payment settled. An unknown result or an unknown status is `503`.
  - Residual: while the payment service cannot say whether it holds an approved payment, its result stays unknown; it needs an operator. A crash after the approval is spent but before that is stored ends as `RJCT` without paying, and the TPP has to ask again. The payment services apply no customer payment limit to these payments and there is none here: the amount is bounded by the balance and by the payer approving that very amount.
- **2026-12-24** — **The consent lifecycle is connected: consent-service stores it, the PSU approves it in sca-service (#15016).** All calls run as `service-account-openbank-psd2`.
  - **S**poofing: the account owner is looked up in account-service from the IBANs, never taken from the TPP. The name shown to the PSU is the organisation (`O`) of the verified certificate; the `TPP-Name` header is not read, and a name with control or invisible formatting characters is not used.
  - **E**oP: the PSU approves on their own device (decoupled) a challenge bound to `psd2-consent:<consent id>`. psd2 spends it, and consent-service activates the consent only against a spent challenge signed for that same consent and party. psd2 cannot approve by itself: a compromised pod can ask a PSU, not answer for them. These endpoints manage account-information consents only; a consent for anything else is unknown to them.
  - **T**ampering: consent-service grants every scope on every listed account, so a request naming different accounts per kind of access is refused rather than granted wider. So is one-off access, because every consent here is recurring.
  - **I**nfo disclosure: an unknown IBAN, a closed account and accounts of two owners give the same `400`. An IBAN with one owner answers `201`, so an authorised TPP can learn that an account exists, and it can make the bank ask that owner. Berlin Group's decoupled flow has this property. A TPP can have one PSU asked at most three times for one consent and ten times over all consents in 24 hours, counted in PostgreSQL before the PSU is asked and also when the answer is lost, and a request names at most 20 accounts. There is no public route and no request rate limit yet; a rate limit is required before a public route.
  - **I**nfo disclosure: approval requests and decisions travel to `sca-service.sca.svc:8443` over TLS 1.3.
    The `upstream-authority` client presents psd2-service's certificate and checks the private CA. The named
    `m2m` token still identifies the caller to sca-service.
  - Fail closed: an unreachable sca-service or consent-service is `503`. A crash between spending the challenge and activating the consent heals on the next read, because consent-service judges the spent challenge itself.
  - Residual: the account owner is the party who is asked. A company has no device of its own, so a consent for its accounts stays pending and grants nothing until approval by its representatives exists.
  - Residual: the decision is carried over when the TPP next reads the consent, not by a push. The challenge lives five minutes; an approval nobody collects in that time grants nothing and the TPP has to ask again.

- **2026-12-26** — **AIS limits (#15016).** The service refuses to start with a TLS listener certificate and no trust store of accepted TPP issuers, or with a listener set through a named or default TLS configuration (`TppTrustStoreGuard`). Transaction dates are limited to ten years back and one year ahead (`400` otherwise). Expired cursors of every consent are deleted when a transaction list continues. transaction-service breaks ties between equal initiation times by id, so offset pages have one fixed order; until its image with this change is live, a page can repeat an entry initiated at the same instant as the last one delivered.
- **2026-12-24** — **TLS listener for XS2A with its own trust store (#15016).** psd2-service serves TLS 1.3 on 8443 with a certificate from the internal CA. Its client trust store holds one dedicated namespaced issuer, `sandbox-tpp-ca`, which signs synthetic TPP certificates. **S**poofing: the fleet CA is deliberately not trusted here, because any workload can obtain a certificate from it. Whoever may create a `Certificate` or `CertificateRequest` in namespace `psd2` can create a synthetic TPP, which is accepted for a sandbox only; production replaces the trust store with the qualified issuers. The CA key is not mounted into the pod. The control works only with an image that asks for a client certificate (`quarkus.http.ssl.client-auth`, a build-time setting) and takes the TPP identity from it; with an older image the trust store has no effect, so that image is deployed first. The service refuses to start with the sandbox CA unless `openbank.psd2.sandbox-tpp-ca.enabled` is set (`SandboxTppCaGuard`), and the gate `demo-only-flags` permits that in the sandbox only. A trust store it cannot read as X.509 stops the start too. Quarkus does not reload this trust store, so removing an issuer takes effect only after a restart. The generated NetworkPolicy opens 8443 to no other namespace until a workload declares its URL, and no public route exists.

- **2026-12-24** — Account and transaction reads use the providers' private-CA mTLS listeners (8443) with psd2-service's own client certificate, not plain HTTP (#15016).

- **2026-12-24** — **AIS reads the real services; no stub is left in the service (#15016).** Accounts and balances come from account-service and transactions from transaction-service, as psd2's own principal `service-account-openbank-psd2` (`ROLE_API`; OPA grants it `account.read` and `transaction.search` by name and nothing else).
  - **S**poofing: the TPP is identified by the verified client certificate and by nothing else. Without a TLS listener and a trust store of accepted issuers every XS2A call is `401 CERTIFICATE_MISSING`. The trust store decides who may issue a TPP identity: it must hold QWAC issuers only. A workload certificate carries no PSD2 identifier and names no TPP. Not checked yet: certificate revocation (OCSP/CRL) and the roles in the PSD2 QCStatement; tpp-registry status and roles decide instead.
  - **I**nfo disclosure: every read, including consent `GET`/status, now requires that the consent was given to the calling TPP. A foreign consent, an unknown one and an account outside the consent give one and the same `401 CONSENT_INVALID`, so the API does not confirm what exists. The account must be named by IBAN in the consent and belong to the party that gave it.
  - **D**oS / RTS Art. 36(5)(b): four accesses per consent and resource in 24 hours without the PSU, recorded in `ais_access` in the same transaction that counts them. A transaction-list cursor is random, bound to consent, TPP and account, and carries its own window, so it cannot widen a read. One atomic `DELETE … RETURNING` spends it, so a replay or a concurrent second use fails; a read that failed upstream puts it back with its original expiry. The expiry is set when the list is opened (15 minutes) and copied to later pages, and entries initiated after that are left out, so paging is no way to poll without using accesses.
  - **T**ampering / integrity: the empty-list, `UNKNOWN`, `PDNG` and `ACSC` fallbacks and stubs are gone. An upstream without an authoritative answer is `503`. Payment initiation, payment status and consent create/revoke refuse with `503` until they are connected; before this a payment could be reported without money moving.
  - Residual: `PSU-IP-Address` is the TPP's own statement, by regulation, and nothing here can verify it. It must be a literal IP address (`400` otherwise, no name lookup), and accesses that carry it are recorded and stop at 100 per consent and resource in 24 hours. A dishonest TPP can therefore make up to 100 unattended reads instead of four; `ais_access.psu_present` is the evidence. The 90-day limit on history without a fresh SCA (RTS Art. 10) is not enforced. psd2's principal can technically read any account, so the consent check in this service is the control; a compromised psd2 pod is bounded by read-only grants.
- **2026-10-29** — **Registry denial no longer reported as an outage (#12695).** `TppAuthorizationGuard` let tpp-registry's documented business denial (HTTP 403 with an `authorized:false` result body) escape as an exception, so an unauthorised TPP got `503` instead of `401 CERTIFICATE_INVALID` and the denial also counted against the registry circuit breaker. The guard now translates only a 403 whose body is a well-formed denial for the same `tppId`; any other status, a malformed 403 or a transport failure still throws and keeps the fail-closed `503`. No access is widened: a denial remains a refusal, and an ambiguous answer is never read as authorisation. The registry's free-text `reason` is logged server-side only: the TPP-facing `CERTIFICATE_INVALID` text is fixed (`EidasMtlsFilterTest`, planted reason asserted absent), and the 403 body read is capped at 16 KiB, oversize counted as malformed (still 503). Covered by `TppAuthorizationGuardTest` (red on the old code) and `TppAuthorizationRestClientIT`.
- **2026-10-08** — **CZK-only `domestic-cz` initiation (#12185).** Both the bespoke and Berlin PIS entry points reject another currency with `400 FORMAT_ERROR` before an idempotency marker, consent lookup or downstream payment call; the use case repeats the guard for non-HTTP callers. Risk class: payment-instruction integrity at the external TPP boundary. A refused request leaves its key available for a corrected CZK retry. The Berlin v1 body schema remains broad and the transaction client remains a stub (#1500), so the runtime guard and its HTTP tests are the evidence for the currency rule. Rollback would reaccept unsupported currencies and must be coordinated with the CZK-only domestic rail.

- **2026-10-08** — **OPA authorization ENFORCED (`AUTHZ_ENFORCE=true`, #12302).** The 22 `@Authorize` methods now block on a deny (403) and fail closed when the PDP is unreachable (503); before this the decisions were advisory and only counted. Checked with `opa eval` against the deployed `psd2-opa-bundle` ConfigMap: an eIDAS TPP (no bearer, so `ANONYMOUS`) is allowed all five `psd2.*` actions via `psd2-tpp-eidas-qwac`; staff and `ROLE_OPERATOR` service accounts get `psd2.list`/`psd2.read` only; nobody but the TPP gets `psd2.create`/`psd2.initiate`/`psd2.delete`; a customer bearer, a `ROLE_API` service account and an AI agent are denied everything. With `psd2_rest_ext.rego` removed, the TPP row turns to DENY. Residual: the TPP grant is keyed only on `ANONYMOUS`, so it is only as strong as the `EidasMtlsFilter` path gating (see the invariant in `psd2_rest_ext.rego`), and a TPP that sends an OIDC bearer is classified `HUMAN` and denied the write surface. Rollback: set `AUTHZ_ENFORCE` back to `"false"` and restore the allowlist entry in `check-authz-enforce-money-path.py`.
- **2026-09-28** — **`EidasMtlsFilter` and `QsealSignatureFilter` converted to non-blocking `@ServerRequestFilter`s so the eIDAS/QSEAL controls #10997 restored can actually execute on `/v1` POSTs (issue TBD).** Once #10997 made both filters actually run, they ran on the Vert.x IO thread — the guarded `BerlinConsentResource`/`BerlinPisResource` methods are Kotlin `suspend fun`s, which RESTEasy Reactive treats as non-blocking, and a request filter inherits the thread of the method it guards. Both filters do blocking work: `EidasMtlsFilter` makes a synchronous `tpp-registry` REST-client call, `QsealSignatureFilter` reads `ContainerRequestContext.entityStream` to verify the QSEAL digest/signature over the raw body. Every gated `POST v1/payments`/`v1/consents` therefore threw `BlockingOperationNotAllowedException` ("Attempting a blocking read on io thread") in `QsealSignatureFilter` before any resource code ran, and that exception type is a Vert.x/SmallRye runtime class thrown by the framework itself and is present in no tracked backend source of this repo — a fail-closed *denial* (bare 500), not an authorization bypass, but it broke every signed Berlin write call including legitimate ones. Fixed by converting both `ContainerRequestFilter` implementations to `@ServerRequestFilter` methods returning `Uni<Response?>`, with the blocking work (registry call / entity-stream read + signature verification) offloaded onto `Infrastructure.getDefaultWorkerPool()` inside the `Uni` pipeline (same pattern as `CopilotChatResource.chatStream`'s `runSubscriptionOn`). Verification semantics are byte-for-byte unchanged: same digest-over-raw-bytes check, same fail-closed responses (`CERTIFICATE_MISSING`/`CERTIFICATE_INVALID`/`SERVICE_UNAVAILABLE`/`SIGNATURE_INVALID`) for the same conditions, same advisory-vs-enforce QSEAL behaviour. New regression test `Psd2QsealBlockingReadIT` drives a real `POST /v1/consents` through both filters and fails on the pre-fix code with the blocking-thread crash; all pre-existing filter unit tests (missing cert, bad signature, unknown TPP, circuit-open, path-normalisation) were ported to the new `Uni`-returning signature and still pass unchanged in substance. The conversion must also carry the ordering: the old classes were `@Priority(AUTHENTICATION)` (eIDAS) and `@Priority(AUTHORIZATION)` (QSEAL), while a bare `@ServerRequestFilter` defaults both to `USER`, leaving transport auth-before-message-signature undefined. Both now declare `@ServerRequestFilter(priority = …)` with the original values, pinned by `FilterPriorityTest` (fails 3/3 without the priorities; an end-to-end ordering test was measured to pass either way, so it cannot guard this). `Psd2QsealEnforceIT` and `Psd2BerlinWriteFilterThreadIT` add enforce-mode and `/v1/payments` coverage.

- **2026-09-26** — **Idempotency key bound to the request (#10916 on the PSD2 path).** `PisResource`,
  `BerlinPisResource`, `BerlinConsentResource` and the bespoke consent resource replayed by key alone,
  so a TPP (or anyone replaying its identifier) reusing `Idempotency-Key` / `X-Request-ID` with a
  different amount, creditor or `Consent-ID` got the FIRST payment's 201 back and believed the second
  was initiated (**T**ampering / integrity). All four now go through `Psd2Idempotency.execute`:
  atomic `reserve` with a `RequestFingerprints` hash of method + concrete path + `Consent-ID` + the
  canonical body (consents: body + `TPP-Redirect-URI` [+ `PSU-IP-Address`]); the use case runs only on
  `Reserved`; the response is stored with the hash; a failed use case releases the marker (under
  `NonCancellable`, never masking the original error); nothing is released after success or replay.
  Different request → **409 `IDEMPOTENCY_KEY_REUSED`**, same request still running → **409
  `IDEMPOTENCY_REQUEST_IN_PROGRESS`**, both in the `tppMessages` envelope (the libs ApiError mappers
  are deliberately not used on this surface, #526). The key namespaces are unchanged, so in-flight
  TPP retries keep working. If the stored marker was claimed by another request after the payment
  already executed, the real 201 is returned (answering 409 would invite a retry under a fresh key).
  No DB-level check was added: this service has no initiation table (see §5). Also closes the
  get-then-save race in which two concurrent first requests both executed. Rollback = revert; legacy
  records remain readable either way.

- **2026-09-26** — **Spoofing/Tampering control restored: the eIDAS TPP gate now actually runs (#10997).** `EidasMtlsFilter`, `QsealSignatureFilter` and `BespokeDeprecationFilter` matched `UriInfo.path` against prefixes with no leading slash (`v1/`, `open-banking/`), while RESTEasy Reactive supplies `/v1/...`, so none of them ever fired. Measured over real HTTP before the fix: a request with no TPP identification got the resource's own `CERTIFICATE_MISSING` (fail-closed, no filter text), an unauthorised `X-TPP-ID` was never checked against tpp-registry, an authorised one was still refused 401 because `tppId` was never set, QSEAL verification (advisory by default) never evaluated, and no bespoke response carried `Deprecation`/`Sunset`. The effect was denial of every TPP call rather than a bypass, since each resource fails closed on a missing `tppId`. Each filter now normalises the path once (`removePrefix("/")`) and accepts both forms; `Psd2FilterPathGatingIT` drives the filters over real HTTP (filter rejection, registry rejection, authorised pass-through, deprecation headers) and fails with the normalisation reverted.

- **2026-09-26** — **AuthzProducer replaced by the shared libs-runtime OPA PDP producer** (PR
  #10952). The service-local a per-service AuthzProducer (since consolidated into libs-runtime `OpaPolicyDecisionPointProducer`) is deleted;
  `application.yaml` now sets `openbank.authz.opa-pdp-producer.enabled: true` to opt into
  `OpaPolicyDecisionPointProducer` (openbank-libs-runtime), gated by that build
  property (`enableIfMissing = false`), so the wiring stays off for any service that does not set
  it. The producer is NOT `@DefaultBean`: if this service's own `src/main` ever produces a second
  `PolicyDecisionPoint` bean, `quarkusBuild` fails loudly on an ambiguous CDI dependency instead of
  one silently displacing the other. Same `opa.url`/`opa.path`/`opa.timeout-ms` defaults as the deleted producer
  (`http://localhost:8181`, `/v1/data/openbank/rest/allow`, 500 ms) and the same fail-closed
  behaviour on OPA sidecar failure — `OpaSidecarPolicyDecisionPoint` itself is unchanged, only its
  construction site moved from a per-service copy to the shared producer. No new caller, endpoint,
  network edge or privilege; no new trust boundary.
- **2026-09-25** — **Transport control tightened: OIDC TLS verification is `required` outside `%dev` (#10865).** `quarkus.oidc(-client).tls.verification: none` sat at the top level of `application.yaml`, so it applied to `%prod` too; inert while the in-cluster Keycloak leg is plain http, it would have skipped certificate and hostname validation of the token issuer / JWKS the moment that leg moved to https (Spoofing of the IdP). It now lives under `"%dev":` only, and gate `oidc-tls-verification-profile-scoped` keeps it there.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or PSD2-control bypass. It preserves the marker before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-07 (#3658, recorded retroactively 2026-08-14)** — The required Berlin Group headers on
  `AisResource` and `PisResource` changed from non-nullable `String` to `String?` plus an explicit
  guard, so a **missing** `Consent-ID` / `Idempotency-Key` answers **400** instead of **500**.
  Previously the non-nullable Kotlin signature made JAX-RS inject `null` and the request died in
  `GenericExceptionMapper`; the exact case those headers exist to gate was the case the API answered
  worst.

  **Security posture is unchanged or improved, and this was verified rather than assumed:**
  - Every REQUIRED header still rejects. `AisResource` guards inline
    (`if (consentId.isNullOrBlank()) throw Psd2RequestFormatException(CONSENT_ID_REQUIRED)`);
    all four `PisResource` initiation endpoints delegate to the shared `initiatePayment`, which
    guards both `Consent-ID` and `Idempotency-Key` before any other work. Checked per endpoint, not
    per file.
  - The rejection is a `Psd2RequestFormatException`, i.e. the Berlin Group error shape, not a bare
    `IllegalArgumentException` — correct for this surface.
  - The other newly-nullable parameters (`dateFrom`, `dateTo`, `bookingStatus`, `limit`,
    `afterCursor`) are genuinely optional query parameters and correctly carry no guard.
  - No consent check is weakened, no new data flow, no new store, no endpoint added or removed.
    The **I**nformation-disclosure and **S**poofing rows are untouched; what improves is the error
    contract on the request-format boundary.

  **Why this entry is late.** ADR-0030 D2's `threat-model-updated-on-trust-boundary-change` gate
  fired on the PR and named this file. The PR was merged past it — the ruleset recorded a
  `required_status_checks` bypass — so the gate's demand was never met and, unlike a red build,
  nothing would ever ask again: the gate evaluates a diff, and that diff is long merged. Surfaced by
  the `merged-past-red-check` watch (#4828) once it could read the bypass log for the first time
  (#4791).

  Rollback: none applicable — this records a change already on `main`.

- **2026-06-15 (ADR-0090 P4)** — Added **QSEAL** message-signature verification
  (`QsealSignatureFilter` after the QWAC gate; `QsealVerifier` pure-JCA: `Digest` body binding +
  `Signature` verification over the canonical signing string via the `TPP-Signature-Certificate`
  public key). **Advisory by default**; `openbank.psd2.qseal.enforce` flips to reject. Strengthens
  the **T**ampering + **R**epudiation rows. Marked the bespoke `/open-banking/v2` surface deprecated
  via RFC 8594 headers (`BespokeDeprecationFilter`). No new data store/flow; residual = no
  cert-chain/revocation validation yet. Rollback = revert.
- **2026-06-15 (ADR-0090 P2)** — Added the Berlin **PIS** surface (`POST /v1/payments/{product}`,
  `GET …/status`) for the pan-EU SEPA products. New external money-path-adjacent flow: PIS request →
  consent validation → transaction-service. Mitigations: PISP role gate, fail-closed consent check,
  `X-Request-ID` idempotency, audit correlation. No new persistent store in this service (delegates
  downstream). Risk class = **integrity/EoP**; residual = no per-message QSEAL yet (P4). Rollback =
  revert; the bespoke `/open-banking/v2/payments` path is unaffected.
- **2026-06-15 (ADR-0090 P1)** — Berlin **AIS + consent** surface (`/v1/consents`, `/v1/accounts`).
  Read-only + consent reuse, no money path. Extended `EidasMtlsFilter` to gate `v1/`. Risk class =
  **confidentiality**, mitigated by per-consent scoping.

- **2026-09-26** — **`sanitizeForLog` de-duplication (#10937), no behavior change.** The outbound
  client adapters, `EidasMtlsFilter.kt` and `QsealSignatureFilter.kt` (inbound REST surface)
  drop their locally-copied `String?.sanitizeForLog()` helper for the single shared implementation in
  `openbank-libs-domain`. The function only replaces CR/LF with `_` (log-forging / CWE-117
  mitigation) — there is no length cap in either the shared function or the copies it replaces; an
  earlier version of this entry claimed one that does not exist. Behavior is otherwise
  byte-for-byte identical to the 14 copies it replaces fleet-wide — verified by the shared helper's
  own unit tests plus this service's existing filter tests. **Risk class:** none — this
  changes which class DEFINES the log-sanitization function, not what it does; the eIDAS mTLS
  certificate check and QSeal signature verification logic in both filters are untouched. Rollback:
  restore the service-local `sanitizeForLog` copy.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.
