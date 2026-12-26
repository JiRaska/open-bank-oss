# Operational resilience service

This service provides the foundation for entity-scoped operational resilience workflows.
Entity grants are proposed, independently approved with strong authentication, and can be
revoked. Each state change and its audit event are committed together; requests are denied
when the caller's grant is missing, expired, or revoked.

The service publishes committed events through a transactional outbox. Publication is not
proof of durable audit receipt: sent records are retained until independent reconciliation is
available. The initial deployment configuration is deliberately inactive until its identity,
Kafka, database, audit, and operating controls have been provisioned and verified.

## Regulatory regime evaluation

Authorized staff can publish signed regime packs and separately signed institutional fact
snapshots. A proposal binds a pack version and hash to an entity, establishment and arrangement,
with an independently approved effective interval. Activation and rollback preserve the earlier
revision history. Signed input is validated against the closed scope vocabulary and independently
configured trust roots. Scope is evaluated for each regime, including missing and conflicting
facts and incompatible signed requirements. Each persisted evaluation has one atomic audit outbox
event identifying the verified actor and exact retained result hash; identical retries return the
original record. Scoped collection reads use bounded keyset pagination. Production pack and source
keys and their independent regulatory qualification are provisioned outside the repository.

## Business impact assessment revisions

Business impact drafts record impact bands, recovery targets and a referenced dependency graph.
A submitted revision retains its maker's natural-person and account identifiers. Approval requires
an independently authenticated person with strong authentication; the approved revision retains
both approver identifiers and time. The database refuses content and impact-band edits after
submission. Draft band changes advance the optimistic row-version token. Submission and approval
produce versioned audit events in the same transaction as the state transition. Approving a
replacement supersedes the function's previously approved revision in that same transaction and
records `bia.supersede`. A submitted revision older than the approved one (a lower revision of the
same assessment, or an assessment created earlier) is refused. The complete graph persistence and
scoped graph verification, data-dependent RPO and authenticated BIA routes remain in the F06
backlog.

## Third-party providers and arrangements

The registry stores provider identity separately from contractual arrangements. A provider
revision records the legal name, optional Party Service link, parent provider, identifiers,
aliases, evidence reference and a half-open validity window. Provider revisions, identifiers
and aliases are immutable after insert. Identifiers and aliases are written in the same
transaction as their revision. A later correction is a new revision, and validity windows
for the same provider must not overlap. Exact identifier collisions across providers are
review candidates, not automatic merges.

An arrangement is scoped to one entity and establishment. Its revisions move only through
DRAFT, SUBMITTED, APPROVED, ACTIVE and TERMINATED. Submission records the maker. Approval
requires a different independently authenticated person and resolved ICT, outsourcing and
intra-group classifications. The database refuses skipped transitions and content edits after
submission, and at most one revision of an arrangement can be ACTIVE. Each accepted state
change writes `arrangement.submit`, `arrangement.approve`, `arrangement.activate` or
`arrangement.terminate` to the audit outbox in the same transaction. The audit consumer
accepts those event types together with the BIA and regime events already documented for
this service.
