# Compliance

> **Money-path classification:** `openbank-analytics-sink` is **NOT** a money-path service (it is absent from `rules.yaml: money_path_services`). It is a downstream, asynchronous analytics consumer with no role in any payment/settlement path. It does, however, hold a long-lived (10-year) PII-masked, pseudonymous store, so it is firmly in **GDPR + data-governance** scope, and it implements the analytics regulatory hardening of [ADR 0023](../../../../docs/adr/0023-analytics-regulatory-hardening.md) (CNB/EBA/DORA/GDPR/BCBS 239 findings).

## Regulatory framework

| Regulation | Relation to this service | Implementation |
|---|---|---|
| **GDPR** | 10-year PII-masked pseudonymous warehouse plus 90-day MCP access facts; right to erasure | `PayloadMasker` (mask at sink, Art. 25); strict MCP projection + per-party Vault HMAC; `ErasureService` + crypto-shred (Art. 17); residency guard (Art. 44) |
| **DORA** (Reg. (EU) 2022/2554) | ICT resilience, monitoring, RPO | freshness telemetry, consumer-group-lag alert (`AnalyticsSinkConsumerBacklog`), metrics/alerting, reconciliation evidence, runbooks |
| **AMLD** | Analytics retains AML-relevant records under statutory hold | `RetentionPolicies` refuse erasure for AML-held categories (Art. 17(3)(b)); 10-year bronze floor |
| **PSD2** | No direct PSD2/Open-Banking surface | analytics is internal-only; no TPP access |
| **NIS2** | Network & info security | mTLS in-cluster, security headers (CSP/HSTS/X-Frame-Options), role-gated REST, JSON audit logs |
| **BCBS 239** | Risk-data aggregation: accuracy, completeness, timeliness | reconciliation vs source-of-record, dead-letter quarantine (no silent gaps), point-in-time `silver_as_of` |
| **CNB/EBA findings** | The 9 regulatory findings on the analytics layer | addressed feature-by-feature in ADR-0023 (F1–F9, below) |

## ADR-0023 regulatory hardening (F1–F9)

| Feature | Topic | Implementation in this service |
|---|---|---|
| F1/F2 | Tamper-evidence | `record_hash` per bronze row + Merkle `integrity_anchors`, chained; authoritative copy in WORM (`S3WormArchive`, Object Lock COMPLIANCE) |
| F3 | Four-eyes recovery loads | `SensitiveReloadService` + `Proposal` state machine; self-approval ⇒ 409; `reload_proposals` trail |
| F6 | GDPR erasure | `ErasureService` + `VaultCryptoErasure` (crypto-shred) / refuse under hold |
| F7 | Schema governance | `SchemaGovernance` quarantines unknown/newer schema to DLQ when `strict` |
| F8 | Ingest freshness / RPO | `IngestFreshness` telemetry + `AnalyticsSinkConsumerBacklog` alert on consumer-group lag (readiness does not gate on event age) |
| F9 | Data residency | `DataResidencyValidator` startup guard (GDPR Art. 44) |
| — | Completeness | dead-letter quarantine + reconciliation against source of record |

## GDPR mapping

### Lawful basis (Art. 6)
- **Legitimate interest / legal obligation** — internal analytics, regulatory reporting and risk-data aggregation derived from events the bank already lawfully processes. No new collection occurs here.

### Data minimisation & by-design (Art. 5, Art. 25)
The masking rules (`PayloadMasker`, see Data) are applied to events stored in bronze, before the row is written; their `aggregateId` is a **pseudonym**. The warehouse is primarily a derived, masked store — not a second copy of raw customer data. Customer MCP records have a narrower boundary: their raw party UUID is present on the authenticated internal Kafka hop and is sent to Vault Transit for keyed HMAC derivation, but `McpChannelConsumer` refuses a projected warehouse row that still contains it. For these records, two deliberate raw-UUID exceptions remain: the sink-internal no-TTL `erased_subjects` compliance tombstone and the original record in the persistent-dependency-failure DLQ (30 days). Neither is a public report. Pseudonymous `party_ref` values remain personal data and are not described as anonymous.

### Data subject rights

| Right | Application |
|---|---|
| Access (Art. 15) | Requests are answered from the operational source services, which are the systems of record. |
| Erasure (Art. 17) | `POST /api/v1/analytics/erasure` → crypto-shred if erasable; **refused** with documented legal basis under AML/accounting statutory hold (Art. 17(3)(b)). For MCP, a verified-source `PARTY_ERASED` on `openbank.party.events` shreds the behavioural `MCP_PARTY` Transit key after writing its tombstone; the `PARTY` KYC hold is unchanged. |
| Restriction (Art. 18) | Achieved upstream; analytics is read-derived. |
| Portability (Art. 20) | N/A — analytics is not the system of record for personal data. |

### International transfers (Art. 44)
`DataResidencyValidator` aborts boot if the warehouse region is not on the allow-list (default `eu-north-1`, ADR-0175 §1). No personal data leaves the approved EU regions.

### Retention (Art. 5(1)(e))

| Data | Retention |
|---|---|
| `bronze_events` (log of record) | 10 years (floor; AMLD/accounting). |
| `backfill_audit`, `reload_proposals` | 10 years (evidence). |
| `integrity_anchors` | indefinite (tamper-evidence must outlive every record). |
| `dead_letter_events` | 1 year (operational, not the log of record). |
| `silver_mcp_tool_calls`, `gold_mcp_abuse_indicators` | 90 days (MCP access/per-party behavioural facts). |
| `erased_subjects` | no TTL (internal evidence preventing recreation of an erased pseudonym; raw subject UUID, never a public report). |
| `openbank.dlq.analytics-sink.analytics-events-in` | 30 days; holds the original record as the producer sent it, which may contain party identifiers, and requires restricted operator handling. |
| `openbank.dlq.analytics-sink.mcp-channel-in` | 30 days; original persistent-failure record may contain the raw party UUID and requires restricted operator handling. |

## DORA mapping (Reg. (EU) 2022/2554)

| Article | Topic | Implementation |
|---|---|---|
| Art. 9 | Identification | `BuildInfo` (gitCommit/buildTime/version) via `/api/v1/info` (openbank-libs). |
| Art. 10 | Detection | consumer-group-lag alert for a stalled sink; ingest freshness and dead-letter gauges; Prometheus metrics + alerting. |
| Art. 11 | Response & recovery | four-eyes backfill runbook; reconciliation evidence; RPO tied to the consumer-group-lag alert. |
| Art. 16/17 | Incident management & reporting | dead-letter visibility + audit/evidence tables. |
| Art. 28 | Third-party risk | all dependencies self-hosted (ClickHouse, Kafka, Vault, Apicurio); S3 Object Lock is the only managed primitive, S3-standard (cloud-agnostic, ADR-0027). |

## Data flows out

- → **BI tools (Metabase / Superset):** read governed masked/pseudonymous gold/silver results — no operational DB access; thresholded MCP abuse results can include `party_ref`, never the raw party UUID.
- → **WORM / S3 Object Lock (`eu-north-1`):** integrity anchors (hashes only, no PII).
- → **Vault/OpenBao Transit (required for MCP):** the raw party UUID is the HMAC input and key-name component; key material stays in Vault. Existing erasure operations also use Vault.
- → **Kafka MCP DLQ:** persistent dependency failures retain the original record, potentially including raw party UUID, for 30 days.

Raw party UUIDs are therefore **not** categorically absent from storage or transmission. Their permitted
scope is the authenticated internal Kafka hop, Vault derivation, the internal compliance tombstone and
the bounded DLQ exception above. MCP tool arguments, response bodies, IBANs and amounts are not added
to the channel fact. No personal data is intended to leave the approved EU region; deployment residency
and operator access still require environment-specific verification.

## Security controls

- ✅ AuthN: Keycloak OIDC (RS256 bearer).
- ✅ AuthZ: `@RolesAllowed` on every verb (`ROLE_ADMIN`/`ROLE_AUDITOR`/`ROLE_COMPLIANCE`); no `@PermitAll` mutations.
- ✅ Masking rules applied to events stored in bronze.
- ✅ Separation of duties: four-eyes maker-checker on recovery loads.
- ✅ Tamper-evidence: per-row hash + Merkle anchors in WORM.
- ✅ Data residency: startup guard.
- ✅ HTTP hardening: CSP, HSTS, X-Frame-Options DENY, nosniff, restrictive Permissions-Policy; CORS limited.
- ✅ No outbound load on operational databases (event-fed, no CDC).
- ⚠️ Adapter bindings (ClickHouse/Vault/S3/Apicurio) default to offline no-op in dev; the durable + WORM + Vault path must be explicitly enabled and verified per environment.
