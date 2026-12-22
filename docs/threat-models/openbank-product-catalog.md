# Threat model — Product Catalog: passport grants and account admission (ADR-0380, ADR-0030)

**Surface:** `openbank-product-catalog` passport-grant administration (`PassportGrantResource`:
propose, approve, revoke) and the internal account-admission endpoint
(`PassportAccountAdmissionResource`: admit, receipt), with the V17 permit fence and the V18 grant
lifecycle publication.
**Posture:** the catalogue holds the authoritative grant row. Every admission decision is made
against that row inside one PostgreSQL transaction, never against a replica.

## Assets
- The passport grant: an approved, unrevoked authority to offer one offering in one EU host
  country, mode, channel and customer segment, inside an effective window.
- Account permits: single-use admissions bound to an operation (`OPEN` / `ACTIVATE`), a party,
  a product revision and a request binding digest.
- The approval record (proposer, approver, reasons) as evidence of four-eyes control.
- Staff identity, held as a minimised identifier rather than a name or e-mail.

## Trust boundaries
1. Staff browser → admin-ui → catalogue (grant administration). Human, MFA-authenticated.
2. account-service → catalogue (admission). Machine, client-credentials JWT.
3. Catalogue → `catalog_outbox` → downstream readers (grant lifecycle stream, V18).

## Threats & mitigations (STRIDE-ish)

| # | Threat | Mitigation | Evidence |
|---|---|---|---|
| S1 | A machine client or non-staff token administers grants | `requireStaff` admits only a token whose `azp` is `openbank-admin-ui`, that carries no `ROLE_API`, reports strong authentication (MFA) via `StaffIdentities`, carries a stable person identity, and holds the required catalogue role in scope via `CatalogScopeRoleMapper`. Anything else is `CatalogForbiddenException` (403). | `PassportGrantResource` |
| E1 | One person both proposes and approves a grant | Four-eyes is enforced twice. The table constraint `approved_by <> proposed_by` rejects the row, and `approve_passport_grant` only updates `WHERE proposed_by <> p_actor`. | `PassportPermitFenceTest` (`only a distinct staff person can activate a proposal for issuance`) |
| S2 | A caller other than account-service obtains an account admission | `requireAccountClient` requires `azp` = `openbank-account` and `preferred_username` = `service-account-openbank-account`, in addition to `ROLE_API`. Any other client is refused with 403. | `PassportAccountAdmissionResource` |
| T1 | An admission races a revocation and is issued against a revoked grant | `admit_passport_account`, `consume_passport_account_permit` and `revoke_passport_grant` all lock the same `passport_grants` row `FOR UPDATE`, so the two operations are serialised. Whichever takes the lock first wins; a revoked grant issues no new permit. | `PassportPermitFenceTest` (`revocation wins when it owns the grant row first`, `consumption wins and only the exact operation replays after revocation`) |
| T2 | A permit is reused for a different operation, party or revision | Permits are unique on `(operation, operation_id)` and are consumed once (`consumed_at`). A replay must match the stored operation, party, revision and `binding_digest`; a mismatch is refused. | `PassportPermitFenceTest` |
| R1 | An exact retry after revocation is mistaken for a new admission | The only post-revocation path returns the original immutable receipt for an already consumed permit. It never issues a new permit. A receipt lookup cannot consume an issued permit. | `PassportPermitFenceTest` (`receipt lookup cannot consume an issued permit and remains readable after revocation`) |
| I1 | Staff personal data spreads into grant rows and the lifecycle stream | Grants store a name-based UUID (`UUID.nameUUIDFromBytes` over the person identity), never a name or e-mail. The V18 snapshot carries no staff identifiers. | `PassportGrantResource` |
| T3 | A downstream reader acts on a rolled-back or stale grant | V18 writes each lifecycle change to `catalog_outbox` in the same transaction as the grant change. Readers only ever see committed states. Admission never consults a reader. | `PassportPermitFenceTest` (`independent catalog readers converge across restart and replay without observing a rolled back grant`) |

## Loan commitments on FOS routes (ADR-0380 C3)

`PassportCommitmentResource` (`/api/v2/internal/passport-commitments`: admit, receipt, route) extends
the same permit ledger to loan signing (`SIGN`) and disbursement (`DISBURSE`).

| # | Threat | Mitigation | Evidence |
|---|---|---|---|
| S3 | Another machine client, including account-service, signs or disburses a loan | `requireLendingClient` requires `azp` = `openbank-lending` and `preferred_username` = `service-account-openbank-lending`, in addition to `ROLE_API`. Any other client is refused with 403. | `PassportPermitFenceTest` (`account principal cannot admit a loan or read its receipt`) |
| T4 | A commitment is admitted on a route or product other than the one granted | `admit_passport_commitment` locks the grant row (`FOR UPDATE OF g`) and requires the bank, establishment, host country, channel, customer segment, pack-set digest, revision, revision content hash and configured loan `schema_id` to match before delegating to the shared admission. The shared admission still checks approval, revocation, the effective window, live subject evidence and the permit binding. | `PassportPermitFenceTest` (`only exact consumed loan operations return receipts`) |
| T5 | A revocation and a loan admission race | Both serialise on the same grant row. A revocation that wins prevents the admission; an admission that wins keeps only its exact receipt. | `PassportPermitFenceTest` (`revocation that owns the grant prevents a new loan admission`, `loan admission that owns the grant preserves only its exact receipt`) |
| T6 | Signing and disbursement share one permit, or an account operation reaches the loan path | `SIGN` and `DISBURSE` consume separate permits keyed by their own operation IDs. `admit_passport_account` now admits only `OPEN`/`ACTIVATE`, and `admit_passport_commitment` only `SIGN`/`DISBURSE`. | `PassportPermitFenceTest` |
| I2 | The route read leaks grants or admits something | The route read returns route fields only for an approved, unrevoked FOS grant with live subject evidence for that party and revision. It neither issues nor consumes a permit, and the receipt read never consumes one. | `PassportPermitFenceTest` (`only an approved live route for the exact verified subject and revision is returned`) |
| T7 | A refused loan commitment is later admitted for the same command, for example after new subject evidence arrives, so the lending side's terminal decision and the catalogue disagree | V20 retains each exact refusal in `passport_commitment_refusals` under the grant lock. `admit_passport_commitment` refuses any later attempt with the same operation, operation ID, grant, party, revision and binding. The response carries `X-FOS-Decision: refused` only for a retained refusal, so lending can tell a definitive refusal from a transient one. A route mismatch is not retained and stays retryable. | `PassportPermitFenceTest` (`an exact refusal does not become an admission when evidence arrives later`) |
| T8 | A FOS receipt or permit authorizes a BRANCH commitment, or the reverse | V21 passes the requested mode into `admit_passport_scoped_operation` and `admit_passport_commitment`, and refuses unless it equals the locked grant's `mode`. Establishment and route are matched under the same lock, so a FOS receipt cannot be replayed as a BRANCH one. | `PassportPermitFenceTest` (`revocation that owns the grant prevents a new loan admission`, `loan admission that owns the grant preserves only its exact receipt`, `only exact consumed loan operations return receipts`; each runs for FOS and BRANCH) |

## Account booking context on the admission receipt (ADR-0380 B2)

V22 makes the consumed account admission receipt the only source of the booking context that
account-service freezes (`/api/v2/internal/passport-account-admissions/context`).

| # | Threat | Mitigation | Evidence |
|---|---|---|---|
| T9 | A caller chooses or alters the bank, establishment, host country or mode an account is booked under | The context is read only from the exact consumed permit, matched on grant, operation, operation ID, party, revision and binding, under the named account-service identity. A request with any other binding, or before consumption, answers 404. Callers supply only the grant reference. | `PassportPermitFenceTest` (`receipt lookup cannot consume an issued permit and remains readable after revocation`; runs for FOS and BRANCH) |
| T10 | A grant's booking scope is edited after a receipt was issued, so a later read reports a different context | `trg_preserve_passport_booking_scope` rejects any update to bank, establishment, host country, mode, offering, channel, segment or pack-set digest on `passport_grants` (SQLSTATE 23514). | `PassportPermitFenceTest` (same test: an update to `bank_id` is refused with SQLSTATE 23514; the other seven fields are covered by the trigger, not by a test) |
| T11 | An account is admitted in a host country the offering is not marketed in | The redefined `admit_passport_account` also requires the grant's host country in the offering's `market.countries` before it issues or consumes a permit. | `PassportPermitFenceTest` (`account admission is refused when the offering is not marketed in the host country`: 409 and no permit row, for FOS and BRANCH) |
| R2 | A receipt context disappears after revocation, leaving recovery unable to prove its booking | The context read, like the receipt read, stays available for an already-consumed permit after revocation and never consumes one. | `PassportPermitFenceTest` (same test, read after `revoke`) |

## Grant reads and the admission dry run (admin-UI U2)

`PassportGrantReadResource` adds `GET /api/v2/passport-grants`, `GET /api/v2/passport-grants/{grantId}`
and `POST /api/v2/passport-grants/simulate`. All three are reads for catalogue viewers
(`ROLE_VIEWER`, `ROLE_OPERATOR`, `ROLE_ADMIN`, `CATALOG_SCOPE_READ` or `CATALOG_SCOPE_PUBLISH`); none
needs author or publish authority to be called, and a machine `ROLE_API` token alone is refused.

| # | Threat | Mitigation | Evidence |
|---|---|---|---|
| T12 | The dry run issues, consumes or refuses a permit, so "asking" changes what a real admission later decides | The simulator reads through `PassportGrantReadRepository`, which runs plain SELECTs only. It never calls the V17-V22 admission functions and takes no row lock. | `PassportGrantReadSimulateContractTest` (`simulation writes no permit, refusal, outbox or grant row`: row counts of permits, refusals, outbox and grants unchanged) |
| T13 | The dry run says "admit" where real admission refuses, or the reverse, and an operator acts on it | The decision is a framework-free restatement of the SQL predicates (`PassportAdmissionSimulator`), each annotated with the condition it mirrors. Its best answer is `ADMIT_IF_SUBJECT_EVIDENCE`, never an unconditional admit. A parity test runs the real functions (in a rolled-back transaction, for a party holding live evidence) and the simulator over the same fixtures and requires identical outcomes, with both outcomes present. | `PassportGrantReadSimulateContractTest` (`simulation and real admission agree on every fixture`) |
| I3 | Any catalogue reader sees who proposed, approved or revoked a grant, why, and the evidence reference | Grant reads are redacted by default: `evidenceRef`, `proposedBy`, `approvedBy`, `approvalReason`, `revokedBy` and `revokeReason` are null and `decisionEvidenceIncluded` is false. The full record goes only to the same staff gate the grant write endpoints use (Admin UI client, no `ROLE_API`, MFA, a stable person identity, no service or agent account), and only when that token also holds catalogue PUBLISH or an approval authority, re-derived from its scope claim (`PassportGrantEvidenceAccess`). The rule applies to both list and detail. | `PassportGrantReadSimulateContractTest` (one test per tier: catalogue reader, publisher without MFA, machine token with publish scope, publisher outside the Admin UI client, all redacted; strongly authenticated staff publisher, full) |
| I4 | The dry run becomes a KYC-evidence oracle: a reader probes whether a person has verified subject evidence for a grant, and until when, by varying the party and evaluation time | The dry run takes no party at all and never reads `passport_grant_subject_evidence`. That check is always `NOT_EVALUATED`, and `evaluationTime` only reaches grant and revision columns, never per-party data. | `PassportGrantReadSimulateContractTest` (`the dry run is not a subject-evidence oracle`: the response is byte-identical before and after the party's evidence row is deleted, while real admission flips from admit to refuse) |

Residual: the dry run does not model an exact-operation replay or a retained commitment refusal
(both keyed by an operation id the dry run does not take), and it reads the revision's current
state even for a past `evaluationTime`.

## Canonical country-pack manifests

| # | Threat | Mitigation | Evidence |
|---|---|---|---|
| T14 | A grant names an arbitrary digest or a digest approved for another market scope | `approve_passport_grant` and the permit-insert fence require an approved manifest whose bank, establishment, host, mode, offering, channel, segment and digest all match exactly. | `CountryPackGrantAdmissionIT`, `CountryPackManifestIT`, V30 `approved_country_pack_scope` |
| T15 | A maker approves their own manifest or an approved snapshot is edited | Manifest approval requires a distinct actor; the V29 trigger rejects every update or deletion after approval. | `CountryPackManifestIT`, V29 `preserve_approved_country_pack` |
| T16 | Serialization differences, Unicode normalization or a second hash family change the approved identity | The pack-set digest is the ADR-0394 D7 `GovernedArtifact` `envelopeHash` under `governed-rfc8785-v1`; every pack reference lives in the payload (covered by `contentHash`) and names the referenced artefact's `envelopeHash`. A pack id may appear once per manifest. An independent Python/hashlib golden pins the result; Unicode is not normalized. | `CountryPackManifestTest` |
| T18 | An expired or not-yet-effective approved pack still admits | `effective_from`/`effective_until` are columns copied from the envelope at insert, immutable under the V29 trigger, and `approved_country_pack_scope` requires the instant inside `[effective_from, effective_until)` for grant proposal, grant approval, permit insert, first consumption and the admission simulator. | `CountryPackConsumptionMigrationTest` |
| T17 | A corrupt or historically unreadable snapshot activates a grant | Approval reads fail closed on non-canonical or altered snapshots; SQL activation requires a persisted approved exact-scope row. | `CountryPackManifestIT`, V30 permit fence |
| T19 | An unsigned manifest, a signature made by an untrusted key, or an unknown pack reference reaches approval | Proposal and approval call `CountryPackAdmission`: real Ed25519 verification of the UTF-8 governed envelopeHash uses only the configured trusted public key, and every exact id/version/envelopeHash tuple must resolve in the domain-owned registry. Missing trust or registry configuration fails closed. V29 requires the verified signature and registry evidence at approval and SQL admission; it is not a substitute for the JCA check. | `CountryPackAdmissionTest`, `CountryPackManifestIT` |

Residual: deployments must provision the publish public key and exact domain-pack registry; without either, new proposals fail closed. Pack activation remains outside this slice.

## ML-DSA-87 half of product IR revision signatures (ADR-0403 D5)

`publish-ir` can add an ML-DSA-87 signature next to the classical IR revision signature
(ADR-0352), over the same revision identity envelope. It sits behind
`openbank.catalog.ir-signing.format`, default `classical`, so deployed behaviour is unchanged
until an operator flips it. The ML-DSA key is an OpenBao Transit `mldsa-87` key (OpenBao 2.7.0+),
non-exportable, with the same custody as the classical key.

| # | Threat | Mitigation | Evidence |
|---|---|---|---|
| PQ1 | A wrong-type or swapped Transit key signs, and a half that verifies under nothing is persisted | The signer checks every half locally before returning it: exactly 4627 bytes, and it must verify under the ML-DSA-87 public key from configuration. At boot, `format=dual` signs a domain-separated probe and verifies it the same way, which proves the key type with a sign-only policy. | `IrMlDsaSigningTest` |
| PQ2 | A verifier trusts whatever ML-DSA key a signature names | Library control, no consumer wired yet (#18533): `DualIrSignatureVerifier` looks keys up only in its configured trusted set and refuses any key that is not ML-DSA-87. A half under an unknown key, or under a known name holding a different key, is BROKEN. | `IrMlDsaSigningTest` |
| PQ3 | The ML-DSA half is stripped from a dual revision so that only the classical half is checked | Library control, no consumer wired yet (#18533). Key marker: `format=dual` requires a FRESH classical key listed in `dual-required-key-ids` and not in `legacy-key-ids`. A verifier reports a classical-only signature under that key as BROKEN. Data-derived: once a product has a dual revision, any later classical-only revision of that product is BROKEN, whatever the configuration. The stored row is immutable (V16 trigger), so the half cannot be removed in the database. | `IrMlDsaSigningTest`, `IrPublishDualContractTest` |
| PQ4 | Turning the format on breaks older revisions | Revisions signed before the cutover, under the legacy key and with no earlier dual revision, still verify as classical. | `IrMlDsaSigningTest` |
| PQ5 | A misconfigured dual deployment publishes classical-only revisions | Boot is refused for `format=dual` when signing is disabled, when the classical key is not the marker or is a legacy key, or when the configured public key is missing or not ML-DSA-87. When the dual format is on, a failure of either half refuses the publication. | `IrSigningFormatTest` |

Residual: the catalog EMITS dual signatures; no consumer ENFORCES them yet. Billing, interest
and simulation still verify only the classical half, their shadow copies do not store the ML-DSA
half, and no trusted ML-DSA key is configured for them. Until that is wired (#18533), the half
protects the catalog's stored evidence and any verifier that reads it, not the consumers' shadow
comparison. When a consumer is wired, the key marker (`dual-required-key-ids`, from configuration)
is its mandatory control: the `ObservedIrMlDsaCutover` ratchet is in memory, empty on every boot,
so a restart forgets the cutover. A consumer with a store should derive the cutover from that store
(the lowest revision number per product carrying an ML-DSA half). A revision with no signature at
all is `BROKEN_UNSIGNED`.

## Publish simulation gate on product IR revisions (ADR-0352 §11.4, phase 5)

`publish-ir` simulates every IR revision before signing it. The catalog generates a deterministic
synthetic portfolio (seed derived from the offering and both revision hashes, size and one-year range
fixed server-side) and replays it under the effective published revision and under the candidate.
The verdict, plus the checker's acknowledgement when the gate requires one, is stored in
`catalog_publish_simulation_evidence` in the publishing transaction (V26).

| # | Threat | Mitigation | Evidence |
|---|---|---|---|
| G1 | A reprice that moves existing contracts is published without anyone confirming the moves | For a revision with an `onParameterChange` hook, any changed holding requires `simulationAcknowledgement` and the preview's `reviewSha256` as `simulationReviewSha256`. Missing evidence returns 422 `PRODUCT_SIMULATION_ACKNOWLEDGEMENT_REQUIRED`; a digest mismatch returns 409 `PRODUCT_SIMULATION_STALE` before signing. The digest covers the candidate and baseline, portfolio, replay range and canonical diff. A revision for new contracts only needs one when outcomes differ or materiality is crossed. The acknowledging actor is the authenticated checker, never a request field. | `RevisionPublishGateContractTest`, `PublishSimulationGateTest` |
| G2 | The caller weakens the gate by choosing a small or favourable portfolio | The request carries no portfolio. Seed, size and range are derived server-side; the same inputs always give the same portfolio and verdict. | `PublishSimulationGateTest` |
| G3 | A revision whose simulation does not conserve money (an interpreter defect) is published | A verdict with `valid=false` is refused with 422 `PRODUCT_SIMULATION_INVALID`, even with an acknowledgement. The V26 table also has `CHECK (valid)`. | `RevisionPublishGateContractTest`, `PublishSimulationGateTest` |
| G4 | Evidence computed against one baseline is used after another revision became effective | Under the offering's row lock, the publishing transaction reads again the published revision effective at the draft's start (`effectiveFrom`, or now), the one the publication supersedes, and refuses with 409 `PRODUCT_SIMULATION_STALE` if it is not the verdict's baseline. Evidence binds to the exact candidate hash and baseline revision and hash. | `RevisionPublishGateContractTest` |
| G5 | The evidence is edited or detached from its publication afterwards | One row per revision (`UNIQUE revision_id`), written in the same transaction as the publication; `CHECK` requires the acknowledgement whenever the verdict required one. A V26 trigger refuses every UPDATE and DELETE of a recorded row, whatever the client. The repository port itself refuses to publish an IR-bearing revision without evidence of that same revision, so a future caller cannot skip the gate. | `RevisionPublishGateContractTest` |
| G6 | Publish or preview requests exhaust the replica's memory (each runs a year-long replay) | The gate's portfolio is fixed server-side (250 holdings, one year; measured ~1-3 MB live, ~1 GB short-lived allocation per run), and every replay takes a permit from the replica's single replay pool (`ReplayPermits`, shared with backtest and explain). With no permit free the request answers 429 with `Retry-After`; it is never queued. | `PublishSimulationGateTest`, `RevisionPublishGateContractTest` |

Residual: the synthetic portfolio is a model, not the bank's real book, so "identical" means
identical over that model. The gate's replay runs on the publish request (about 91,000 holding-days)
and is not counted against the backtest permits.

## Statutory product terms from jurisdiction packs (ADR-0405)

A pack schema may declare `legalBinding` in `pack.json`; the banking `statutory-protection` v1 schema
does. Every draft write and every publish then checks the offering's market countries and prices
against the jurisdiction packs bundled into the image from `openbank-libs/governance/legal-process`.
`GET /api/v2/offerings/{id}/legal-terms` is a `catalog.read` view of those terms for product studio.

| # | Threat | Mitigation | Evidence |
|---|---|---|---|
| L1 | A product owner publishes a fee on a product the law makes fee-free | The pack's requirement (`protected-account-fees`) drives a price rule; a non-zero FEE (or an unclassified AMOUNT) outside the exempt cadence is refused with 422 at create, at update and again at publish, so a row that bypassed the write path still cannot become pinnable. | `ProtectedAccountCatalogPackResourceTest`, `LegalBindingTest` |
| L2 | The product is offered in a market whose law has no such product (SK, DE per ADR-0395) | Every market country must have a pack carrying `protected-account-link`; no pack, or a pack without it, refuses the write and the publish. An empty market is refused too. | `ProtectedAccountCatalogPackResourceTest` (`SK`), `LegalBindingTest` |
| L3 | Studio shows terms from a different pack than the one enforced | One source: the same bundled JSON feeds the rule and the read view, with the pack revision and its manifest SHA-256 in the response. The copy is produced by `processResources`, never committed. | `ProtectedAccountCatalogPackResourceTest` (`packRevision`, `packSha256`) |
| L5 | A credit facility (overdraft) is attached to a protected account | Pack list `protected-account-credit-facilities: forbidden` drives an attribute rule; `features.overdraft: true` is refused with 422 at create, update and publish; the schema's closed `features` object offers no other credit facility. | `ProtectedAccountCatalogPackResourceTest` (overdraft cases), `LegalBindingTest` |
| L6 | A product is published against law that is still under review | `refusePublishInPackStates: [design]`: publish is refused while any market country's pack is in `design`; drafts stay editable. | `ProtectedAccountCatalogPackResourceTest` (`design-state`), `LegalBindingTest` |
| L4 | A malformed binding silently binds nothing | `ClasspathLegalTerms` is `@Startup` and parses in its constructor; an unknown role or cadence, or a rule with no requirement, fails boot. | boot of every `@QuarkusTest` |
| L7 | A caller opens under the wrong product because the qualifying list is short or one entry was picked | `GET /api/v2/qualifying-offerings` (`catalog.read`) returns every match and never picks. Candidates are selected in SQL by market and declared capability; one that declares the capability but cannot be mapped fails the read, and one that does not declare it is never loaded, so it cannot deny the read either. | `QualifyingOfferingsResourceTest` |

Residual: the legal-terms read discloses only pack content that is already public in this
repository. A pack-only change redeploys the catalog (`auto-deploy.yml` push paths list the pack
JSON). The usage-fee rule (`same-as-source-account`) is per debtor and is NOT enforced by the
catalog; it binds the opening (ADR-0405, slice 2 and billing).

## Residual risk / follow-ups
- **No subject-evidence writer exists yet.** `admit_passport_account` requires an unexpired row
  in `passport_grant_subject_evidence`, and nothing in this change writes one. In production,
  every new admission is therefore refused. That is fail-closed by design until the evidence
  publisher (C4) lands.
- **BRANCH account operations are refused.** `admit_passport_scoped_operation` refuses `OPEN` and
  `ACTIVATE` in BRANCH mode. Account booking on a branch needs the separately approved branch
  ledger path (B2).
- **Nothing writes subject evidence yet.** Lending calls the commitment endpoint (#16539, #16587).
  It still admits nothing without a subject-evidence row, which nothing writes yet.
- **BRANCH loan commitments are admitted by the catalogue but not executed.** Lending refuses branch
  origination and commitment execution at normal runtime until B2 provides branch-aware booking.
- Consumers of the V18 grant lifecycle stream are not enabled yet. Until one is, the outbox rows
  wait unconsumed. They are not on the admission path, so they admit nothing.

Rollback: revert the account-service consumer first, then this service. The Flyway migrations are
forward-only once applied. Preserve approval history and consumed permits.
