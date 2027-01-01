# Threat Model — openbank-customer-edge

Status: Draft
Date: 2026-06-07
Author(s): OpenBank platform
ADR references: ADR-0065, ADR-0069
Review cadence: before GA, then annually or on material change

---

## 1. Scope

`openbank-customer-edge` is the **sole internet-facing path** for the retail customer app
(`openbank-app`, ADR-0064). It sits between the public internet and the OpenBank cluster's
private cluster network. No service mesh is deployed (#1914). Every customer API call — onboarding, account reads, balance checks,
and SCA device enrollment / payment decisions — transits this service.

**In scope:** customer-edge Quarkus service, its ingress (nginx + Let's Encrypt), the
Keycloak `openbank-customers` realm JWT validation, upstream calls to party-service,
account-service, balance-service, and sca-service.

**Out of scope:** Keycloak internals, upstream service threat models (covered separately
for sca-service and account-service), mobile app attestation (ADR-0064 appendix).

---

## 2. Data Flow Diagram (DFD Level 1)

```
[Internet / Mobile App]
         │  HTTPS (TLS 1.3, HSTS)
         ▼
  [nginx Ingress]  ──── rate-limit (20 req/s/IP), HSTS, X-Robots-Tag
         │
         ▼
  [customer-edge pod]
    ┌────────────────────────────────────────────────────────┐
    │  1. Quarkus OIDC: validate Bearer JWT (openbank-       │
    │     customers realm, PKCE-issued token)                │
    │  2. Extract party_id claim → CustomerIdentity          │
    │  3. Proxy allow-listed routes with M2M operator token  │
    │     + X-Customer-Party-Id header                       │
    └──────┬─────────────┬──────────────┬──────────────┬─────┘
           │             │              │              │
    party-service  account-service  balance-svc  sca-service
    (identity ns)  (accounts ns)   (balances)   (sca ns)
         │              │              │              │
       [Kafka / PostgreSQL — inside cluster, not reachable from internet]
```

Trust boundaries:
- **TB-1**: internet ↔ nginx ingress (TLS, rate-limit)
- **TB-2**: nginx ↔ customer-edge (cluster-internal hop; no mesh mTLS)
- **TB-3**: customer-edge ↔ upstream services (cluster-internal; M2M bearer token; most configured upstream URLs use HTTP)

---

## 3. STRIDE Analysis

### 3.1 Spoofing

| ID | Threat | Mitigation | Residual risk |
|----|--------|-----------|---------------|
| S-1 | Attacker forges or reuses a customer JWT minted for another resource to impersonate a party | Quarkus validates the Keycloak RS256 signature, pinned `iss`, and `aud=openbank-edge` (OIDC discovery, key rotation). The `openbank-app` and `openbank-synthetic-retail` clients receive this audience from the customers realm's existing mappers. Token short-lived (5 min). `party_id` bound to Keycloak user attribute at user creation time. | Low — requires Keycloak private key compromise or a misconfigured realm mapper |
| S-2 | Attacker replays a captured customer token | Short `accessTokenLifespan: 300s`. Keycloak session binding. Token revocation via `revokeRefreshToken: true`. | Low |
| S-3 | Attacker presents operator-realm token to customer edge | Quarkus OIDC validates `iss` = `openbank-customers` realm only. Cross-realm token rejected with 401. | Negligible |
| S-4 | Attacker spoofs `X-Customer-Party-Id` header to upstream | Header is set by the edge from the validated JWT — never from the request. Upstream services never read this header from untrusted clients (only from the M2M token's ROLE_OPERATOR caller). | Low |
| S-5 | Customer sends `x-openbank-synthetic: true` so their real activity is tainted and drops out of FINREP/COREP, the ledger's real-only scope and analytics (ADR-0252) | The edge's `SyntheticTaintRequestFilter` honours the header only for a principal listed in `openbank.synthetic.trusted-principals` (empty by default) and treats every other claim as real. `UpstreamClient.upstreamRequest()` forwards only that inbound decision, never the client's header, so an untrusted claim cannot reach any upstream. Proven by `UpstreamClientSyntheticTaintTest`. | Low — the trust list is the whole control. Since ADR-0331 it names exactly one principal, the bank-owned canary `service-account-openbank-synthetic-retail`, and the `synthetic-customer-identity` gate fails any other value, as well as any canary client with a browser, password or implicit flow or a role beyond `ROLE_CUSTOMER` |

### 3.2 Tampering

| ID | Threat | Mitigation | Residual risk |
|----|--------|-----------|---------------|
| T-1 | Attacker tampers with request body between app and edge | TLS 1.3 (HSTS with preload). Certificate pinning (Phase 2, ADR-0064). | Low |
| T-2 | Attacker injects `partyId` in `POST /onboarding/account` body to open account for another party | `partyId` is taken from JWT `party_id` claim, not from request body. Request-body `partyId` field is ignored and replaced. | Negligible — by design |
| T-3 | Attacker modifies upstream response body | Most configured upstream calls use HTTP with no mesh transport authentication. The edge passes the response through unmodified and does not verify a response signature; the M2M bearer token authenticates the edge to the upstream, not the upstream to the edge. | High until each upstream hop has authenticated transport; #1914 |
| T-4 | Attacker injects `partyId` in `POST /sca/challenges` body to raise a challenge for another party | `partyId` is injected from the JWT `party_id` claim (edge appends it to the body); any client-supplied value is overridden (last-key-wins). Same pattern as T-2 / device enrolment. | Negligible — by design |
| T-5 | Customer labels their own declared holding as an expert appraisal or market reference, so net worth presents an unchecked figure as a verified one (#11966) | `CustomerHoldingsResource` builds the upstream valuation itself and always sets `source = CUSTOMER_DECLARED`; any `source`, `appraiserReference` or `ownerPartyId` in the body is dropped. A customer revaluation of an appraised holding therefore downgrades its label. Proven by `CustomerHoldingsResourceTest`. | Negligible — by design |
| T-6 | The edge's `party_id` write (`KeycloakAdminClient.setPartyIdAttribute`, a read-then-PUT because Keycloak 26 refuses a partial user PUT) echoes a STALE copy of the user, re-enabling a user an admin disabled between the GET and the PUT, or wiping a required action / credential change (review of #16672) | The PUT body carries only the user-profile fields Keycloak validates (`username`, `email`, `firstName`, `lastName`) plus `attributes` with `party_id` merged; `enabled`, `credentials`, `requiredActions`, `emailVerified`, federation and access are absent, and Keycloak leaves omitted fields untouched. Unit: `KeycloakAdminClientPartyIdTest` (account state absent). Live: `test_edge_service_account_can_still_write_party_id` disables the user between the read and the write and asserts it stays disabled (red with the old full-body PUT, measured on Keycloak 26.8.1). | Low — the `attributes` map is still read-then-written, so a concurrent change to ANOTHER attribute in the same window is lost; no attribute other than `party_id` is security-relevant today |

### 3.3 Repudiation

| ID | Threat | Mitigation | Residual risk |
|----|--------|-----------|---------------|
| R-1 | Customer denies making a payment / SCA decision | `POST /sca/challenges/{id}/decision` is signed by the device's SCA private key (ADR-0021 dynamic-linking). Signature + party ID logged in sca-service. | Low |
| R-2 | Edge log tampering | Logs ship to OpenTelemetry collector (in-cluster). Edge pod has `readOnlyRootFilesystem: true`. | Medium — log storage tampering not covered here |

### 3.4 Information Disclosure

| ID | Threat | Mitigation | Residual risk |
|----|--------|-----------|---------------|
| I-1 | Customer reads another customer's account/balance via a guessed `accountId` (account-service / balance-service scope by id only) | **Edge enforces ownership before proxying** on `/accounts/{id}` and `/balances/{id}`: the account is resolved via account-service and the read is rejected (403, not 404 — no existence oracle) unless the account's `partyId` equals the JWT party. Same explicit re-check as the transactions/statements reads (I-5), not upstream-trust. | Low — IDOR closed at the edge |
| I-2 | Unauthenticated attacker reads customer data | All data routes require `ROLE_CUSTOMER`. `/onboarding/start` creates a party (no PII read). | Low |
| I-3 | Edge logs contain PII (legalName, email) | Quarkus access log includes URL path and status, not request body. Avoid logging request body in onboarding routes. | Medium — application-level log discipline required |
| I-4 | JWT party_id claim visible to mobile app (native) | JWT is in app memory only; not logged or stored in plaintext. Platform (iOS Keychain) stores tokens. | Low |
| I-5 | Customer reads another customer's **transaction history** via a guessed `accountId` (transaction-service lists by `accountId` only, no party scope) | **Edge enforces ownership before proxying**: `/customer/v1/transactions` resolves the account via account-service and rejects (403) unless the account's `partyId` equals the JWT party. Stronger than the balance route (I-1) — an explicit re-check, not upstream-trust. | Low — IDOR closed at the edge for the transactions read |
| I-6 | FX rate sheet (`GET /customer/v1/fx/rates`, `/fx/rates/{base}/{quote}`) leaks customer data | **Intentionally not party-scoped** — the published rate sheet is the same public reference data for every customer, carries no PII and no account/party identifiers. Still `ROLE_CUSTOMER`-gated (no anonymous access, feeds the per-IP rate-limit) and read-only; the edge projects fx-service's record to {base,quote,rate,bid,ask,timestamp} only, never conversion/party history. | Low — no party data on this surface by construction |

### 3.5 Denial of Service

| ID | Threat | Mitigation | Residual risk |
|----|--------|-----------|---------------|
| D-1 | Flood of requests to `/onboarding/start` (unauthenticated) | nginx rate-limit 20 req/s/IP (burst × 3). `/onboarding/start` creates a party per request — M2M token acquisition adds latency but not a bottleneck. | Medium — IP rate-limit alone insufficient against distributed attack |
| D-2 | Slow-loris / large body attack | Quarkus HTTP body size limit (default 10 KB). nginx `client_max_body_size`. | Low |
| D-3 | SCA challenge enumeration (guessing challenge UUIDs) | Challenge IDs are cryptographically random UUIDs (128-bit entropy). A customer reads only their own challenge: customer-edge compares its `partyId` with the authenticated person and answers every other id with the same `404`. A decision is accepted only from a device enrolled to the challenge's person (sca-service). Tests: `OwnScaChallengeTest`. | Low |

### 3.6 Elevation of Privilege

| ID | Threat | Mitigation | Residual risk |
|----|--------|-----------|---------------|
| E-1 | ROLE_CUSTOMER reaches operator-only endpoints | Class-level `@RolesAllowed("ROLE_CUSTOMER")` on all authenticated routes. Operator realm (`openbank`) is entirely separate from `openbank-customers`. | Low |
| E-2 | Edge service account (ROLE_OPERATOR M2M) abused | `openbank-edge` client in `openbank` realm has a client secret (Kubernetes Secret, not in git). Rotation via Vault ExternalSecret. Compromise of this secret → attacker could call any ROLE_OPERATOR endpoint. | High — secret rotation SLA needed before GA |
| E-3 | Container escape → access cluster APIs | `readOnlyRootFilesystem: true`, `allowPrivilegeEscalation: false`, `capabilities: drop ALL`, `seccompProfile: RuntimeDefault`. No cluster API access in ServiceAccount. | Low |
| E-4 | Party with PENDING_KYC opens account | `POST /onboarding/account` KYC gate checks party-service for `status == ACTIVE` before forwarding to account-service. | Low — enforced by edge |
| E-5 | Customer initiates a payment debiting another party's account without a current, attributable delegation, races concurrent payments past a cumulative ceiling, or has a rejected payment keep consuming their ceiling | Owner debits stay local. A non-owner must receive `authorized=true`, `outcome=DELEGATED`, UUID grant and grantor evidence from account-service; every other shape is the same 403. The edge then reserves the amount against the grant in delegation-service BEFORE SCA under the payment's Idempotency-Key (a generated one when the caller sent none); a reservation that cannot be established is a refusal. Settlement of that reservation is owned by one edge function (`settleDelegatedSpend`) and depends on `openbank.edge.delegated-payment-bound-create.enabled`. OFF (default, legacy): the ordinary create, confirm on the rail's 2xx, release on any other answer — a payment REJECTED/CANCELLED after acceptance keeps the headroom consumed (over-count, #16000). ON: the edge creates through domestic-payment's reservation-bound route with the reservation id, delegation id, acting party and the reservation's own key, and never confirms; the payment's terminal outcome settles the reservation in delegation-service. Every refusal answers neutrally (409 PAYMENT_NOT_ACCEPTED or 503); PROJECTION_PENDING / ACCOUNT_AUTHORITY_UNAVAILABLE are first retried at most 3 times with Retry-After capped at 2 s. The edge RELEASES only when the rail's code proves nothing was bound (PROJECTION_PENDING, RESERVATION_MISMATCH, ACCOUNT_AUTHORITY_UNAVAILABLE, DELEGATION_AUTHORITY_WITHDRAWN — all emitted before the binding row is written; the last is the ADR-0375 D1 create-time authority refusal and is not retried) AND delegation-service said this reserve created the reservation (`X-Idempotency-Replayed: false`); a replayed or unknown reservation, NOT_RESERVED, IDEMPOTENCY_KEY_REUSED, any uncoded status and any 5xx are left to delegation-service, which settles from the payment's terminal event or the rail's finalized-absent event (`DelegatedBoundCreate.dispositionForRefusal`, one exhaustive decision, unknown code never releases). Rail refusal codes stay in the audit trail. | Medium while OFF (over-count on later rejection). ON: residual over-count until the rail's finalized-absent sweep for refusals the edge may not release; no under-count path on the edge. |
| E-6 | Customer is served ANOTHER party's data because the edge follows an ADR-0179 `merged_into` pointer | `PartyMergeResolver` rewrites the JWT `party_id` to the surviving party when party-service reports the claimed party as `MERGED`, or as `CLOSED` with a pointer from an earlier merge. This is the intended meaning of a merge (the two rows are one human), so the whole gate is on WRITING the pointer, not on reading it: `POST /api/v1/parties/{id}/merge` is `@Authorize(action = "party.merge")` and `party.merge` is listed in `rules.yaml: four_eyes.actions`, so a merge needs a maker plus a different checker. The resolver reads only party-service (configured HTTP with an M2M token; no mesh mTLS) — never a client-supplied id — follows at most 5 hops with a visited-set so a corrupted or cyclic pointer cannot redirect indefinitely, and fails OPEN so a party-service outage never yields a wrong identity: a merge an earlier read established is still followed, otherwise the claimed id is used and read again after thirty seconds. | **High until the merge gate is enforced** — a wrongly-approved merge is an account-takeover primitive, and today the four-eyes gate that is supposed to prevent one is WIRED BUT INERT: party-service ships `AUTHZ_FOUR_EYES_ENFORCE` at its `false` default and `gitops/components/party/party-service.yaml` sets `AUTHZ_ENFORCE="false"`, so a single `ROLE_OPERATOR` can merge unilaterally and this resolver will follow that merge. Flipping both flags is the mitigation; the resolver's own kill switch (`openbank.edge.party-merge-follow-enabled`) is the containment lever meanwhile |
| E-7 | Under `X-Acting-For` (ADR-0284 D4) one mandate holder approves, or is credited with, another's SCA — or the approval is attributable only to the company | Every SCA route binds to the token's HUMAN, never the acting-for entity: `POST /sca/challenges` injects the human's `partyId`, `/sca/pending` lists the human's challenges, device enrolment accepts only the human's `partyId`, `POST /sca/challenges/{id}/decision` is forwarded and audited (`SCA_DECISION_RECORDED.partyId`) as the human with `actingForPartyId` as context, and the payment/card `consume` expects the human. `X-Acting-For` is still verified first by `ActingForResolver`, fail-closed 403 (`ScaActingForBindingTest`). | Medium — devices already enrolled to an ENTITY party before this change can still approve entity-bound challenges in sca-service, and neither the mandate's `authority` (SOLE/JOINT) nor `requiredSignatures` is enforced on a business payment yet (#10281). |

| E-8 | A JOINT representative moves company money alone, a co-signature is replayed onto another instruction, the initiator counts twice, or a held payment reaches the rail twice (#10281) | With `openbank.edge.business-approvals.enforce` on, every payment POST under `X-Acting-For` (domestic, SEPA, SCT Inst, SWIFT) asks delegation-service to evaluate the entity's signing policy first. When it needs more than one signature, the initiator's SCA is consumed (amount/currency/creditor-linked), an approval request carries the frozen rail body, and the edge answers 202 without calling the rail. If the policy cannot be evaluated, the edge refuses with 503 and does not fall back to one signature. `required == 1` is byte-identical to before (`BusinessPaymentSingleSignatureRegressionTest`). The signer is always the token's human, and a consume whose recorded decider is someone else is refused. Signing consumes an APPROVAL challenge linked to approvalId + payloadSha256 (+ amount/currency/creditor for a payment). A payment's initiator cannot co-sign, nobody signs twice, and a policy or payee change takes no co-signature until its initiator has signed it (AWAITING_INITIATOR). Release takes a single-use claim and calls the rail once, with `Idempotency-Key` = approval id. A lost claim never reaches the rail, and a rail refusal is reported as RELEASE_FAILED. The rail URL comes from a closed enum, never from the payload. | Medium: the hold is OFF by default until delegation-service serves the signing API. While it is off, a JOINT mandate is still enforceable only by policy, as before. The edge relies on delegation-service's live mandate re-check and its compare-and-set release claim. |
| E-9 | Customer reads, revalues or withdraws ANOTHER party's declared holding by guessing or replaying its id (#11966) | wealth-service acts on a holding id alone and trusts its M2M caller, so the edge enforces ownership: every `/customer/v1/holdings/{holdingId}` route first reads the holding and answers 404 unless `ownerPartyId` equals the caller's resolved party (token claim, merge-followed, verified `X-Acting-For`). An unknown id, a malformed id and another party's id give the same 404, and nothing is written in any of them. Only the canonical UUID goes upstream. Upstream error bodies are never forwarded (one names the pledging loan). Proven by `CustomerHoldingsResourceTest`; removing the ownership check fails it. | Low — enforced by the edge only; a direct M2M caller bypasses it, the same class as the open risk on account/balance-service below |
| E-10 | A customer writes their own `party_id` (account console, registration, update-profile) and so receives an MCP token, and an MCP-connect consume, for another party (ADR-0385, review of #16672) | `party_id` is a declared customers-realm user-profile attribute with `view` and `edit` both `["admin"]` and no input type, so no user-facing form can set it; the edge's M2M service account (realm-management `manage-users`) remains the only writer. Held by `check-mcp-client-realm-parity.py` and proven live by `test_customer_cannot_set_party_id`. | Low — any holder of `manage-users` in the customers realm can still set it; that is E-2's exposure |
| E-11 | The secret of `openbank-edge-webauthn`, the customers-realm client behind passkey login, leaks, or the enrolment-ticket key stored beside it | Never in git. Both are in the `customer-edge-webauthn` Secret and its OpenBao path; the client secret is also in the customers realm import artifact. Only this client may exchange for a customer session (`customers_realm_token_exchange_test.py`), and the nightly drift job compares the import artifact's enforcement mode, policies and admitted clients with git. `/admin` is blocked at the gateway and the network policy limits in-cluster callers. See [Leak of the passkey secrets](#leak-of-the-passkey-secrets). | High: both work from the internet and either lets a holder act for a customer until it is rotated |
| E-12 | A session outlives the party it belongs to | The edge honours the closed party status in one place: `ClosedPartyFilter` runs on every route and `ClosedPartyGuard` refuses with one neutral 403; passkey enrolment, sign-in and session refresh ask the same guard before a session is handed out, and a closed entity cannot be acted for under `X-Acting-For`. `ClosedPartyRoutesIT` calls every route found in the compiled classes with the token of a closed party, so a route the check does not reach fails the build; the passkey routes that hand out a session without a token are tested one by one in `WebAuthnResourceTest`; only `POST /webauthn/session/revoke` is exempt. | Low — a replica may serve a party for up to five minutes after it was closed (sixty seconds for acting for an entity). When party-service cannot answer, the request goes on, because refusing would lock out every customer; each failed lookup is counted in `openbank.edge.closed.party.lookup.failed` and `CustomerEdgeClosedPartyLookupFailing` alerts on it |
---

Company delegation acceptance (#10247) sends the verified human actor and acting-for principal
separately. Delegation-service accepts the actor header only from the authenticated edge service
account and checks the actor's current sole mandate and human-owned SCA. The edge depends on that
current Party mandate evidence for company acceptance.

### Business factoring receivables (read only)

The estimate uses the same direct-session and current-mandate checks as the list.
An invoice ID is a single opaque route segment. The edge accepts only a complete,
positive-advance CZK calculation or an unavailable response without amounts.
It drops additional fields such as internal limits, risk decisions and journal IDs.
A foreign or absent invoice gives the same empty 404. The mobile app must label
this read as illustrative, with no promise of eligibility or approval.

The customer app calls `GET /customer/v1/business/factoring/receivables` with a
customer token, one `X-Acting-For` business profile and a page offset. The edge
checks the direct first-party session, verifies the human's surviving party and
requires a different active company or sole trader from a fresh mandate list.
A profile switch, an old positive cache entry or a displayed capability grants no
product rights. The `customer.business.factoring.read` OPA restriction rejects
delegated, foreign-client, non-customer and machine sessions. A separate
actor-and-business factoring entitlement is mandatory even after OPA allows a
session. `ConfiguredFactoringReadEntitlement` reads those pairs from a deployment Secret.
It is empty by default, so the route refuses reads until the bank issues a grant.

The edge builds the two downstream identity headers from the verified context.
It forwards neither caller-provided identity headers nor a seller, buyer, facility
or debtor filter. The service must independently authorize the mandate and
facility. The edge returns only invoice ID and number, due date, original and
funded amounts, currency and an explicitly listed customer status. Invalid pages,
unrecognized statuses and upstream diagnostics cannot be returned as customer data.
The cache directive prevents storing a successful page across profile changes.

Before enabling the read, verify both product authorities, the edge service token's
audience and the internal policy against real fixtures. A stale mandate or a wrong
facility binding can disclose a seller's invoices. Check profile revocation, crossed
ownership, staff tokens and a forged service identity before rollout.
Evidence: `CustomerFactoringResourceTest`, `CustomerFactoringRoutingIT` and
`customer_edge_rest_ext_test.rego`. See the [factoring threat model](openbank-factoring-service.md)
for the database boundary.

## 4. Open Risks (pre-GA gate)

| Risk | Severity | Owner | Target |
|------|----------|-------|--------|
| Defense-in-depth: account/balance-service do not self-enforce party ownership (read scoped by id; rely on edge + `ROLE_*` gating). A direct caller holding a `ROLE_SERVICE`/`OPERATOR` token bypasses the edge guard. | Medium | Platform | Phase 2 OPA (ADR-0034) + NetworkPolicy so customers reach these services only via the edge |
| M2M client secret rotation SLA (E-2, E-11): no defined rotation schedule | High | SecOps | Before GA — define in runbook |
| `/onboarding/start` CAPTCHA / proof-of-work (D-1): IP rate-limit alone insufficient for distributed flood | Medium | Platform | Phase 2 — behind feature flag |
| Request body PII logging (I-3): no automated PII scan of log payloads | Medium | Platform | Structured logging policy before GA |
| Mobile certificate pinning (T-1): Phase 2 only | Low | Mobile | ADR-0064 Phase F2 |

---

## 5. Security Controls Summary

| Control | Status |
|---------|--------|
| TLS 1.3 + HSTS preload | ✅ Deployed |
| Rate-limiting (20 req/s/IP) | ✅ Deployed |
| JWT validation (PKCE / RS256, `openbank-customers` realm only) | ✅ Deployed |
| `party_id` claim binding (user attribute mapper) | ✅ This PR |
| KYC gate before account opening | ✅ This PR |
| readOnlyRootFilesystem + drop ALL capabilities | ✅ Deployed |
| Denial-by-default route allow-list | ✅ Deployed |
| Device signing (SCA, ADR-0021) | ✅ Deployed |
| Edge-side ownership re-check on transaction-history read (IDOR guard, I-5) | ✅ 2026-06-08 (transactions route) |
| Edge-side debtor-account ownership check on payment initiation (IDOR guard, E-5) | ✅ 2026-06-08 (domestic-payments route; instruction only, no settlement yet) |
| SCA-challenge `partyId` injected from JWT (T-4) | ✅ 2026-06-08 (sca/challenges initiate) |
| Edge-side ownership check on statement-list read (IDOR guard) | ✅ 2026-06-08 (statements route) |
| Edge-side ownership check on account & balance reads (IDOR guard, I-1) | ✅ 2026-06-09 (`/accounts/{id}`, `/balances/{id}`) |
| OPA per-resource ownership policies | 🔲 Phase 2 |
| M2M secret rotation SLA | 🔲 Pre-GA |
| Mobile certificate pinning | 🔲 ADR-0064 Phase F2 |

## 6. Change log

- **2026-12-18** — **Passkey secrets documented (#19247).** New E-11 and a section on what a leak of the `openbank-edge-webauthn` client secret or the enrolment-ticket key allows, what limits it and how to rotate both. The import parity check now also compares the enforcement mode, resource scopes, policy bindings, the client behind each permission and role composites, so an artifact with enforcement disabled fails the drift job.

- **2026-12-02** — **Customer MCP connection activity (#16650).** New route `GET /mcp/connections/{connectionId}/activity` and two optional fields on `GET /mcp/connections` (`clientName`, `lastUsedAtEpochSecond`), read from delegation-service.
  - **Elevation of privilege / spoofing.** New OPA action `customer.mcp-native-connect.connections.activity.read` joins the native-connect set: only a first-party app session (`azp` `openbank-app` or `openbank-edge-webauthn`, no `act`). Staff, service-account and assistant tokens are denied in rego (`customer_edge_rest_ext_test.rego`) and again in the handler (403 before any upstream call).
  - **Information disclosure (IDOR).** The party comes from the token, never the request. Delegation answers 404 for an unknown or other party's connection, and the edge keeps it a 404.
  - **Accepted: activity ownership rests on delegation.** The edge does not re-check which connection belongs to the party. The only ownership control is delegation-service's party-scoped query: every activity page is selected by party and connection in SQL, and the unsigned cursor is re-scoped the same way. The committed pact pins it, and delegation's `@PactFolder` replay verifies a 404 for a connection the party does not own. A delegation regression there would expose another party's activity through this route, so the replay is the contract test that guards it.
  - **Logging.** An upstream failure on this route logs the call with every UUID replaced by `{id}`, and the exception type only. A connection id never reaches the edge's error log.
  - **Tampering (query injection).** `limit` (1..100) and `cursor` (base64url, max 64) are checked at the edge before the upstream URL is built. A bad value answers 400 and is never forwarded.
  - **Information disclosure (pass-through).** The upstream page is read into closed types and written back out. Unknown fields are dropped. An entry whose tool, capability, time or cursor does not match the contract fails the whole page as 503. Entries never carry arguments, results or account ids.
  - Tests: `McpConnectProxyTest`, `CustomerEdgeDelegationProposalPactConsumerTest` (MCP connection interactions; replayed by delegation-service's `@PactFolder` provider verification added in #18001).

- **2026-11-30** — **MCP draft navigation from the customer inbox.** The authenticated inbox scopes rows to an authorized origin party. The detail projection carries `proposalId` only for the exact draft template after origin-party validation and canonical UUID parsing. A proposal ID is navigation data. Opening the proposal still uses the personal app identity and its own ownership check. Signing still requires the existing SCA challenge bound to that exact draft.

- **2026-11-22** — **`party_id` writes stop echoing account state; `party_id` is admin-only (review of #16672, ADR-0385).** New T-6: `KeycloakAdminClient.setPartyIdAttribute` now PUTs only the user-profile fields plus `attributes`, so a concurrent disable or required-action change survives the write (it did not before: measured live, the full-body PUT re-enabled a disabled user). New E-10: the customers realm declares `party_id` admin-view/admin-edit only, so a customer cannot set the party their MCP token asserts. Tests: `KeycloakAdminClientPartyIdTest`, `openbank-infra/e2e/keycloak_mcp_client_admission_test.py`.
- **2026-11-19** — **Customer approval surface for MCP payment proposals (ADR-0383 D6, #16590).**
  New routes `GET /mcp-proposals`, `GET /mcp-proposals/{id}`, `POST /mcp-proposals/{id}/reject`,
  `POST /mcp-proposals/{id}/approve`, backed by delegation-service's proposal store. The app screen
  lives in the separate app repository (ADR-0064); this slice is API only.
  - **Elevation of privilege (an MCP client approves).** Every route requires the customer's OWN app
    session: `azp == openbank-app`, no `act` claim, no acting-for context. An MCP client token, an
    exchanged token or a business context answers 403 before any upstream call.
  - **Tampering / TOCTOU.** Approval re-reads the proposal from the store, RECOMPUTES its canonical
    SHA-256 from the returned instruction (vector shared with delegation-service) and requires it to
    equal both the stored hash and the hash the app sent, before SCA is touched. The payment body
    is built only from the stored instruction.
  - **SCA bypass.** Execution goes through the ordinary domestic/SEPA initiation path and its
    settlement gate; the proposal adds `approvalRequestId = mcp-proposal:<id>` and `payloadSha256` to
    the dynamic linking (additive only: the amount/currency/payee keys can never be overridden), so
    only an APPROVAL challenge signed for this exact proposal is consumed. No SCA exemption applies.
  - **Replay / double execution.** The store records APPROVED only after the gate reports the
    challenge spent (`ProposalScaBinding.consumed`), by hash CAS. An APPROVED proposal not yet
    executed may be approved again (the retry path, fresh SCA each time); only an EXECUTED one is
    refused. What keeps concurrent or repeated approvals to one payment is the payment idempotency
    key `mcp-proposal-<id>`, so a retry is safe only while the payment service retains that key.
  - **App session = `azp openbank-app` + audience `openbank-edge` + no `act`.** The audience mapper
    exists only on the `openbank-app` client, so an MCP client's token (audienced to mcp-service)
    fails even if it named the app's azp. Residual: `openbank-app` is a public client that also
    admits `http://localhost:*` redirects, so a local attacker program can complete the app's own
    login flow; tracked with the PDP gap under #16612 / #16848.
  - **Retry body stability.** The retry replays under the same key (`mcp-proposal-<id>`) whatever
    SCA challenge id is presented — the challenge is a header the payment service never sees. The
    payee, amount, currency and reference come from the immutable stored instruction; the edge
    re-derives only the debtor's account number and legal name. If those changed between attempts
    the payment service sees a different body under the same key and refuses it as key reuse —
    a failed retry, never a second payment.
  - Residuals: the store trusts the edge's report of SCA (as every edge-gated route does); the VoP
    display and push coalescing of D6 are app/notification work not in this slice.
  Tests: `McpProposalApprovalTest`, `CustomerMcpProposalTest`.

- **2026-11-14** — **A delegated payment's reservation is settled by its outcome, behind a switch
  (#16000 part 4, ADR-0249 D3 amendment).** New `openbank.edge.delegated-payment-bound-create.enabled`
  (default `false`: the legacy create and confirm-on-2xx, unchanged). On: `POST /customer/v1/domestic-payments`
  for a DELEGATED debit calls `POST /api/v1/domestic-payments/delegated` with the reservation reference and
  the reservation's own Idempotency-Key, and does not confirm. New outbound route only to an existing
  upstream (domestic-payment); same M2M identity. Information disclosure: every bind refusal is a neutral
  `PAYMENT_NOT_ACCEPTED` (no field, state or amount named), so a mismatch cannot probe a reservation.
  DoS: retries are bounded (3 attempts, ≤2 s each) on a `@Blocking` worker thread. Tampering: the ids sent
  come from the edge's own reservation answer and the JWT, never from the request body. Switch-on order:
  delegation-service outcome consumer → domestic-payment bound route and its edge-only policy → this
  switch. Rollback: switch off; reservations taken while on keep settling from outcomes. The 2026-09-01
  entry below describes a reserve-header design that did not ship as written; E-5 now states what the
  code does.

- **2026-11-12** — **Delegated card actions gate on their own capability (ADR-0375 D7).** `freeze`, `unfreeze`, `block` and the channel toggles under `PUT /cards/{id}/controls` were all gated on `CARD_MANAGE_LIMITS`, so two capabilities the grant vocabulary offers — `CARD_MANAGE_STATUS` and `CARD_MANAGE_CHANNELS` — were grantable and read by nothing, and a delegate given limits ALONE could freeze a shared card and switch its channels off. Elevation of privilege, bounded: the caller still had to hold an ACTIVE `CARD` grant from the holder, and the actions are reversible and can only reduce what the card may do, which is why this is a correction rather than an incident. Status actions now ask for `CARD_MANAGE_STATUS` and the channel toggles for `CARD_MANAGE_CHANNELS`; the shared-card check (now `cardAccess`), the holder and account-owner arms, and every other card route are unchanged. Both card role presets grant all five card capabilities, so no preset-based delegate loses access. `CARD_VIEW_TRANSACTIONS` remains unenforced because the edge exposes no per-card transaction route — nothing to gate, rather than the wrong gate. Falsified by restoring the old gating: exactly the two tests asserting WHICH capability is asked for fail. Rollback: revert; limits-only delegates regain freeze and channel control.

- **2026-10-25** — **Delegated accounts reach `GET /customer/v1/accounts` (#13711).** The merge of accounts shared WITH the caller only ran when the upstream body was a bare array, but account-service answers `{data, pagination}`, so a grantee never saw what they were given (fail-closed, but a functional gap). The edge now appends them into `data`, de-duplicated by id, and raises `pagination.totalCount` by the count appended when that field is present. Authority is unchanged: the grantee is the JWT `party_id`, and only ACTIVE `ACCOUNT` grants carrying a read capability are listed, each marked `sharedWithMe: true`. Cursors are not touched; shared accounts sit outside cursor pagination and ride on whichever page is fetched. Real-HTTP test `DelegatedAccountsListIT` covers present, absent, REVOKED and no-read-capability. No new outbound edge. Rollback: revert; shared accounts disappear from the list again, reads by id still work.

- **2026-10-04** — **Canary customer trusted for the synthetic taint (ADR-0331).** `OPENBANK_SYNTHETIC_TRUSTED_PRINCIPALS` names `service-account-openbank-synthetic-retail`, a customers-realm service account bound to one SYNTHETIC party. The identity's shape and the trust list are held by the enforced `synthetic-customer-identity` gate. S-5 residual updated.

- **2026-10-04** — **Synthetic taint survives the edge (ADR-0252 phase 1, #4348).** `UpstreamClient` builds every upstream request through `upstreamRequest()`, which forwards the edge's own trusted taint decision as `x-openbank-synthetic`. Before this the marker died at the edge, so a canary customer would have been real to every service behind it. New threat S-5.

- **2026-10-03** — **Declared holdings write routes (#11966, ADR-0301 D1).** New customer routes
  `/customer/v1/holdings` (list, declare, read, revalue, withdraw, valuation history) proxying
  wealth-service over the existing edge→wealth call path that `GET /net-worth` already uses, so no
  network policy changes. New threats T-5 (valuation-source tampering) and E-9 (cross-party access by
  id). Routing behind the customer realm is proven over real HTTP by `CustomerHoldingsRoutingIT`.

- **2026-09-21** — Standing orders and SDD mandates follow the business signing policy (#10281,
  ADR-0312 addendum). `POST /customer/v1/standing-orders` and `POST /customer/v1/sdd/mandates`
  under `X-Acting-For` now go through `holdForApproval` like the four payment rails: a policy
  needing more than one signature consumes the initiator's SCA (optional `X-SCA-Challenge-Id`,
  required only then), holds the exact upstream body and answers 202; a policy that cannot be
  evaluated answers 503 rather than creating the instruction on one signature. The release targets
  are a closed enum (`PaymentRail.STANDING_ORDER` / `SDD_MANDATE`), never a URL from data, and the
  sign route releases every kind in `RELEASABLE_KINDS`. Personal (no `X-Acting-For`) and
  `required == 1` calls are unchanged. Proven by `BusinessRecurringApprovalIT`.
  **Feature publication.** `EdgeFeaturesFilter` adds `X-Edge-Features: standingorders.replace` to
  `GET`/`POST /customer/v1/standing-orders` responses only while `EdgeFeatures.replaceEnabled()` (config
  `openbank.edge.features.standingorders-replace`, default off) holds, and the same switch makes the edge
  refuse `replacesStandingOrderId` with 501 otherwise: an older standing-order-service would ignore the
  field, create a second order and cancel nothing (double debit), so the route and the header cannot
  disagree. Enable it only after standing-order-service is rolled out. Proven by `EdgeFeaturesHeaderIT`
  and `EdgeFeaturesOffIT`.

- **2026-09-19** — **Business multi-signature payments and signing routes (#10281, E-8).** New
  customer routes under `X-Acting-For` (mandate-checked, fail-closed): signing policy read and change,
  trusted payees list, add and remove, and approvals list, detail, sign and reject. There is also
  `/me/approvals/pending`, which is always the human's. Payment POSTs can answer 202 PENDING_APPROVAL.
  A new edge→delegation-service call path uses the existing declared edge, so the network policy
  does not change. A new edge→rail call happens on release, with the same rails, party header and
  service token as before. The hold ships disabled
  (`BUSINESS_APPROVALS_ENFORCE=false`) until delegation-service's internal signing API is deployed.
  The APPROVAL dynamic-linking bytes are sca-service's:
  `challengeId|decision|amount|currency|creditor|reference|approvalRequestId|payloadSha256`.
- **2026-09-18** — **SCA under `X-Acting-For` is the human's; company profile route.** Before this,
  the profile-switch header re-scoped the SCA routes to the ENTITY: challenges were raised for the
  company, `/sca/pending` showed every mandate holder the approvals raised by every other one, a
  device could be enrolled to the company, and a decision was forwarded and audited as the company,
  so sca-service's device-party binding accepted any co-representative's company-enrolled device and
  the audit row could not say who approved. All SCA routes and both `consume` call sites now bind to
  the human (E-7). New read-only `GET /customer/v1/business/company` requires `X-Acting-For` with an
  active mandate (403 otherwise, and 403 without the header) and reads party-service, kyb-service's
  cached register extract and account-service as that entity; it writes nothing. Rollback: revert the
  `customer.human` call sites — SCA returns to entity binding.
- **2026-09-08** — **Merchant logos are served through the edge, not fetched from a third party.**
  New inbound surface `GET /customer/v1/merchants/{descriptorKey}/logo`, proxying bytes from
  transaction-service, plus a rewrite of `merchant.logoUrl` in the transaction page from the
  service's `/api/v1/...` prefix to this edge's `/customer/v1/...`. The route serves PUBLIC BUSINESS
  data — a trading name's mark, identical for every customer who shopped there — so there is no
  account to own and no ownership check to make; authentication is the gate, and the descriptor in
  the path is a merchant key that carries nothing customer-derived. The reason it exists at all is
  the exposure it removes: a logo loaded from an external host would tell that host the customer's
  IP address and which merchant they paid, on every statement render, with the image loading
  correctly the whole time and nothing in the app looking wrong. The rewrite is the one field the
  edge does not forward byte-for-byte, and it is what keeps the URL resolvable — this edge serves
  `/customer/v1`, so the service's own origin-relative path would 404 here. An absolute URL in that
  field is left untouched rather than laundered into looking local. Bytes and content type pass
  through unchanged; no new outbound edge (transaction-service was already a caller). Rollback:
  revert; `logoUrl` reverts to the upstream path, which resolves to nothing and renders as no logo —
  the same as today.

- **2026-09-01** — **Delegated domestic spend is reserved before the rail.** The edge now accepts
  delegated debit authority only as the complete `DELEGATED` + grant UUID + grantor UUID tuple,
  consumes SCA, then reserves the exact amount and currency under the caller's stable
  Idempotency-Key before domestic-payment. The trusted grant and reservation headers are produced
  only inside the edge. The sender binding gate defaults off: owner payments stay unchanged and
  delegated initiation returns 503, preventing deployment order from restoring an unreserved
  bypass. A reservation refusal, outage, or invalid evidence never reaches the rail;
  a key replay with different money is 409. Domestic 201 and ambiguous failures retain headroom
  because neither proves settlement nor absence. Remote 400 is ambiguous too: the same key may have
  persisted on an earlier attempt, so without explicit `NOT_PERSISTED` evidence the edge never
  releases synchronously and leaves settlement to an authoritative terminal outcome or atomic
  receiver-side absent-payment tombstone; time alone never releases headroom. Rollback:
  revert the integration as one unit; otherwise removing only the reserve would re-open the
  concurrency gap while leaving downstream evidence headers optional.

- **2026-08-01** — ADR-0211 customer intake. `POST /customer/v1/loan-applications` forwards a loan
  application to lending-service. The party travels as `X-Customer-Party-Id`, derived from the
  customer JWT here — the app supplies only amount and term, so a customer can only apply for
  themselves. Deliberately NOT fail-soft (unlike the `/loans` read, which degrades to `[]`): for a
  write, a synthesised success would tell the customer an application was filed when none was, so
  the upstream status and reason pass through. The endpoint is inert until lending-service's own
  `lending.intake.enabled` is turned on, and lending refuses any caller that is not this service's
  configured principal — see §9 of the `openbank-lending-service` threat model for why the role gate
  cannot be that control.

- **2026-09-03** — **A delegated payment reserves against the grant's cumulative ceilings before it
  moves** (ADR-0249 D3). `POST /customer/v1/domestic-payments` now calls
  `POST /api/v1/delegations/{id}/reservations` on delegation-service before initiating, confirming
  on acceptance and releasing on every failure branch. Risk class = **elevation of privilege**: the
  per-transaction ceiling account-service already checked cannot see a second concurrent payment, so
  before this two requests could each pass a check that neither passes together. Properties this
  rests on: (a) reserve-then-confirm, never count-after — a RESERVED row consumes headroom while the
  payment is in flight; (b) a reservation that cannot be ESTABLISHED at all is a refusal, so an
  unreachable delegation-service stops the payment rather than waving it through; (c) the
  reservation carries the PAYMENT's idempotency key, so a rail replay takes the headroom once, and
  when the caller supplied no key each attempt reserves separately — over-counting a retry rather
  than under-counting a ceiling; (d) release runs on the SCA-refused and rail-refused branches, a
  leaked reservation being a ceiling that silently shrinks; (e) an owner paying from their own
  account reserves nothing, having no grant to count against. Named limit, stated rather than
  implied: "confirmed" means the rail ACCEPTED the instruction, not that it settled in clearing, so
  a payment accepted and later failed in clearing leaves the headroom consumed — over-counting, the
  safe direction for a ceiling. The refusal answers `code: DELEGATED_SPEND_LIMIT_EXCEEDED` and does
  not echo remaining headroom; the classified 409 stays in the audit trail.
  In the same change `POST /customer/v1/delegations` stopped refusing `dailyLimit`/`monthlyLimit`.
  That refusal existed because nothing counted cumulative spend, and once something did it became a
  deadlock rather than a control: delegation-service REQUIRES a cumulative ceiling on any grant
  carrying `ACCOUNT_INITIATE_PAYMENT` (ADR-0249 D5), so a payment-capable grant could not be created
  through the customer channel at all — and `POST /customer/v1/cards/delegated`, which requires such
  a grant to exist, was unreachable as a result. Rollback: revert the `reserveDelegatedSpend` call
  site and restore `rejectUnenforcedCeilings`; the route returns to per-transaction ceilings only,
  and payment-capable grants become unconstructible again.

- **2026-08-03** — **A delegate can pay from a shared account** (ADR-0232 D3/D5, issue #2990
  AC9/AC10). `POST /customer/v1/domestic-payments` previously 403'd any account the JWT party did
  not own; it now falls back to account-service's
  `/api/v1/accounts/{id}/delegation/payment-authorization` and proceeds when that answers
  `authorized`. Risk class = **elevation of privilege / spoofing**. Properties this rests on:
  (a) the edge does not decide — the decision is account-service's, and the only input the edge
  contributes is WHO is asking, resolved from the validated `party_id` claim and never from the
  body; (b) the authorization question carries the AMOUNT, without which the grant's
  per-transaction ceiling is not evaluated at all; (c) a non-200, unparseable, or
  `authorized`-without-a-grantor answer is a refusal — this path fails CLOSED; (d) every refusal
  reason collapses to one identical 403, so the route is not an oracle for other parties' accounts
  or grants; (e) SCA is unchanged and belongs to the INITIATOR — a grant is not a substitute for a
  device-signed, amount-and-payee-bound challenge.
  Two consequences worth naming. The delegated path re-fetches the debtor account **as the
  grantor**, because account-service's `X-Customer-Party-Id` guard is an ownership guard and 404s a
  delegate by design; that is not the edge self-authorizing, since the grantor's identity came from
  the authoritative decision one call earlier — but it does mean a bug in that decision widens into
  an account read, so the edge re-checks that the fetched account's owner IS the named grantor
  before proceeding. And the instruction now carries the ACCOUNT HOLDER's legal name as
  `debtorName`, not the initiator's: sending the delegate's would misattribute the transfer on the
  counterparty's statement and in every downstream AML party resolution.
  `GET /customer/v1/delegations/activity` is the grantor-side transparency view over audit-service's
  chain; the grantor is the token party, and the optional filters can only narrow a set already
  scoped to the caller. Rollback: revert the `resolveDebitAuthority` call site — the route returns
  to owner-only.

## Company payment drafts (slice 6)

The customer routes are **off by default** under
`openbank.edge.business-payment-batches.enabled=false`
(`BUSINESS_PAYMENT_BATCHES_ENABLED=false`). Every method returns 404 before mandate resolution or
backend access while disabled. This is a server-side gate; hiding the app entry alone is not an
activation control. The HTTP tests exercise all four disabled methods and prove no draft request
reaches domestic-payment.

The edge requires a verified customer-realm JWT from the interactive `openbank-app` client
(service accounts disabled in the realm template), a nonblank subject, and `X-Acting-For` on
every draft route. Both machine-note claims (`client_id` and `clientId`) must be absent, even
when their value is null or malformed. An optional username must be a nonblank human username;
its absence remains compatible with the customer producer's mapper contract. Unreadable claims
fail closed. A machine token with customer roles and a mapped party cannot become the editing
human merely by presenting that party's mandate. The edge resolves the
human's live representation mandate, and forwards only the verified company and human to the
persisted domestic draft aggregate. A missing, invalid, foreign, or expired mandate fails closed.
Batch IDs cannot switch company by changing the header because the owning service scopes reads
and writes by company. The API has no submit or rail dispatch route in this slice.

For item replacement, the edge forwards the human token identity as the editing actor; the
backend persists it with the new revision. An unverified client header cannot name that actor.

**Enablement:** deploy the schema and draft-owning service first, then the edge with the flag off.
Keep it off until the money-moving follow-up has passed the independent money-path reviews,
ADR-0312 signing, per-item idempotency and recovery tests, and a verified sandbox rollout. A
separate reviewed GitOps change may then set `BUSINESS_PAYMENT_BATCHES_ENABLED=true` in sandbox;
verify the enabled HTTP contract, company isolation, 404 for foreign IDs, and the app's business
entry. Production enablement requires its own reviewed config change and observed rollout. On
failure, set the flag back to false; retain stored drafts for reconciliation and retention review.

### Audit upstream client identity

The edge reaches audit-service on its required-mTLS 8443 listener. A dedicated `customer-edge-upstream-client-tls` Certificate has client-auth usage and is mounted read-only. The JDK upstream client obtains the named Quarkus `upstream` TLS context, verifies the private-CA server chain and retains normal hostname verification. It rejects trust-all configuration. The client certificate is transport identity; the request still carries the edge client-credentials bearer, and `audit.customerRead` remains restricted to `service-account-openbank-edge`.

The named TLS bucket reloads certificate material hourly. A matching `CertificateUpdatedEvent` invalidates the captured JDK client context and gracefully shuts down the previous client; unrelated bucket events are ignored. Application shutdown also closes the transport. Real HTTPS tests require a client certificate, preserve the bearer token and verify that renewal cannot keep using a previously valid client identity when the new context lacks one.

## Synthetic transfer admission (#7284)

The synthetic transfer admission requires the verified canary client and the authenticated taint decision. It resolves an active SYNTHETIC party and checks ownership of the configured account pair before calling Transaction. The customer supplies only the run date and direction.

Sandbox GitOps projects only the party ID and two account IDs from the fixture-owned
identity entry into explicit optional references. A missing projection leaves fixture
admission unavailable. Credential provisioning and the trusted synthetic principal
configuration require separate owner review.

## Native MCP passkey verification

The app presents an opaque handoff only through an authenticated own-party session. Edge resolves the selected accounts and request binding from Delegation. It consumes a dedicated one-use WebAuthn challenge, verifies user presence and user verification, and accepts only the stored credential for the same customer and Keycloak subject. Missing age evidence fails closed until the verified 72-hour lower bound is met. Successful proof is recorded only at the bank authority. The app still requires a separate SCA approval and receives no OAuth code or passkey evidence from Edge.

With the same feature enabled, the app can list and revoke its owned MCP connections from a native
session. Edge requires the exact first-party WebAuthn client, Edge audience, canonical party and
subject claims, and an absent actor context. It forwards only the authenticated party and the
existing idempotency key to Delegation. Delegation enforces ownership against the connection
record, and Edge rejects a list response containing another party. The pending-request collection,
OAuth approval and payment approval continue to use their existing authorization rules.

An explicitly enabled sandbox can apply an expiring, administrator-issued exception to the
native passkey minimum for one active synthetic party. Edge looks up the policy for the verified
party through its authenticated Party client. The policy changes only the age comparison and
requires a recorded timestamp, the original WebAuthn assertion and the existing bound SCA.
Unavailable or invalid policy falls back to 72 hours. Party appends an audit record on issuance
or revocation and revokes when the party loses synthetic eligibility. Disable the sandbox policy
switch to restore the standard minimum immediately at the next deployment.

The separately enabled shared-sandbox policy can supply a temporary minimum for all eligible
active individual profiles. The Party authority rechecks the bound party and the policy expiry.
Edge validates the returned duration and expiry and retains its 72-hour default when no valid
policy is available. The synthetic per-party policy has precedence. The new site switches
default off independently of the original synthetic setting. Disable the Edge site switch to
revert immediately after its pods restart, then disable Party and Admin UI.

## Leak of the passkey secrets

Two secrets decide who gets a passkey session (E-11). Both are in the `customer-edge-webauthn`
Secret, so unless a leak clearly exposed only one, treat both as leaked:

- `kc-client-secret` authenticates `openbank-edge-webauthn`. After a ceremony the edge uses it to
  ask Keycloak for a token of that customer. Keycloak sees only the secret. It cannot tell whether
  a passkey was verified. The customers realm import artifact holds a second copy, in its own
  OpenBao path and in the `keycloak-customers-realm-import` Secret, which the drift job also reads.
- `enrollment-ticket-secret` signs the ticket that lets a new customer's device register its first
  passkey. The edge trusts the party named in a validly signed ticket.

**What a holder can do**

- With the client secret, from the internet: obtain a session for any customer whose Keycloak id or
  username is known. That session passes the edge's own token checks, so it reads what the customer
  reads and can start enrolment of a new passkey or SCA device for that customer.
- With the client secret, from a pod the Keycloak network policy admits (many namespaces): also call
  the Admin API as this account. It holds `manage-users`, `view-users` and `impersonation` in the
  customers realm, so it can create users and change their credentials.
- With the ticket key, from the internet: register a passkey for any party whose id is known and
  receive a session for that party.

**What limits it**

- Both work only for the customers realm. Staff accounts live in a separate realm.
- The client has no browser or password flow, and no other client holds the exchange permission.
- A payment still needs an SCA decision signed by an enrolled device. This is a weak limit while
  enrolment itself is not SCA-gated (see the sca-service threat model): a holder could enrol their own.
- Access tokens last 5 minutes. The refresh token is an offline token with a 30-day idle limit, and
  refreshing it needs the same client secret. A ticket lasts 10 minutes, but the key signs new ones.

**Detection** is weak, and no alert exists yet. Keycloak stores `TOKEN_EXCHANGE` events with the
client and source address for 30 days. An exchange by `openbank-edge-webauthn` from outside the edge
pods is misuse. The reverse proves nothing: the address can come from a forwarded header, and use of
a forged ticket is exchanged by the edge itself. Registering a passkey emits no audit event.

**Rotation**

There is no overlap period. Passkey login and enrolment fail from step 1 until step 3 finishes. A
session refresh in that window also consumes the app's single-use device session, so that customer
has to sign in again. Keep the window short. Hosted login is not affected.

1. In the customers realm regenerate the secret of `openbank-edge-webauthn`. The old one stops
   working at once.
2. Write to OpenBao `openbank/customer-edge-webauthn` with `bao kv patch`: the new value as
   `kc-client-secret`, and a new random value as `enrollment-ticket-secret`. A `put` with only one
   property would delete the other.
3. Force the sync of the `customer-edge-webauthn` ExternalSecret, then restart customer-edge
   (`kubectl argo rollouts restart customer-edge -n customer-edge`). The pods read both values from
   environment variables, so a synced Secret alone changes nothing. The old ticket key stays valid
   until the last old pod is gone.
4. Check that a passkey login succeeds and that the old client secret answers 401.
5. Write the same client secret into the customers realm import artifact (runbook 0009). Otherwise a
   rebuilt realm brings the leaked one back. The drift job does not compare secret values.

**After a leak, rotation is not enough.** It does not undo what was done with the secrets, and a
passkey registered by the holder keeps working. Review the exchange events, the
`SCA_DEVICE_ENROLLED` audit events and the realm's admin events since the suspected leak, and the
registration time of stored passkeys. For each affected customer end the Keycloak sessions, and
remove passkeys, SCA devices and credentials the customer does not recognise. Passkeys and device
sessions are stored in the edge's Redis by their own ids, with no index by customer, so finding them
means scanning the store. If the scope is unclear, removing all of both is the safe choice, but
plan recovery first: a customer onboarded natively has no hosted credential to sign in with.

## Business domestic approval recovery

Before SCA or dispatch, Edge binds a new company domestic key to the same human, company, debit
account, active grant, and frozen payload in Delegation. The claim stores a key digest and a
separate domain-separated authority correlation. The raw key stays in the client header and the
existing direct rail header. A missing or unreadable claim stops dispatch. A held command cannot
fall through to direct dispatch when current signing policy relaxes or enforcement is disabled.
The approval policy uses the canonical IBAN of the resolved destination. The initiator's SCA
still validates the original signed destination representation, including a NearbyPay mask.

Lookup verifies the current authority and sends both digests to the named approval endpoint. A
receipt exposes only the approval ID, lifecycle status and a proven rail ID. After an ambiguous
mode-bound rail response, Edge retains the one-shot claim and leaves the result unreported.
Customer reads keep the approval `APPROVED` until release evidence exists. Original-key lookup
accepts a recorded rail ID or a rail instruction that matches the approval ID as its transport key,
the verified debit account and authority, and the stored original-key digest. The rail must echo the
matched digest. A missing or unqualified result leaves the approval unchanged. Lookup does not
create or release an instruction, consume SCA, or record a release result.

Activate the new Edge writer after the Delegation migrations and routes are available, and drain
old company domestic writers before accepting bound commands. Older commands without original-key
evidence have no backfilled approval receipt. Clients keep the pending warning if both lookups
return `UNKNOWN`.

For a mode-bound domestic release, Edge uses the dedicated Delegation claim and forwards the
original key digest to the dedicated rail writer. The rail's uniqueness constraint covers
historical direct keys. The frozen body and approval-ID idempotency key are preserved. Activate
this writer after the release-capable Delegation and rail endpoints are available.

### Statutory delegation customer routes

The edge gets the signer from the customer JWT and resolves the selected company through its
acting-for guard. Delegation independently verifies the current statutory roster. The edge
creates a device approval from the operation it fetched for that exact human and company.
The response is marked no-store. Personal profiles cannot create company signing requests.

### Customer protected-account view (o.s.ř. §304c)

`GET /customer/v1/me/protected-account` and `/me/protected-account/accounts/{accountId}` are
read-only. Only the first-party app's own session is admitted (`openbank-app` or the edge's passkey
sessions, audience `openbank-edge`): a request with `X-Acting-For`, a token with `act` and any other
client get 403, and `customer_edge_rest_ext.rego` vetoes the client and `act` cases independently.
Spoofing/IDOR: the party is the token's explicit `party_id`, never `sub`; no route takes a party id.
A wrong "none" would mislead the debtor, so unknown is always 502: when the merge lookup fails
(`PartyMergeResolver.resolveVerified`, which ignores cache entries written by a failed lookup), when
a 404 lacks account-service's unknown-party code, and when the answer is contradictory.
**Residual, "none" can still be wrong:** a verified "not merged" answer may be up to 300 seconds old,
so a merge inside that window is not seen yet. party-service refuses to merge a party with a request in
progress; what that check cannot see is in the account-service threat model.
The per-account route answers the same 404 for "not protected", "another
customer's account" and a malformed id, and the edge never asks account-service about any party but
the caller's — the IT asserts the other party's upstream path receives zero requests. Information
disclosure: account-service's answer is projected to `protected`, `status`, `designatedAccountId`,
`designatedAt`, `protectedAmount`, `remaining`; staff identities, court notice, executor details
and the back-office request id are dropped at the edge, and an upstream failure becomes a
bare 502 so no upstream error body reaches the client. A protected account reveals that the
customer is in enforcement, so responses are only ever about the authenticated debtor. Customer
filing of a §304c request is out of scope: account-service intake is staff-only and human-only by
design (court notice, maker-checker), and the edge has no customer step-up write into it yet.

## Restrictions on accounts, cards and shared access

- **Disclosure.** Account, card and delegation answers pass one view before they leave the edge. A reason is
  shown only when it is listed: the customer's own action or a plain lifecycle state. Any other value,
  including one added upstream later, gets the same fixed answer. The status and what the account or card
  allows are unchanged, and an unreadable or scalar response body is replaced with {}.
- **Staff and audit.** They read the owning service, which keeps the original values.
- **Free text.** Only the two fixed texts recorded for a revocation are listed; other free text is left out.
  A grant answer does not say who recorded a revocation text.
- **Cards.** Only listed card fields pass, for the holder, the account owner and a delegate alike, so a field
  added to the card service stays inside until it is listed. The time of a block is shown only with its reason.
- **Evidence:** `CustomerRestrictionViewTest`, `CustomerCardViewTest`.

## Customer-requested review of an automated lending decline

- **Identity.** The edge admits the authenticated customer role and takes the applicant from the token.
  With `X-Acting-For`, the applicant is the named company, and only after party-service confirms an
  active mandate (fail-closed 403). A representative can therefore request a review of the company's
  decline. Lending decides whether the application belongs to the applicant.
- **Replay.** A request without an idempotency key is rejected before Lending is called. Lending scopes
  replay records to the applicant.
- **Disclosure.** Lending's answer is reduced to the documented outcomes. Its text is not forwarded, so
  a refusal written for the edge as a caller does not reach the customer. An absent application and
  another party's application share one 404. A 404 without Lending's own body, which an older Lending
  release gives for the missing route, is a 502 and not a statement about the application.
- **Audit.** The event records the human as the actor and, under a mandate, the represented company. It
  carries the application identifier and Lending's status. The reply is marked no-store.
- **Scope.** The route declares no OAuth scope, like `POST /loan-applications`. The edge enforces the
  customer role, not scopes, and the customers realm issues no lending write scope.
- **Condition for the app.** The app must not offer this review until a customer can attach a statement
  that the reviewer sees (#19273). Until then the review rests on the data the engine already had.

## Payment answers shown to the customer

- **Disclosure.** Domestic, SEPA, SEPA Instant and SWIFT answers pass one view before they leave the edge. A
  reject reason is shown only when it is listed as one the customer can act on; every other value, including
  one a rail adds later, reads `DECLINED`. Details and processing fields, among them the submission and update
  times and the revision, are left out, and a body that is not a JSON object or array is not forwarded.
- **Refused requests.** A 4xx keeps its field-level validation details. An error text that names an unlisted
  reason or a control is replaced as a whole.
- **Company approvals.** A signer sees that a payment was not carried out, not the rail's error text: in the
  approval list, its detail, the answer to the last signature, and the notification, which names no reason.
- **Staff and audit.** They read the rail and the approval record, which keep the original values.
- **Evidence:** `CustomerPaymentViewTest`; for the notification `ApprovalNotificationConsumerTest` and
  `ApprovalCopyTest` in notification-service.

## Payee verification bound into SEPA authentication (#15759, ADR-0171)

Behind `openbank.edge.payee-verification.enforce`, off by default.

- **Tampering: a client that claims a match.** No request field carries a result. The edge asks vop-service on
  every call with the IBAN and name it is about to send to the rail. `payeeConfirmation` counts only when it
  names the outcome just obtained, so "match" from a client is refused.
- **Tampering: a signature for something else.** The challenge must be an APPROVAL challenge whose
  `payloadSha256` covers operation, customer, account, payee, amount, currency, outcome, disclosed name and
  confirmation, in a length-prefixed encoding. sca-service compares it when the challenge is spent. A plain
  payment challenge, or one signed before the result changed, releases nothing. For an assistant proposal the
  proposal's own hash is one of the inputs, so one signature covers both.
- **Repudiation.** Each check emits `CUSTOMER_PAYEE_VERIFICATION` with outcome, confirmation and hash, and the
  payment's audit event repeats outcome and hash. Neither carries the payee's name or IBAN. A held company
  payment freezes the outcome in the payload, so every co-signer signs it.
- **Information disclosure.** The holder's name is returned for a close match only (ADR-0171 section 6). The
  payment routes add no oracle beyond `/vop/verify`; both spend the same per-customer rate limit.
- **Denial of service.** The check has its own 4 s budget. Any failure is `unavailable`, which the customer may
  confirm, so a vop-service outage adds a warning and never blocks payments. Residual: someone able to
  suppress vop-service can turn a "no match" into a weaker warning; watch the share of `unavailable` in
  `openbank_edge_payee_verification_total`.
- **Residual.** Domestic CZK, SWIFT and standing orders are not covered.
  Tests: `PayeeVerificationIT`, `PayeeVerificationTest`.

## Customer signature on recurring instructions (#15759)

Behind `openbank.edge.recurring-sca.enforce`, off by default. It covers standing orders and direct-debit mandates that
are created directly; one held for co-signatures already spends the initiator's challenge in its hold.

- **Elevation of privilege.** A session alone cannot create a recurring debit: the edge spends the customer's challenge
  in the same gate as a payment. The challenge belongs to the signed-in person, also under `X-Acting-For`.
- **Tampering.** Amount, currency and creditor come from the exact body sent on, and sca-service compares them with what
  the device signed. An order the edge cannot read is refused with 400 before anything is spent. An edit that replaces
  an order is a creation and needs its own signature. A mandate has no amount; its creditor identifier is signed.
- **Exemption.** An order to the same customer's own account needs no signature (RTS 2018/389 Art. 15), as transfers
  between own accounts do not. The edge looks the payee's IBAN up in account-service and compares the owner with the
  party it acts for. The request cannot claim the exemption; an error, no account or another owner means that the
  signature is needed. The audit event of the order keeps the exemption or the spent challenge. Mandates have none.
- **Replay.** sca-service spends a challenge once. A repeated request with a spent challenge creates nothing.
- **Denial of service.** sca-service being unavailable refuses creation, as it does for payments. If the creating service
  fails after the challenge was spent, the customer signs again.
- **Repudiation.** Each refusal emits `CUSTOMER_PAYMENT_REFUSED` with the operation. `openbank_edge_recurring_sca_total`
  counts outcomes without customer data, also while the switch is off.
  Tests: `RecurringPaymentScaIT`, `RecurringPaymentScaSwitchedOffIT`.

## Public app version policy

- **Exposure.** `GET /customer/v1/app/version-policy` needs no token. It answers the same configured
  values to every caller, calls no upstream and logs nothing. A request that does carry a customer token
  passes the rate limit and the closed-party check like on every route. It adds no other public path;
  `AppVersionPolicyIT` checks its neighbours.
- **Denial of service.** The gateway limits requests per client address, as for the other public routes.
  The answer is built from memory and may be cached for five minutes.
- **Lockout by configuration.** A minimum set too high keeps customers out of the app. A malformed value,
  or a minimum without the latest version or above it, stops the new pod at startup, so the rollout does not
  proceed. A well-formed but wrong minimum is not detected; it is a reviewed GitOps change, and lowering
  it works the same way.
- **Tampering.** The app opens `storeUrl`, so only an https address is accepted at startup.
- **Not a security control.** The app compares and decides. A modified app, or one that cannot reach the
  route, continues. The edge does not refuse unsupported versions, so a vulnerable old version must not
  be considered shut out by raising the minimum.

## The customer's own log and export

- **Log.** `/privacy/access-log` shows the neutral categories that audit-service returns.
- **Export.** `/privacy/gdpr-export` passes on the document party-service builds from an allowlist.

## Verification state

- **Information disclosure.** `/kyc`, `/profile`, `/profiles` and the consent update go through
  `CustomerVerificationView`: named fields only, with one overall state and a next step for the
  customer.
- **Shared cards.** A card reached only through a grant carries neither the holder's party id nor the
  account id.
- **Availability.** `/kyc` needs party-service, and kyc-service unless the party status already decides
  the answer. If a needed record cannot be read, the answer is 503 and never "not started".

## Held company payment to a payment-session payee

- **Tampering.** The payer sees and signs a masked account. The edge resolves the account
  from the session it created, freezes the full account and marks the request
  `creditorFromPaymentSession`. The client cannot set the mark. Co-signers see the full account.
- **Information disclosure.** sca-service states what a challenge signed (`linking`: amount, currency,
  creditor account, request id, payload hash), and the edge passes it on to the challenge's person on three
  routes. `POST /sca/challenges` puts the authenticated person into the challenge.
  `GET /sca/challenges/{id}` answers only the owner. For `POST /sca/challenges/{id}/decision` the control
  is in sca-service: the device must belong to the challenge's person and its signature must verify; the
  edge does not compare the caller. For a payment-session payee `linking` holds the mask that was
  signed, not the full account. This edge goes live before sca-service returns `linking`.
