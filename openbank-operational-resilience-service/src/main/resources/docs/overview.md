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
