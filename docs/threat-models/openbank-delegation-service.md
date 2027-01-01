# Threat model — openbank-delegation-service (ADR-0030, ADR-0232)

Status: draft for first deploy. Money-path-adjacent: the service mints payment rights,
so abuse cases are authorization failures, not data-loss failures.

Rows T1, T2, T4 and T8 were rewritten after review found they described mitigations the code did
not implement — the T1 and T2 claims were not merely incomplete, they were the reasoning that let
an account-takeover chain and an unlimited-SCA-replay ship as "mitigated". Where a gap remains it
is now stated in the row rather than implied away.

## Assets

- `DelegationGrant` records — who may do what on whose resources (confidential; contract
  evidence under the ADR-0118 retention schedule). Since issue #3604 a grant also carries the two
  counterparty **display names**, snapshotted at offer time from the eligibility lookup — so this
  service now holds personal names at rest, not only party ids. Nothing else about the party is
  stored: the pid client materialises `givenName`/`familyName` and drops the rest of
  `coreAttributes` (birthdate, birth number, documents, nationality) at the parser.
- Grant list and detail responses identify an assistant recipient by its registered OAuth client
  identifier. Existing party and staff read policy applies. The response omits the proof-key
  thumbprint and connection binding. The administrative view renders the client identifier as
  text and reserves party lookups and party eligibility checks for actual parties.
- Enforcement integrity of the whole platform: every product service's delegation
  projection trusts this service's event stream.
- SCA ceremony integrity (grant + acceptance).
- `ApprovalGroup` rosters and thresholds used to select future corporate operation approvers.
- `ExternalDisclosure` evidence — a short-lived, bounded release of one sealed document to an
  external recipient. It holds only recipient label, document/delegation ids, state timestamps and
  domain-separated SHA-256 hashes of the link secret and OTP; it never stores either raw secret.

## Customer MCP grant projection (ADR-0384)

Delegation publishes two aggregate counts from one database snapshot. One counts live
account grants per registered client label and the other counts distinct clients holding
such grants. The database groups every unknown client into the same bucket before returning
results. Party, grant, account, connection and key identifiers never become metric labels.
The configured label set is bounded at startup. A failed count preserves the previous
snapshot and does not advance workflow liveness. Before the first successful count the
gauges report no measured value.

## Lifecycle approval execution

Bank-side lifecycle proposals bind to the exact `lifecycleRevision` observed by the maker. An
approval is executed only while the proposal row and referenced grant are locked, the observed
revision still matches, and the status transition remains legal. The grant CAS, lifecycle outbox
event and immutable `EXECUTED` evidence commit in one transaction. A stale or pre-revision legacy
proposal remains readable evidence but is never executed. Mutation endpoints remain default-off
and require a human operator plus OPA; client applications do not receive a bank-side override.

## Trust boundaries

1. Customer edge → REST API (OIDC JWT, coarse `ROLE_API` + OPA sidecar per ADR-0034).
   Admitted at the network layer by delegation's generated ingress policy, which lists
   `customer-edge` on 8126 only because customer-edge's gitops env declares the URL
   (#4248). Before that the boundary existed in code and not in any policy, so the hop was
   dropped rather than authenticated — a closed door is not the same control as a checked one,
   and the failure looked like a timeout instead of a 403.
2. delegation-service → sca-service / pid-service (REST, fail-closed on outage).
3. delegation-service → Kafka (`openbank.delegation.events`) → product-service
   projections (ADR-0232 D3).
4. Customer edge → reservation API (`/delegations/{id}/reservations`, ADR-0249 D3) — a new inbound
   surface on boundary 1, and the first one on the synchronous path of a payment: if it is down or
   slow, a delegated payment must fail rather than proceed uncounted.
5. Admin UI → role-preset API (`/delegation-role-presets`) — operator/admin reads and admin-only
   writes over the existing OIDC boundary. Presets are configuration for future offers: grants copy
   their capabilities and never retain a mutable reference to a preset.
6. delegation-service → compacted Kafka (`openbank.delegation.spend-reservation-state`) — complete
   domestic reservation snapshots. The stream is default-off for new domestic reservations until
   a compatible binding consumer is deployed; rail-neutral callers remain unchanged.
7. delegation-service → party-service (`https://party-service.party.svc:8443`) — authoritative
   principal status/type and live representation mandates. Single-signature preview and offer
   require the current actor's explicit sole mandate with a one-signature quorum. Mutual TLS uses the platform private CA
   with per-service client identity and hostname verification; OIDC authenticates the application
   principal and the network policy admits only the declared namespace/port edge.
8. Customer edge → business-signing API (`/api/v1/entities/{entityId}/…`,
   `/api/v1/parties/{humanId}/approval-requests/pending`, ADR-0312). delegation-service holds no
   money: a held payment is a frozen request body; the rails are called only by the edge, only
   after a single-use release claim. Outbound on the same boundary: live mandate reads from
   party-service and approval-linked SCA consumes at sca-service; lifecycle events on
   `openbank.delegation.approval-events` (notification-service, audit-service).
   An amount in a request is bounded (30 digits, 30 decimal places, 18 integer digits) before
   anything is computed with it; stored policies and approvals load without that check. A policy
   change whose trusted-payee cap the database would round or refuse is rejected, not applied.
9. External recipient → customer-edge → delegation-service disclosure endpoint. The public edge
   owns anonymous ingress and its per-IP ingress rate limit; it authenticates upstream using only
   its M2M identity. OPA permits precisely `delegation.disclosure.verify` and
   `delegation.disclosure.release` for that identity, never the shared backend client. Every
   unavailable state is a uniform 404 and the only successful payload is a sealed PDF derivative.
10. delegation-service → private KYB authority listener (#10247). KYB requires a trusted client
    certificate and an OIDC bearer on 8443. The generated policy admits only the Delegation
    workload on that port and preserves existing KYB HTTP peers on 8157. Statutory collection
    remains disabled until the deployed KYB authority route and named bearer policy are verified.

10. Keycloak, customer edge and balance-service → customer MCP consent and read-permit
    APIs (ADR-0383, ADR-0385). Keycloak's verified service account alone stages and activates
    a consent or asks for a balance-read permit, using distinct issuer actions and service
    identities. The verified customer-edge service account forwards the customer party for
    selecting accounts, listing connections and revoking them. The dedicated balance reader
    can only recheck its live grant. Delegation reads the consumed SCA receipt over the configured
    HTTPS client using the delegation-service workload credential. Consent endpoints default to disabled.
11. delegation-service → private KYB authority listener (#10247). KYB requires a trusted client
    certificate and an OIDC bearer on 8443. The generated policy admits only the Delegation
    workload on that port and preserves existing KYB HTTP peers on 8157. Statutory collection
    remains disabled until the deployed KYB authority route and named bearer policy are verified.

## Threats and mitigations

| # | Threat | Mitigation |
|---|--------|-----------|
| T1 | Grantor offers a grant for a resource they do not own | **Offer-time ownership gate** (`ResourceOwnershipClient`): the grantor's ownership of ACCOUNT/SAVINGS_GOAL is confirmed against account-service and of CARD against card-issuance-service; UNVERIFIABLE (outage, or an object type with no lookup wired) refuses the offer. The previous mitigation was **wrong**: it claimed a product service's `owner OR grant` check would reject a foreign resource id, but that check is a DISJUNCTION — an active grant row is authority by itself, and the projection carries no grantor to compare. Two consenting parties could therefore mint payment rights over a third party's account with nothing but their own valid SCA. Residual: the consuming projection still does not compare the grant's grantor to the resource owner (defence in depth, tracked for the account/card projection PRs). |
| T2 | SCA ceremony replay / cross-party substitution | Challenge must be COMPLETED, purpose-bound (`DELEGATION_GRANT`/`DELEGATION_ACCEPT`) and party-bound; accept requires the *grantee's* challenge — **and the challenge is then SPENT** through sca-service's compare-and-consume gate (RTS Art. 5 single-use, atomic on `consumedAt`). Reading `status == COMPLETED` alone did not mitigate replay at all, which this row previously claimed: completion is a fact that stays true, so one ceremony authorised unlimited grants of arbitrary scope. Residual: the challenge is not dynamic-linked to the grant's *content* (resource, capabilities, ceilings) — that needs a delegation-shaped `DynamicLinkingData` in sca-service. |
| T3 | Eligibility bypass (un-KYC'd or sanctioned grantee) | Fail-closed eligibility gate at offer (D5); KycLevel.FULL for execution capabilities. Follow-up: continuous re-screening on party status change events → auto-suspend. |
| T4 | Repudiation ("I never granted that") | Both ceremonies SCA-bound with session ids persisted on the aggregate and single-use; every transition emits an outbox event; `closedBy` is now derived from the authenticated caller, not from a query parameter the caller chose. **Gap, stated honestly:** ADR-0133 tamper-evident audit-chain threading is NOT implemented — this service publishes no audit envelope at all. This row previously cited it as a mitigation. Tracked with the money-leg/onBehalfOf slice. |
| T5 | Outbox/event forgery feeding product projections | Kafka mTLS (ADR-0137 pattern); projections key on aggregate id and re-check status transitions monotonically. |
| T6 | Revocation delay (eventual consistency) | Documented seconds-level propagation (ADR-0232 Negative); fraud suspend hook consumes the same topic; grantor UX states the window honestly. |
| T7 | Idempotency replay duplicating offers | `X-Request-ID` idempotency store (Redis) on POST /delegations. |
| T8 | Excessive grant harvesting (`/grantor`, `/grantee` lists, `GET /{id}`) | Every customer-facing handler is scoped by `X-Customer-Party-Id` — the party customer-edge authenticated, the one identity in the request the caller cannot choose. The edge's service account holds ROLE_OPERATOR, so a missing header is not treated as staff reach: `CustomerContext` refuses a customer-acting token that omits it (#17843). A list for another party is 403; a grant the caller is not party to is **404, not 403**, so the endpoint is not an existence oracle. `delegation_rest_ext.rego` grants the customer actions to the edge principal only, and excludes `service-account-*` from the operator write rule (the shared `openbank-services` identity carries ROLE_OPERATOR in the realm — a role-only rule would hand every backend service the power to mint or revoke payment rights). `/check` returns a decision, never the grant. |
| T9 | Panache/native-SQL injection in claim query | Static SQL constants, bound parameters only (fleet-wide #1201 pattern). |
| T10 | Object-level grant used as execution channel | Aggregate invariant: EXECUTION capabilities rejected on object resource types; object grants are read-only disclosure. |
| T11 | Unauthorized revoke / forged revoker | `revokedBy` is derived: a customer revoke acts as the party the edge authenticated and must be the grantor; the query parameter survives only on the role-gated bank path. Previously it was a required, trusted query parameter that both authorised the act and wrote the audit field, so any authenticated caller could revoke any grant and sign it as somebody else. `suspend`/`reinstate` are additionally narrowed to ROLE_OPERATOR/ROLE_ADMIN and reject a customer-scoped call. |
| T12 | A grant outliving its `validTo` in the product projections | Hourly expiry sweep flips ACTIVE → EXPIRED and enqueues `DelegationExpired`, so projections close their rows. The sweep is a `suspend fun` (rules.yaml: scheduled_methods): as a plain `@Scheduled` method it ran with no Vert.x context, so every reactive Panache call threw HR000068 into a single ERROR line and the sweep had **never expired a grant**. A grant past `validTo` still reads as inactive to anything that computes it, so the exposure was the projections that need the event. |
| T13 | Counterparty display name used as a party-name oracle, or leaked to a non-party (issue #3604) | The name is **snapshotted onto the grant at offer time**, never resolved at read time, so no lookup surface is created and customer-edge gains **no new authority** — its party OPA grants stay `party.consent.update` + `party:resolve` (the ADR-0072 blind-index dedup gate, not an id lookup). It rides the existing `DelegationResponse`, which T8 already scopes: a customer sees only grants they are grantor or grantee of, a list for another party is 403, and a grant the caller is not party to is 404. Both parties are by construction already identified to each other by the grant itself, so the name discloses nothing the relationship does not. The two alternatives were rejected for exactly this row: granting the edge `party.read` would let it read ANY party (the usage is scoped, the *grant* is what gets reviewed), and a dedicated display-name endpoint would create a new lookup surface for a value that does not need to be live. Residual: role-gated bank staff (`ROLE_OPERATOR`/`ROLE_ADMIN`) can read grants for any party and now see the names too — unchanged in scope from the ids they already saw, but a wider PII surface; and a snapshot goes stale on a legitimate rename, which is deliberate (an authorisation record states what was true at consent) but means the label is not an identity assertion. |
| T14 | Delegated spend exceeding the grantor's ceiling (ADR-0249 D3) | **Reserve before the money moves, in one place.** `POST /delegations/{id}/reservations` counts the amount against the daily and monthly ceilings inside a transaction that opens with `SELECT id FROM delegation_grants WHERE id = ? FOR UPDATE`, so Postgres serialises concurrent reserves against one grant and count-then-insert is indivisible. Two simultaneous payments can no longer both pass a check neither passes alone — the failure mode that made counting-after-settlement not a control. The window is `AccountingClock.BANK_ZONE`, not UTC, so a delegate cannot spend a full daily ceiling at local midnight and another an hour later. Per D5 a grant with `ACCOUNT_INITIATE_PAYMENT` and no ceiling at all is refused at creation. Residual: the counter is authoritative only for rails that ask it. ATM withdrawal does not, which is why D5 refuses delegated cash — and any future rail that spends a grant without reserving reintroduces exactly the gap this row closes. |
| T15 | Reservation abuse: replay inflating the counter, or a leaked reservation released by a third party | Replay is a **database** fact, not a read-then-write: a unique index on `(grant_id, idempotency_key)` returns the original reservation, so a retried payment never takes the headroom twice. Every reservation endpoint is scoped by the verified token and the same `X-Customer-Party-Id` as T8: a customer-acting caller that omits the header is 403 before the grant is loaded, and a present party must be the grant's grantee. An unknown reservation is 404, not 403. Residual, stated rather than implied: **reserve/confirm/release emit no audit event yet** (the T4 gap, unchanged) and a leaked reservation shrinks a delegate's own headroom until it expires — a denial-of-headroom, not a spend. |
| T16 | A lower-privileged operator changes a preset to widen future grants, or an edit silently widens existing grants | The resource allows ROLE_OPERATOR/ROLE_ADMIN reads but narrows POST/PUT/DELETE to ROLE_ADMIN. The domain validates every capability against the closed resource-capability matrix and rejects empty roles. Existing grants contain their own copied capability set, so editing or deleting a preset cannot change live authority. The expanded account/card vocabulary remains deny-by-default at consumers: a product action must ask `/check` for its exact capability; a broader-looking role name is not authority by itself. Residual: preset changes are authenticated and persisted but do not yet emit a dedicated audit envelope; database audit/retention for this configuration surface must land before treating it as a regulated approval record. |
| T17 | A delayed activation/reinstatement event reopens a revoked, suspended or expired grant; concurrent writers overwrite a newer lifecycle state | `delegation_grants.lifecycle_revision` is monotonic and database-owned. A `BEFORE UPDATE` trigger serialises every writer, enforces the legal status graph, and increments exactly once. New application writes additionally compare-and-set the revision and update only lifecycle-owned columns, never merge a detached aggregate. An old rolling-deployment image remains compatible for acyclic transitions, but its revisionless `SUSPENDED → ACTIVE` is refused: that state can cycle, so accepting it would let a stale pre-cycle reinstatement undo a newer fraud suspension (ABA). A DEFERRABLE outbox trigger stamps the committed revision after all statements, so old Hibernate ordering (`outbox INSERT` before grant `UPDATE`) cannot publish the previous value. Account/card consumers must deploy first with durable per-grant cursors: only a strictly newer revised event mutates authority, revisionless opens are ignored, and revisionless closes create a legacy tombstone. Residual: a legacy tombstone cannot be safely ordered and therefore requires explicit reconciliation or reissue; availability is sacrificed rather than guessing that a later open is safe. |
| T18 | A reservation is created without recoverable state, a stale grant is used after revoke, or a delayed publish makes a rebuild reopen headroom | The grant is re-read under `PESSIMISTIC_WRITE` in the same transaction as ceiling evaluation, reservation insertion and outbox insertion. New DOMESTIC_PAYMENT admission is default-off unless the state writer is enabled; exact retries remain replayable, while a key reused for another immutable tuple is 409. The compacted stream publishes no raw idempotency key and uses bounded `reservationId:v1`/`:v2` keys, so an ambiguous delayed v1 completion cannot replace terminal v2. Consumers must fold the greatest payload revision. Rollback must first stop creators and prove zero RESERVED domestic rows plus zero unsent state rows; turning the writer off alone is unsafe. |
| T19 | A service account, maker, or replay decides a bank-side lifecycle proposal | Proposal/decision actions are human-only and exclude `service-account-*`; the domain rejects maker = checker. The proposal request key is unique in Postgres and terminal rejection is serialized by a row lock, preserving the original actor, reason and timestamps. The admin BFF exposes GET only. Residual: direct staff lifecycle endpoints are not routed through the inbox, so mutation activation remains prohibited until that authority is narrowed. |
| T20 | Approval races a newer lifecycle transition and overwrites state or emits stale evidence | This first slice is fail-closed: `approve=true` returns 409 even if the dark mutation setting is enabled, so no grant row or outbox event is touched. Execution may land only on top of lifecycle V8-V10 through their expected-revision/CAS transition and revision-stamped event, proven by a real-Postgres race test. Emergency suspend remains only the existing fraud/AML safety path. |
| T21 | Stale business mandate, a foreign account, or a guessed portfolio id widens an active profile's account scope | `customer-edge` resolves `X-Acting-For` against party-service on every request and forwards a business profile only after an ACTIVE mandate check; absent that header, the active profile is the token party. Portfolio create/list/get additionally require the authenticated active profile to equal `ownerPartyId`; the customer API does not accept an owner field at all, and a supplied one is refused before the upstream call. Before persistence, every account is checked against account-service's authoritative owner; a foreign account returns 422 and an unavailable lookup returns retryable 503 without storing the portfolio. A mismatched or absent principal is 403, including before an idempotency replay can reveal a cached response. A guessed detail id remains a 404 at the customer boundary. The aggregate requires a non-empty, bounded account set, so it cannot become a client-only "all accounts" selector. A portfolio is explicitly **not** a grant, N-of-M decision, or payment authorization; no payment rail reads it until a later enforcing producer/consumer slice exists. Residual: ownership changes after creation require revalidation when a later grant binds or uses the portfolio; co-signing is not yet built and cannot be represented as active authority. |
| T24 | A caller forges an entity profile, reuses a revoked mandate, or intercepts the authority lookup | The edge derives the human actor from the authenticated token; it is not accepted from the app. delegation-service re-checks the selected principal and the actor's currently active mandate at issuance time against party-service, before consuming SCA. Unknown, inactive, malformed and unavailable results fail closed. The new east-west call uses party-service's parallel private-CA mTLS listener on 8443: hostname verification authenticates the server, a namespace-local cert identifies delegation-service, and TLS 1.3 is pinned; OIDC and namespace/port NetworkPolicy remain independent controls. An event-only projection was rejected for this admission decision because bootstrap/replay lag and a revocation race would trade authorization freshness for availability. Residual: this establishes statutory/owner representation, not a delegated employee capability such as `delegation.manage`. |
| T22 | Product service releases an operation under a weaker policy because the grant event discarded its approval policy | `DelegationOffered`, `DelegationActivated` and `DelegationReinstated` carry `approvalPolicy` and `requiredApprovals`; the account consumer contract proves exact N-of-M projection and legacy-without-fields → SOLO. Non-SOLO offer remains fail-closed until the eligible-member snapshot and atomic decision ledger land. Rollout is consumer-first; producer-first would create a promise the enforcer cannot yet retain. |
| T23 | Product service releases an operation under a weaker policy because the grant event discarded its approval policy | `DelegationOffered`, `DelegationActivated` and `DelegationReinstated` carry `approvalPolicy` and `requiredApprovals`; the account consumer contract proves exact N-of-M projection and legacy-without-fields → SOLO. Non-SOLO offer remains fail-closed until the eligible-member snapshot and atomic decision ledger land. Rollout is consumer-first; producer-first would create a promise the enforcer cannot yet retain. |
| T26 | A periodic review silently changes access, or a company is misclassified as SME/corporate | Recertification context is a nullable, **review-only** snapshot on the grant: it never participates in capability checks or product enforcement. PERSONAL/FOP are accepted only for `INDIVIDUAL`/`SOLE_TRADER` respectively; SME/CORPORATE only for `COMPANY`; company size is explicitly selected by its verified acting user and never inferred from registry data. Existing grants remain unclassified rather than receiving a guessed cadence. The approved policy is personal 12 months, FOP 12 months, SME 6 months and corporate 3 months. A later overdue workflow may notify and create audit evidence, but must never suspend or otherwise alter the grant automatically; keep, narrow and revoke remain explicit user actions. |
| T27 | A caller records a customer review without the customer session, including through an idempotency replay | Confirmation requires the authenticated customer-edge principal and a non-null customer party matching the grantor, checked before cache lookup. The use case independently requires customer scope; OPA vetoes confirmation for other principals. Pending tasks expose only active grants at the recorded lifecycle revision, while obsolete cycle rows remain as evidence. |
| T28 | Double release of a co-signed business payment (ADR-0312) — two edge pods, a retry, or a replayed claim post the same payment to a rail twice | `release-claim` is a database compare-and-set `UPDATE approval_requests SET status = 'RELEASED' … WHERE status = 'APPROVED' AND expires_at > now` — exactly one caller gets the claim token and the frozen payload, every other and every later claim is 409 (`ALREADY_CLAIMED`). A CHECK constraint makes a RELEASED row without a claim token unrepresentable. The edge posts with `Idempotency-Key = approvalId`, so a crash between the claim and the rail call cannot produce a second rail payment either. Proven by `BusinessSigningApiIT` racing eight concurrent claims (one 200, seven 409). |
| T29 | Stale mandate — a representative removed from the register after a request was created still signs, or their earlier signature still counts at release | Eligibility is re-read LIVE from party-service at every signature (`MANDATE_NOT_ACTIVE`, checked before the signer's SCA is consumed) and again at release for every counted signer; a round that no longer reaches N is refused (`MANDATE_LAPSED`) rather than executed. No cache, no retry: an unreadable register is 503 (`MANDATES_UNAVAILABLE`), never "no mandates". |
| T30 | Initiator self-cosign / one person counted twice | The initiator's own consumed payment SCA is the first signature; every signer's party id counts once, enforced in the aggregate (`ALREADY_SIGNED`) and again by `UNIQUE (approval_request_id, party_id)`. Each SCA challenge authorises one signature ever (`UNIQUE (sca_challenge_id)`). |
| T31 | A signature bound to something other than what executes (payload swap, cross-request replay) | The payload is frozen at creation as canonical JSON (sorted keys, exact decimals); its SHA-256 is stored. delegation-service consumes each co-signer's challenge at sca-service stating `approvalRequestId + payloadSha256` (plus amount, currency, creditor for a payment), so a challenge raised for another request or payload is refused (`SCA_NOT_LINKED`). `release-claim` returns exactly the stored payload. Residual: sca-service must store and compare those two fields — until it does (sca-service slice of #10281), the consume returns a non-APPROVAL purpose and every co-signature fails closed. |
| T32 | Device key bound to the ENTITY signs for it (#10281 item 1) | A signer is always a natural person's party id from the edge's token and must hold a live mandate over the entity; the entity itself is never eligible (it holds no mandate over itself). The enrolment refusal and the purge of entity-bound credentials live in sca-service (#10281). |
| T33 | Trust or policy widened without the full round | PAYEE_ADD / PAYEE_REMOVE / POLICY_CHANGE use the STRICTEST rule of the current policy, never a trusted-payee shortcut, and take effect only in the transaction that records the last signature. A trusted payee is written by no other code path. A POLICY_CHANGE prepared against an older version is refused as `SUPERSEDED` rather than applied over a newer policy; signer-group edits move the version. Trusted payees lower the signature COUNT to one — they are not the RTS Article 13 exemption; the initiator's SCA is always required. |
| T34 | Only the edge may drive signing | `delegation_rest_ext.rego` grants the twelve `delegation.signing.*` actions to `service-account-openbank-edge` only and `prohibited` vetoes the whole family for every other principal — including the shared backend identity that base `operator-read-any` would otherwise admit, and staff operators. |
| T35 | A leaked external-link token becomes an unbounded, permanent document download | Each disclosure has a per-record SHA-256 link-secret hash, hard expiry, revocable state and a positive maximum view count. The row and its immutable view timestamps are locked and transitioned in one database transaction, so replicas cannot both consume the last allowed view. Raw secrets never persist. customer-edge maps every 4xx to the same unavailable response and is behind its per-IP ingress limit. |
| T36 | A link alone releases a confidential document | The model requires a separate OTP hash before any view may be consumed. Invalid attempts are persisted and permanently lock the disclosure at five failures; OTP verification, revocation, expiry and view-limit denial occur before document bytes are requested. The raw OTP is generated only at issuance and never persists. Residual: an out-of-band delivery adapter remains a rollout dependency, not an API fallback. |
| T37 | A concurrent view and revocation allow a post-revocation release | Issuance, OTP verification, view consumption and revocation are expressed as transitions on one disclosure aggregate. The repository takes `SELECT … FOR UPDATE` on the exact disclosure before executing a transition, records at most one append-only view timestamp and updates the count in that transaction. A request that locks after revocation sees unavailable and cannot issue bytes. The exporter is called before the final CAS so an outage cannot burn a view; only the CAS winner receives a derived sealed artifact, never document-service's internal original `/content`. |
| T38 | A customer shares a document they are not entitled to disclose, or shares a broad live API | The intended issuer path will re-read the linked grant, require `ACTIVE`, require the authenticated grantor and require `DOCUMENT` + `OBJECT_READ`; D7 is an immutable single-object emission rather than a new product-service authorization path. Residual: this command/API is not yet implemented, so no production control should claim these checks have run. |
| T39 | Disclosure evidence exposes unnecessary recipient or device data | The storage schema deliberately retains one human recipient label and the event time required for grantor transparency, but not recipient account identity, IP address, user-agent, raw link or raw OTP. View rows are append-only so a later counter update cannot erase earlier access evidence. Residual: retention, data-subject access and audit-envelope routing must be specified with the sealed-export integration before external exposure. |
| T40 | A compromised client changes an approval-group member or threshold after the owner completes SCA, or manages an organization's roster through a stale/forged profile | The edge first requests a versioned, server-canonical SHA-256 reference over operation, owner, group id/revision, trimmed name, sorted unique members and threshold. The approving device signs that reference in `DynamicLinkingData`; sca-service compares it exactly in the atomic consume gate. The edge forwards the authenticated human separately from the selected owner, and delegation-service revalidates that actor's current organization mandate before every create, revise or deactivate and consumes that actor's SCA—not the entity's. Any changed field, revoked authority or actor mismatch refuses before persistence. Group revisions are monotonic and every full roster is stored and published transactionally, so downstream operation snapshots can retain the exact authority they evaluated. Cross-tenant reads collapse to 404. Residual: groups are configuration only; non-SOLO execution remains refused until resource-policy binding, immutable per-operation snapshots and an atomic distinct-actor decision ledger land. |
| T41 | A forged, replayed, reordered or misclassified payment event confirms or releases a spend reservation it should not (ADR-0249 D3 amendment, #16000) | Only domestic-payment holds Write on `openbank.domestic.payment.events` (KafkaUser ACL); delegation-service holds Read on it and its own group, and Write only on its DLQ. Dispatch is on the outbox `ce-type` header compared to literals, never on a body field, so a body cannot promote itself into a settlement. A settlement is a compare-and-set from the state the domain names, under the grant row lock: SETTLED only from RESERVED; REJECTED/CANCELLED/finalized-absent only from RESERVED; RETURNED is the single transition allowed out of CONFIRMED (`PaymentOutcomeSettlement.decide`), so a stale or forged rejection can never re-open a ceiling already spent through. The event's `delegationId` must own the `reservationId` and the reservation must be a DOMESTIC_PAYMENT one. Replays are no-ops; contradictions are acked and counted (`conflict`), unclassifiable records counted (`unrecognised`), both alerted. The consumer is off by default and, while off, the channel does not exist. Residual: a compromised domestic-payment producer can still settle any domestic reservation with a well-formed outcome; until the edge switch an edge-confirmed reservation whose payment is REJECTED stays CONFIRMED (counted conflict); a RETURNED release of a CONFIRMED reservation writes no second state-stream snapshot, so the stream shows CONFIRMED while the row and the SpendReleased audit event show RELEASED. |
| T42 | An ambiguous domestic submission creates a duplicate approval or exposes another initiator's request | Only the verified customer-edge workload can attach or look up a receipt. The Edge contract requires a SHA-256 correlation bound to the authenticated human, entity, debit account and active authority. An immutable PostgreSQL receipt commits with the request, signature and outbox and is scoped by the original entity and initiator. Concurrent exact replay reuses the frozen request. Changed payloads fail with 409. The lookup returns only approval ID, lifecycle and the recorded rail reference, uses no-store and leaves a missing receipt or unconfirmed release unknown. |
| T43 | A domestic retry changes signing mode or debit authority and dispatches again | Before SCA or dispatch, the mode-aware Edge claims the original-key digest against an immutable PostgreSQL binding. Delegation compares actor, entity, debit account, grant-bound correlation and frozen payload fingerprint. The same key cannot switch modes. With approval enforcement enabled, current policy can refuse a direct retry or a held retry without a committed approval. Disabling approval enforcement preserves existing HELD bindings. Only a committed receipt supplies a payment outcome. |

## Outbound authentication (added 2026-08-06)

Every REST client this service owns — sca-service, pid-service, party-service, account-service,
card-issuance, document-service —
carries the shared `openbank-services` client-credentials token via
`OidcClientRequestReactiveFilter`. Before the outbound-authentication fix, the original four called
out with **no Authorization header**
and every one 401'd, so the service could not complete a single ceremony: offers refused with the
ownership gate's `UNVERIFIABLE`, accepts never reached the SCA read.

Two things worth carrying from how that was found and what it means:

- **A fail-closed verdict names the CHECK, not the CAUSE.** The offer reported "ownership of
  ACCOUNT/… could not be established", which is literally true and completely misleading: the
  account belonged to the grantor and the real error was `Unauthorized, status code 401` in the pod
  log. Any `UNVERIFIABLE` here should be read as "the check could not run", and the first question
  is whether the call was even authenticated.
- **`quarkus.oidc` and `quarkus.oidc-client` are different things with confusingly similar names.**
  The first validates bearers this service RECEIVES and mints nothing; only the second produces an
  outbound token. Having the first configured is what made the omission invisible.

Residual: the token is the SHARED `openbank-services` identity, which carries ROLE_OPERATOR
fleet-wide. delegation-service's outbound calls are therefore indistinguishable at the callee from
any other backend service's — the same pre-existing fleet design point recorded in the account OPA
bundle, not introduced here. It is why the callee-side rules gate on action, not merely on role.

No test could see this: every test mocks the client interface, so nothing exercises the wire. The
gap closes only with a consumer pact or a run against a deployed stack.

### Document ownership read (added 2026-11-12, ADR-0375 D5)

A sixth outbound edge: `DocumentOwnershipRestClient` calls document-service
`GET /api/v1/documents/{id}/owner` before an OBJECT_READ grant over a document is minted. It is the
narrowest of the six and deliberately does NOT ride the shared identity above.

- **Principal.** The NAMED `m2m` oidc-client (`openbank-delegation`, ROLE_API only), so the callee
  sees `service-account-openbank-delegation` rather than the fleet-wide subject. document-service's
  OPA extension pins `document.verifyOwnership` to that exact subject and **vetoes every other
  caller explicitly** — the veto is load-bearing, because base `rest.rego` grants the customer edge
  the whole `document.` family. Measured with `opa eval` against the generated bundle, not read off
  the rego: the allow fires for that subject with reason `service-delegation-document-ownership`,
  while the shared subject, the edge and `document.read` all resolve false.
- **Why not `document.read`.** That action returns the whole metadata record and is granted to other
  subjects. The authority needed to MINT a delegation must not also be able to read the document the
  delegation is over, so the new action answers only who owns it.
- **Information disclosure.** The response is `{id, partyId}`. A 404 covers both an unknown document
  and one with no owner recorded, so the boundary does not leak document existence to a caller that
  guesses ids.
- **What this closes.** Before it, this client answered `UNVERIFIABLE` for every object resource
  type and the offer path refuses on that, so NO object grant could be minted at all — while
  customer-edge's reader for a document grant was already built. Both sides' tests were green
  because each mocked the other. T1 (a grant naming a stranger's resource) is now actually enforced
  for DOCUMENT instead of being enforced by universal refusal.
- **Residual, unchanged in kind.** As with the five clients above, no test exercises the wire: the
  tests mock the client interface. The `opa eval` probe covers the authorization half — the half
  that was wrong — not the transport half. A missing filter would surface as `UNVERIFIABLE`, i.e.
  as the fail-closed verdict naming the check rather than the cause, exactly as recorded above.
- **PAYMENT and STATEMENT still answer `UNVERIFIABLE`, and by measurement rather than omission.**
  statement-service is addressed by `accountId` and holds no statement object with an id of its own;
  a payment id resolves in no single service, since six rails own payments and nothing maps an id to
  its rail. Neither has an owner to ask, so both remain refused at the writer until those pairs
  leave `CAPABILITY_MATRIX`.

### Statutory KYB authority client

The statutory KYB client sends its named Delegation workload token over the private mTLS listener.
The TLS client verifies the server hostname against the configured private CA and presents the
existing Delegation certificate. Connection and read each have a two-second timeout. The
consumer and provider replay expect 204 only for the current revision, 404 for a stale revision,
and 403 for the shared workload on the same resource. The JOINT signing flow requires successful
authority evidence before proceeding.

### Separate company identity from representation authority (#20757)

Factoring now joins Delegation in the KYB ingress allow-list on TCP 8443. Sharing a listener
does not make the two callers interchangeable. A valid company registration identifies the
entity, but cannot prove who may sign for it. Delegation must still inspect the specific
statutory evidence revision with its own client. KYB reserves `kyb.factoring-identity.read`
for the verified factoring workload. Neither the Delegation credential nor a staff role
authorises that read. When rotating the bundle, verify both directions of this separation.
If the representation check fails, keep signing blocked. Never use a registration match
as a substitute for the authority check.

## Out of scope (tracked as follow-ups)

- D7b sealed-document exporter: redaction/watermark rendering, institutional PAdES seal, OTP
  delivery/attempt throttling, recipient-facing rate limit and audit-envelope routing. The
  disclosure persistence boundary is implemented, but **no external ingress is enabled** until
  this export path and its controls ship together.
- Exposure-shaped object disclosure (D7b): **fail closed.** New non-null `exposure` is refused
  with `EXPOSURE_UNSUPPORTED`, before SCA or persistence. Historical rows remain readable for
  audit but are excluded from the authorization decision and shared-document list. This stays the
  rule until delivery creates a transformed artifact and atomically enforces redaction, watermark,
  download policy and view counting; proxying original object bytes would not implement any of them.
- EUDI verifiable-credential delivery channel (follow-up ADR on ADR-0094).
- `AccountAuthorization` migration dual-run window (two grant sources for accounts).
- ~~**Cumulative daily/monthly ceilings are REFUSED at the API, not silently accepted.**~~
  **Superseded 2026-08-08 by ADR-0249 D3** — see T14/T15 above and the change-log entry. The
  reasoning below is kept because it is the argument that decided the shape of the fix: a counter
  needs a point where spend is observed, so the fix had to create one (reserve-then-confirm) rather
  than add a counter to a service that never sees the money. The stated residual still stands:
  rows created before #3613 keep ceilings that went uncounted, and finding those grantors is work
  that has not been done.

  The
  aggregate still carries the fields and `DelegationOffered` still publishes them, but no
  projection counts spend against them, so they were never a control. A request supplying
  `dailyLimit` or `monthlyLimit` is now rejected `400 CUMULATIVE_LIMIT_UNSUPPORTED` at
  delegation-service and at customer-edge, so a grantor cannot be shown "max 5 000 Kč/den" and
  believe they capped their delegate. Only `perTransactionLimit` binds.

  The refusal is placed AHEAD of the SCA gate: a doomed request must not spend the customer's
  single-use challenge. Rows created before this change keep their unenforced ceilings and still
  serialize — each is a grant a customer accepted under a false belief, and finding those grantors
  is work that has not been done.

  Enforcing them was rejected on evidence, not effort: a counter needs a point where spend is
  observed, and there is none. `isAuthorizedForAmount` has no production caller, no money-moving
  service reads a delegation grant, and `DelegationOffered` does not carry the figure to a
  projection that could count against it. A counter shipped today would sit at zero and read as
  implemented — the same false promise, harder to notice.
- **No notification on any lifecycle transition** (ADR-0232 D4 requires both parties be told).
- **No sanctions/PEP screening at grant time** (ADR-0232 D5); the eligibility gate checks party
  status and KYC level only.
- **LEGAL_ENTITY grantors are bound to a human actor** (ADR-0232 D5 / ADR-0284): customer-edge
  derives `X-Customer-Actor-Party-Id` from the authenticated token while keeping the selected
  entity in `X-Customer-Party-Id`; delegation-service resolves the principal type in party-service
  and requires a current mandate in which that human has explicit sole authority and a quorum of
  one. The same human owns the consumed grant SCA challenge. Missing identity, an expired or
  revoked mandate, an inactive principal, malformed evidence or unavailable evidence refuses preview
  and offer before SCA is spent. A verified retail principal signs directly. Approval-group
  management applies its own current-mandate checks.
- **Company offer acceptance retains issuer evidence** (#10247). An offer stores the issuing
  human and their exact mandate ID. Acceptance revalidates that mandate with Party before spending
  the grantee's SCA. A company grantee must also present the customer-edge-authenticated human
  with a current sole mandate. For an older offer without recorded issuer evidence, only a verified
  individual grantor can be established. The new nullable columns retain historical records.

## Change log

New entries are one file each in the openbank-delegation-service.d directory beside this document, named
YYYY-MM-DD-slug.md and starting with a bold date. The block below is assembled from them by the
change-log fragment generator (run the repo's regen-derived entrypoint), so never edit between the
markers. Entries recorded before this section adopted fragments follow the block.

<!-- changelog-fragments:begin (generated from openbank-delegation-service.d/ — do not edit between markers) -->

- **2026-12-28 · Joint authority for a retained receivables assignment (Refs #19283).**
  - **Trust boundary.** Only a bank decision may specify the product right, business,
    ceremony, revision, effective statutory rule, ordered representatives and original document.
    The live Party and KYB decision must still match. A client cannot supply the roster or a grant.
    This candidate introduces no enabled consumer, public operation, seeded permissions or writer.
  - **Substitution.** Each ordered reservation identifies its own signer, challenge and action
    on a single agreement. The bank issuer must derive the action from the retained request,
    offer, immutable PDF, signer, ordinal, challenge and command. Compare the independent bank
    reservation before issuing and consuming the challenge. A later signer gets a fresh binding.
    Re-read the product decision across the directory call and reject any concurrent change.
  - **Evidence and replay.** The document-service consumer must authenticate the issuer, verify
    the signature and match the original and signed bytes before importing a receipt. A reference,
    hash or successful SCA event alone supplies no signing authority. Only the matching new receipt
    advances the cursor. A concurrent revocation and an append serialize on the same row. The next
    permission requires an approved prefix and a new reservation. The final signature closes this
    projection. Separate review submission, checker approval and posting are still required.
  - **Expiry during contention.** A timely signature can reach a blocked writer before the
    deadline and still wait past it. Recheck the deadline with the database clock after acquiring
    the mandate lock on both reservation and receipt. Rejecting a late write rolls back its evidence
    and cursor update together. This protects admission, not external signing or commit time.
  - **Least privilege and audit.** Keep migration ownership separate from the bank product issuer,
    reservation writer, verified receipt consumer and read-only service. Restrict revocation to its
    own column. Deny direct progress changes, deletion and truncation. Retain the issuer decision,
    signed document and receipt under the bank evidence policy. Do not log the roster, bindings,
    challenges, document references or party identifiers. Before enabling any consumer, verify
    these permissions under actual runtime roles, revocation at finalization and service identity
    with authorization enforced. A rollback must keep existing evidence available for reconciliation.

- **2026-12-26: an unknown party or SCA challenge is an answer, not a failure (#19337).** A 404 from
  pid-service now makes the party ineligible; every other failure still throws. A 404 from sca-service
  is no longer retried and no longer counts as a failure in the circuit breaker.
  - *Denial of service:* reduced. Four lookups of made-up challenge ids could open the breaker and
    refuse every customer's ceremony for five seconds.
  - *Elevation:* none. An unknown party is inactive with KYC `NONE`, which every caller that
    decides on it refuses.
  - *Availability:* a `null` in `capabilities` or `listedPayeeIbans` is refused with 400 while the body
    is read, before any downstream call.

- **2026-12-24: an initiator may have signed an APPROVAL challenge (#15759).** A held company payment takes
  the initiator's consumed payment authentication as its first signature. With payee verification enabled in
  customer-edge that authentication is an APPROVAL challenge over the verified instruction, so
  `RestApprovalScaVerifier` accepts purpose APPROVAL besides PAYMENT_INITIATION.
  - *Tampering:* the other conditions are unchanged. The challenge must exist, be consumed and belong to the
    initiator. customer-edge compares what was signed with the payment when it spends the challenge.
  - *Elevation:* who may create an approval request is still decided by the
    `delegation.signing.approval.create` policy. The other signers' own challenges are consumed as before.

- **2026-12-24: the initiator's signature is compared with the held instruction (#15759).**
  delegation-service reads what the consumed challenge signed and compares amount, currency and
  creditor with the instruction it holds. An APPROVAL counts only for a verified payee on a SEPA
  rail. The rail request must state the same debit account, amount, currency and creditor as the
  held instruction, and a rail belongs to exactly one kind.
  - *Tampering:* a missing or unknown form is refused, amounts are bounded before arithmetic. A
    masked account is accepted only for a domestic payment from the verified customer-edge workload
    that states it resolved the account from its own payment session.
  - *Availability:* customer-edge (with `creditorFromPaymentSession`) and sca-service (with `linking`)
    are live before this delegation-service. Without `linking` a new request gets a 503 and nothing is
    held. The challenge is spent by then, so the customer authenticates again. Without the mark from
    customer-edge a held payment to a payment-session payee is refused. The check runs only when a request is created: one
    that is already held is signed, released and expires as before.

- **2026-12-23: reservation writes refuse a customer-edge call that omits the party header (#17843).**
  `SpendReservationResource` previously passed a nullable header into reserve, confirm, and release.
  A null caller skipped the grantee check, so an edge token without `X-Customer-Party-Id` could
  reserve another party's grant. The routes now resolve `CustomerContext` from the verified token.
  - *Elevation:* closed. A customer-acting caller with no header is 403; staff without the header
    stay unscoped.
  - *Spoofing:* unchanged. A present UUID is still trusted as that party, the #17843 contract.

- **2026-12-18: a downstream 404 is a refusal, not an outage (#19315).** The authority and ownership
  lookups caught `NotFoundException`, which the REST client never throws, so an unknown principal or
  resource became `UNVERIFIABLE`. They now test the status: 404 maps to `DENIED` / `NOT_OWNED`; every
  other status, a timeout and a connection failure stay `UNVERIFIABLE`.
  - *Elevation:* none. Both verdicts refuse; no path to `OWNED` or to an authority is added.
  - *Information disclosure:* reduced. For authority checks and portfolios an unknown id answered 503
    while an existing foreign one was refused, so the two could be told apart; both now refuse.
  - *Availability:* `null` inside `rules`, `memberPartyIds` or `accountIds` is a 400, previously a 500.

- **2026-12-18: receipt v2 signing ON in sandbox (ADR-0403 D3 step 2, #18533).** The sandbox
  manifest moves the receipt signer from `none` to `kms` and the format to `v2`: ES256 under a FRESH
  key that never signed v1 (no v1 receipt was ever signed in sandbox; the signer was `none`), the
  ML-DSA-87 half under its own `ML_DSA_87` key, and `v1-kms-key-id` naming the v1 key so boot refuses
  a v2 signer that resolves to it. All three are aliases, resolved and compared as ARNs at boot.
  - *Availability:* a misconfigured key fails the rollout at boot (key spec, usage, distinctness),
    never an approval; a KMS outage leaves rows `PENDING`, alerted as before.
  - *Rollback:* `DELEGATION_RECEIPT_SIGNER=none` (new rows wait `PENDING`); stored v2 receipts keep
    both halves. Never sign v1 under the v2 ES256 key.

- **2026-12-11: receipt v2 signer, ES256 + ML-DSA-87 (ADR-0403 D3 step 2).** The signer can emit
  receipt v2 behind `openbank.delegation.receipt.format` (default `v1`, so nothing changes until an
  operator flips it). The ML-DSA-87 half comes from a dedicated managed `ML_DSA_87` key, signed
  `ML_DSA_SHAKE_256` with message type `RAW` over the whole v2 signing input (at most 4096 bytes,
  refused above that before any key is called). V67 adds the nullable `ml_dsa_signature` column;
  the V62 immutability trigger already freezes it once a row is `SIGNED`.
  - *Spoofing (wrong or swapped key):* both halves are verified with the v2 verifier, against the
    public keys the signers report, before the row is stored; a half that does not verify leaves
    the row `PENDING` as `signature_mismatch`. The ML-DSA kid is derived from its own public key
    with a distinct prefix, so it cannot equal the ES256 kid, and boot refuses an ML-DSA key id
    equal to the ES256 key id or a key that is not an enabled `ML_DSA_87` sign/verify key.
  - *Tampering by downgrade:* v2 must be signed under a FRESH ES256 key published with
    `receiptVersion: 2`, so the step-1 key-based cutover applies. Pointing `kms-key-id` at the
    fresh key and publishing `v2CutoverAt` is an operator step. With `v1-kms-key-id` set, boot
    refuses v2 when the ES256 signing key resolves (by KMS ARN) to the v1 key; unset, boot logs a
    warning. Key distinctness (ES256 vs ML-DSA) is likewise checked on resolved ARNs, so an alias
    and an ARN naming one key cannot pass as two. An ML-DSA answer of the wrong length is refused
    as `signature_malformed` before verification.
  - *Elevation through IAM:* the workload role may sign with the ML-DSA key only under
    `kms:SigningAlgorithm = ML_DSA_SHAKE_256` and `kms:MessageType = RAW`, so `EXTERNAL_MU` is
    refused by policy as well as by code; it is not granted `kms:Verify` on that key, and boot
    requires the key to list `ML_DSA_SHAKE_256`.
  - *Repudiation / availability:* an unconfigured v2 under `signer=none` leaves receipts `PENDING`
    as `signer_unconfigured`, alerted as before; approvals are never blocked. Rollback is flipping
    back to `v1`; stored v2 receipts keep their ML-DSA half.

- **2026-12-10: receipt v2 verify path, ES256 + ML-DSA-87 (ADR-0403 D2 to D4, step 1).** Every
  verifier now accepts receipt format v2: the v1 body with `v: 2`, `alg: ES256`, a fresh `kid`,
  `mlDsaAlg: ML-DSA-87` and `mlDsaKid`, plus an `mlDsaSignature` over the same domain-separated
  JCS bytes as the ES256 `signature` (domain `openbank.mcp.proposal.receipt.v2`, at most 4096
  bytes, RAW ML-DSA only). The signer still emits v1. The shared v1 JCS helper now also refuses lone
  surrogates, nesting beyond 64 levels and output above its caller-supplied bound (65,536 chars by
  default); this is intentional compatibility hardening for direct callers and unusually large or
  malformed statements, while the committed v1 signing vector remains byte-identical.
  - *Spoofing (quantum forgery of ES256):* a v2 receipt needs both halves. The offline verifier
    checks ML-DSA-87 through an ML-DSA-capable `cryptography` backend; without one it reports
    `PARTIALLY VERIFIED (classical only)` with exit 3, never VERIFIED. A v2 receipt missing any
    ML-DSA field is REJECTED, not partial.
  - *Tampering by downgrade (mitigated):* an attacker who can forge ES256 could strip
    `mlDsaSignature`, relabel the body v1 and re-sign it. Cutover is by key: v2 is signed under a
    fresh ES256 key marked `receiptVersion: 2`, and the key set's `v2CutoverAt` is published,
    required when any v2 key exists. A v1 receipt verifies only under an unmarked ES256 key whose
    `notAfter` is at or before `v2CutoverAt`, with `approvedAt` before it; a set with a v2 key and
    no cutover rejects every v1 receipt (fail closed). Same rule in the Python verifier and the
    Kotlin helper; tests run the downgrade, expect REJECTED, and fail when the guard is removed.
    Reusing the same EC public key under distinct kids is refused, so renaming a v2 key to a legacy
    kid cannot bypass that guard. Kotlin verification returns false on malformed JCS rather than
    throwing through the Boolean decision boundary.
  - *Expired or not-yet-valid keys:* both v1 and v2 require each selected key to carry a non-empty,
    ordered `notBefore`/`notAfter` window containing the signed `approvedAt` (`notBefore` inclusive,
    `notAfter` exclusive). A v2 receipt must lie in both the ES256 and ML-DSA windows; missing or
    malformed time metadata fails closed.
  - *Algorithm confusion:* `alg` and `mlDsaAlg` are pinned, `mlDsaKid` must differ from `kid`,
    each key entry must match the role it is resolved for (an EC entry never serves the ML-DSA
    check and vice versa), ML-DSA entries require `use: sig`, and signature and key lengths are
    fixed. ES256 keys must match every P-256 domain parameter, not merely advertise an EC key or
    a 256-bit field.
  - *Unicode differential and resource exhaustion:* malformed UTF-16 lone surrogates are rejected
    in JCS member names and values, before UTF-8 replacement characters can make two inputs share
    signed bytes. Canonicalization has a nesting limit and a caller-supplied output bound checked
    before each append; v2 bounds it to the remaining signing-input budget instead of allocating
    first and checking afterward.
  - *Supply chain:* the offline gate installs a hash-pinned `cryptography` into a private venv;
    the verifier itself stays standard-library-only for ES256.

- **2026-12-04: hash-linked proposal audit, review follow-up (#18009).** Each audit record's
  `occurredAt` is now the time of its own transition. Only an approval or rejection carries the
  decision time; an execution outcome no longer inherits the approval time. An ingest-lag alert
  compares the producer's chain head with what audit-service stored.
  - *Information disclosure, accepted:* `payloadSha256` is an unkeyed SHA-256 of the canonical
    instruction, so anyone who can guess the instruction (payee, amount, reference) can confirm a
    guess against it. Its readers are delegation-service, audit-service and the staff authorised
    to read the audit trail, who already have higher access to the proposal itself. The same hash
    is in the customer's own signed receipt by design (ADR-0401 D1), so the audit record adds no
    new exposure.
  - *Personal data in an append-only record, accepted:* for a customer's own approval or
    rejection, `actorId` is the deciding party's id (actorType `HUMAN`). It lands in a hash-linked
    chain that cannot be edited without breaking verification, and in audit-service's append-only
    store. As in audit-service's `06-compliance`, the 10-year AML and EBA ICT retention is a legal
    obligation that overrides erasure under Art. 17, so the party id is not erased from these
    records. It is the only personal identifier in the record: the instruction is bound by hash,
    and the MCP client is a client id, not a person.
  - *Lock order:* a create that expires stale rows and a grant revoke that rejects them used to
    lock the same rows in opposite orders around the chain-head lock, which could deadlock (40P01)
    and make the revoke the victim. Both now lock proposal rows in id order before the chain head,
    which is always the last lock. A structural test and a concurrent IT cover this.
    A connection revoke spanning several grants rejects all of their pending rows in ONE
    set-based statement, so every row is locked before the first head write; a structural test
    forbids calling a transaction-joining, head-writing repository method from inside a loop.
  - *Residual (accepted):* `ORDER BY id FOR UPDATE` under READ COMMITTED re-checks a row that
    changed while waited on and can skip it, so the locked set may be smaller than the set first
    selected. The order of the locks actually taken is still ascending, so no cycle forms; the
    skipped row was decided by the other transaction. Low risk, no change.

- **2026-12-03 — ADR-0400 D4–D6: default mandate at connect, per-account scope shortening.**
  `openbank.delegation.mcp-mandate.required` is now `true` in production. *Elevation (a new
  connection proposes without any customer limit):* activation creates a conservative default
  mandate (5 000 CZK per payment, 20 000 CZK per 7 days, KNOWN payees only, expiry = grant end) for
  every propose-capable grant in the same transaction as the grants, under the connect SCA, and
  publishes one `CONNECT_DEFAULT` event per mandate. A replayed activation inserts nothing.
  Grants created before the switch carry no mandate and are refused (`MANDATE_REQUIRED`). The
  default values are policy constants, not part of the signed connect context: changing them is a
  reviewed config change. **Known limitation:** the customer's connect SCA does not dynamically link
  the default mandate's values (they are not in the connect context hash), so the SCA proves consent
  to the connection, not to these exact limits; binding them needs an app change; residual risk accepted by owner 2026-12-03. *Tampering:* shortening a grant's `valid_to` is edge-only, may only move
  earlier and stay in the future; the V54 trigger clamps the mandate and both changes publish
  events in the same transaction.

- **2026-12-02** — **Expiry sweep: an MCP grant no longer stops party grants from expiring**
  - *Defect (authorization):* the hourly sweep built `DelegationExpired` for an expiring
    `MCP_CLIENT` grant. That event's dormancy guard throws for a non-PARTY grantee, and the exception
    aborted the batch. Every PARTY grant processed after it stayed `ACTIVE` past `validTo`, so product
    projections kept enforcing delegated access that had ended. The only signal was one ERROR line
    per hour.
  - *Fix:* MCP grants expire with no event on the shared topic. Every grant is expired in isolation,
    with a failure counter, and a run with any failed grant records no liveness success.
  - *Detection:* the gauge `openbank_delegation_expiration_overdue_active_party` counts PARTY grants
    still ACTIVE more than an hour past `validTo`. Owners can run the same count read-only in the
    database to check whether live data was affected.

- **2026-12-02: hash-linked audit of payment-proposal state changes (ADR-0323, ADR-0401 D5).**
  delegation-service now writes a producer-side hash-linked audit record for every proposal
  state change, including the bulk rejection when a grant is revoked, in the same transaction
  as the change (Flyway V60). It goes through one repository choke point, guarded by a
  structural test. The record carries the real actor, and a system rejection has its own
  operation name. Each link is a row of the existing lifecycle outbox, so there is no second
  dispatcher and no outbox cutover. Links go to `openbank.delegation.audit-chain` under a new Write
  ACL, sent byte-identical so the hash still verifies. If the audit row is not written, the whole transaction fails.
  - *Repudiation:* a committed decision always has a chain position. Deleting, reordering or
    editing a record breaks `AuditChain.verify`, and that position is what an ADR-0401 receipt
    will sign.
  - *Information disclosure:* the record carries the instruction hash, never the payee, IBAN,
    amount or reference, and a test asserts their absence.
  - *Denial of service:* the per-producer head lock serialises decision commits. Decisions are
    human-paced, and the lock is taken last in the transaction.

- **2026-12-02 — MCP connection activity, client name and last use (#16650).** New internal ingest
  `POST /api/v1/delegations/mcp-client/activity` (action `delegation.mcp-client.activity.record`)
  and edge read `GET …/mcp-connect/customer/connections/{id}/activity` (action
  `delegation.mcp-connect.customer.read`). **Spoofing:** ingest is admitted only for mcp-service's
  own service-account, keyed on the principal ID in `delegation_rest_ext.rego` (never a principal
  type) and re-checked in code by verified client id; the customer-party header is refused. A record
  lands only on a connection of the (party, client) it names, resolved in SQL, so a compromised
  caller cannot write into another customer's history by guessing a connection id. **Information
  disclosure:** the read answers 404 for an unknown and a foreign connection alike (no existence
  oracle); entries hold tool name, capability, outcome enum and time only — no arguments, results,
  account ids, IPs or key thumbprints. **Tampering:** `occurred_at` is clamped to the database clock
  and records older than one hour are dropped, so injected timestamps cannot reorder the view.
  **DoS:** batches are capped at 100, `last_used_at` is coalesced to one write per connection per 5
  minutes, retention purges past 90 days in bounded chunks. **Erasure (ADR-0118):** a new
  `PARTY_ERASED` consumer deletes the party's activity and last-use stamp and writes a tombstone
  (`mcp_connection_activity_erased_parties`) that makes ingest refuse every later record for that
  party, so a grant left ACTIVE cannot re-create erased history. Delegation had no erasure consumer
  before this; grants are authority records and are deliberately not revoked by erasure here. The
  consumer ships gated **OFF** (`openbank.delegation.party-erasure-consumer.enabled`, default false)
  until its KafkaUser ACLs and DLQ topic are applied. **Residual risk while it is off:** erasure of
  activity relies only on the 90-day retention purge, and no tombstone is written, so an erased
  party's still-active connection keeps recording until retention or revocation. Owner action:
  enable the switch once the `kafka` application has synced. Ingest validates per record (a
  malformed one is dropped and counted in `openbank_delegation_mcp_activity_rejected_total{reason}`).
  The activity cursor is unsigned and is not a guard; every page query is re-scoped by party and
  connection, and an out-of-range cursor is a 400.

- **2026-12-02** — **Customer MCP operator controls and connection lifecycle events (ADR-0384 D2/D4)**
  - *New surface:* `/api/v1/delegations/mcp-operator/*` for bank staff, reached through the admin BFF. It
    lists per-client counts, shows one party's connections (by party id only), revokes one connection,
    suspends a client, and runs a four-eyes queue for lifting a suspension and bulk-revoking a client.
  - *Threat — a machine or a single insider loosens access:* every route sits behind `@RolesAllowed`, an
    OPA rule that admits human operators only and vetoes every service account
    (`delegation_rest_ext.rego`, tested by a negative case), and a refusal of `service-account-*` in code.
    Lifting a suspension and bulk revoke need a second operator. The service refuses maker == checker,
    the shared `Proposal` state machine refuses it, and so does a CHECK on the approval row.
  - *Threat — the kill switch is abused or forgotten:* suspension is a single-actor break-glass act,
    because halting must not wait. It opens a review due in 24 hours that only a different operator
    can close. The `openbank_delegation_breakglass_review_overdue` gauge counts overdue reviews. An
    unsuspend proposal is bound to the suspension revision it saw, so it cannot lift a newer stop.
  - *Enforcement path:* a suspended client resolves to no grant in `McpClientGrantResolver` (every
    mcp-service call) and in the per-read balance recheck. Connect activation refuses it. A failed
    suspension read is a 5xx, which mcp-service already refuses on. Grants are not mutated, so lifting
    the stop restores exactly what existed.
  - *Data minimisation:* lifecycle events go to `openbank.delegation.mcp-client-events`, never to the
    shared topic. They carry the DPoP key only as `jktRef`, an HMAC under
    `openbank.delegation.mcp-jkt-ref-key`. With no key the field is null, never an unkeyed digest.
    Operator reasons are a closed enum, and no free text reaches events, audit payloads or logs.
  - *Defect fixed:* the expiry sweep built `DelegationExpired` for an expiring MCP grant. That
    event's dormancy guard throws, so the first expiring MCP grant failed the whole hourly batch and
    left party grants active past `validTo`. MCP grants now expire onto their own topic.
  - *Review hardening:*
    - `delegation.check` answers for PARTY grantees only. It is keyed by grantee, and every customer of a client shares that client's grantee id, so it could otherwise answer "covered" for a suspended client's grant and bypass the kill switch.
    - Suspend, bulk revoke and connect activation take one per-client advisory lock, so an activation cannot commit after a concurrent suspension.
    - A bulk revoke also closes in-flight connect ceremonies. It does not suspend: reconnecting with fresh consent stays possible.
    - Every operator write commits `McpOperatorActionRecorded` in the same transaction as the change.
    - The jktRef key is required in %prod (at least 32 UTF-8 bytes, from an ExternalSecret), so a deployed service without it refuses to boot.
  - *Delta review:*
    - The kill switch also stops live sessions: while a client is suspended, no refresh family is active (`activeFamily`) and no hosted refresh token rotates.
    - An already-approved proposal's retry is checked under the shared client lock.
    - Client-scoped events are tainted synthetic only when every selection the client ever had was synthetic; one real selection makes them real.
    - A suspended client's hosted connection admits no new payment proposal and no hosted status read. Both answer 409 `CLIENT_SUSPENDED`, which is distinct from the 403/404 for a connection without the proposal scope.
    - Hosted refresh rotation, the active-family read and the hosted proposal check take the client lock SHARED, the same key suspend takes EXCLUSIVE. None of them can land after `suspendClient` returns.
    - A repeated suspend is audited with outcome `NOOP`.

- **2026-12-02 — ADR-0400 customer spending mandates on MCP grants.** New asset: the customer's
  per-grant mandate (`mcp_spending_mandates`, listed payees in `mcp_spending_mandate_payees`).
  *Elevation (injected model proposes past what the customer allowed):* the BINDING check is at
  approval, under a `FOR UPDATE` grant lock, re-evaluating the full mandate (payee policy included;
  KNOWN payees re-read, so a payee no longer trusted is refused) against APPROVED and EXECUTED
  proposals decided in the rolling period ending then; create runs the same rule as an advisory
  precheck. A lowered mandate binds every unapproved proposal; two approvals cannot jointly pass the
  total. Errors refuse; nothing admits: an unreadable trusted-payee set answers a stable
  `503 MANDATE_CHECK_UNAVAILABLE` at create and approval (no proposal written, none approved), and at
  mandate edit it forces SCA. The mandate never outlives its grant, and **part of that control lives
  outside Kotlin**: the V54 trigger `trg_mcp_spending_mandate_clamp_to_grant` on `delegation_grants`
  clamps the mandate expiry when `valid_to` shortens, in the same transaction, for every writer,
  and writes the `McpSpendingMandateChanged` outbox row itself (reason `GRANT_EXPIRY_CLAMP`), so the
  audit trail sees that change too.
  Reviewers of grant-lifecycle changes must read it; `PaymentProposalApiIT` asserts it exists and
  is enabled. The Kotlin check additionally uses the earlier of the two dates.
  *Tampering (assistant or edge widens the mandate):* creating the first mandate, every removal and
  every change that is not a provable narrowing on every dimension (payee rules as sets; any period
  change counts as widening) require an SCA challenge this service consumes with reference
  `mcp-mandate:` + the canonical hash of the new mandate. The routes accept only the verified customer edge (OPA
  `mcp-connect-customer-edge`; mcp-service is denied by test). *Information disclosure:* a refusal
  carries a closed reason code only — no limit, headroom, total or payee — and the change event
  carries no IBANs or amounts. Residual: `openbank.delegation.mcp-mandate.required` defaults to
  `false` until the app sets a mandate at connect (ADR-0400 D6).

- **2026-12-02** — Delegation adds an mTLS identity guard for MCP-only operations (ADR-0383 D3).
  The HTTPS listener requests a client certificate and verifies any certificate presented against
  the fleet CA. In report mode it records potential refusals while preserving the original MCP
  client route. In enforce mode it requires a verified certificate containing the pinned DNS SAN
  for grant resolve, activity ingest, proposal create, hosted create and hosted proposal status.
  API routes continue to authenticate with the existing bearer and service-account checks.
  **Rollout:** the owner verifies the actual Keycloak authority certificate chain before the
  listener change ships. Balance uses server-only TLS. After the listener and MCP ingress have
  been verified and the new MCP client certificate is ready, the separate client-switch phase
  mounts that identity and switches the MCP client to HTTPS. The guard stays in `report`; a full
  day of successful traffic with no potential refusals gates the later enforcement change
  (runbook `docs/runbooks/mcp-transport-mtls-cutover.md`).
  **Residual:** shared-CA issuance leaves the SAN pin dependent on certificate issuer policy.
  The bearer and service-account checks continue to enforce request identity. A dedicated issuer
  restricted to the MCP client identity remains a follow-up.

- **2026-12-02** — Payment-proposal expiry sweep (ADR-0383 D6). A scheduled job now persists
  PENDING → EXPIRED for proposals past `expires_at`, with `PaymentProposalExpired` in the same
  transaction, through the aggregate's `expire` and the existing revision compare-and-set. Before
  it, an unread proposal stayed PENDING in storage (it was refused on read, so never approvable),
  and its expiry was never announced. No new trust boundary, input or principal: the job takes no
  external input, writes only rows already past expiry, and the V38 trigger still forbids any
  transition but PENDING → EXPIRED for them. Concurrency: party advisory lock TRIED (same key as
  create), rows `FOR UPDATE SKIP LOCKED`, so an approval racing the sweep either wins the row
  (and is refused as expired by the aggregate) or finds it EXPIRED. Each row is expired in its own
  transaction, so a row that cannot be expired rolls back alone and is parked (per pod, capped,
  one-hour TTL); a parked row is visible as a gauge with an alert rather than silently retried. Logs
  carry counts, proposal ids and exception class names only.

- **2026-12-02: signed approval receipts (ADR-0401 D1 to D4).** An approval enqueues a `PENDING`
  receipt in its own transaction (Flyway V62). A scheduled signer, leasing rows of that table (no outbox
  table), signs it after commit with ES256 over a
  domain-separated JCS body that binds the instruction hash and the approval's audit-chain
  position.
  - *Repudiation:* the bank's statement of what it approved is verifiable offline with the
    published key.
  - *Spoofing and tampering:* the domain prefix stops a signature being reused as any other
    statement, and changing any field breaks verification. Tests cover both.
  - *Denial of service:* signing never blocks or rolls back an approval. Retries are per row with
    backoff, so one bad row cannot stall the rest, and backlog and stuck alerts make the lag
    visible.
  - *Information disclosure:* the receipt carries no payee, IBAN or amount.
  - *Elevation:* production signs only with a managed, non-exportable key. Without one,
    production leaves receipts `PENDING` and never falls back to a software key.
  - *Repudiation of the evidence itself:* `delegation_approval_receipts` refuses DELETE and
    TRUNCATE by trigger, like the proposals table, so a receipt cannot be removed quietly.
    Receipts exist from the V62 deploy onward; earlier approvals have none. With no managed key
    configured (`signer=none`), approvals still succeed and their receipts wait as
    `signer_unconfigured`.

<!-- changelog-fragments:end -->

- **2026-11-23** — **Customer MCP consent, bound balance-read permit and proposal revocation**
  (ADR-0383, ADR-0385, #16864).
  - **Consent substitution or replay.** The issuer verifies the consumed SCA receipt against the
    stored request, challenge, signed context hash, party, deciding party and expiry. Activation
    rechecks ownership and atomically creates account-specific grants linked to the same party,
    client, DPoP key and refresh family. The server owns the connection ID. The customer can only
    select accounts it owns and revoke connections belonging to its verified party.
  - **Reading after scope changes.** The balance-read permit requires the exact account and
    balance capability on the active MCP grant, current account ownership and a first-use
    issuer proof reference in PostgreSQL. The balance reader separately rechecks the live grant
    before serving the account. The bound path requires the same connection ID throughout.
  - **Proposal execution after revocation.** Revocation records the connection's revocation,
    closes its grants and rejects pending proposals in one transaction. Proposal processing
    checks the linked grant and locks it while applying the transition. Only a separately
    authenticated customer decision can approve a proposal.
  - **Residual boundary.** The issuer and edge remain trusted to attest their respective caller
    contexts. A failed receipt, ownership or grant check closes the operation before issuance.

- **2026-11-22** — **Payment-proposal idempotency: a 5xx is released, never stored** (ADR-0383 D6,
  #16845). `PaymentProposalResource.idempotent` previously saved whatever answer the handler
  returned under the reserved key; it now saves only a definitive (non-5xx) answer and releases the
  reservation on a 5xx, exactly as it already did when the handler throws.
  - **Denial of service via replay (repudiation of a customer's decision).** customer-edge sends a
    FIXED key per proposal for reject (`mcp-proposal-reject-<id>`), so a stored transient failure
    would have been replayed to every retry for the record's whole TTL and the customer could never
    reject the proposal. A retry under the same key now re-executes the operation instead.
  - **Replay safety of re-execution.** The handler path that returns a 5xx persists no idempotency
    record, and re-execution is bounded by the store's own controls (dedupe on create, revision CAS
    on every transition), so a retry cannot apply a transition twice. Definitive answers (2xx/4xx)
    are still stored and replayed verbatim; a key reused for a different request is still 409.
    Tested by `PaymentProposalIdempotencyTest`.

- **2026-11-21** — **New ingress edge: mcp-service -> delegation-service** (ADR-0383 D3).
  `delegation-service-ingress-allow-list` now admits the `platform` namespace, where mcp-service
  runs, so it can call `POST /api/v1/delegations/mcp-client/resolve`. The edge is derived by
  `gen-network-policies.py` from `QUARKUS_REST_CLIENT_DELEGATION_SERVICE_URL` in the mcp-service
  manifest, never hand-written. The lookup is read-only (`McpClientGrantResolver` queries ACTIVE
  `MCP_CLIENT` grants for one party/client/key triple and writes nothing) and authenticated: the
  caller is mcp-service's own `m2m` identity, and a tokenless request must be refused 401. The pact
  interaction in `pacts/openbank-mcp-service-openbank-delegation-service.json` states that
  expectation but is NOT proof of it — a consumer mock answers whatever the pact says. Provider-side
  proof lives with the route itself (#16793): `McpClientGrantIdentityGuardIT` drives it over HTTP
  with no token (401), and the `@PactFolder` replay verifies the no-token interaction against the
  real security layer (see the 2026-11-18 entry below).
  Information disclosure is bounded by the triple: the party id comes from the verified customer
  token and the key from its `cnf.jkt`, so the network edge alone exposes no other party's grants.
  Residual: the namespace selector admits every pod in `platform`, not only mcp-service; the
  endpoint's authn, not the NetworkPolicy, is the control that separates callers.

- **2026-11-19** — **Customer MCP payment-proposal store** (ADR-0383 D6, #16590). New table
  `delegation_payment_proposals` (V38), REST family `/api/v1/payment-proposals` and topic
  `openbank.delegation.payment-proposal-events`. A proposal moves no money; it is executed only by
  customer-edge, after the customer's own SCA, through the ordinary payment initiation path.
  - **Elevation of privilege (MCP approves its own proposal).** Two disjoint caller halves, checked
    in the resource by verified client identity (`ServiceAccountIdentity.isPrincipal`, #12448) AND
    in `delegation_rest_ext.rego`: mcp-service may only `create`; the edge may only
    `read/approve/reject/execution`; staff and the shared backend identity reach neither (veto at
    the allow head). Tests: `PaymentProposalApiIT`, `delegation_rest_ext_test.rego`.
  - **Spoofing a grant.** The grant is FOUND from (party, `azp`, `cnf.jkt`) among ACTIVE MCP_CLIENT
    grants with `ACCOUNT_PROPOSE_PAYMENT` over the debtor account, never named by the caller.
    Residual: mcp-service passes the party/client/key as body fields under its own M2M token, so a
    compromised mcp-service could propose under any party that holds such a grant; a proposal still
    needs that customer's SCA in the app. Binding the create to the exchanged customer token is a
    follow-up.
  - **Trust in mcp-service and the edge (stated, not verified).** The store does not re-verify
    the `mcpClientId`/`keyThumbprint` mcp-service passes (it sees only mcp-service's service-account
    token), nor the `paymentId` the edge records on execution (it sees only the edge's token; the
    edge takes it from the payment service's create response). Both callers are pinned by verified
    client identity and OPA; a lie from either can at worst attach a proposal to the wrong grant of
    a party that holds one, or mislabel which payment executed it — never move money, which still
    needs the customer's SCA at the edge and the payment service's own checks.
  - **Tampering / TOCTOU.** The instruction columns and hash are immutable (entity
    `updatable = false` plus the V38 trigger), the state graph is one-way at the database, DELETE
    raises, TRUNCATE raises (statement trigger). The SHA-256 covers proposal id, party and every instruction field; approval and
    execution both re-compare it, and a row whose hash does not describe its columns fails to load.
  - **Stale authority.** A proposal is only as alive as its grant: reading or approving one whose
    grant is no longer ACTIVE persists REJECTED first, and a grant write that leaves ACTIVE rejects
    its PENDING proposals in the same transaction.
  - **Display spoofing (D7).** Payee name and reference refuse Unicode Cc/Cf/Zl/Zp (bidi
    overrides, zero-width, line separators), Cs (unpaired surrogates), Co and Cn, `<>[]` backtick
    and `://`, and must be NFC (refused, never re-encoded).
  - **Denial of service.** ≤10 open and ≤20 created per party per 24 h, decided under a per-party
    advisory transaction lock; an open proposal identical in every instruction field from the same client and grant is
    deduplicated; TTL 24 h (capped).
  - **Repudiation.** Every transition writes an outbox event in the same transaction (data-
    minimised: no IBAN/name/reference).
  - Not in this slice: the push coalescing and VoP display of D6 (app/edge), an expiry sweep
    (expiry is applied on read and at create).

- **2026-11-18** — **`POST /api/v1/delegations/mcp-client/resolve`** (ADR-0383 D3, #16590), the lookup
  the V34 `(grantor, azp, jkt)` index was built for. Read-only; a machine-only grant on a money-path
  service.
  - *Information disclosure.* The query filters in SQL on grantor party, client id, key thumbprint,
    `grantee_type = 'MCP_CLIENT'` and `ACTIVE` (V34 partial index `idx_delegation_mcp_client_binding`),
    so another customer's grant to the same client is never loaded; the resolver repeats every check
    in code (thumbprint compared in constant time, in-window, non-exposure). The answer carries only
    grant id, resource type/id, capabilities and `validTo` — no names, limits, approval policy,
    thumbprint or other PII. An empty list is the refusal, so it cannot enumerate.
  - *Elevation of privilege.* OPA admits only `service-account-openbank-mcp` (reason
    `mcp-client-grant-resolve`), with `service_account == true` pinned explicitly — `machine_named`'s
    legacy branch would otherwise admit a principal with no marker by name alone — and `client_id ==
    openbank-mcp`. Every other principal is VETOED, so a staff ROLE_OPERATOR/ROLE_ADMIN token
    (`operator-delegation-write`), `operator-read-any` and other service accounts cannot reach it.
    The handler re-checks the verified client id in code and refuses a request carrying the
    customer-party header, so an advisory PDP does not widen it.
  - *Spoofing (unauthenticated caller).* The route carries `@RolesAllowed("ROLE_API")`, so Quarkus
    refuses a tokenless request 401 before the handler runs. Before that, an anonymous call reached
    the identity guard and got 403, the same answer as a wrong caller, and nothing showed the route
    rejected it as unauthenticated. Control: `McpClientGrantIdentityGuardIT` drives the real route over
    HTTP (no token 401; another service-account 403 with ROLE_API and with ROLE_OPERATOR; mcp-service 200).
    Removing the annotation turned the no-token case red (403), as it did the pact replay below.
  - *Evidence.* `opa test` (must-allow mcp; must-deny shared backend, edge, staff operator, renamed
    machine, marker-less principal; each guard removed went red); `opa eval` on the regenerated
    `delegation-opa-bundle`; `McpClientGrantResourceIT` over real HTTP and a real database (another
    customer's grant never returned; non-mcp client and customer header 403; missing body and bad
    thumbprint 400). The HTTP `@PactFolder` replay
    (`DelegationMcpClientGrantPactFolderProviderVerificationTest`) starts verifying when mcp-service's
    consumer pact lands with the S4 mcp-service PR; until then it has no pact to replay. It also
    verifies the consumer's no-token interaction: an interaction whose expected status is 401 runs
    with the test identity cleared, so the real security layer has to answer it, while every other
    interaction stays authenticated as mcp-service.
  - No write path changes: MCP_CLIENT grants stay dormant, so in practice the endpoint answers empty
    until the connect flow ships. Rollback: revert; no schema change.

- **2026-11-17** — **New grantee class `MCP_CLIENT`** (ADR-0383 D3). A grant may now name a
  customer-admitted third-party MCP client as grantee instead of a party. Existing grants are
  `PARTY` (V34 defaults the column), and their behaviour is unchanged. Elevation of privilege is
  bounded in the aggregate, which is the only writer: an `MCP_CLIENT` grant may hold ONLY the
  account reads (`ACCOUNT_READ_BALANCES`, `ACCOUNT_READ_TRANSACTIONS`, `ACCOUNT_VIEW_DETAILS`,
  `ACCOUNT_DOWNLOAD_STATEMENTS`) and `ACCOUNT_PROPOSE_PAYMENT`. The set is an allow-list, so every
  executing or managing capability (`ACCOUNT_INITIATE_PAYMENT`, every `*_MANAGE_*`,
  `DELEGATION_MANAGE`, savings and card capabilities) is refused whatever the ceilings, and so is
  any capability added to the vocabulary later until someone names it. Spoofing: the grant records
  the client id (`azp`) and the DPoP key thumbprint (`cnf.jkt`) at grant time, and a DB CHECK pins
  the shape so a half-bound MCP grant or a PARTY grant with client bindings cannot be stored. The
  grantee id of an MCP client is derived from its `azp`, so there is no party for it to impersonate.
  A PARTY grant may not use a name-based (version 3) UUID as grantee id, so an MCP client cannot
  be smuggled in as a PARTY grant. An MCP_CLIENT grant is never accepted by a party; it is activated
  by the future SCA-bound connect flow (ADR-0383 D1), and `accept()` refuses it before any SCA
  challenge is spent. **Dormancy guard:** every write path in `DelegationService` refuses an
  MCP_CLIENT grant (`MCP_CLIENT_GRANTEE_DORMANT`), and no lifecycle event can be constructed for one,
  which also covers the lifecycle-approval executor and the expiration sweep. No new endpoint, caller
  or privilege ships. Nothing creates an MCP_CLIENT grant yet, and the `(grantor, azp, jkt)` lookup
  is indexed but not served.
  Residual risks:
  - **Event field.** The lifecycle events and the AsyncAPI contract (1.7.0) gain optional
    `granteeType` (default PARTY) and `granteeClientId`. Today's consumers (account-service,
    card-issuance-service, context-service) ignore unknown fields, so they would read an MCP grant
    as a grant to a party with that id. The dormancy guard is what keeps that from happening, and it
    may only be lifted after every consumer skips `granteeType != PARTY`.
  - **Tampered row.** The DB pins the binding shape but cannot check the capability allow-list. A
    row edited to give an MCP_CLIENT grant an executing capability fails closed on read: the
    aggregate refuses it. The trade-off is availability, not authority: a list endpoint that
    contains such a row answers 500 for that grantor or grantee until the row is corrected.
  - **Key binding.** Until the triple lookup exists, enforcing the `jkt` binding depends on the
    future caller.
  Rollback: a forward migration dropping the three columns, after confirming there are no
  `MCP_CLIENT` rows.

- **2026-11-12** — **Document ownership read added as a sixth outbound edge** (ADR-0375 D5).
  `DocumentOwnershipRestClient` reads `GET /api/v1/documents/{id}/owner` on the NAMED `m2m`
  principal (`service-account-openbank-delegation`, ROLE_API), under document-service's own OPA
  action `document.verifyOwnership`, which is pinned to that subject and vetoed for every other
  caller. New outbound network path and new privilege, both narrow: the response carries only
  `{id, partyId}`, and the action deliberately excludes `document.read`. Elevation of privilege is
  bounded by the callee-side pin rather than by this service's own restraint. What it closes: the
  DOCUMENT branch previously returned `UNVERIFIABLE`, which the offer path refuses, so no object
  grant of any type could be minted while a reader for one was already deployed. Rollback: revert
  the branch; the service returns to refusing every object grant, which is fail-closed.

- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `delegation_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

- **2026-09-27** — **Party-eligibility client resilience values now sourced from the shared
  `READ` profile** (ADR-0321, PR #11072). `ResilientPartyEligibilityClient.eligibilityOf` is
  annotated `@ResilienceProfile(READ)` and its `@Timeout`/`@Retry`/`@CircuitBreaker` arguments
  are the named constants in `ResilienceProfiles.Read`; the effective values on the wire are
  unchanged (2000 ms timeout, 2 retries, same breaker thresholds). No new caller, endpoint,
  credential or network path — the delegation → party-service boundary (trust boundary 7) and
  its fail-closed eligibility gate (T3) are as before. Rollback: revert.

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

- **2026-09-21** — Two releasable approval kinds, `STANDING_ORDER` and `SDD_MANDATE` (#10281,
  ADR-0312 addendum, migration V26). Same boundary and caller as `PAYMENT` (customer-edge's service
  account); the guards are unchanged code paths — distinct signer and initiator-not-cosigner in
  `ApprovalRequest.sign`, live mandate at sign and release, the single-use CAS in `claimRelease`
  (now `kind in` the releasable set). New: `SigningPolicyEvaluator.evaluateRecurring` never applies
  the trusted-payee shortcut and falls back to the strictest rule when an SDD mandate has no
  maximum. Sabotage: letting a standing order take the payment evaluation, or evaluating an
  amount-less mandate against the first band, each turns a named `BusinessSigningApiIT` test red.
  Rollback: V26 only widens two CHECK constraints; revert after no row of the new kinds exists.

- **2026-09-07** — Role-preset creation is now replay-safe (#8351, ADR-0292). A retried
  `POST /api/v1/delegation-role-presets` stacked a duplicate catalog row; `create` now checks the
  admin-supplied natural key (name, resourceType) first and replays the original, with
  `uq_delegation_role_presets_name_type` (V15) as the race backstop. The grant-offer idempotency
  (Berlin Group `X-Request-ID`, already enforced) is recorded in ADR-0292. No new caller, endpoint
  or privilege. Rollback: revert + `DROP INDEX uq_delegation_role_presets_name_type`.

- **2026-09-03** — `authz.enforce` now defaults to **true** in `application.yaml` (#3679). Until
  now it read `${AUTHZ_ENFORCE:false}`, so enforcement was a property of one gitops manifest
  rather than of the service: the deployed Rollout sets the variable to `"true"`, so the cluster
  was enforcing, but **any environment that does not set the variable ran this money-path service
  in advisory mode** — a new cluster, a local run, an ad-hoc container, a restored namespace. In
  advisory mode `AuthorizeInterceptor` evaluates every `@Authorize` decision, logs the deny at
  WARN and lets the request through, so the failure is silent — and for this service that means
  the boundary in row 1 above degrades from a checked door to an observed one: every scoping rule
  that keeps `edge-service-delegation` off the bank-side `suspend`/`reinstate` actions, and
  `service-delegation-check` down to a single read-only action, is **inert** there. This closes
  that gap at the source. **No new caller, endpoint, network edge or grant** — the change can only
  ever move a request from allowed-while-denied to denied. Grantability was measured before
  flipping, since enforcing an action that no reason grants turns it into a 403: all 14 gated
  actions were evaluated with `opa eval` against the deployed bundle ConfigMap, each probe
  carrying a must-DENY and a must-ALLOW control, and every one resolves `allow=true` for at least
  one real principal. Residual: an operator running this service with no OPA sidecar reachable now
  gets 503 rather than an unauthorized success — the intended fail-closed direction, but it makes
  a missing sidecar a hard outage instead of a silent control bypass. Rollback: set
  `AUTHZ_ENFORCE=false` in the environment, which needs no code change.

- **2026-09-03** — Four-eyes remains **off**, recorded here because it is a different control from
  the one above and was verified rather than assumed (#3679). Measured against the deployed
  bundle, `delegation.revoke` and `delegation.reserve.release` DO evaluate
  `four_eyes_required=true` — both end in a verb listed in `rules.yaml: four_eyes.verbs`
  (`revoke`, `release`) and this service is in `money_path_services`; the other twelve actions are
  false. But **no `ApprovalStore` bean is wired in this service**, so
  `AuthorizeInterceptor.requireFourEyesOrProceed` takes its `no_approval_store` branch: it logs an
  error and **proceeds** (ADR-0155 D3 keeps it a no-op rather than failing closed). Flipping
  `AUTHZ_FOUR_EYES_ENFORCE` today would therefore gate nothing while appearing to gate two
  money-path actions, which is a worse state than being visibly off. Prerequisite: an
  `ApprovalStore` of the kind account-, balance- and billing-service carry
  (a per-service ApprovalConfig (since consolidated into libs-runtime `RedisApprovalStoreProducer`)). One decision to take deliberately at that point:
  `delegation.reserve.release` is a routine customer spending action that matches the `release`
  verb by accident of naming, so inheriting the money-path default would put a second approver in
  front of ordinary customer traffic.

- **2026-09-01** — Lifecycle transitions gained database-authoritative monotonic revisions (T17). The migration is expand-compatible with an old producer for acyclic transitions; legacy reinstatement fails closed because only a revision-aware writer can distinguish a repeated SUSPENDED state. The database state machine supplies the revision and the deferred outbox trigger stamps the committed value. Rollout is consumer-first and quiesces writers while immutable V8–V10 apply; producer deployment before revision-aware account/card cursors would publish an ordering fact nobody enforces. Rollback retains the lifecycle migrations when reverting the producer image, because their triggers are the compatibility layer for that old image.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or authorization bypass. It preserves the marker before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-09** — customer-edge → delegation-service admitted at the network layer (#4248). The URL lived only in `openbank-customer-edge/src/main/resources/application.yaml` and the resource's `@ConfigProperty` default, so `gen-network-policies.py` — which derives every ingress allow-list from gitops `env:` — never saw the edge and delegation's policy never named customer-edge. Declaring `DELEGATION_SERVICE_URL` in customer-edge's Deployment env regenerates the policy to admit `customer-edge` on 8126. **No new caller and no new capability**: this is the same caller the API was always designed for, and every request still passes OIDC + `ROLE_API` + the OPA sidecar. What changes is that the hop now reaches those controls at all. Two consequences worth recording. (a) The plaintext hop is now visible to the ASVS V9.1 gate and baselined there with the same reasoning — the traffic was already plaintext, it was simply undeclared; it retires with the fleet-wide mTLS work. (b) It makes the OPA gap in #4196 observable: `delegation.reserve`, `.confirm` and `.release` are absent from `edge-service-delegation` in `delegation_rest_ext.rego`, so once traffic arrives they answer a clean 403 instead of timing out. Rollback: drop the env var and regenerate; the edge returns to being dropped.

- **2026-08-03** — Missing required query/header parameter answered 500, not 400 (#3104). A required `@QueryParam`/`@HeaderParam` declared with a non-nullable Kotlin type was fed `null` by JAX-RS when the caller omitted it, and answered **500** rather than 400 (#3104). Kotlin's null-safety is compile-time only, so the declared type only decided where the failure landed: a non-suspend handler threw `Intrinsics.checkNotNullParameter` at the method boundary, and a **suspend** handler got no intrinsic at all, so the null flowed into the body. Four parameters on the grantee-response endpoints: `granteePartyId` on accept/decline/renounce and `scaSessionId` on accept. Both are authorization-relevant — `granteePartyId` names WHO is responding to the grant and `scaSessionId` is the SCA evidence for accepting it — so a null reaching the use case is a delegation transition with no identified actor. The `X-Customer-Party-Id` header stays nullable by design (its absence is what distinguishes a bank-initiated call). No new caller or boundary. Rollback: revert.
- **2026-08-08** — Cumulative ceilings became a control (ADR-0249 D3). New inbound REST surface: reserve / confirm / release on `/delegations/{id}/reservations`, boundary 4 above, rows T14 and T15. `dailyLimit` / `monthlyLimit` stop being refused (#3613) because a place now exists where spend is observed *before* it happens. Two properties carry the row: concurrency is a `FOR UPDATE` row lock on the grant, not an in-JVM lock (which does nothing across replicas), and idempotency is a unique index on `(grant_id, idempotency_key)`, not a read-then-write. Windows are `AccountingClock.BANK_ZONE` per ADR-0207 D1 rather than a second hand-written `ZoneId.of("Europe/Prague")`. Residual, unchanged: no audit envelope on the new transitions (T4), no rail other than the edge's delegated-payment path asks the counter, and pre-#3613 grants still carry ceilings nobody counted. Rollback: revert — the reservation table is additive and no existing path reads it.
## Approval-group history and projection recovery

Every create, revise and deactivate now appends the full roster revision in the same database
transaction as the mutable current row and transactional outbox message. The current table remains
the fast management view; `delegation_approval_group_revisions` is the authoritative historical
source for audit and reconciliation. Product services bootstrap from the dedicated compacted
`openbank.delegation.approval-group-revisions` stream, keyed by `groupId:revision`, rather than
calling delegation-service synchronously on an authorization path. Rows are
immutable and uniquely keyed by `(group_id, revision)`, while a deterministic primary key makes a
duplicate write fail rather than create two histories. A later internal reconciliation endpoint
can repopulate that stream under an audited recovery procedure. N-of-M admission is limited to the
consumer and operation shape that proves immutable snapshot enforcement. Rollback keeps the append-only table because
dropping it would erase evidence even though no existing authorization path depends on it.

# Client draft preview

`POST /api/v1/delegations/preview` deliberately creates no authority. It repeats the caller,
constraint, resource-ownership and party-eligibility gates used by `offer`, but never reads or
consumes SCA, writes a grant or publishes an event. `offer` repeats every check so a stale preview
cannot become authorization. It returns no counterparty attributes, so the pre-SCA endpoint cannot
become a party-directory oracle. It returns a SHA-256 reference over the complete authority-bearing
draft and server-resolved group revision/threshold. The app signs that opaque value in the
DELEGATION_GRANT challenge; `offer` recomputes it before compare-and-consume. Changing capability,
resource, limit, validity, group or revision after SCA therefore fails closed.

For `N_OF_M`, the client selects only `approvalGroupId`; it does not own the threshold or revision.
The service loads the current active group, verifies grantor ownership, derives the threshold and
pins the revision on the grant and lifecycle events. Admission is restricted to a `SAVINGS_GOAL`
grant containing exactly `SAVINGS_PROPOSE_WITHDRAW`, the only operation resolver with an immutable
roster snapshot and atomic distinct-actor ledger. `ANY_ONE`, `ALL`, direct withdrawal and payment
combinations remain refused rather than storing policy their execution paths would ignore.
Admission is additionally guarded by `DELEGATION_N_OF_M_ENABLED=false` during the expand deploy.
Operations enable it only after the account consumer has replayed group revisions and the new
schema/decision-ledger path is healthy; rollback flips the flag before reverting either service.
- **2026-09-21** — **Party-eligibility and card-ownership reads move to the service's own machine identity (#10486 batch 6).** `PidServiceRestClient` (`GET /api/v1/parties/{id}`) and `CardIssuanceRestClient` (`GET /api/v1/cards/{id}`) now mint their bearer from a NAMED oidc-client `m2m`, Keycloak client `openbank-delegation` (`ROLE_API` only). pid-service grants it `party.read` by identity; that endpoint gained `@Authorize` in the same change and pid enforces OPA. card-issuance grants `card.read` by identity, plus a Kotlin named-caller check while it runs OPA advisory. **STRIDE-S:** a new credential at Vault KV `keycloak/delegation-service`, projected by `delegation-service-m2m-oidc`, env ref `optional: false`; compromise reaches those two reads only. The account-ownership client stays on the shared client, where its `account.read` is already identity-granted. Rollback: revert the commit.

- **2026-09-29** — **Grantor mandate reads move to the service's own machine identity (#10486 batch 8).** `PartyMandateRestClient` and `PartyAuthorityRestClient` (`GET /api/v1/parties/{id}`, `/{id}/mandates`, `/{id}/acting-for`) now mint their bearer from the existing NAMED oidc-client `m2m`, Keycloak client `openbank-delegation` (`ROLE_API` only), instead of the shared `openbank-services` principal, whose `ROLE_OPERATOR` was the only thing granting `party.mandate.read`. party-service grants it `party.mandate.read` by identity (`service-delegation-mandate-read` in `party_rest_ext.rego`); `GET /api/v1/parties/{id}` is RBAC-only and admits `ROLE_API`. **STRIDE-E:** no new credential; the grant is one read verb, never `party.update` or a mandate write (`party_rest_ext_test.rego`). Rollback: revert the commit, and the clients return to the shared principal, which keeps `ROLE_OPERATOR` until the follow-up removes it.

- **2026-09-26** — **Idempotency-Key bound to a request fingerprint, reworked onto the final
  atomic reserve/save/release API (#10959, v2).** `DelegationPortfolioResource.kt` and
  `DelegationResource.kt` (`offer`, `confirmRecertification`, portfolio `create`) now call
  `IdempotencyStore.reserve(key, hash)` BEFORE running the use case, closing the lookup-then-save
  race a plain `lookup`+`save` pair left open (two concurrent first requests could both miss and
  both execute); on a use-case failure the reservation is `release`d so a retry with the same body
  can still succeed. The fingerprint is `RequestFingerprints.of(objectMapper, method, path, dto)`
  (`openbank-libs-runtime`, the ONE canonicaliser — the service-local fingerprint
  helper is removed). Reusing the same key with a DIFFERENT request now answers **409**
  IDEMPOTENCY_KEY_REUSED (not 422 as an earlier revision of this entry stated), and a request still
  in flight under the same key answers 409 IDEMPOTENCY_REQUEST_IN_PROGRESS.
  `confirmRecertification`'s fingerprint covers only the ids already present in its cache key
  (task id + grantorPartyId) — there is no request body — so a mismatch can only arise from a
  stale/legacy stored record, never from two live requests with different bodies; `openapi.yaml`
  therefore documents only IDEMPOTENCY_REQUEST_IN_PROGRESS for that operation, not
  IDEMPOTENCY_KEY_REUSED, and `DelegationIdempotencyFingerprintIT` simulates the stale-record case
  directly rather than through two differing live requests. **Body-shape note:** these three
  endpoints answer with the fleet-wide libs `ApiError` envelope (`traceId/status/code/message`),
  which is a DIFFERENT JSON shape from the pre-existing, unrelated
  `SpendReservationIdempotencyConflictExceptionMapper` (`type/title/status/detail/code/error`,
  `application/problem+json`) that spend-reservation endpoints already used for the same 409
  IDEMPOTENCY_KEY_REUSED code — both are 409, but a client cannot rely on one body shape across
  every idempotent endpoint on this service; reconciling the two shapes is out of scope here.
  Covered by `DelegationIdempotencyFingerprintIT` and the plain-unit `WithReservationTest`.
  **DB-level dedupe (migration brief step 5) does not apply**: the only
  `findByIdempotencyKey`-style lookup in this service is `SpendReservationRepositoryImpl`'s
  pre-existing, independent dedupe for spend reservations, which already compares the full
  reservation tuple (`sameSpend`) rather than trusting key presence alone — it does not ignore the
  fingerprint and is unrelated to this Redis-based rework. **Risk class:** integrity of
  delegation-offer, recertification-confirmation and delegated-portfolio create — strictly tightens
  the existing idempotency contract (closes a race the previous revision left open), no new
  principal or data path. Rollback: revert to the non-atomic `lookup`+`save` pair (reopens the
  lookup-then-save race, does not remove any control).

- **2026-09-29** — **N-of-M admission for savings-goal withdrawal proposals, behind a flag (#9430).**
  The former SOLO-only approval-policy refusal is replaced by `resolveApprovalPolicy`. SOLO is unchanged.
  `N_OF_M` is admitted ONLY when `openbank.delegation.n-of-m-enabled` (env
  `DELEGATION_N_OF_M_ENABLED`) is true — the default is **false**, and with it off every N_OF_M
  offer is refused with 400 `APPROVAL_POLICY_UNSUPPORTED` before the SCA challenge is spent — and
  only for a `SAVINGS_GOAL` grant carrying exactly `SAVINGS_PROPOSE_WITHDRAW`; `ANY_ONE`/`ALL` and
  every other resource/capability combination keep main's refusal. The threshold and revision are
  server-derived from an active approval group the grantor owns (threshold >= 2); the grantor
  authority / ownership gates from the organisation-authority foundation run unchanged before it.
  New surface: owner-only approval-group CRUD (`/api/v1/delegations/approval-groups`, edge-only via
  `delegation.approval-group.manage`), every create/revise bound to a `DELEGATION_APPROVAL_GROUP`
  SCA challenge whose reference fingerprints the complete roster; immutable revisions are published
  on the compacted `openbank.delegation.approval-group-revisions` topic (account-service, audit).
  A group change after a grant was issued does not silently re-scope it: account-service refuses a
  new proposal with "approval group changed; the grant must be reissued" when the group is inactive
  or its revision/threshold differs from the one pinned on the grant (T40). Risk class: elevation
  of privilege / tampering. Rollback: flip the flag off first (new offers refused, existing
  proposals keep their snapshots), then revert; migrations V29–V32 are additive.

## Machine-caller identity binding (#12448)

Recertification confirmation (`POST /recertifications/{id}/confirm`) admits only customer-edge, recognised by `ServiceAccountIdentity` (openbank-libs-runtime): a verified JWT with `azp` = `openbank-edge` and `preferred_username` = `service-account-openbank-edge`. It is never recognised by the principal name, which Quarkus takes from a username claim. A token carrying that username but issued to another client is refused with 403.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

## Business approval replay

A payment approval retry authenticates the same initiator and entity at the existing boundary.
A consumed SCA challenge can only replay the original instruction kind and canonical payload.
A changed instruction is refused before another approval or outbox record can be written.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

### Hosted MCP connection binding (ADR-0385)

A bearer token must resolve to an active grant for the exact customer, client, approved connection and account. Hosted lookup matches only grants whose DPoP thumbprint is null; it cannot select a grant created with DPoP. Balance authorization is restricted to the dedicated issuer service account and requires a fresh proof reference and a current account ownership verdict. The resource endpoint refuses hosted requests without a connection ID. Revoking the connection invalidates its hosted grants and blocks refresh.

The shared sandbox exposes a separate TLS 1.3 port on the internal Delegation Service for
Keycloak and Balance workloads. The added cross-namespace rule is limited to those two pod
identities. TLS authenticates the Delegation server. The issuer and reader still present
distinct staff tokens and pass their existing action-specific authorization checks. The
existing service and management listeners continue serving their current callers.

The shared Keycloak issuer uses its dedicated MCP TLS context when calling this listener.
It validates the Delegation service hostname and CA, then presents a staff token issued to
the read issuer account. The explicit port 8443 policy admits the Keycloak and Balance pod
identities. The authorization decision still requires the exact service account and a current
customer grant.

## Native MCP authorization handoff

The private HTTPS listener admits only Customer Edge workload pods for the new app-facing authority calls. Keycloak and Customer Edge use distinct staff identities. Delegation stores the hash of a short-lived handoff and binds it to the exact guarded OAuth request and browser session. Claim and request registration commit together. A native proof must match the authenticated customer and the frozen account selection. The issuer consumes the evidence once and separately requires SCA before any OAuth code is released. A rollback disables native handoff and removes the additional Edge peer from the private listener.

### Hosted MCP proposal admission

In account selection, the bank-hosted ChatGPT and Claude client IDs require the explicit
`mcp:payment:propose` authorization scope before Delegation stores any proposal capability.
A DPoP thumbprint binds the OAuth request to its key. Hosted clients also use DPoP, so the
thumbprint cannot substitute for proposal consent. Delegation checks the stored OAuth context
before ownership checks or writes, and Keycloak independently checks the selected capabilities
against that context before attesting the selection.

The hosted create route is restricted to the same verified MCP service principal as the DPoP
create route. A separate request shape requires an exact connection ID and carries no DPoP
thumbprint. Delegation resolves the active hosted grant by party, bank client, connection and
debtor account. It requires the original request's `mcp:payment:propose` scope, current
ownership and the explicit account capability, including before returning a cached write response. The insert locks the grant against
revocation. The resulting proposal remains PENDING and retains the existing in-app decision and
execution boundaries.

The hosted status read is machine-authenticated under a separate MCP-only OPA action.
It checks the approved connection and the original active proposal grant, matching party,
client, connection, grant ID and source account. Bearer-hosted reads require a stored null
DPoP thumbprint; combined DPoP reads require the exact non-null thumbprint, and neither form
can substitute for the other. Unknown proposals and out-of-scope proposals return the same
response. One query checks that the original grant still covers the source account while
reading lifecycle metadata. It does not load the payment instruction.
Only the proposal ID, effective lifecycle status and
expiry are returned. The read never writes a transition or triggers payment execution.
An EXECUTED status acknowledges execution and conveys no settlement guarantee.

### Own-account assistant drafts

An assistant may save a pending transfer only through the machine-authenticated proposal endpoint, using a live connection with proposal permission on the source account. Delegation checks current ownership of both accounts on creation and idempotent replay. The immutable v2 instruction binds both account IDs, amount, currency, party and proposal ID. Only the native customer approval route can consume a matching device-signed challenge. Customer Edge rechecks ownership before consuming the challenge and uses the proposal ID to deduplicate execution.

### Account type for assistant discovery

The resolver reads the account only when MCP explicitly requests its type or identifiers and the active grant includes account details. It verifies the account ID and owner and returns an allowlisted personal account type. When identifiers were requested, it validates the authoritative IBAN and derives its BBAN using the shared account-number model. It omits details for a mismatched or unavailable record. A malformed IBAN yields no identifiers. Labels, owners and other account fields are excluded.

## Independent hosted MCP consent

The authority binds the signed lifecycle to the exact bank client, DPoP key, original
scope set and selection presented in the SCA challenge. The combined profile requires
balance access on every selected account and proposal access on at least one. Only
explicitly selected accounts grant proposal or account-detail access. Every proposal
requires a separate payment SCA to move funds. Rotating a new credential updates the
stored last-use timestamp atomically, retaining its original 90-day deadline. Every new
activation of either hosted profile requires the explicit 30-day idle timeout. The no-idle
exception applies only to independent read-only families already stored before V66; it is
not an activation mode and cannot be used to create a new family. A family idle for 30 days
cannot rotate. Earlier balance-only credentials retain their original lifetime and can never
acquire proposals by refreshing.

The bank issuer binds refresh to the original hosted connector, customer subject and proof-of-possession key. Refresh is available only for an active, app-approved connection and preserves the original absolute expiry. Delegation stores only the refresh credential digest and rotates it atomically under the same row lock used by connection revocation. The absolute lifetime and revocation check apply independently of the ordinary banking session. Disable independent consent and revoke affected grants before rolling back to the previous issuer.

### Customer payment proposal telemetry

Customer Edge is the trusted ADR-0331 relay for the bank app's authenticated account
selection. Delegation records its origin with each selected account on the first successful
selection. A repeat selection cannot change it. When locked for proposal creation, the grant
must match that selection, account, connection, party and MCP client before its origin can
be copied to the draft. The MCP request's headers have no authority over this classification.

Historical or unlinked grants with no retained origin produce an unclassified count. They
are excluded from the customer rejection ratio. In existing boolean outbox envelopes only
a proven synthetic origin can set the synthetic flag. The durable origin concerns telemetry.

The counter accepts six fixed stages, a registered short client label or the shared
`unlisted` bucket, and the origin flag. Decisions counted as customer rejections originate
in the authenticated customer decision path. Grant revocation and expiry cannot manufacture
a customer rejection. Proposal IDs, parties, amounts and instructions never become labels.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.

## Statutory co-signatures (#10247)

Customer-edge supplies separately authenticated company and human identities. Delegation
corroborates the exact Party rule, active mandates and KYB attestation, then records a bounded
operation with frozen terms and, for acceptance, the offered grant revision. Different verified
humans must fill the current quorum and office slots. Each receipt can commit only its company,
actor, challenge and payload. PostgreSQL locks the operation and grant, and writes signatures,
provenance and the lifecycle event in one transaction. Collection defaults to disabled.

## 2026-12-09 — MCP client transport switch (ADR-0383 D3)

The separate client-switch phase moves mcp-service's grant, activity and proposal calls to this
service's HTTPS listener with the dedicated pinned client identity. Existing bearer authorization
is unchanged and the guard remains in `report` mode. Other callers and the plaintext listener are
unchanged. A missing client Secret, failed certificate verification or unavailable HTTPS endpoint
fails the MCP call without a plaintext fallback. Enforcement remains a later change gated by a
full day of successful guarded traffic and zero potential refusals; rollback first keeps `report`
mode and then restores the previous client configuration.

## 2026-12-08 — Proposal approval fraud evidence (ADR-0384)

**Tampering, repudiation and information disclosure.** Wrong payload hashes and expired proposals
are refused before the payee can leave the service on a fraud call. A live first approval calls the
existing fraud scoring route under the dedicated `openbank-delegation` M2M client and relays only
the authenticated synthetic taint. The call uses fraud-service's parallel private-CA mTLS listener
on 8443 with TLS 1.3, hostname verification and delegation-service's existing mounted client
certificate; the original HTTP listener remains for callers not yet migrated. Timeout, transport
error and malformed response become explicit
unavailable evidence, never an ALLOW or UNKNOWN verdict; caller cancellation is not swallowed.

The checked mandate and minimised common/shadow evidence are written by the same one-shot
PENDING-to-APPROVED update as the lifecycle outbox, hash-linked audit and receipt enqueue. V65 makes
the flat evidence shape all-or-nothing and write-once while allowing legacy null evidence during a
rolling deployment. The APPROVED retry returns stored evidence without another fraud call. The
additive event contains no proposal, party, amount, IBAN or reference inside its evidence object.
Neither observation changes approval, execution, grants or the ordinary verdict. Rollback: revert
the caller and additive mapping; retain or archive the V65 approval evidence rather than rewriting
an approved proposal's history.

### Independent staff review (#20857)

Staff lifecycle review is independent of an agent's client-action scope.
The capability read must report both mutation and reviewed-decision support.
The service locks the lifecycle, binds the pending request and revision and
requires a checker distinct from the original proposer. The client cannot
provide staff identities. Stale or already decided rows cannot be replayed.
V70 retains verified maker and checker person IDs inside the service. Missing
maker evidence leaves historical requests read-only. Staff need strong
authentication at each mutation. Reject aliases of the maker, stale revisions
and concurrent dispositions under the lock. Roll out the migration before
deploying the enabled writer. Stop admission and drain old replicas before
accepting new proposals. Set
`OPENBANK_DELEGATION_LIFECYCLE_APPROVALS_MUTATIONS_ENABLED=false` to suspend
writes during reconciliation. Keep decisions, actor evidence and receipts.
Exercise both capability states with DelegationLifecycleApprovalResourceTest
and replay concurrent decisions with DelegationLifecycleApprovalConcurrencyIT.
