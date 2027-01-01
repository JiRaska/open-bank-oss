# 02 — Architecture

## Current module boundary

```mermaid
flowchart LR
  Service[Quarkus service] --> Runtime[openbank-libs-runtime]
  Runtime --> Domain[openbank-libs-domain]
  Finance[openbank-libs-finance] --> Domain
  Fincrime[openbank-libs-fincrime]
  Restriction[openbank-libs-restriction] --> Domain
  Legacy[openbank-libs compatibility umbrella] --> Runtime
  Legacy --> Domain
  Runtime --> DocsResource[DocsResource /q/openbank/docs]
  DocsResource --> DocsCatalog[DocsCatalog and ClasspathMarkdownLoader]
  DocsCatalog --> ServiceDocs[service JAR docs/*.md]
```

`openbank-libs-domain` contains shared domain primitives and ports. Its build file documents the framework boundary; it must not import Quarkus or CDI. `openbank-libs-runtime` contains framework adapters, HTTP resources and CDI wiring. It exports domain types to consumers. The root `openbank-libs` module remains a compatibility umbrella for existing dependencies; it no longer owns the library source.

The domain runtime retains only the existing identifier Jackson annotations; `openbank-libs-runtime` explicitly owns JSON engines and Kotlin reflection. Identifier wire forms remain unchanged. Tests using serialization or reflection declare those dependencies in their own test scope. A standalone domain consumer using those tools must declare them itself; runtime and compatibility-umbrella consumers continue to obtain them from runtime. The `:openbank-libs-domain:verifyDomainRuntimeDependencies` task, wired into `check`, verifies resolved transitive artifacts and rejects engines or reflection returning to the domain runtime.

`openbank-libs-finance` uses the domain kernel's `BusinessCalendar` and `BusinessDayConvention` for financial schedules. It has no enum of its own for this; schedule rules take the kernel enum directly. `UNADJUSTED` leaves a date unchanged even on a holiday; the four existing roll conventions retain their order and behavior. Calendar closures and any extra holidays affect schedule fingerprints, so changing them can change a schedule's version.

The service owns its documentation files at `src/main/resources/docs/`. The common Gradle convention generates `00-build.md` during `processResources` and packages it beside authored Markdown. `ClasspathMarkdownLoader` reads those classpath resources, `DocsCatalog` selects language variants and hashes content, and `DocsResource` publishes the index, metadata and documents from the running build. The Admin UI fetches the running endpoint through Kubernetes discovery. This keeps the displayed service documentation tied to the deployed image.

`openbank-libs` itself has no running endpoint. Its top-level `docs/` tree is bundled with the Admin UI image as a snapshot. Refer to the source modules and the service's own `/q/openbank/docs` for current runtime behavior.

## Build and compatibility

The root build uses Gradle subprojects. Service modules generally declare `implementation(project(":openbank-libs-runtime"))`, while older consumers can use the umbrella. The authoritative dependency versions are in `openbank-libs/gradle/libs.versions.toml`; Gradle conventions are in `build-logic/src/main/kotlin/`. Each service's release version is its own `version.txt`.

Shared libraries and services use Quarkus **3.40.1.1 LTS** from the same catalog. Framework dependencies in runtime, testing and Temporal adapters retain their existing dependency scopes; the domain kernel remains framework-free. Shared Micrometer APIs use the platform's **1.17.1** version. Security overrides must preserve or exceed the platform's patched versions. See the [upgrade and rollback runbook](../../docs/runbooks/quarkus-lts-upgrade.md) for compatibility checks and promotion criteria.

## Four-eyes: approval summaries

`AuthorizeInterceptor` (`openbank-libs-runtime`, ADR-0155) parks an operation OPA flags `four_eyes_required`, answers 202 with an `approvalId`, and binds the approval to a fingerprint of the exact request (endpoint + arguments, #11675). It also stores a human-readable `summary` for the checker.

- **Default:** a service without a renderer gets the generic summary — action, endpoint, resource and the arguments with credential-like fields (`password`, `token`, `pin`, …) redacted, control characters flattened. It is never cut: a request whose summary exceeds the store's limit (8192 characters in Redis, 1024 in the Postgres stores) is refused with 422.
- **`ApprovalSummaryRenderer` (optional):** a service may supply a CDI bean with `suspend fun render(action, resourceId, arguments): String?`. The interceptor passes it the same business arguments the request fingerprint covers, and its output (flattened and limited the same way) replaces the generic summary. It runs whenever a request is bound (a retry with `X-Approval-Id` included) but is stored only when the approval is created, so the checker reads the summary of what was bound, never a re-derived one. Returning `null` keeps the generic summary for actions the renderer does not cover.
- **Failure:** a renderer exception refuses the call (503, `PolicyDecisionException`): no approval is issued with a missing summary or with the generic argument dump the renderer exists to replace.
- **Informational only:** the fingerprint alone decides whether a retry matches, never the summary text.
- **PII:** operators read the summary, so include only what the checker needs to recognise the target. Mask accounts and IBANs (e.g. last 4 characters), never print key material (a short SHA-256 prefix is enough), no secrets, and shape-check caller-supplied values rather than echoing them. Worked example: `ScaApprovalSummaryRenderer` in sca-service.

## Policy-rate topic ownership

`openbank-libs-domain` maps `openbank.fx.cnb-policy-rate.published` to `fx-service` in `TopicProducers`. This records the producing service for shared analytics and governance checks; it does not publish or consume the event. The producer is the FX ingestion pipeline, while risk-engine and audit-service consume its facts and audit trail. Keep the mapping in step with a topic rename or ownership change.

`TopicProducers` maps the shared `openbank.oversight-triggers` topic to `multiple-producers`, because both aml-service and sanctions-service publish independent oversight requests to it. Audit-service subscribes to the same topic so those requests become part of the audit trail. The shared mapping attributes ownership; it neither publishes nor consumes events.

## Build-time producers

`RedisApprovalStoreProducer` (four-eyes `ApprovalStore`, opt-in `openbank.approval.store: redis`) and `OpaPolicyDecisionPointProducer` (OPA sidecar PDP, opt-in `openbank.authz.opa-pdp-producer.enabled: true`) are gated with `@IfBuildProperty`, off when the property is missing. Neither is `@DefaultBean`: a service that opts in and also keeps its own producer fails `quarkusBuild` as an ambiguous dependency. Bean presence matters because `AuthorizeInterceptor` switches four-eyes on when an `ApprovalStore` exists.

## Temporary legal-role elevation (ADR-0406)

The Legal Process identity augmentor attaches the database-backed elevation to the server-side security identity. `AuthorizeInterceptor` forwards the elevation ID, expiry, roles, and access mode to OPA. The shared policy validates those attributes and restricts elevated access to the configured roles and actions. Its lifecycle exceptions cover the declared management actions so an administrator can end an elevation even when its configuration is invalid. READ access limits only what the elevation adds: an action named `.read`, `.list` or `.search` that the same person may perform without the elevated roles stays allowed. Account and Balance hold no record of their own; they ask Legal Process to verify each ordinary elevation and to record each use.

The Legal Process admission filter independently revalidates the database record and records the request before dispatch. It orders admission and revocation under the same row lock. See [ADR-0406](../../docs/adr/0406-just-in-time-admin-elevation-into-legal-roles.md) for the service boundary and audit behavior.

For a restricted elevation (ADR-0406 D7), `AuthorizeInterceptor` forwards the restricted flag,
the second administrator's approval, grant time and `admin_elevation_restricted_case_id` from
the trusted record. The requester provides one UUID as `caseId`. The approver must confirm
`restricted: true` and that exact UUID. Policy checks the binding, approval and 30-minute cap.
Legal Process then restricts reads to the approved case. The service must prove that a related
row or attachment belongs to that case alone, before pagination, counting or download. A shared
or unlinked receipt never qualifies. Court notifications and unmatched obligations stay hidden.
A court trigger alone cannot establish the link. Ordinary role rules are unchanged.

The audit chain records `scope_case_id` even for a list. The separate `case_id` comes only from
the URL. Account and Balance receive neither the scope nor the roles of a case grant.
Both internal routes, `live` and `uses`, refuse it. End existing grants and resolve pending requests
before upgrading. Keep elevation disabled until every reader enforces the binding. An older
replica may still interpret it as global. A legacy restricted grant without a case grants nothing.

## Optional object-store backend

`PostgresBlobStore` and `ObjectStoreBlobRepository` use Hibernate Reactive Panache. `openbank-libs-runtime` declares the Panache Kotlin extension as `compileOnly`, so a service using another object-store backend does not inherit Panache on its runtime classpath. The adapter and its CDI repository are both enabled only when the build-time property `openbank.objectstore.backend=postgres` is explicitly set (`@IfBuildProperty`, `enableIfMissing=false`). A service selecting S3 keeps the Postgres repository bean out of its CDI container; it can run without Panache classes. The shared entity may still be indexed by ORM-enabled consumers, and the startup warm-up skips it when the Postgres adapter is absent.

A service selecting Postgres must add the Panache runtime dependency and its own migration for `object_store_blobs`. Document-service selects Postgres and owns that table in `V4__add_object_store_blobs.sql`; customer-edge selects S3 and supplies the AWS SDK dependency itself.

## Outbox trace context

`PanacheOutboxEntityTraced` (libs-runtime) extends the v2 outbox entity with a nullable `trace_context` column holding the W3C `traceparent` captured by `TraceparentCapture` when the row is written. `OutboxEntry.traceparent` carries it to the dispatcher and `OutboxKafkaHeaders` emits it as the `traceparent` Kafka header. It is opt-in per service together with an `ALTER TABLE ... ADD COLUMN trace_context TEXT` migration; the v1 and v2 bases are unchanged because a mapped column a table lacks fails every SELECT.

## Bank-own transfer rail vocabulary (ADR-0344 phase 1b)

`openbank-libs-iso20022` holds the vocabulary of the bank-own institution-transfer rail, so swift-service and treasury name it the same way:
- `InstitutionTransferRail` is CERTIS, TARGET2 or SWIFT, each with its currency and pacs.009 clearing system code.
- `InstitutionTransferStatus` is the rail's lifecycle. Only ACCEPTED, SENT, SETTLED and REJECTED are published (contract 9.2).
- The pacs.009 builder and reader validate against the bundled `pacs.009.001.08` XSD.

The shared `TopicProducers` table in `openbank-libs-domain` attributes `openbank.swift.institution-transfers` to swift-service, which is how audit-service labels the rows it reads from that topic.

`TopicProducers` attributes `openbank.delegation.mcp-client-events` to delegation-service (ADR-0384 D2, #16605): customer MCP connection lifecycle and the per-client kill switch, read by audit-service.

`TopicProducers` attributes `openbank.delegation.payment-proposal-events` to delegation-service (ADR-0383 D6, #16590). audit-service subscribes before the producer publishes; `rules.yaml` lists the topic as a consumer-first exemption until the producer PR removes it.

`TopicProducers` attributes `openbank.psd2.payment.events` to psd2-service (#15016), so audit-service can name the source of each step of a third-party payment.

The same table attributes `openbank.tpp.registry.event` to tpp-registry-service, so audit-service can label the TPP register changes (registered, blacklisted) it records on the audit trail.

### Temporal worker pilot

The version catalog exposes Temporal SDK/testing 1.40.0 for transaction-service's
versioned worker pilot (ADR-0355). `openbank-libs-temporal` retains its compile-only
1.25.1 contract, and other services retain their existing SDK version. This is not
a fleet-wide runtime upgrade. Original histories gate forward replay; new histories
must not be assumed readable by the old SDK.

`TopicProducers` attributes `openbank.accounts.account.status-changed` and `openbank.accounts.savings-withdrawal.approved` to account-service (#9073); audit-service and analytics-sink subscribe to both before the producer switches.

### Customer MCP proof and consent contracts

The shared security library holds the common DPoP proof verifier and replay result
used by the MCP and Balance paths. A caller may act only after its replay store
records a fresh proof. A repeat, exhausted quota or unavailable store cannot
produce an authorization. Delegation uses the same result vocabulary for its
separately committed, deployment-scoped proof reference.

The V2 connect context shares the canonical serialization of the request,
customer, expiry, accounts and capabilities. Keycloak and the bank services use
the same digest to attest the exact selection for SCA. Live ownership, TLS
identity and grant validity remain responsibilities of the services that read or
issue the protected resource.

## Czech domestic account to IBAN

`CzechDomesticIban.fromAccountNumber(accountNumber, bankCode)` in `openbank-libs-domain` (package `account`) converts a Czech account number (`[prefix-]base`) and a four-digit bank code into an ISO 13616 IBAN (`CZkk` + bank code + prefix zero-padded to 6 digits + base padded to 10 digits, mod-97 check digits). Spaces are ignored. Non-numeric input, a prefix over 6 or a base over 10 digits, an empty side of the dash, or more than one dash returns `null`, never an exception. It checks shape and check digits only, not that the account exists or that the bank code is in the CNB register. customer-edge uses it for domestic payments.
