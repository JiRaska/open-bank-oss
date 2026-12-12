# Quarkus 4 platform port — openbank-regulatory-obligations-watcher

The 2026-12-09 Quarkus 4 port moves this service's Jackson databind, core, module and YAML APIs
to Jackson 3 and aligns reactive client types with Vert.x 5. Jackson annotations remain unchanged.
Endpoint paths, request and response contracts, caller roles, OPA grants, event names, persistence
schemas and stored data are intentionally preserved.

The compatibility controls are the existing module tests, Quarkus augmentation, negative
authorization tests and contract replays. Residual risk is a serialization or client-behavior
difference not covered by those controls. Rollback is to revert the platform port.
