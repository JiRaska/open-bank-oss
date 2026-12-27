# Campaign Service API

Campaign management (ADR-0200 / ADR-0209 D3 / ADR-0333): deterministic, versioned segments;
per-enrolment Temporal journeys; consent-gated delivery through notification-service; and bounded,
resumable audience admission.

## Authorization

Authentication is the outer gate, `@Authorize` (OPA) the fine-grained one. Every REST resource
carries a class-level `@RolesAllowed` — `ROLE_OPERATOR`, `ROLE_ADMIN`, and `ROLE_AUDITOR` for
read-only oversight — so an unauthenticated (anonymous) caller is refused with 401 regardless of
`AUTHZ_ENFORCE`; write methods narrow to `ROLE_OPERATOR`/`ROLE_ADMIN`. There is no M2M caller for
these resources — `CampaignInteractionResource` keeps its own `ROLE_API` gate for the customer-edge
opaque-reference validation. That route takes the party from `CustomerContext` (#17843): a
customer-acting caller without `X-Customer-Party-Id` is refused, and a reference owned by another
party stays a 404. Before this gate, a resource with `@Authorize` alone reached the PDP as
an `ANONYMOUS` principal and, with the interceptor advisory, served 200 to a caller with no bearer.

Every endpoint carries `@Authorize`. The build sets `openbank.authz.opa-pdp-producer.enabled: true`,
so decisions go to the OPA sidecar in the pod (`opa.url`, default `http://localhost:8181`; `opa.path`
`/v1/data/openbank/rest/allow`; `opa.timeout-ms` 500), which serves `campaign-opa-bundle`. Without
that switch no decision bean exists and every call takes the interceptor's "no PolicyDecisionPoint
bean" branch, so the sidecar is never asked. `AUTHZ_ENFORCE` in the deployment decides whether a
deny blocks the request or is only logged as an advisory `would DENY`; the service is deployed
advisory until that log is clean. Tests run with `authz.enforce: false` under `%test`.

`resource = "#id"` on `@Authorize` passes the named method parameter to the policy as the resource
identifier. The read endpoints without such a parameter (the lists of campaigns, segments, templates
and triggers, plus the cadence and contact-guardrail settings) declare only the action,
`campaign.read`. A `resource` that names no parameter of its method is a wiring fault:
with `AUTHZ_ENFORCE` on, the call is refused with 503; in advisory mode it is logged and proceeds.

## Bulk admission

`POST /api/v1/campaigns/{id}/bulk-runs` creates a durable run for an active campaign. The scheduler
admits ordered audience pages under one global database lease; the list and detail endpoints expose
progress and a hold reason. A different operator can resume a held run. Starting a second live run
for the same campaign returns a conflict. The older synchronous enrol endpoint and scheduled sweep
use the same global lease and reject an audience larger than one configured page before admitting
anyone. A page times out before its one-hour lease can be reclaimed; settlement requires both the
run and global budget leases to remain owned by the worker.

`openbank.campaign.bulk-admission-per-minute` defaults to `0`, which blocks all bulk admission. Set
it to a measured value from 1 to 500 only after the target environment has a capacity exercise.
The value limits journey starts; it does not establish email/push provider capacity or the load from
customers opening links. A run against the current analytics projection is not a frozen audience
snapshot until preparation completes. `openbank.campaign.max-bulk-audience` defaults to 100000 and
cannot be raised above 100000. The streamed snapshot holds a larger run before starting a journey;
resume rebuilds its partial snapshot. This audience ceiling does not prove that 100000 contacts can
meet a delivery deadline. `openbank.campaign.mass-activation-enabled` separately defaults to false
until the provider, destination and end-to-end capacity controls in ADR-0333 are demonstrated.
`openbank.campaign.mass-completion-deadline-minutes` defaults to `0` and blocks run creation. When
configured, a run with a completed snapshot is held before the next page if even the minimum number
of one-minute admission slots exceeds this deadline. The check is a necessary condition only:
provider delivery, other users of the global slot and destination clicks add time and load.
Mass runs also require positive measured values for
`openbank.campaign.mass-dispatch-capacity-per-minute`,
`openbank.campaign.mass-landing-capacity-rps`,
`openbank.campaign.mass-click-fraction` (0–1) and
`openbank.campaign.mass-click-burst-factor` (at least 1). All default to zero and block run
creation or hold a prepared run. The frozen audience must fit the provider's minimum number of
one-minute slots within the deadline. The estimated click burst from one admission page
(`pageSize / 60 * fraction * burstFactor`) must fit the destination budget. These are necessary
checks against configured evidence; they do not monitor live provider or destination health,
account for multiple messages per journey, or establish that a 100000-person send is safe.

Before publishing a campaign notification, the service stores its correlation ID and campaign
identity in a durable handoff-intent row. A provider outcome can arrive before the journey records
its send row; that outcome reconciles the row using the provider event time. An ambiguous transport
failure keeps the intent available for later reconciliation, with no age-based expiry. Before
rolling back this migration, stop campaign sends, reconcile every remaining intent, and retain the
resulting send history under the campaign retention policy.

## Authorization

The deployed OPA sidecar is connected to the shared `PolicyDecisionPoint` producer. `@Authorize` evaluates policy in advisory mode while `AUTHZ_ENFORCE` remains false; enabling enforcement requires reviewing live would-deny evidence (issue #9105). The `%test` profile disables the producer because HTTP contract tests run without a sidecar.

## Interface

The committed `src/main/resources/openapi.yaml` defines the API contract. Read `/q/openapi` on the running service for the exact paths, request bodies, responses, and contract version of its image.

## Build identity

The generated `00-build` page in this same documentation index reports the release version, full source commit, and API contract version packaged in the running image. The index is available at `/q/openbank/docs`.

## Build-time wiring

- **Four-eyes approval store.** `openbank.approval.store: redis` in `application.yaml` makes libs-runtime's `RedisApprovalStoreProducer` supply the Redis-backed `ApprovalStore`. It is read at build time; removing it removes the bean, and the service then fails `quarkusBuild` instead of silently running without four-eyes. The deployed Redis host comes from `QUARKUS_REDIS_HOSTS` on the workload, never the `localhost` default.

## Shared configuration defaults

This service's `application.yaml` does not declare the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Datasource password default

The deployed default for `quarkus.datasource.password` is a non-working sentinel, so a pod whose database Secret failed to mount fails authentication instead of booting on a credential baked into the image. The local-only password used by the dev compose stack and the test containers is set in the `%dev,test` profile block. The `appyaml-secret-literals` gate enforces this shape.

## Activities run on the safe Vert.x context

Temporal invokes the journey and enrolment-sweep activities on plain worker threads, so each one bridges onto Vert.x through `runOnSafeVertxContext` (`openbank-libs-runtime`). That helper keeps every coroutine continuation on the safe duplicated context that Hibernate Reactive requires, including the continuation after an awaited call that another thread completed. The earlier bridge, `subscribeAndAwait` with `Dispatchers.Unconfined`, only started on that context. Two paths were exposed. In `deliverStep`, the consent and suppression REST clients are awaited before the send log is read and written. In the sweep, the segment page runs on `Dispatchers.IO` before the enrolment lookup and save. The other journey activities read and write only after repository calls and were latent only. If the bridge is broken, a reactive call that follows an awaited one fails with the message `The current operation requires a safe (isolated) Vert.x sub-context`; the contact gate then fails closed and the activity throws, so no step is delivered until Temporal retries. `DeliverStepSafeVertxContextIT` drives the real `deliverStep` from a plain worker thread against a real database.

Because continuations now run on the event loop, they must not block it. `KafkaNotificationSendAdapter` suspends until the broker acknowledges the record instead of blocking on it, and `CampaignService` starts the Temporal journey on `Dispatchers.IO`. The send hand-off, the per-party enrolment loop and the bulk enrolment page rethrow `CancellationException` ahead of their catch-all handlers, so a cancelled activity is not recorded as a failed send or a failed party.

## Erasure of a party (GDPR Art. 17)

On `PARTY_ERASED` contact stops: running journeys are signalled, active enrolments end, and queued work that never
ran (journey start intents, and bulk recipients that a resumed run could still admit) is removed. A journey that
misses the signal cannot send, because delivery needs an active enrolment, and a step that read the enrolment earlier
cannot make it active again. The bare party id stays in `erased_parties`, and every write that would store a
party id asks it under a lock shared with the erasure. So a late event, a retried start or a bulk run cannot enrol the
party again, and no new message is handed off. Enrolments, send history, handoff intents and processed recipients are
kept and reported as `RETAINED_PENDING_DECISION`: `governance.yaml` states five years, ADR-0240 D5 says that
attribution rows go at erasure, and the owner has not decided between them (issue #15755).

The answer goes to `openbank.party.erasure-outcomes`; party-service alerts when it is missing. A failed erasure
changes nothing, is parked in `openbank.dlq.campaign.party-events-in` and can be replayed. See
`docs/runbooks/party-erasure.md`.
