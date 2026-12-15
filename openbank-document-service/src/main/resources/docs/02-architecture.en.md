# Architecture

## Hexagonal layers (ADR-0002)

```
domain/            pure Kotlin, ZERO framework imports
  model/           DocumentTemplate, Document, SignatureCeremony (+ Signer), enums
  event/           DocumentTemplatePublished, DocumentGenerated, DocumentSigned, SignatureCeremonyCompleted
application/
  port/in/         DocumentTemplateUseCase, DocumentRenderUseCase, DocumentQueryUseCase, SignatureCeremonyUseCase
  port/out/        TemplateRepositoryPort, DocumentRepositoryPort, CeremonyRepositoryPort,
                   ObjectStorePort, TemplateRenderPort, PdfRenderPort, SignatureSealPort, DocumentOutboxRepository
  usecase/         DocumentTemplateService, DocumentRenderService, DocumentQueryService, SignatureCeremonyService
infrastructure/
  rest/            DocumentResource, SignatureCeremonyResource (+ dto)
  persistence/     entities, Panache reactive repositories, mappers
  render/          HandlebarsTemplateRenderer, HttpPdfRenderAdapter, PdfBoxPadesSealAdapter
  client/          ScaChallengeClient, ScaVerificationAdapter (sca-service integration, ADR-0021/0162 D4)
  kafka/ outbox/   KafkaDocumentOutboxEventPublisher, DocumentOutboxDispatcher, DocumentOutboxBacklogGauge
  authz/           AuthzProducer (OPA PDP)
```

The domain layer imports only the JDK (`java.time`, `java.util`, `java.security.MessageDigest`) — no
Quarkus, Jakarta or Panache. Framework wiring lives entirely in `infrastructure/`.

## Real adapters behind stable ports

Every port has a real, non-placeholder production adapter — nothing here is a no-op:

| Port | Adapter | Notes |
|---|---|---|
| `TemplateRenderPort` | `HandlebarsTemplateRenderer` — Handlebars.java, no custom helpers, default HTML escaping | logic-less by contract (ADR-0162 D2): no arbitrary code execution |
| `PdfRenderPort` | `HttpPdfRenderAdapter` — HTTP call to `openbank-document-renderer` (WeasyPrint, default) or Gotenberg (opt-in, `openbank.render.profile`) | bounded connect/request timeouts (ADR-0162 D3) |
| `ObjectStorePort` | Shared `openbank-libs-runtime` adapter (ADR-0161): `PostgresBlobStore` (dev/default) or `S3ObjectStore` (production, Object Lock WORM) | selected by `openbank.objectstore.backend` |
| `SignatureSealPort` | `PdfBoxPadesSealAdapter` — real PAdES-B seal (Apache PDFBox + BouncyCastle CMS), ephemeral self-signed cert in dev (loud `WARN`), a configured PKCS12 keystore in production | phase-2 = EU DSS PAdES-LTA with a QSeal/HSM key (ADR-0007/0162 D4) |

## Render flow

1. `DocumentRenderService.render` looks up the **published** template (`findPublished`).
2. `TemplateRenderPort.renderHtml` merges the data map into the body (HTML-escaped).
3. `PdfRenderPort.htmlToPdf` produces the bytes; `ObjectStorePort.put` stores them under `documents/<id>`.
4. The `Document` (content-addressed by `Document.sha256`) is persisted **together with** a
   `DocumentGenerated` outbox row in one transaction (transactional outbox, ADR-0050).
5. `DocumentOutboxDispatcher` relays outbox rows to Kafka on a timer, with a circuit-breaker / retry /
   bulkhead / timeout resilience stack. `DocumentOutboxBacklogGauge` publishes the backlog metric
   (`openbank.outbox.backlog`, tag `service="document"`).

## Signature flow

`SignatureCeremonyService.openCeremony` builds an ordered signer list and opens the ceremony
(`DRAFT → PENDING`). A `SIGNED` decision must first pass SCA verification
(`ScaVerificationAdapter` → `openbank-sca-service`: challenge must be `COMPLETED` and owned by the
signer, then spent via `consume` so the same evidence can't be replayed) and must come from the
next signer in order (out-of-order decisions are rejected). `recordDecision` applies the decision;
when all signers have signed, the ceremony reaches `COMPLETED` **only if** sealing the stored bytes
via `PdfBoxPadesSealAdapter` succeeds first — a sealing failure fails the whole call, so an unsealed
document can never be persisted as `COMPLETED`. Only then is the `SignatureCeremonyCompleted` outbox
event emitted. `SignatureCeremonyEntity` carries a `@Version` column (optimistic locking) so two
concurrent decisions on the same ceremony conflict loudly (422) instead of lost-updating each other.

## OpenBao transport for client signatures

`OpenBaoClientSignatureAdapter` obtains each one-time client-signing certificate from OpenBao's
`pki-document-signing` engine over TLS only (#18710): `openbank.signature.client-pki.bao-addr`
defaults to `https://openbao.vault.svc:8203`, and `openbank.signature.client-pki.bao-ca-file` names
the PEM CA trusted for that leg alone (the deployment points it at the openbank-ca `ca.crt` it already
mounts). A configured but missing CA file fails the signing call, not service start.

## Persistence

Repositories use Hibernate Reactive. The JDBC datasource remains available for Flyway startup migrations,
while `quarkus.hibernate-orm.blocking=false` prevents an unused blocking Hibernate factory from starting.
This keeps migration access separate from reactive session creation. Do not disable the JDBC datasource
or Hibernate Reactive to achieve this separation.

`DocumentPersistenceModeProviderVerificationTest` checks the absence of a blocking factory, matching
reactive/JDBC reads from the migrated database, and HTTP 401 when an M2M identity is missing.

Dedicated database `openbank_documents`, `generation: none`, Flyway V1..V3. Only the outbox entity
extends `PanacheOutboxEntity` (Hibernate sequence `document_outbox_seq`, created in V3 — guarded by
the CI gate `hibernate-sequence-guard`); all other entities use application-assigned UUID/String ids.

## Seeded pension templates

`DocumentTemplateSeed` seeds all eight `pension-*` templates at `1.0.0` as `DRAFT`.
Legal review of their wording is required before publication (#12392). Live rendering resolves
only published rows, so neither omitting nor changing `legalReviewRequired` makes a draft usable.
Drafts remain available for authoring review and preview. Seeding a draft preserves any existing
published version of the same code; publish reviewed wording through the existing reviewed process.

Live rendering also refuses any previously published template containing `LEGAL-REVIEW-REQUIRED`, before creating or storing a PDF. Existing fixed-ID seed rows are not rewritten; caller data cannot bypass this guard.

## Outbox trace propagation

The outbox row stores the W3C `traceparent` of the request that wrote it (`document_outbox.trace_context`, migration `V16`, nullable). The dispatcher publishes the record with that `traceparent` header and parents its producer span on the stored context, so a consumer span links to the originating request instead of starting a trace at the scheduler thread. Rows written outside any span carry no value and are published as before.

## Product-catalog reads use this service's own identity

The product read (`ProductCatalogClient.getById`) is sent with the named OIDC client `m2m`, which authenticates as `openbank-document` (ROLE_API plus the
`catalog:read` scope), not as the shared `openbank-services` client. product-catalog grants
`catalog.read` to this identity by name (`service-named-catalog-read`); it deliberately refuses the
shared client on ROLE_API alone. If the Keycloak client lacks the `catalog:read` scope, the read is
denied once product-catalog enforces authorization. `M2mOidcClientIdentityWiringTest` pins the
client selection.

## Ownership projection (ADR-0375 D5)

`GET /api/v1/documents/{id}/owner` answers one question — which party owns this document — and
returns `{id, partyId}` and nothing else. delegation-service calls it before it mints an
`OBJECT_READ` delegation over a document.

It carries its own authorization action, `document.verifyOwnership`, rather than reusing
`document.read`. `document.read` returns the whole metadata record (template, storage key, sha256,
case and product refs) and is granted to other subjects; the authority needed to **mint** a
delegation over a document must not also be able to read it. The OPA extension pins the new action
to `service-account-openbank-delegation` and vetoes every other caller explicitly — the veto
matters because base `rest.rego` grants the customer edge the whole `document.` family.

A 404 covers both an unknown document and one with no `partyRef` recorded. A caller treats the two
identically, and distinguishing them would tell someone enumerating ids which documents exist.

What this unblocked: before it, delegation-service answered `UNVERIFIABLE` for every object
resource type, its offer path refuses on that, and so no document could be shared at all — while
customer-edge's reader for a shared document was already deployed.


## Account reads ride the generated account client (ADR-0319)

The framework agreement's account lookup (`AccountServiceClient`, `GET
/api/v1/accounts?partyId=…`) is GENERATED from account-service's own `openapi.yaml`
(`openbank-client-account`). The interface attaches only what is consumer-specific (the
`account-service-api` config key, the synthetic-taint filter, the NAMED oidc-client `m2m`),
and every call goes through the `AccountClient` facade, the one place that classifies
account-service's raw `Response`s; the adapter stays fail-open exactly as before (ADR-0162 D7).
