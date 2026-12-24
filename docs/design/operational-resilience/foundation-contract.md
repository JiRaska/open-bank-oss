# Operational resilience service foundation contract

ADR-0411 F02 design, pending ADR merge and #20062 methodology. This contract specifies qualification cases for the future service and contains no production configuration.

## Boundary

The service owns arrangement, function, assessment and evidence metadata. Party identity, document contents, incidents and regulatory return transport remain owned by their respective services. Integrations use scoped APIs or versioned events. An unavailable source produces an explicit unknown or stale state and does not fabricate a finding of compliance.

## Invariants

- Legal-entity and establishment scope is derived from approved institutional records and enforced at the service boundary for every read, write and export.
- An approval identifies the approved aggregate revision and requires distinct maker and checker. Concurrent changes invalidate a pending approval.
- A successful state transition and its audit outbox entry commit in the same database transaction. Dispatch retries preserve the event identifier and consumers deduplicate it.
- Unknown applicability stays review-required. A country, language or provider location alone cannot establish regulatory applicability.
- Document data stays in its owning service. Stored evidence metadata contains source, version, retrieval time, classification and an authorized reference.
- Agent identities can propose findings but cannot approve, activate a pack or submit a return. Human decisions use ordinary authorization checks.

## Contract fixtures

| Scenario | Expected observation |
|---|---|
| Two operators approve the same revision concurrently | At most one transition, one state version and one audit event |
| Approver is the maker or lacks entity scope | Denied, no mutation and no success audit event |
| Aggregate changes after proposal | Approval is rejected as stale |
| Database commit fails after outbox insert | Neither transition nor outbox entry persists |
| Dispatcher retries after acknowledgement loss | One logical event is processed despite repeated delivery |
| Identity, document or telemetry source is unavailable | Source status is unavailable or stale, not compliant |
| Model provider is unavailable | Manual review and deterministic work remain available |
| Unauthorized entity accesses an evidence link | Denied by both metadata and document owner |
| Backup restored into isolated environment | State, revisions, pending outbox and audit trail reconcile |
| Multiple regimes apply to one arrangement | Independent regime decisions and citations are retained |

## Required delivery evidence

Implement OpenAPI first and provider contract tests for authenticated and denied paths. Exercise transaction and concurrency cases on PostgreSQL, CDI via Quarkus build, and the normal BFF entry point. Add threat model, backup and restore evidence, explicit operational ownership, runtime authorization policy, restricted data handling, service catalog and release registration, and fast-jar deployment. Verify a deployed environment before reporting the smoke test as passed. F02 remains open until its acceptance criteria and #20062 are met.
