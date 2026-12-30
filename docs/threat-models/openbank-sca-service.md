<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — sca-service

- **Date:** 2026-05-30
- **Status:** Lightweight STRIDE/DFD (ADR-0030 D2). **PSD2 SCA trust boundary — security-critical.**
- **Service ADR:** see `docs/adr/`; platform controls per ADR-0029/0030/0034. PSD2 RTS Art. 97/98.

## 1. Scope & purpose

Strong Customer Authentication: initiate and verify challenges (OTP, TOTP, biometric). This service
is the **authentication assurance gate** for payments and consent — defeating it defeats SCA bank-wide.

## 2. Data flow (DFD)

```
[Payment/Consent services] --> (POST /api/v1/sca/challenges) --> [sca-service] --> [(Postgres: sca challenges)]
[Customer channel] --------> (challenges/{id}/verify) ----------^                       |
                                                                                        +--> [(sca_outbox)] --> [Kafka sca events]
```

- **External entities:** payment/consent services (request challenge), customer channel (verify).
- **Trust boundaries:** customer edge (OTP delivery); service↔Postgres/Kafka.
- **Assets:** challenge secrets/OTP, verification state, attempt counters, biometric assertions.

## 3. Authn/Authz

- Challenge issuance is service-to-service (mTLS). Verify is bound to the challenge id + customer
  session. OPA enforce.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | Attacker verifies on victim's behalf | Bind challenge to transaction + party + channel session |
| **T**ampering | Replay a captured verify | One-time challenge; short TTL; nonce; state→consumed |
| **R**epudiation | Customer denies authenticating | AuditEvent with challenge id + outcome (SCA evidence retained) |
| **I**nfo disclosure | OTP leakage / enumeration | Never log OTP; constant-time compare; opaque challenge ids |
| **I**nfo disclosure | Domain metrics leak PII / enable per-customer inference via high-cardinality labels | `DomainMetrics` low-cardinality contract (ADR-0077): `openbank.sca.challenges` tagged only by `method` (closed `ScaMethod` enum) and `openbank.sca.completions` adds an `outcome` from a **closed set** (`completed`/`failed`/`expired`/`cancelled`) derived from the terminal `ScaStatus` — never a challenge id, party id, OTP, or device credential; outbox-backlog gauge tagged only by `service`. Counters increment only after the terminal state is committed (a retryable failed attempt that stays `PENDING` is not counted). `/q/metrics` is cluster-internal |
| **D**oS | Challenge flooding / OTP cost abuse | Rate limit issuance per party; backoff |
| **E**oP | **Brute-force / bypass of verify** | Strict attempt cap → lock; short TTL; fail-closed; deny-by-default |
| **E**oP | **SCA bypass via push/biometric (audit K2)** | **FIXED (ADR-0021):** push/biometric `verify` no longer auto-approves; it consults a signature-verified, dynamic-linked decision recorded out-of-band by the enrolled device. No decision ⇒ challenge stays `PENDING` (never auto-completes). |
| **S**poofing | Forge a device approval | Decision must carry a signature over the challenge's dynamic-linking payload, verified against the party's enrolled public key; device must belong to the challenge party (ownership check) |
| **T**ampering | Replay an approval for a different amount/payee or flip DENIED→APPROVED | Signed payload binds challenge id + decision + amount + currency + creditor (RTS Art. 5); a captured signature is invalid for any other payload |
| **S**poofing | A person's device key enrolled to a COMPANY party approves any challenge raised for that company, unattributed (#10281 item 1) | Enrolment reads the party's register type from party-service and refuses anything but `INDIVIDUAL`/`SOLE_TRADER` (422); a register that cannot answer fails closed (503). Pre-existing entity-bound rows: inventory + reviewed purge (`openbank-sca-service/scripts/purge_entity_bound_devices.py`, dry-run default, `--expect-count` gate) |
| **T**ampering | A co-signature on one business approval spent on another approval, or on an edited payload (#10281 item 2) | `APPROVAL` purpose: the device signs the canonical `id|decision|APPROVAL|approvalRequestId|payloadSha256[|amount|currency|creditorIban]` (amount `0.00` form, currency and IBAN upper-case and compact); initiate refuses an `APPROVAL` challenge without both (400); consume compares both, so a mismatch is 409 and does not burn the challenge |
| **R**epudiation | A decision record that names only a credential cannot answer "who approved" once the transient decision expires (#10281 item 3) | The resolved challenge row carries `decided_by_party_id` + `decided_by_credential_id` (from the enrolled device) and `on_behalf_of_party_id` (the entity as context); both are returned by consume |
| **T**ampering | An `Idempotency-Key` reused with a different initiate body is answered with the first challenge, so the caller acts on a challenge minted for another purpose or redirect (#10946) | The key is claimed atomically in Redis (`reserve`) together with a SHA-256 fingerprint of method, path and the canonical request body (libs `RequestFingerprints`: sorted keys, null == absent) BEFORE any challenge is minted. A different body under the key is 409 `IDEMPOTENCY_KEY_REUSED`, a concurrent duplicate is 409 `IDEMPOTENCY_REQUEST_IN_PROGRESS`; neither mints anything. A failed initiate releases its marker. Residual: records stored before the fingerprint existed replay without a check until their 300 s TTL lapses; there is no DB-level check, so the binding lasts only as long as the Redis record |
| **E**oP | A stolen pension-service credential (`service-account-openbank-pension`) spends a customer's payment, card or document approval, or another consumer spends a customer's pension signature (ADR-0335 D1) | OPA admits that identity to `scaChallenge.consume` only (`service-sca-scoped-consumer`, reading the structured `rules.yaml: scoped_sca_consumers` declaration); every other SCA action is denied to it. The domain then resolves a `ConsumerScope` from the authenticated principal, never from the body: pension may spend only an `APPROVAL` challenge whose **stored, device-signed** `approvalRequestId` matches `pension-<operation>:<ref>`, and every other consumer may spend anything except that namespace. A refusal is 403 and happens before the compare-and-consume, so the challenge is not burned. The party, binding and single-use checks are unchanged. Each consume is audited with the consuming principal as actor and the customer as subject, and a scope refusal is audited as `DENIED`. |

## 5. Residual risks / assumptions

- **Brute-force resistance** (attempt cap + TTL) is the dominant control — must fail closed.
- OTP delivery channel integrity is out of scope (assumed secure transport).
- **Dynamic linking is now enforced** for decoupled approval (ADR-0021): the device signs the
  exact amount+payee bound to the challenge. Full WebAuthn/FIDO2 *attestation* (CBOR/COSE
  attestation statement, device-integrity attestation) is a follow-up — the current verifier
  checks the *assertion* signature, not the attestation chain.
- Enrollment trust: a credential is bound at enrol time; enrollment must itself be SCA-gated /
  attested in production (sandbox: enrollment is open, behind the customer-edge auth of ADR-0065).
  Revocation by the customer is SCA-gated since #19204; enrollment is not.

## 6. Change log

- **2026-12-27** — **Own signed form for third-party consents (#15016).** A `CONSENT_GRANT` in the
  `psd2-` namespace is signed as `<challengeId>|<decision>|CONSENT_GRANT|<approvalRequestId>|`, the
  request-linked form that `APPROVAL` uses, for an approval and for a denial.
  - **T**ampering: the signature names the purpose and the consent, so it verifies for nothing else.
    Initiate refuses any other linking field on such a challenge, so none is stored unsigned.
  - **D**oS: an app that does not know the form can neither approve nor deny; the request stays listed
    until it expires. The app release that knows it comes before the first such request.
  - The content of the consent (accounts, scopes, validity) is not in the signature. It cannot change
    after the challenge exists. Covered by `ApprovalLinkingPayloadTest` and `McpClientConnectScaTest`.
- **2026-12-27** — **An explicit denial on the customer's device ends the challenge (#15016).** The first read
  of a signed DENIED decision makes the challenge FAILED: the first `verify` answers `401` and later ones
  `429`; consume and a device revocation answer `400` with `VALIDATION_ERROR` every time. **E**oP: no operation can be
  approved on a challenge its owner refused; the decision itself was already write-once. **R**epudiation: the
  row names the credential that refused. A wrong one-time code keeps its three attempts.

- **2026-12-27** — **Network path from psd2-service (#15016).** The ingress allow-list admits namespace `psd2` on
  the service port, because psd2-service now asks a PSU to approve a consent and spends the approval. The path
  adds no authority: the scoped-consumer rules of 2026-12-24 decide what `service-account-openbank-psd2` may do,
  and a pod in `psd2` without its token gets nothing. Residual: a compromised psd2 pod
  holding that token can raise consent challenges to PSUs; it cannot answer them.

- **2026-12-26** — **Operator approvals compare persons (#15724, ADR-0374).** V19 adds the nullable
  `maker_person_id` and `decided_by_person_id` to `sca_operator_approvals`; both come from the verified
  token. **E**oP: a checker who is the maker's person on another account is refused with 403 under the same
  row lock as the account comparison, and a table CHECK repeats it. The account comparison always applies as
  well. Residual: a side whose token has no person id is compared by account and counted as
  `decided_without_person`; correct assignment of the id is an identity-administration control.
  **I**nfo disclosure: two pseudonymous staff ids per approval, kept and deleted with the row, 1826 days after
  it expires (`openbank.sca.approval-retention-days`); they are neither logged nor returned by the API, and
  the approval event does not carry them. Rollback:
  an abort during the canary returns to the earlier image; after the full rollout, roll forward. Going back
  then is an emergency step that needs the owner's approval. In both cases keep
  `QUARKUS_FLYWAY_IGNORE_FUTURE_MIGRATIONS=true`, the nullable columns and the check.

- **2026-12-24** — **The creditor is compared like every other linking field.** An operation that
  names a creditor needs a challenge that signed the same one. Checked before the change: the app, customer-edge,
  the MCP and pension flows and the committed pacts either sign the creditor they name or name none.
  A stored challenge is read back with every linking field it was raised with, including a lone
  `reference`, and one that signed nothing is compared by the same rule. account-service and
  delegation-service already state the reference they expect. Rollback: redeploy the previous image; no
  data changes. Tests: `DynamicLinkingDataTest`, `ScaChallengeEntityTest`, `ScaApprovalLinkingIT`.
- **2026-12-24** — **A challenge states what it signed.** The challenge response has a `linking` object
  (amount, currency, creditor account, request id, payload hash) so that a service relying on a
  consumed challenge can compare it with its own instruction. *Information disclosure:* `linking`
  is in every answer that returns a challenge. Its readers are the services that policy admits
  to those actions (psd2-service only for challenges in its own namespace) and, through customer-edge, the
  person the challenge belongs to. That is three routes: initiate puts the authenticated person into the
  challenge, `GET /customer/v1/sca/challenges/{id}` answers only the owner, and for a decision
  sca-service checks that the device belongs to the challenge's person and verifies its signature
  (customer-edge does not compare the caller there). Deploy the customer-edge with the owner check first.
  `creditorIban` is the text that was signed: for a payment-session payee it is the mask, never the full
  account. The creditor name and the document, card and device fields are not
  included. No new route and no new database field; the initiate answer, now with `linking`, stays in the
  idempotency cache (Redis) for 300 s. Tests: `ScaResponseMapperTest`.
- **2026-12-24** — **psd2-service becomes a scoped SCA consumer (#15016).** New caller `service-account-openbank-psd2` (`ROLE_API`), admitted by `rules.yaml: scoped_sca_consumers` to `scaChallenge.initiate` and `scaChallenge.consume`, and exempt from four eyes on consume (a ceremony-only identity, ADR-0280).
  - **S**poofing / **E**oP: the domain confines it to `ReservedNamespace.PSD2`. At initiate the id must be well formed and match the purpose (`psd2-consent:` with `CONSENT_GRANT`, `psd2-payment:` with `APPROVAL` and an amount); at consume it may spend nothing outside the namespace. Every other caller is refused a `psd2-` challenge at both ends, so an approved consent cannot be spent as a payment.
  - **T**ampering: a consent challenge must repeat its id in `reference`, the field a `CONSENT_GRANT` signature covers.
  - **I**nfo disclosure: no `scaChallenge.read`. That action also lists the pending challenges of any party with amounts and creditors, and policy cannot tell the two routes apart. psd2-service learns the outcome from consume, which answers `SCA_CHALLENGE_PENDING` until the PSU decides.
  - **Order of rollout:** the confinement is in the sca-service and consent-service images, the grant in the policy bundles. Create the `openbank-psd2` client only after both images containing this change are live; a client that already exists stays disabled until then, or the images go live before the policy. Before returning either service to an earlier image, disable the client. A full revert removes the grant first. Steps: `docs/runbooks/0009-keycloak-realm-import-reconcile.md`.
  - `ScaChallengeResponse` now returns `approvalRequestId`, so consent-service can check which consent was signed. It is an opaque id; the signed amount and creditor are in `linking`, see the entry above.
  - The Keycloak client does not have to exist for this change; until it does the grant has no holder. Covered by `ConsumerScopeTest`, `ConsumerScopesRulesParityTest`, `McpClientConnectScaTest` and `sca_rest_ext_test.rego`.
- **2026-12-24** — **Input validation of a new challenge.** A challenge carries only linking fields its
  purpose signs: `approvalRequestId` and `payloadSha256` are accepted for `APPROVAL` and
  `MCP_CLIENT_CONNECT` (a `CONSENT_GRANT` may repeat its signed `reference` as `approvalRequestId`),
  and an `APPROVAL` carries no document or card field. Amounts are limited in length, scale and
  integer digits before any arithmetic, at initiate and at consume. An `APPROVAL` is stored in the
  form its device signs, so the text a signer reads back is the text that is verified; vectors in
  `openbank-contracts/openbank-sca-service/approval-linking-vectors.json`. No new caller, route or stored
  field. Rollback: redeploy the previous image; no data changes. Tests: `ChallengeInputInitiateTest`
  (enumerates every purpose), `ApprovalLinkingPayloadTest`, `DynamicLinkingDataTest`,
  `ScaApprovalLinkingIT`.
- **2026-11-23** — **Delegation reads the consumed MCP connect receipt (ADR-0385).**
  The Delegation read-issuer calls SCA's private mTLS listener with its workload certificate and
  service access token. It uses the receipt to verify that the consumed challenge, customer,
  purpose and context match the approved connection before issuing a read permit. A missing
  receipt, identity mismatch or unavailable SCA endpoint prevents issuance. The receipt lookup
  does not create a challenge or change its state. Compromise of an authorized workload can
  expose receipt metadata, so the endpoint must enforce the receipt-specific caller and
  network policy before this flow is enabled in an environment.

- **2026-12-18** — **Customer device revocation requires the customer's step-up (#15748, #19204).**
  Threat: a stolen customer session could revoke the customer's real device, as the first step of
  replacing it. Customers reach this service only through customer-edge's machine identity
  (`service-account-openbank-edge`), which proves nothing about the customer, and which policy already
  granted the whole `device.*` family: an edge route could have revoked a device with no second factor.
  **Controls.** (1) The service classifies the caller from verified token claims, never from the
  principal name: a verified person with an operator or admin role is staff; the verified edge must
  present an approved `DEVICE_REVOCATION` challenge (`X-SCA-Challenge-Id`); everyone else is refused
  403 in code, so the answer does not depend on `AUTHZ_ENFORCE`. The use case takes the mode explicitly
  and refuses a customer proof without a challenge. (2) The party comes from the path and is proven by
  the challenge: raised for that party, approved by that party's own enrolled credential, bound to that
  device. The device signs the id of the device being revoked, and no other purpose may carry that id.
  (3) The challenge is re-checked on its locked row and spent in the revocation transaction, so it
  works once and a failure spends and revokes nothing. (4) A device enrolled less than 72 h ago cannot
  approve, the rule `MCP_CLIENT_CONNECT` already has. (5) The generic consume endpoint refuses the
  purpose for every caller. Unknown and foreign devices answer the same 404 and leave the challenge
  unspent, and so do unknown and foreign challenges. Staff behave as before: the header is ignored.
  **Policy.** `device.revoke` is prohibited to every machine but the verified edge; an input without the
  machine marker counts as a machine, and an edge name without the verified marker gets neither the
  grant nor the exemption. The edge is exempt from the operator approval obligation for this action
  only, because the service always demands the device-signed challenge from it.
  **Assumption: only the edge's service account holds the username `service-account-openbank-edge`.**
  The edge is recognised by two claims together: `azp` is `openbank-edge` and `preferred_username` is
  that service-account name. A person logging in through the client carries their own username, so they
  do not match and get no exemption. The exemption therefore rests on three facts: only the edge's
  service-account user has that username, that user exists in the running realm, and Keycloak keeps
  usernames unique. In the realm template `preferred_username` comes from the username alone, users
  cannot edit it, and self-registration is off, so only a realm administrator could reassign the name.
  Defence in depth: the client is confidential, with standard, implicit and password login off and no
  device, CIBA or token-exchange setting, so a person cannot obtain its `azp` either.
  `CustomerEdgeClientAssumptionTest` holds the template to this. No test sees a change made in a
  running realm, including a deleted or renamed service-account user.
  **Removed: the direct customer path.** `device-self-revocation` granted a customer token. It was dead
  in deployment: this service trusts the staff realm, and `openbank-app` belongs to the customers realm.
  Its tokens also carry no `preferred_username`, so they would have classified as a machine. Customer
  tokens now get no grant and `ROLE_CUSTOMER` is not admitted to the endpoint.
  **Evidence.** The `DEVICE_REVOKED` outbox row commits with the revocation and names the challenge and
  the approving credential (null for staff); audit-service subscribes to that topic, but
  its storing of `DEVICE_REVOKED` is untested (`AuditSubscriptionSurfaceIT` covers only
  `SCA_DEVICE_DECIDED`). `actorId` is the edge,
  so those two fields are what ties the revocation to the customer.
  **Staff four-eyes is wired but inactive.** `authz.four-eyes.enforce` defaults to false and no
  sca-service manifest sets it, so today one operator can revoke a customer's device alone. The
  two-principal path is exercised only by tests that switch it on.
  **Not built yet.** No edge route and no app screen exist, so no customer can use this. When built, the
  edge must take the party from the caller's verified token and never from the request. A party taken
  from the request could still not be revoked without that party's device, but one customer could then
  push approval prompts to another.
  **Residuals.** A compromised edge can raise revocation challenges, but cannot approve one without the
  customer's device key. Enrolment still needs only a token, and the edge may enrol: the 72 h floor
  delays a thief who enrols a device but does not stop one who goes unnoticed that long. A customer
  whose only device is lost or younger than 72 h must go through support. Reachability, read from the
  GitOps manifests and not from a running cluster: no public route names this service and its
  NetworkPolicy admits only listed in-cluster callers.
  Rollback: V18 is additive and must be retained, and so must the challenge rows and their signed
  decisions. Stop raising `DEVICE_REVOCATION` challenges and let the open ones expire before an older
  binary runs: it cannot read that purpose (steps in `docs/runbooks/sca-device-revocation.md`). Tests: `ScaDeviceRevocationStepUpIT`,
  `DeviceRevocationLinkingTest`, `DeviceRevocationInitiateTest`, `DeviceRevocationStepUpTest`,
  `CustomerEdgeClientAssumptionTest`,
  `ScaOidcApprovalIT` (real Keycloak tokens from the deployed realm templates, and OPA),
  `ScaFourEyesFlowIT`, `sca_rest_ext_test.rego`.
- **2026-11-17** — **The MCP_CONNECT namespace gets its consumer: the authorization server (ADR-0385 D3, #16590).** New caller `service-account-openbank-keycloak-mcp` (openbank realm client `openbank-keycloak-mcp`, ROLE_API only), used by the Keycloak withheld-code authenticator. `rules.yaml: scoped_sca_consumers` admits it to `scaChallenge.initiate` and `scaChallenge.consume` only (OPA, measured with `opa eval` against the regenerated bundle: initiate/consume allow, read/decide/enroll deny; the same id with a suffix is denied everything) and exempts its consume from four-eyes under ADR-0280's bar (ceremony-only identity). New domain control: **a scoped consumer may initiate only its own namespace** (`requireInitiateScope`, 403 `ScaInitiateScopeViolationException`, nothing minted), so this identity cannot push a payment or approval prompt to a customer's device; general initiators are unchanged. Spoofing/EoP: a stolen credential of this client can raise connect prompts (bounded by ADR-0385 D4 caps, not yet built) and spend a connect challenge the customer approved for the exact PAR request and party it binds, once — it can spend nothing else. The canonical connect context the device signs is now specified in `McpConnectContext` and held byte for byte to one fixture shared with the Keycloak extension. Tests: `McpClientConnectScaTest` (initiate scope), `ConsumerScopesTest`, `ConsumerScopesRulesParityTest`, `McpConnectContextTest`; live: `openbank-infra/e2e/keycloak_mcp_client_admission_test.py`.

- **2026-11-17** — **New purpose `MCP_CLIENT_CONNECT` (ADR-0385 D3, #16590).** The in-app approval that connects a customer MCP client. Four controls, all in this service: (1) **reserved namespace** `ReservedNamespace.MCP_CONNECT` (ADR-0335) that owns the purpose outright, so `ConsumerScope.General` is refused for any connect challenge whatever id it was signed with, and pension cannot spend one either; **no principal holds it yet** (superseded by the entry above) — the authorization server's consumer does not exist, so every consume is refused until it is declared in `ConsumerScopes` and `rules.yaml: scoped_sca_consumers` (fail closed; the parity test forces both); (2) **dynamic linking required at initiate** (400 otherwise): `approvalRequestId` `mcp-connect:<PAR request id>` and `payloadSha256` over the canonical connect context, no payment/document/card fields; the idempotency key carries both, so two concurrent connects get two challenges; (3) the device signs `challengeId|decision|MCP_CLIENT_CONNECT|approvalRequestId|payloadSha256` — the existing APPROVAL form with the challenge's own purpose segment, byte-identical for APPROVAL — and consume re-compares both fields plus `expectedPartyId` before the existing single-use CAS; (4) **a device enrolled < 72 h cannot approve** a connect (403, nothing recorded; a denial is still accepted). **Not delivered here: the passkey-age half of ADR-0385's 72 h rule** (a passkey enrolled < 72 h cannot authorize a connect) belongs to the Keycloak authenticator slice. **Delivered 2026-11-22 (#16672):** the `openbank-mcp-withheld-code` authenticator refuses a passkey younger than 72 h (`test_young_passkey_refused`); see `openbank-mcp-service.md` T-S3. The `mcp-connect:` prefix is also refused at initiate on every other purpose (400), so no existing purpose can sign itself into the namespace. Spoofing/EoP: an approval for request A cannot release request B; a freshly enrolled device (the first thing an account takeover yields) cannot connect an assistant. Repudiation: unchanged audit of consume. consent-service refuses the purpose as PSD2 consent evidence (purpose equality, now pinned by a test). Residual: attacker-initiated consent that the victim approves (ADR-0385 D5); the app must render only the signed context. Tests: `McpClientConnectScaTest`, `ConsumerScopeTest`, `ConsumerScopesTest`, `PushMessageCoverageTest`, consent `ConsentServiceTest`.

- **2026-10-09** — **pension-service is a scoped SCA consumer** (ADR-0335 D1, #12385). New caller `service-account-openbank-pension` (ROLE_API), which holds `scaChallenge.consume` and nothing else, and is exempt from four-eyes under ADR-0280's bar. The domain confines it to device-signed `pension-` APPROVAL challenges and reserves that namespace to it. Spoofing/EoP: a stolen pension credential cannot spend a payment, card or document approval, and pension cannot initiate, read, decide or verify a challenge. The remaining exposure is a pension challenge the customer has already approved, which pension could spend on the exact operation it binds, for the right party, once. Repudiation: consumes now emit an `AuditEvent` (actor = principal, resource = party). Tests: `ConsumerScopeTest`, `ConsumerScopesTest`, `ScaServiceTest` (scope cases), `ScaResourceConsumeAuditTest`, `ScaPensionScopedConsumeIT`, `sca_rest_ext_test.rego`.

- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `sca_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. For this service the payloads at stake are `DEVICE_ENROLLED` (party id, credential id) and `SCA_DEVICE_DECIDED` with the signed payment payload (creditor IBAN). This closes the residual the durable-decision entry below records: the outbox copy no longer outlives the 1 826-day retention of `sca_device_decisions`. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

- **2026-10-06** — SCA approval GET and pending-list responses expose `makerActorKind` from
  the durable approval record (#11588). The `ROLE_OPERATOR`/`ROLE_ADMIN` and
  `scaChallenge.approval.read` checks are unchanged. This is informational maker provenance,
  not a new permission or a substitute for the maker/checker identity comparison; old records
  return `UNKNOWN` rather than inferring a human or agent from a display name. The real-HTTP
  durability test reads an `AI_AGENT` record through GET as well as PostgreSQL and the outbox.
- **2026-10-03** — **Operator approvals publish what they bind (`summary`).** `GET
  /api/v1/sca/approvals` and `/{id}` now return a `summary` rendered by `ScaApprovalSummaryRenderer`
  (through the new optional libs-runtime `ApprovalSummaryRenderer` hook) from the same arguments the
  #11675 fingerprint covers, once, when the approval is issued, and stored in the existing V15
  `summary` column — so it is the summary of what was bound, never re-derived (a later revocation
  does not rewrite it; `ScaFourEyesFlowIT` proves it on an executed approval). **STRIDE-I (what it
  reveals, and why):** to OPERATOR/ADMIN only (`scaChallenge.approval.read`), the party id (already
  the approval's `resourceId`), an 8-character credential handle and device-id handle, the
  algorithm, the enrolment date, the first 8 hex of the SHA-256 of an enrolling public key, and for
  a consume the challenge purpose (only when the challenge belongs to the stated party), amount,
  currency and the creditor masked to its last 4 alphanumerics. That is the minimum a checker needs
  to recognise the target and compare it with what the maker claims; without it the checker
  approved blind. It never carries the public key, a full IBAN or any secret: caller-supplied
  values are shape-checked (amount, ISO currency, card action, SHA-256 hex) or shortened, so a
  crafted field cannot be echoed or impersonate another `key=value`. Before this change the shared
  generic summary — the full argument dump, public key and creditor IBAN included — was stored but
  never served; for these three actions it is no longer stored either. The `summary` is not in the
  `SCA_OPERATOR_APPROVAL_CHANGED` event (payload unchanged). A renderer failure refuses the call
  (503) rather than issuing an approval with the generic dump. **Tampering:** none — the summary is
  informational, the fingerprint alone decides a match. **Residual:** the two shared M2M
  service-accounts that can read the queue (see the slice 9b entry) now also read the summary.
  **Rollback:** revert the binary; stored summaries are inert text and need no data change.
- **2026-10-03** — **Durable challenge and device lifecycle** (#10041 slice 9a). Four changes,
  one risk class: integrity and non-repudiation of the decoupled-approval ceremony.
  (1) Optimistic `version` on `sca_challenges` (V12): every lifecycle write, including the
  compare-and-consume, carries the version it read, so a stale verify cannot erase a consumption or
  overwrite a newer attempt count; expiry is now inclusive at the exact deadline. Conflicts fail
  closed (422). (2) Device decisions move from Redis (`SET` with TTL) to `sca_device_decisions`
  (V13): the first signature-verified decision, the exact signed payload, the deciding party
  (#10281 item 3) and an `SCA_DEVICE_DECIDED` outbox event commit in one transaction under a row
  lock on the challenge; a second decision is refused. Expiry limits authorisation, not evidence
  retention, and losing Redis can no longer erase an acknowledged approval. New outbound event on
  the existing `openbank.sca.events` topic, published in `openbank-contracts/openbank-sca-service/asyncapi.yaml`;
  audit-service already subscribes. (3) New inbound operation `DELETE
  /api/v1/sca/parties/{partyId}/devices/{deviceId}` (`device.revoke`, V14 `revoked_at`): revokes
  the credential and cancels its pending or completed-but-unconsumed challenges in the same
  transaction as the audit event; a revoked credential cannot decide and cannot be re-enrolled.
  `sca_rest_ext.rego` gains `device-self-revocation` (HUMAN + `ROLE_CUSTOMER` + `principal.id ==
  resource.id`); the money-path four-eyes obligation is unchanged. (4) Customer party routes
  (pending, list/enrol devices, revoke) now require a UUID party identity for `ROLE_CUSTOMER`
  callers rather than skipping the ownership check when `sub` is not a UUID. Operator approvals
  (four-eyes resolution endpoints) are NOT in this change; they follow in slice 9b. Rollback: the
  three migrations are additive and must be retained; draining unexpired challenges is required
  before any binary rollback, and a rollback after the first revocation is unsafe (older binaries
  ignore `revoked_at`) — recover forward. Runbooks: `docs/runbooks/sca-lifecycle-conflicts.md`,
  `sca-durable-decisions.md`, `sca-device-revocation.md`.
  **Retention (STRIDE-I).** The durable evidence row keeps the exact signed payload, which for a
  payment embeds amount and creditor IBAN, so moving decisions out of a TTL store would otherwise
  have made that disclosure surface unbounded in time. It is now bounded: `openbank.sca.decision-retention-days`
  (default 1826 days, the AMLD Art. 40 record-keeping period for transaction evidence) and a daily
  `DecisionEvidencePurgeScheduler` (`suspend` `@Scheduled`, batched oldest-first by
  `idx_sca_device_decisions_decided_at`, liveness `sca-decision-evidence-purge`, counter
  `openbank.sca.decision.evidence.purged`) deletes rows decided before the cutoff; the challenge
  row is untouched. Residual: the `SCA_DEVICE_DECIDED` copy of the same payload in `sca_outbox`
  is not covered by this purge — sca-service does not call the shared outbox `purgeSent` today, so
  SENT outbox rows remain unbounded until outbox retention is wired; the audit store's copy follows
  audit-service retention.
- **2026-09-26** — Challenge initiation binds its Idempotency-Key to a request fingerprint
  (#10916, #10946). The key is reserved atomically before a challenge is minted. Same key + same
  body still replays; same key + different body is now 409 `IDEMPOTENCY_KEY_REUSED` instead of a
  replay of the first challenge, and a concurrent duplicate is 409
  `IDEMPOTENCY_REQUEST_IN_PROGRESS`. No new endpoint, caller or privilege; the inbound surface
  gains one error response (409, two codes).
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

- **2026-09-19** — Business approvals and attribution (#10281 items 1 and 3, plus the SCA half of
  item 2). New outbound call sca → party-service (`GET /api/v1/parties/{id}`, `partyType` only,
  service token) gates device enrolment to natural persons; fail-closed on a register outage,
  so enrolment availability now depends on party-service. New `APPROVAL` purpose with dynamic
  linking to an approval request and its payload hash. Challenge rows record the deciding party.
  No new caller or privilege; the purge of existing entity-bound credentials is a documented,
  reviewed procedure and has not been executed.
- **2026-09-09** — Extended challenge consumption with an optional opaque `reference` for
  approval-group management dynamic linking (ADR-0284 D3). This changes the existing inbound REST
  trust boundary, but adds no endpoint or caller: delegation-service remains the authorised M2M
  consumer. When supplied, the value must exactly match the reference stored on the challenge before
  the one-shot transition to `COMPLETED`; a mismatch fails closed and leaves the challenge
  unconsumed. The reference is a SHA-256 fingerprint over operation, owner, roster, threshold and,
  for revisions, group id plus expected revision, so a completed ceremony cannot authorise altered
  authority. Compatibility is deliberate, in both directions. A challenge created WITHOUT a reference is
  legacy and binds exactly as before: a consumer that supplies one is still accepted, so today's
  app, which creates DELEGATION_GRANT challenges without the preview `scaReference`, keeps working
  while delegation-service starts sending it. A challenge created WITH a reference for an
  operation-bound purpose (DELEGATION_GRANT, DELEGATION_APPROVAL_GROUP, SAVINGS_WITHDRAW_APPROVAL)
  is strict: a differing or absent supplied reference is refused. For every other purpose the
  field is an informational payment remittance reference that payment consumers do not restate, so
  it is compared only when supplied. The binding therefore strengthens per challenge as clients
  opt in, never regresses an existing one (`ScaChallengeReferenceBindingTest`).
  Risk class = **tampering / elevation of privilege**. Verified by SCA service tests and the
  delegation→SCA Pact contract. Rollback: revert the optional field after delegation callers stop
  sending it; no schema or stored-data migration is involved.
- **2026-09-07** — Idempotency contract of the two creation POSTs verified and documented
  (ADR-0296, burn-down #8351). No code change: challenge initiation already replays on
  Idempotency-Key/X-Request-ID via the idempotency store (X-Idempotency-Replayed: true, 300 s
  window), and device enrollment already dedups on the credentialId natural key
  (`credential_id UNIQUE`, V4) — same party replays, a different party is refused. Spec-only:
  the OpenAPI now declares the replay headers and the credentialId semantics. No new endpoint,
  caller, privilege or control bypass.
- **2026-09-03** — Resolve the four-eyes stalemate via per-action service-account exemptions
  (#8360, ADR-0280). `device.enroll` and `scaChallenge.consume` are now in
  `rules.yaml: four_eyes.actions` with `four_eyes.exemptions` naming their verified M2M callers
  (`service-account-openbank-edge` for both; `service-account-openbank-services` for consume —
  the delegation grant-accept and document-signing ceremonies, #3734). What becomes gated is the
  residual HUMAN path: `operator-sca-write` (ops-console enroll-on-behalf, manual challenge
  consumption) is flagged `four_eyes_required` once `authz.four-eyes.enforce` (ADR-0155) is
  enabled — until then the flag is computed and carried, and nothing pauses. The exemption trusts
  the edge client credentials to remain customer-edge's alone; no new privilege class is created
  beyond what those identities already hold. New `four_eyes_exempt` rule and clauses in
  `rest.rego` are additive and backward-compatible (a bundle predating the `exemptions` key
  behaves exactly as before — pinned by rest_test.rego).

- **2026-08-05** — Close the role-only M2M path on the SCA ceremony; widen the shared-client
  identity rule to `scaChallenge.consume` FIRST (#3734). `operator-sca-write` was role-only over
  the whole `scaChallenge.*`/`device.*` families, so both M2M clients (HUMAN-classified,
  ROLE_OPERATOR) were admitted to every SCA write — including `scaChallenge.verify` (the OTP
  fallback, documented human-channel-only) and any future action in those families. SCA differs
  from the other #3734 rows: the edge IS a legitimate ceremony caller (initiate/read/decide/
  consume via `service-sca-edge-m2m`; `device.*` via base `edge-service-notification`) and the
  shared client legitimately consumes challenges — delegation-service's grant-accept ceremony
  and document-service's DOCUMENT_SIGNING ceremony (ADR-0169 D2) both POST
  `/api/v1/sca/challenges/{id}/consume` and rode the role-only hole until now. So the ordering
  is the #3734 "identity-scoped rule FIRST" pattern: `service-sca-shared-client-m2m` gains
  `scaChallenge.consume`, THEN `operator-sca-write` excludes every `service-account-*`
  principal. No prohibition clause: `rules.yaml`'s matrix grants no `scaChallenge.*`/`device.*`
  write to ROLE_OPERATOR, so `matrix-allows` admits nothing the exclusion doesn't close (unlike
  balance/ledger/fraud). Falsified by `sca_rest_ext_test.rego` — stripping the exclusion turns
  4 of 11 red; removing the consume widening turns the delegation/document regression test red.
  The ext moved from a generator heredoc to a standalone `sca_rest_ext.rego` so `opa test` can
  load it. Rollback: revert the ext — the ceremonies keep working via the widened identity rule.
- **2026-06-11** — Domain metrics + outbox-backlog gauge (ADR-0077 / ADR-0079). New `DomainMetrics`
  call sites: `scaChallengeIssued(method)` after a challenge is persisted in `initiate`, and
  `scaChallengeResolved(method, outcome)` once a challenge reaches a terminal `ScaStatus`
  (`COMPLETED`/`FAILED`/`EXPIRED`/`CANCELLED`) in the `verify` paths; plus a `@Startup`
  `ScaOutboxBacklogGauge` publishing the PENDING+FAILED outbox count as `openbank.outbox.backlog`
  tagged `service="sca"`. Touches the **I — information disclosure** row: the only labels are the
  closed `ScaMethod` enum + a closed outcome set + the static service name — no challenge id, party
  id, OTP, or device credential ever becomes a label. **No new endpoint, data flow, or trust
  boundary** (metrics are scraped cluster-internally on `/q/metrics`). Risk class = **confidentiality
  / observability**. Mitigated by `ScaServiceTest` (issued + resolved tag/outcome assertions,
  including no-emit on a retryable failure) and `ScaOutboxBacklogGaugeTest`. Rollback: revert the
  commit (no DB or schema change).
- **2026-06-05** — ADR-0021 decoupled device approval. Closes audit **K2** (push/biometric SCA
  bypass): `verify` consults a signature-verified, dynamic-linked decision instead of returning
  `true`. New surface: `POST /api/v1/sca/parties/{partyId}/devices` (enrol) and
  `POST /api/v1/sca/challenges/{id}/decision` (record), both `@Authorize`-gated. New table
  `sca_enrolled_devices` (durable public keys); decisions held transiently (Redis, TTL=challenge).
  Risk class = **EoP/spoofing** — primary control is signature verification + dynamic-linking +
  ownership check; fail-closed on any malformed assertion. Rollback: `DROP TABLE sca_enrolled_devices`
  (forces re-enrollment, never a silent bypass).
- **2026-05-30** — Added `sca_outbox_seq` (Hibernate fix). Additive DDL only — no new flow/surface/
  boundary, no change to challenge/verify logic. Risk class = **availability**, mitigated by
  the `hibernate-sequence-guard` gate (`.github/scripts/check-hibernate-sequence-guard.py`). Rollback: `DROP SEQUENCE`.

- **2026-08-02** — **New inbound trust edge: the `delegation` namespace.** `#3414` added
  `delegation` as an allowed ingress peer in this component's `network-policies.yaml`, so
  `delegation-service` can now reach this service's API from inside the cluster. A NetworkPolicy is
  coarse — it decides *reach*, not *permission* — so the actual authorization is unchanged and still
  rests on OIDC (`@RolesAllowed`) plus the OPA sidecar (ADR-0034); this edge widens who may attempt a
  call, not who may succeed. Risk class = **elevation of privilege** if a policy gap exists on an
  endpoint that previously had no in-cluster caller: network reach was an implicit second control for
  such endpoints and is now gone for this peer. Per ADR-0232 delegation-service holds
  `DelegationGrant` and enforcement stays with the product services, which build their own local
  projection — so a compromised or buggy delegation-service should not be able to grant access it
  never had, and that property is the mitigation this edge depends on. Rollback: drop the
  `namespaceSelector` entry for `delegation`. Recorded here because #3431's measurement showed this
  change landed with no threat-model update.

- **2026-08-06** — **Error-envelope disclosure: `ApiError.timestamp` now carries a real
  clock reading.** `#3874` — the shared `ApiError` envelope (openbank-libs-domain) defaulted
  `timestamp` to `Instant.EPOCH` and no call site passed it, so every error this service served
  carried `1970-01-01T00:00:00Z`. The field is now a required constructor argument, stamped
  `Instant.now()` at construction in this service's mappers. **Risk class = information
  disclosure**, and it is a deliberate, bounded increase: error responses now reveal the server's
  wall-clock time to any caller who can provoke an error, including an unauthenticated one on
  endpoints that answer 401/403 through this envelope. Assessed as acceptable — the value is
  second-resolution UTC already implied by the HTTP `Date` header on the same response, so it
  discloses nothing a caller could not already read, and it is what makes the envelope's own
  instruction ("contact support with traceId=…") actionable by letting support bind a trace to a
  moment. No new field, no new endpoint, no authorization or ingress change; the response SHAPE is
  unchanged (`string`/`date-time`), so no API-contract bump under ADR-0048. Not a timing oracle:
  the stamp is taken when the error object is built, not measured against request start, so it
  does not expose per-request processing duration. Rollback: revert; the field is
  serialisation-only and nothing persists it.

- **2026-09-03** — `initiate` refuses `ScaMethod.TOTP` instead of minting a challenge nobody could
  ever satisfy (#8432). `preferredMethod` on `POST /api/v1/sca/challenges` comes straight off the
  request body, and TOTP had no delivery transport at all: a challenge was generated, stored, and
  the code sent nowhere, so whatever it was meant to authorise — a payment, a consent, a card
  action — could never proceed. `ScaResource` gained one new response class, no new endpoint: a
  `ScaMethodNotDeliverableMapper` maps the new `ScaMethodNotDeliverableException` to 422, same
  status family as an already-documented "valid request, cannot proceed" answer (expired
  challenge). Risk class = **denial of authorisation**, not an authentication bypass —
  `ScaChallenge.fail` still caps attempts on any challenge that *is* minted, so an undelivered code
  was never brute-forceable within its life; the defect was availability of the authorisation
  path, not its integrity. No new trust boundary: the check runs before a challenge exists, on the
  same authenticated `initiate` call, against a caller-supplied enum the service already validated.
  Rollback: revert the commit; TOTP goes back to silently minting a dead challenge.

- **2026-09-20** — **New inbound edge: a parallel private-CA mTLS listener (8443, client auth
  REQUIRED, TLSv1.3; server cert `sca-service-internal-tls`), the same shape as account-service's and
  document-service's.** HTTP/8110 stays for existing callers (document-service, consent-service).
  Note the two certificates in this namespace are different objects: `sca-internal-tls` is this
  service's CLIENT certificate for its read of party-service; `sca-service-internal-tls` is the new
  SERVER certificate. The only caller on 8443 is account-service's `SavingsProposalService`
  (`GET /api/v1/sca/challenges/{id}`, `POST /{id}/consume`) as the shared
  `service-account-openbank-services`. Both methods are
  `@RolesAllowed("ROLE_API","ROLE_OPERATOR","ROLE_ADMIN")` + `@Authorize("scaChallenge.read" /
  "scaChallenge.consume")`, and `sca_rest_ext.rego`'s `service-sca-shared-client-m2m` rule already
  admits that principal for both — no policy change. Before this, account-service had no
  `SCA_SERVICE_URL` and dialled localhost, so the edge existed in code but never reached this
  service, and its client sent no bearer at all (both fixed together, #10383). **Risk class:**
  integrity of challenge consumption — a consume is state-changing, so the caller is now both
  mutually authenticated at the transport and identified by an M2M token at the application layer,
  where previously it was neither. Rollback: drop the listener env and account-service's env var.

- **2026-09-20** — **Correction, and the fix: the 8443 listener's client-certificate validation was
  declared but not in effect.** Earlier entries describe this listener as "client auth REQUIRED".
  That posture was expressed only as the container env `QUARKUS_HTTP_SSL_CLIENT_AUTH`, and
  `quarkus.http.ssl.client-auth` is a **build-time** property: Quarkus fixes it into the image at
  build time and ignores a differing runtime value (it says so in the boot log). The deployed
  listener therefore ran with the default, `none` — server-authenticated TLS, encrypted in transit,
  but the caller's certificate was not demanded or validated. The transport-confidentiality claims in
  the earlier entries hold; the caller-authentication half did not, and those entries should be read
  with this one. Completed here by setting `quarkus.http.ssl.client-auth: required` in this service's
  `application.yaml`, the file the image is built from, so the value is baked rather than injected;
  the gitops env is kept in the same spelling so manifest and image cannot disagree. Every declared
  caller of this listener already mounts a private-CA client certificate and names it on its
  rest-client, so no caller changes posture. **Risk class:** authentication of east-west callers —
  restored to what the design always stated. Rollback: revert the property (and expect the listener
  to return to server-only TLS).

- **2026-10-03** — **Durable four-eyes for SCA operator actions (#10041 slice 9b).** New surface:
  `GET /api/v1/sca/approvals`, `GET /api/v1/sca/approvals/{id}` and `PATCH /api/v1/sca/approvals/{id}`
  (`@RolesAllowed(ROLE_OPERATOR, ROLE_ADMIN)`, `@Authorize("scaChallenge.approval.read"/".decide")`,
  admitted by the existing `operator-sca-write` (decide; excludes `service-account-*`) and base
  `operator-read-any` (read) rules — no rego or `rules.yaml` change). SCA now wires an `ApprovalStore`
  bean, so with `authz.four-eyes.enforce=true` (default false, unset in every manifest) the gated
  actions `device.enroll`, `device.revoke` and `scaChallenge.consume` park with 202 instead of
  failing closed with 503. **Four-eyes:** the paused request runs only on a retry carrying an
  `APPROVED` approval for the same action and maker whose request fingerprint (SHA-256 of endpoint +
  arguments, #11675) equals the retry's; the claim is one-use. So an approval for one device cannot
  revoke another, and one for an enrollment cannot enrol a different credential, key or algorithm.
  **Self-approval prevention:** `PostgresApprovalStore.decide` refuses `decidedBy == makerId` before
  the status check, under a row lock, and V15 repeats it as a table CHECK
  (`decided_by <> maker_id`), so neither a REST-layer omission nor a direct writer can record one.
  **Identity of the decider:** the checker id is the authenticated `principal.name`, resolved by
  `ApprovalEndpointSupport` after the body check, never taken from the request body — the same
  representation the interceptor records as the maker, so the comparison is between like values;
  `ScaOidcApprovalIT` proves it with real Keycloak tokens rather than injected identities. Every
  transition commits in one transaction with an `SCA_OPERATOR_APPROVAL_CHANGED` outbox event naming
  its actor, so who made, who decided and who claimed survive the authorization's expiry (a failed
  audit insert rolls the transition back). **Risk class:** segregation of duties on device
  credentials and settlement-gate consumption. **Residual:** the shared M2M client still classifies
  as HUMAN with `ROLE_OPERATOR` in some realms. Measured with `opa eval` on the generated bundle
  (2026-10-03): `service-account-openbank-services` and `-edge` are DENIED
  `scaChallenge.approval.decide` but ALLOWED `scaChallenge.approval.read` via `operator-read-any`,
  so they can see the queue (action, party id, maker id — not the request summary or fingerprint; the summary since the `summary` entry above)
  but cannot decide it (least-privilege restriction deferred to slice 10). **Retention:**
  `OperatorApprovalPurgeScheduler` (`suspend` `@Scheduled`, daily `0 45 3 * * ?`, bounded batches
  and a per-run cap, liveness `sca-operator-approval-purge` and counter
  `openbank.sca.operator.approval.purged` registered only when enabled) deletes approvals whose
  authorization expired more than `openbank.sca.approval-retention-days` (default 1826, AMLD Art. 40
  — the approval is part of the authorisation evidence for the operation it gated) ago, via V15
  `idx_sca_operator_approvals_retention`. Expiry, not status, makes a row terminal: an expired
  PENDING approval can never be decided or claimed, so it ages out on the same clock. A still-live
  approval never matches, because the cutoff lies in the past. The outbox events are not touched. A legal hold is `openbank.sca.approval-purge.enabled=false`. **Rollback:** revert
  the binary with four-eyes enforcement off; keep `sca_operator_approvals` and its outbox rows.
- **2026-10-11** — **The 8443 listener no longer accepts a client certificate as a login (#12511).**
  `client-auth: required` (2026-09-20 entries above) also registers Quarkus's mTLS authentication
  mechanism, which turned any certificate the private CA had signed into an authenticated
  `SecurityIdentity`: a workload holding a fleet-CA certificate and NO bearer reached `/api/*` as a
  logged-in principal (measured: 403 from authz instead of 401). `%prod` now restricts `/api/*` to
  `auth-mechanism: bearer` (the #12506 pattern), so the certificate is transport authentication only and
  the OIDC bearer is the only identity a route or OPA sees, identically on 8443 and the plain port.
  **STRIDE-S/E:** closes a spoofing / elevation path; callers are unaffected because every 8443 caller
  already sends its own bearer. Proven by `ScaListenerAuthParityIT` (production listener shape, real
  HTTP; 1 of 4 failing without the change, 4 of 4 with it) and gated fleet-wide by `mtls-bearer-only`.
  Rollback: revert the commit (re-opens the path).


## Pension integration boundary (ADR-0334/0335, #12435)

**Pension challenge consumption.** This integration adds the `pension` namespace to `sca-service-ingress-allow-list`.
That grants namespace-wide network reachability to the selected provider pods; it does not
restrict traffic to one workload and does not grant an application action. The pension REST
client uses its own `openbank-pension` client-credentials identity for `POST /api/v1/sca/challenges/{id}/consume`.

**Threat and required controls.** Challenge consumption is an authorization boundary. Knowledge of the challenge id does not establish the party, operation or payload binding. A machine caller must not create a staff-role shortcut or bypass dynamic linking and single-use consumption.
Compromise of any admitted namespace workload is therefore a network threat, while compromise
of the pension client credential reaches whichever actions its provider authorization permits.
Keep token validation, identity-scoped authorization and the provider's domain checks enabled.

**Rollout dependency and proof limits.** The integration depends on #12419 for scoped downstream
authorization; the allow-list change alone does not prove that grant is deployed or correct.
Review the corresponding provider grant and negative caller/ownership tests before enabling
this integration. Consumer contracts pin request/response shape; they do not prove a live token
or account entitlement. No live deployment verification is claimed by this documentation update.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## MCP connect receipt access

The consumed-receipt endpoint accepts the exact Delegation service principal. The
runtime identity guard and OPA policy protect the receipt independently. It returns
a receipt only for the requested, consumed MCP connect challenge and marks it
`Cache-Control: no-store`. A storage outage returns a service error. The consumer
checks the party and context against its pending connection before granting access.
A compromised authorized Delegation workload could read receipt metadata for a known
challenge ID; the private listener and explicit network policy limit access to
the service path.

## Sandbox Connect V2 transport

Keycloak uses SCA's private 8443 listener with the existing authority workload certificate. TLS authenticates the connection. SCA still requires the scoped `openbank-keycloak-mcp` staff OAuth bearer and authorizes only MCP connect challenge initiation and consumption. The connection continues to require the customer's approval, the bound request context and the existing device-age rule. Roll back by reverting the Connect V2 flags and Keycloak endpoint settings through GitOps. Leave the existing SCA listener and policy in place for other consumers.

## MCP connect push delivery

The scoped MCP initiation sends the dedicated `MCP_CONNECT_APPROVAL` security
notification. Its optional navigation hint is derived from the validated request
binding and can contain only the canonical public request reference. The payload
does not contain the browser handoff token or the approval context. Tapping it
requires a personal app session and an authenticated request lookup. The bound
challenge and device signature still govern approval.

Deploy Notification before the SCA producer when enabling this event. Notification
validates the template and route together. Retain the consumer while rolling
back the SCA producer so any in-flight events remain readable.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.

### Statutory delegation receipts

The reserved statutory namespace requires the named Delegation caller and a completed device
decision. The receipt binds the human, the company and the frozen operation identifier and hash.
The same scoped request can recover its persisted receipt after an interrupted response. The
generic SCA inbox excludes these challenges because the statutory screen supplies the terms.
