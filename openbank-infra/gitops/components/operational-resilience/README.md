# Operational resilience deployment

This directory is an inactive deployment foundation. It is not referenced by an Argo CD Application.
The namespace starts with default-deny network policy. The Kafka topic uses the existing sandbox
cluster's topology. Production replication and retention require an approved environment profile.

Before activation, deliver a signed and attested fast-jar image, a CNPG cluster with tested restore,
scoped workload identity and secrets, TLS, a service-specific OPA bundle, restrictive network rules,
metrics and alerts, a Deployment and Service, and an Argo CD Application. Activate only after the
service's authenticated API and its authorization tests are complete.

Discovery activation is staged with the component: `admin-ui-discovery.yaml` creates the namespace
RoleBinding and an optional ConfigMap in the admin-ui namespace. Once both resources are reconciled,
roll the admin-ui Deployment so its optional `OPENBANK_OPTIONAL_NAMESPACES` environment value is
loaded. Before the ConfigMap exists, the existing discovery scope is unchanged. Check the discovery
snapshot is complete and the workload is visible after the rollout. When decommissioning, remove
that ConfigMap and roll admin-ui before removing the namespace.

Audit event topic, retry topics, DLQ, producer identity and audit-service consumer ACLs are
declared for this component. Enable the audit consumer only after the topics, mTLS credentials,
permissions, monitoring, replay procedure, and matching audit-service image are deployed and
verified. The configured retry and DLQ retain failed records for operational recovery; neither
Kafka acceptance nor an outbox SENT state confirms durable audit receipt. Independent receipt
reconciliation remains a prerequisite for retention cleanup and production qualification.
