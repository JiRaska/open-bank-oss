# Live governance allowlists

`GovernanceReadAdapter` reads two governance allowlists from the fleet's live
`rules.yaml` (via the same mount → URL → mirror chain as
`GovernanceRulesReadAdapter`, ADR-0164) instead of carrying compiled-in copies:

- `event_consumer_liveness/topic` — the Kafka topics whose consumer liveness
  the sentinel is expected to watch.
- `lineage_code_audit/edge` — the code-audit edges in scope.

Both lists fail open: an unreachable or unparsable source yields an empty
allowlist (the sentinel reports liveness absence rather than inventing
subjects), and the divergence is logged at WARN. A service entering or leaving
one of these lists is now a governance-rules change, not a code change here —
which is the point: the compiled mirror and the rules file could no longer
silently disagree.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.
