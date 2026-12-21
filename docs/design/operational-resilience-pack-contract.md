# Operational resilience regime pack contract (G02)

Proposed design for #20086, dependent on #20085 and #20063. The synthetic examples are test inputs, pending review and runtime qualification. They confer no regulatory or activation authority.

## Domain and publication boundary

Use `GovernedArtifact<RegimePackPayload>` and `GovernedArtifactVerifier` from `openbank-libs-domain`. New artifacts use the registered `governed-rfc8785-v1` hash profile. A versioned payload schema controls scope, requirement IDs and evaluation methods; a separate signed envelope binds artifact identity, effective interval, legal sources and approval under ADR-0394 D7. Retain the canonical payload bytes, content hash and envelope hash. Reject duplicate identity/version with changed content, unknown schema versions, unsupported operators, duplicate IDs and invalid source references before publication. Source revisions include source ID, authority, publication/version identifier, locator and content reference; citations point to immutable reviewed versions. No second regulator or entity directory is required.

The payload is composed of the following typed records, each with a closed schema. A regime can belong to a supranational, national, subnational or voluntary profile. The pack carries one authority/regime identifier; a portfolio can include multiple packs, including several packs within a country.

| Record | Fields |
|---|---|
| Profile | regimeId, authorityId, profileKind, scope, sources, requirements |
| Scope | institutionTypes, licenseTypes, supervisorIds, establishmentJurisdictions, activities, arrangementKinds, materialityCriteria |
| Requirement | regime-qualified requirementId, sourceRevisionIds, obligationNature, evaluationMethod, appliesWhen, trigger, deadlineRule, controlRefs, requiredEvidenceKinds, reportingSpecRef, interpretationRestriction |
| Scope facts | entityId, establishmentId, arrangementId, snapshotId, asOf, fact values with provenance and verification state |
| Activation | scope identifiers, artifact reference including envelopeHash, approval attestation, effective interval, recordedAt, predecessor reference |
| Outcome | regimeId, pinned artifact reference or absent, snapshotId, status, reason codes, missing/conflicting fact paths, source citations |

`obligationNature` distinguishes law, supervisory guidance and voluntary policy. `evaluationMethod` references a server-owned, versioned evaluator. Deadline rules carry trigger, amount, unit, calendar and timezone where applicable. No executable expressions, dynamic code, external network requests or model inference may enter evaluation. Authority-specific reporting and deadline calculators are resolved from reviewed registered ports; absence of a required port produces review-required evidence.

## Evaluation and replay

The evaluator takes an explicit reference instant, immutable verified fact snapshot, candidate regime IDs and matching recorded activations. It does not read the wall clock or persistence directly. Scope conditions are a bounded conjunction of typed membership predicates across distinct fact dimensions. A field in a predicate list may accept several alternative values. Empty lists and unknown field names are invalid. An omitted dimension is unconstrained. Predicate equality uses exact canonical codes from the approved fact vocabulary, never labels, locale, currency or vendor domicile. A fact is either verified with one canonical value or unavailable/conflicting. An unavailable or conflicting constrained fact yields `REVIEW_REQUIRED`, including when another constraint is definitely false; in the absence of uncertainty, any false condition yields `NOT_APPLICABLE` and all true conditions yield `APPLICABLE`.

A missing, inactive, expired, unverified or ambiguous active artifact gives `REVIEW_REQUIRED` with its corresponding reason, even when other regimes can be evaluated. Only a verified artifact with one authorized activation covering the instant may produce an applicable or not-applicable status. Activation intervals are half-open in explicit instants; local-date rules are normalized with their signed timezone and end semantics. Canonical output order is regime ID and requirement ID. Repeated evaluation against identical snapshots and pinned artifacts produces identical output; later source revisions and activation rollbacks never rewrite earlier results. Cross-regime incompatible legal outcomes retain each regime's scope conclusion and create a separate review-required conflict with both requirement IDs and evidence; do not aggregate into one compliance score or choose whichever deadline appears stricter.

## Proposed API operations

All paths below are relative to `/api/v1/entities/{entityId}/establishments/{establishmentId}/arrangements/{arrangementId}`. The implementation is published with the service OpenAPI contract.

| Method and route | Contract |
|---|---|
| POST /regime-packs | Publish a signed immutable regime pack under the configured pack trust root. |
| POST /regime-fact-snapshots | Publish a signed institutional fact snapshot under the separately configured source trust root. |
| GET /regime-packs/{id}/versions/{version} | Authorized metadata and pinned content/envelope hashes, source citations and valid interval |
| POST /regime-packs/{id}/activation-proposals | Expected current activation revision, exact artifact reference, scope, interval, rationale and idempotency key. Returns immutable proposal ID and revision. |
| POST /regime-packs/{regimeId}/activation-proposals/{id}/approvals | Expected proposal revision, hash and decision. Checker must differ from maker and hold required compliance/legal entity-scoped authority. Approval does not activate. |
| POST /regime-packs/{regimeId}/activation-proposals/{id}/activations | Approved proposal, expected current scope revision and hash, idempotency key. Separate strong-auth authorized activation; verify signature and attestation and commit with audit outbox. |
| POST /regime-packs/{regimeId}/activation-proposals (rollbackOf set) | Same approval and activation protocol. Reference retained predecessor, new effective interval and reason; preserve historical records. |
| POST /regime-evaluations | Authorized entity/establishment/arrangement references, immutable input snapshot ID and reference instant. Return persisted evaluation ID, per-regime outcomes, conflicts, snapshot and pack provenance. |
| GET /regime-evaluations/{id} | Read immutable decision/evidence under original entity scope. |

Entity scope is verified in server authorization and data access for every request and relationship. Actor identity is obtained from the authenticated principal. System and agent principals can request allowed evaluations and suggest proposals, never approve or activate. Stale revision, overlapping active intervals and conflicting reuse of an idempotency key return 409. Invalid payload or effective date returns 400, unauthenticated 401 and unauthorized 403. No data from unrelated entity scopes is included in responses; opaque IDs do not authorize access. Lock the scope activation key or use an equivalent transaction constraint to prevent concurrent overlapping activations. A successful activation and its outbox record commit atomically.

## Golden cases and qualification

See [synthetic applicability fixtures](fixtures/operational-resilience/regime-evaluation.json). These are fictional profiles and identifiers. The expected records are business-oracle examples, independent of production legal rules. The runtime suite must additionally validate closed-schema rejection, signature/hash verification, unknown profile, mismatched source revision, stale maker/checker approval, overlapping concurrent activations, cross-entity reads/writes, agent denial, rollback with historical replay, and activation/outbox atomicity against a real database. Approval, legal interpretation and production source verification remain separate deliverables.

## Implementation boundary in the G02 draft

The runtime provides signed pack publication and separate institutional fact-snapshot publication, scope evaluation, person-bound proposal/approval/activation and historical rollback, and immutable evaluation persistence. The bundled payload schema rejects arbitrary expressions and unknown fields. Separate configured trust keyrings validate pack envelopes and source snapshot signatures. Each authenticated REST route includes entity, establishment and arrangement in its path. The current entity grant is read before OPA and locked/rechecked in the transaction for writes; a missing or expired grant refuses the operation. Proposal, approval and activation events commit with the corresponding state change on the same PostgreSQL connection. An activation is a new revision; a rollback approves and appends an earlier exact signed pack as a new effective revision. Earlier decisions remain queryable. The secured OpenAPI routes reflect this scoped implementation. Production trusted keys, independently approved regulatory sources, operational grant provisioning and deployment approval remain go-live prerequisites.
