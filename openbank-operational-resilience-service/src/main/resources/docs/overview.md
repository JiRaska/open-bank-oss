# Operational resilience service

This service provides the foundation for entity-scoped operational resilience workflows.
Entity grants are proposed, independently approved with strong authentication, and can be
revoked. Each state change and its audit event are committed together; requests are denied
when the caller's grant is missing, expired, or revoked.

The service publishes committed events through a transactional outbox. Publication is not
proof of durable audit receipt: sent records are retained until independent reconciliation is
available. The initial deployment configuration is deliberately inactive until its identity,
Kafka, database, audit, and operating controls have been provisioned and verified.
