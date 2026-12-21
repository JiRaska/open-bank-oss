# Operational resilience deployment

This directory is an inactive deployment foundation. It is not referenced by an Argo CD Application.
The namespace starts with default-deny network policy. The Kafka topic uses the existing sandbox
cluster's topology. Production replication and retention require an approved environment profile.

Before activation, deliver a signed and attested fast-jar image, a CNPG cluster with tested restore,
scoped workload identity and secrets, TLS, a service-specific OPA bundle, restrictive network rules,
metrics and alerts, a Deployment and Service, and an Argo CD Application. Activate only after the
service's authenticated API and its authorization tests are complete.
