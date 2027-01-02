// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.authz

import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.hasCutSummary
import com.openbank.libs.interceptor.GuardedInvocation
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.security.SecurityTelemetry
import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.Priority
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import jakarta.interceptor.AroundInvoke
import jakarta.interceptor.Interceptor
import jakarta.interceptor.InvocationContext
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.SecurityContext
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Instant
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.kotlinFunction

/**
 * CDI interceptor that turns [Authorize]-annotated methods into a call to
 * the injected [PolicyDecisionPoint] (ADR-0034 D5 Phase 2). Bound by the
 * [Authorize] annotation itself (it is also an `
@InterceptorBinding`); no
 * `beans.xml` is required because Quarkus discovers CDI components via
 * Jandex from the libs JAR (ADR-0014).
 *
 * Resource extraction (`@Authorize(resource = "#partyId")`):
 *   1. Parse the leading `#`, take the remainder as a parameter name.
 *   2. Find the parameter via Kotlin reflection on the intercepted method
 *      (preferred — keeps names without `-parameters` javac flag).
 *   3. Pull the runtime arg by index from [InvocationContext.parameters].
 *   4. Derive `ResourceRef.type` from the action prefix
 *      (`party.update` → "party") — keeps the policy schema stable when
 *      callers pass a String id rather than a typesafe-id wrapper.
 *
 * Enforce vs advisory (`authz.enforce`, ADR-0034 D5 phased rollout):
 *   - `true` (default — safe for any service that opts in): failure modes
 *     below apply as written (403 on deny, 503 on outage).
 *   - `false` (Phase 3 pilot): the decision is still computed and a deny /
 *     outage is logged at WARN, but the call PROCEEDS. This is how a service
 *     adopts `@Authorize` without changing externally observable behavior,
 *     so the CI audit can confirm the policy rejects the right calls before
 *     anyone flips enforce on. Advisory must never brick an endpoint when no
 *     sidecar is deployed yet.
 *
 * Every decision — either mode — increments `openbank.authz.decisions`
 * (see [DomainMetrics.authzDecision]), tagged with the `enforced` value in
 * effect. This is what makes each service's stated rollout precondition ("flip
 * to true only after an observation window with a clean advisory report")
 * actually evaluable: `outcome=deny, enforced=false` IS that report. Before
 * this metric existed the only advisory signal was a WARN line on stdout, so
 * the precondition could not be checked for any service in the fleet.
 *
 * Failure modes (enforce=true):
 *   - PDP returns `deny`  → `ForbiddenException` (HTTP 403) — the user is
 *     authenticated, the role check passed, but the policy denied.
 *   - binding only on the class, or `resource` naming no parameter → the same 503: there is no
 *     decision to ask for ([Authorize]).
 *   - PDP unreachable     → `PolicyDecisionException` → HTTP 503 (via its
 *     ExceptionMapper in openbank-libs-runtime; issue #1797) — do
 *     NOT fail open, do NOT pretend the user was forbidden. Distinct
 *     audit signal so an outage doesn't look like a flurry of access
 *     violations.
 *
 * Priority sits between PLATFORM_AFTER (authn already populated the
 * SecurityContext) and APPLICATION (business logic). The same slot the
 * Quarkus `@RolesAllowed` interceptor uses.
 *
 * Four-eyes (ADR-0155, issue #395): an ALLOWED decision may still carry
 * `attributes["four_eyes_required"] == true` (OPA's `rest.rego`, for a
 * money-path action). When a service opts in (`authz.four-eyes.enforce=true`)
 * and wires an [ApprovalStore], such a call is paused instead of proceeding —
 * see [requireFourEyes] — until a second, distinct principal decides a
 * [com.openbank.libs.approval.PendingApproval] via the service's own
 * approval-decide endpoint and the maker retries with `X-Approval-Id`.
 * Default off, so shipping this in the shared libs JAR does not retroactively
 * change behavior for services that haven't opted in; once opted in, a missing
 * [ApprovalStore] fails closed (503). An approval is bound to the request it was
 * issued for and consumed atomically — see [requireFourEyes].
 */
@Authorize(action = "")
@Interceptor
@Priority(Interceptor.Priority.PLATFORM_AFTER + 100)
class AuthorizeInterceptor {
    private val log = Logger.getLogger(AuthorizeInterceptor::class.java)

    // Resolved lazily via CDI Instance rather than a hard @Inject: the libs JAR
    // is on every service's classpath, so the interceptor bean (and its injection
    // points) is validated at Quarkus ArC augmentation in EVERY service — even
    // those that never annotate a method with @Authorize. A hard
    // `@Inject lateinit var pdp: PolicyDecisionPoint` therefore breaks the whole
    // fleet's build until each service ships a PDP bean. Instance<T> defers
    // resolution to call time: a service that has not opted in simply has no
    // @Authorize methods, so authorize() never runs; one that does opt in must
    // provide a PolicyDecisionPoint producer (see ADR-0034 D5 Phase 2).
    @Inject
    lateinit var pdp: Instance<PolicyDecisionPoint>

    // Instance<> (not a hard @Inject) for the same reason as `pdp` above: the libs JAR is
    // on every service's classpath, so this interceptor bean is validated in EVERY service —
    // including those with no security extension (e.g. the in-memory product-catalog). A hard
    // `@Inject SecurityIdentity` / `SecurityContext` therefore breaks those services' build
    // with an UnsatisfiedResolutionException. Instance<> defers resolution to call time, which
    // only happens inside an @Authorize-annotated request — a security service always has the
    // beans there; a non-security service simply has no @Authorize methods, so authorize()
    // never runs and the lookup never happens.
    @Inject
    lateinit var securityContext: Instance<SecurityContext>

    @Inject
    lateinit var identity: Instance<SecurityIdentity>

    // Optional — absent in non-HTTP contexts (batch/timer). Instance<> defers
    // resolution so the interceptor can still be used without an active HTTP request.
    @Inject
    lateinit var httpHeaders: Instance<HttpHeaders>

    @Inject
    var resourceTenants: Instance<ResourceTenantResolver>? = null

    /** Records which approval this request consumed, for a resource that binds to it. */
    @Inject
    var fourEyesConsumption: Instance<FourEyesConsumption>? = null

    @Inject
    lateinit var clock: Clock

    // Instance<> for the same reason as `pdp`/`securityContext` above. DomainMetrics ships in this
    // same JAR and is itself no-op-safe without a MeterRegistry, so it is resolvable in practice —
    // but a hard @Inject here would make this interceptor's validation depend on it in EVERY
    // service, which is precisely the fleet-wide build hazard the comments above exist to avoid.
    @Inject
    lateinit var metrics: Instance<DomainMetrics>

    // Instance<> for the same reason as `metrics` directly above: SecurityTelemetry ships in
    // this same JAR and no-ops without a MeterRegistry, but a hard @Inject would tie every
    // service's ArC validation to it.
    //
    // This is the ONLY production call site of SecurityTelemetry.recordAuthorizationDecision.
    // Between #8554 (which added the primitive) and this change there was none at all, so
    // `openbank.security.authz.decisions` was never registered in any registry and
    // AuthzDenyRatioElevated — written against that exact constant in #8583 — could not fire.
    // Measured on the sandbox 2026-09-07: the series did not exist on any of the 293 targets.
    @Inject
    lateinit var securityTelemetry: Instance<SecurityTelemetry>

    // Instance<> for the same reason as `pdp`/`securityContext` above: most services
    // never wire an ApprovalStore, so a hard @Inject would break their build.
    @Inject
    lateinit var approvalStore: Instance<ApprovalStore>

    // Instance<> and nullable for the same reason as `approvalStore`: almost no service supplies an
    // ApprovalSummaryRenderer, and a hand-built interceptor (unit tests) need not wire one.
    @field:Inject
    var summaryRenderer: Instance<ApprovalSummaryRenderer>? = null

    private val summaryRendererOrNull: ApprovalSummaryRenderer?
        get() = summaryRenderer?.takeIf { it.isResolvable }?.get()

    /**
     * Phase toggle (ADR-0034 D5). Default `true` so a service that adds
     * `@Authorize` without an explicit setting gets enforcement — the safe
     * default. The Phase-3 pilot sets `authz.enforce=false` to run advisory.
     */
    @ConfigProperty(name = "authz.enforce", defaultValue = "true")
    var enforce: Boolean = true

    /**
     * Four-eyes opt-in (ADR-0155). Default `false`: merging this feature into the
     * shared libs JAR must not retroactively start blocking traffic anywhere. A
     * service flips this only after wiring an [ApprovalStore] and reviewing its
     * threat model for the maker/checker flow.
     */
    @ConfigProperty(name = "authz.four-eyes.enforce", defaultValue = "false")
    var fourEyesEnforce: Boolean = false

    /** Exact issuer actions (#20857) graduate independently of the service-wide flag. */
    @ConfigProperty(name = "authz.four-eyes.native", defaultValue = "true")
    var nativeFourEyes: Boolean = true

    /**
     * [PolicyDecisionPoint.allow] and [ApprovalStore] calls suspend. The dispatch bridge must
     * preserve suspend, Uni and CompletionStage return shapes without parking the event loop.
     * Ordinary synchronous methods retain their worker-thread blocking bridge.
     */
    @AroundInvoke
    fun authorize(ctx: InvocationContext): Any? {
        val annotation = ctx.method.getAnnotation(Authorize::class.java)
        return GuardedInvocation.proceed(ctx) {
            // Only a bound method gets here, so no method annotation means the binding is the class's.
            if (annotation == null) {
                onWiringFault(ctx, UNKNOWN, "misconfigured", "@Authorize is declared on the class, not the method")
            } else {
                decide(ctx, annotation)
            }
        }
    }

    /**
     * The whole authorization verdict, and nothing else: it returns normally to let the call
     * through and THROWS to refuse. It deliberately never calls `ctx.proceed()` — that belongs to
     * the dispatch bridge in [authorize], so all return shapes share the same policy checks.
     */
    // Cancellation, provider outage and policy denial are distinct outcomes and must propagate.
    @Suppress("ThrowsCount")
    private suspend fun decide(ctx: InvocationContext, annotation: Authorize) {
        if (!pdp.isResolvable) {
            onWiringFault(ctx, annotation.action, "pdp_unconfigured", "policy decision point not configured")
            return
        }
        val decisionPoint = pdp.get()

        val query = ApprovalTenant.bind(buildQuery(ctx, annotation), identity.get(), resourceTenants)
        val decision: AuthzDecision = run {
            runCatching { decisionPoint.allow(query) }
                .getOrElse { ex ->
                    if (ex is CancellationException) throw ex
                    record(annotation.action, "pdp_unavailable", query.principal.type)
                    if (!NativeFourEyes.enforced(annotation.action, enforce, nativeFourEyes)) {
                        log.warnf(
                            "advisory: PDP unavailable for action=%s: %s — proceeding (enforce=false)",
                            annotation.action,
                            ex.message,
                        )
                        return@run null
                    }
                    // Propagate the domain PolicyDecisionException (503 via its ExceptionMapper in
                    // openbank-libs-runtime). A thrown JAX-RS ServiceUnavailableException was being
                    // laundered to 422 across the Kotlin suspend/coroutine bridge (issue #1797); a
                    // mapper keyed on the concrete domain type is immune to that.
                    throw PolicyDecisionException("policy decision point unavailable: ${ex.message}", ex)
                }
        } ?: return // advisory + PDP unavailable: observe, do not block

        if (!decision.allow) {
            // The rollout signal: outcome=deny + enforced=false is the "would DENY" population that
            // a service's advisory window has to show empty before AUTHZ_ENFORCE can flip.
            record(annotation.action, "deny", query.principal.type, decision.reason ?: "unspecified")
            if (!NativeFourEyes.enforced(annotation.action, enforce, nativeFourEyes)) {
                log.warnf(
                    "advisory: would DENY action=%s resource=%s principal=%s reason=%s — proceeding (enforce=false)",
                    annotation.action,
                    query.resource,
                    query.principal.id,
                    decision.reason ?: "unspecified",
                )
                return
            }
            log.debugf(
                "deny: action=%s resource=%s principal=%s reason=%s",
                annotation.action,
                query.resource,
                query.principal.id,
                decision.reason ?: "unspecified",
            )
            m2mDecisionLine(annotation.action, query.principal.id, "deny", decision.reason)?.let(log::info)
            throw PolicyDeniedException(decision.reason ?: "policy denied", decision.attributes)
        }
        record(annotation.action, "allow", query.principal.type, decision.reason ?: "unspecified")
        m2mDecisionLine(annotation.action, query.principal.id, "allow", decision.reason)?.let(log::info)
        val review = NativeFourEyes.requiresReview(query, decision, identity.get(), ctx.method, nativeFourEyes)
        val approvalId = resolveApprovalIdHeader(annotation.action, review)
        if (review) requireFourEyes(ctx, annotation, query, approvalId)
    }

    /**
     * The endpoint cannot be decided at all: no [PolicyDecisionPoint] is wired, the annotation is only
     * on the class, or its `resource` names no parameter. Advisory proceeds; enforce fails CLOSED with
     * 503 (not 403) — an authorization point that cannot reach a decision must not silently allow, and
     * a wiring fault must not read as a flurry of policy denials in the audit trail.
     */
    private fun onWiringFault(ctx: InvocationContext, action: String, outcome: String, fault: String): Nothing? {
        // No query was built yet, so the principal type is not yet known — hence the "unknown" tag.
        record(action, outcome, UNKNOWN)
        val method = "${ctx.method.declaringClass.simpleName}.${ctx.method.name}"
        if (!NativeFourEyes.enforced(action, enforce, nativeFourEyes)) {
            log.warnf("advisory: %s for @Authorize method %s — proceeding (enforce=false)", fault, method)
            return null
        }
        log.errorf("%s for @Authorize method %s — failing closed", fault, method)
        throw PolicyDecisionException(fault)
    }

    /**
     * `null` when no [DomainMetrics] bean resolves, so every call site is a safe-call no-op.
     * [DomainMetrics] in turn no-ops without a [io.micrometer.core.instrument.MeterRegistry], so a
     * service with no micrometer extension records nothing and pays nothing.
     */
    private val meters: DomainMetrics?
        get() = if (metrics.isResolvable) metrics.get() else null

    /**
     * Writes both authorization signals for one verdict. [DomainMetrics.authzDecision] is the
     * ADR-0034 D5 rollout signal, scoped by `action` — "can this service graduate to enforce?".
     * [SecurityTelemetry.AUTHZ_DECISIONS] is the ADR-0279 WS2 security signal, scoped by
     * `reason` and also stamped on the trace — "is somebody being refused, and why?".
     *
     * [securityReason] is non-null on a real ALLOW or a real DENY only — the caller passes it as
     * `null` for a wiring fault (see [onWiringFault]), and it is deliberately excluded there:
     * a missing PolicyDecisionPoint is a wiring fault, not a verdict, and folding it into DENY
     * would make any misconfigured service read as a 100% deny ratio — an alert that says "under
     * enumeration attack" about a deployment mistake. Two such services were live on the sandbox
     * when this was written (product-catalog's `catalog.read` / `catalog.list`), so this is a
     * case that exists, not a hypothetical.
     */
    private fun record(action: String, outcome: String, principalType: String, securityReason: String? = null) {
        val enforced = NativeFourEyes.enforced(action, enforce, nativeFourEyes)
        meters?.authzDecision(action, outcome, enforced, principalType)
        if (securityReason != null && securityTelemetry.isResolvable) {
            val decision = if (outcome == "deny") {
                SecurityTelemetry.AuthzDecision.DENY
            } else {
                SecurityTelemetry.AuthzDecision.ALLOW
            }
            securityTelemetry.get().recordAuthorizationDecision(decision, securityReason, enforced)
        }
    }

    /**
     * ADR-0155: gate an otherwise-allowed money-path action behind a second
     * approver. Native staff commands require this by default, including when
     * the PDP omits `four_eyes_required`. Other actions follow [fourEyesEnforce].
     * A missing [ApprovalStore] fails closed with 503 when review is required.
     *
     * The pending approval is bound to this exact call ([ApprovalRequestBindings]): the retry that
     * carries `X-Approval-Id` must hit the same endpoint with the same arguments, or the approval
     * does not apply. Native retries return 409 without creating another proposal. Consumption is atomic, so a
     * concurrent second retry with the same id gets 409 rather than a second execution. A call
     * whose arguments cannot be fingerprinted is refused with 503, and one whose summary the store
     * cannot hold in full with [com.openbank.libs.approval.ApprovalSummaryTooLongException] (422); a
     * maker at the store's pending-approval limit gets [com.openbank.libs.approval.ApprovalLimitExceededException]
     * (an IllegalStateException, so 422 with its message).
     */
    private suspend fun requireFourEyes(
        ctx: InvocationContext,
        annotation: Authorize,
        query: AuthzQuery,
        approvalId: String?,
    ) {
        if (!NativeFourEyes.enforced(annotation.action, fourEyesEnforce, nativeFourEyes)) {
            meters?.authzFourEyes(annotation.action, "required_not_enforced")
            // debug, not warn (issue #1391): this is normal/expected state fleet-wide today, not a
            // misconfiguration — flipping authz.four-eyes.enforce is a deliberate, separate
            // operational decision. But the metric above wasn't paired with any log line, so this
            // advisory state was invisible to anyone tailing logs rather than querying metrics —
            // asymmetric with the ApprovalStore-missing branch below, which does log loudly for
            // exactly this class of "silently not enforcing" gap.
            log.debugf(
                "four-eyes: action=%s is flagged four_eyes_required but authz.four-eyes.enforce=false " +
                    "— proceeding without the second-approver gate (advisory)",
                annotation.action,
            )
            return
        }
        if (!approvalStore.isResolvable) {
            meters?.authzFourEyes(annotation.action, "no_approval_store")
            // Fails CLOSED (503, a wiring fault) like the missing-PDP branch: an enforced action
            // must not execute without a place to record its approval. This used to proceed.
            log.errorf(
                "four-eyes: action=%s requires a second approver but no ApprovalStore bean is wired — refusing.",
                annotation.action,
            )
            throw PolicyDecisionException("four-eyes approval store not configured")
        }
        val store = approvalStore.get()
        val resourceId = query.resource?.id
        if (approvalId != null && nativeFourEyes && annotation.action in NativeFourEyes.actions) {
            val fingerprint = ApprovalRequestBindings.canonical(ctx, annotation.action).fingerprint()
            store.consumeNativeRetry(approvalId, query, fingerprint, identity.get(), clock)
            fourEyesConsumption.record(approvalId)
            meters?.authzFourEyes(annotation.action, "approval_satisfied")
            return
        }
        val limit = store.maxSummaryLength
        val binding = ApprovalRequestBindings.of(ctx, annotation.action, resourceId, summaryRendererOrNull, limit)

        if (approvalId != null) {
            if (store.consumeLegacyRetry(approvalId, query, binding.fingerprint, identity.get())) {
                fourEyesConsumption.record(approvalId)
                meters?.authzFourEyes(annotation.action, "approval_satisfied")
                return
            }
            log.warnf("four-eyes: invalid legacy retry for action=%s — re-issuing pending", annotation.action)
        }

        val pending = store.createFor(annotation.action, query, identity.get(), binding)
        meters?.authzFourEyes(annotation.action, "pending_approval")
        log.infof(
            "four-eyes: action=%s resource=%s maker=%s requires a second approver — approvalId=%s",
            annotation.action,
            resourceId,
            query.principal.id,
            pending.id,
        )
        throw WebApplicationException(
            Response.status(PENDING_APPROVAL_STATUS)
                .entity(mapOf("status" to "PENDING_APPROVAL", "approvalId" to pending.id))
                .type(MediaType.APPLICATION_JSON)
                .build(),
        )
    }

    private fun resolveApprovalIdHeader(action: String, review: Boolean): String? {
        val native = nativeFourEyes && action in NativeFourEyes.actions
        if ((!native && !review) || !httpHeaders.isResolvable) return null
        val headers = httpHeaders.get()
        val values = headers.getRequestHeader(APPROVAL_ID_HEADER)
        if (!native) return values?.firstOrNull()
        // RESTEasy Reactive also returns an empty list for an absent field. Only a genuinely
        // missing key starts a proposal. An explicit but empty retry must still fail closed.
        val absent = values.isNullOrEmpty() &&
            headers.requestHeaders.keys.none { it.equals(APPROVAL_ID_HEADER, ignoreCase = true) }
        return when {
            absent -> null
            !review -> approvalConflict() // Automation cannot consume a staff approval.
            else -> nativeApprovalId(values.orEmpty())
        }
    }

    private fun buildQuery(ctx: InvocationContext, annotation: Authorize): AuthzQuery {
        val sc = securityContext.get()
        // The machine flag comes from VERIFIED claims only, never from the name above.
        // A malformed or unreadable claim is never proof of a named client.
        val verifiedClient = runCatching { ServiceAccountIdentity.verifiedClientId(identity.get()) }.getOrNull()
        val principal = Principal(
            id = sc.userPrincipal?.name ?: "anonymous",
            type = principalType(sc, identity.get()),
            roles = identity.get().roles.toList(),
            // FAIL CLOSED: anything not positively verified as a person is a machine.
            serviceAccount = !ServiceAccountIdentity.isVerifiedPerson(identity.get()),
            // A named machine grant must bind to the token's azp AND matching
            // service-account username, never to the optional client_id session note alone.
            clientId = verifiedClient,
        )
        val resource = annotation.resource.takeIf { it.isNotEmpty() }?.let { expr ->
            extractResource(ctx, annotation, expr)
        }
        val attrs = resolveAttributes(annotation) +
            customerTokenAttributes(annotation.action, identity.get().principal) +
            stepUpTokenAttributes(identity.get().principal) +
            adminElevationAttributes(identity.get())
        return AuthzQuery(principal = principal, action = annotation.action, resource = resource, attributes = attrs)
    }

    private fun resolveAttributes(annotation: Authorize): Map<String, Any?> {
        if (annotation.attributes.isEmpty()) return emptyMap()
        val headers = if (httpHeaders.isResolvable) httpHeaders.get() else null
        val principalName = securityContext.get().userPrincipal?.name
        val serviceToken = if (principalName?.startsWith("service-account-") == true) {
            identity.get().principal as? JsonWebToken
        } else {
            null
        }
        return annotation.attributes.mapNotNull { key ->
            val value: Any? = when (key) {
                "time-of-day" -> Instant.now(clock).toString()
                "client-ip" -> headers?.getRequestHeader("X-Forwarded-For")?.firstOrNull()
                "idempotency-key" -> headers?.getRequestHeader("Idempotency-Key")?.firstOrNull()
                "azp" -> serviceToken?.getClaim<String>("azp")
                "subject" -> serviceToken?.subject
                "preferred_username" -> serviceToken?.getClaim<String>("preferred_username")
                else -> null
            }
            value?.let { key to it }
        }.toMap()
    }

    private fun extractResource(ctx: InvocationContext, annotation: Authorize, expr: String): ResourceRef? {
        val fault = "resource expression '${annotation.resource}' names no readable parameter or property"
        if ('@' in expr) {
            val parts = expr.split('@')
            if (parts.size != 2) return onWiringFault(ctx, annotation.action, "misconfigured", fault)
            val name = extractResource(ctx, annotation, parts[0]) ?: return null
            val version = extractResource(ctx, annotation, parts[1]) ?: return null
            return name.copy(id = "${name.id}@${version.id}")
        }
        // "#param" -> whole parameter; "#param.field" -> one property of that parameter
        // (ADR-0206), resolved via the parameter's own primary-constructor properties —
        // one level deep only, no nested paths.
        val (paramName, fieldName) = expr.removePrefix("#").split('.', limit = 2)
            .let { it[0] to it.getOrNull(1) }
        // First parameter on instance functions is the receiver; skip it.
        val paramIndex = ctx.method.kotlinFunction?.parameters.orEmpty()
            .drop(1)
            .indexOfFirst { it.name == paramName }
        if (!expr.startsWith("#") || paramIndex !in ctx.parameters.indices) {
            return onWiringFault(ctx, annotation.action, "misconfigured", fault)
        }
        val argValue = ctx.parameters[paramIndex] ?: return null
        val type = annotation.action.substringBefore('.')
        val resolvedValue = if (fieldName == null) {
            argValue
        } else {
            resourceField(argValue, fieldName).getOrElse {
                log.warnf("resource field '%s' could not be read: %s", fieldName, it.javaClass.simpleName)
                return onWiringFault(ctx, annotation.action, "misconfigured", fault)
            } ?: return null
        }
        return ResourceRef(type = type, id = resolvedValue.toString())
    }

    private fun principalType(sc: SecurityContext, authenticatedIdentity: SecurityIdentity): String {
        // The agent convention is on the verified bearer token's `sub`, not on
        // SecurityContext.name (which may be a display/preferred username).
        // Keep the existing HUMAN policy type for service accounts; the approval
        // record separately preserves their SERVICE_ACCOUNT provenance.
        val name = sc.userPrincipal?.name ?: return "ANONYMOUS"
        val subject = (authenticatedIdentity.principal as? JsonWebToken)?.subject
        if (subject?.startsWith("agent:") == true) return "AI_AGENT"
        return if (name.startsWith("agent:") && subject == null) "UNKNOWN" else "HUMAN"
    }

    private companion object {
        const val APPROVAL_ID_HEADER = "X-Approval-Id"
        const val PENDING_APPROVAL_STATUS = 202
        const val UNKNOWN = "unknown"
    }
}

private suspend fun ApprovalStore.createFor(
    action: String,
    query: AuthzQuery,
    maker: SecurityIdentity,
    binding: ApprovalRequestBinding,
) = createByPerson(
    action,
    query.resource?.id,
    query.principal.id,
    makerPersonId = StaffIdentities.personOf(maker),
    binding = if (ApprovalTenant.scoped(action)) {
        binding.copy(tenant = ApprovalTenant.requireStaffTenant(maker))
    } else {
        binding
    },
    makerActorKind = makerActorKind(query, maker),
)

private const val CUSTOMER_ACTION_PREFIX = "customer."
private const val TOKEN_AZP_ATTRIBUTE = "token_azp"
private const val TOKEN_ACT_ATTRIBUTE = "token_act"
private val UNREADABLE_CLAIM = Any()

/**
 * For every `customer.*` action, the issuing client (`token_azp`) and whether the token was
 * exchanged or delegated (`token_act`, presence of an `act` claim) — added unconditionally so
 * `rest.rego` can tell the customer's own app session from any other customer-realm token
 * (e.g. one issued to a connected MCP client) without each endpoint having to opt in (#16848).
 * Additive: no other action gains a key, and a policy that does not read them is unaffected.
 * An unreadable `azp` is simply absent, which the policy treats as "not the app" (fail closed);
 * an unreadable `act` counts as present, because it can never prove "not delegated".
 */
internal fun customerTokenAttributes(action: String, principal: java.security.Principal?): Map<String, Any?> {
    if (!action.startsWith(CUSTOMER_ACTION_PREFIX)) return emptyMap()
    val jwt = principal as? JsonWebToken ?: return emptyMap()
    val azp = runCatching { jwt.getClaim<Any?>("azp") }.getOrNull() as? String
    val act = runCatching { jwt.getClaim<Any?>("act") }.getOrElse { UNREADABLE_CLAIM }
    return buildMap {
        azp?.let { put(TOKEN_AZP_ATTRIBUTE, it) }
        put(TOKEN_ACT_ATTRIBUTE, act != null)
    }
}

private const val TOKEN_ACR_ATTRIBUTE = "token_acr"
private const val TOKEN_AUTH_TIME_ATTRIBUTE = "token_auth_time"

/**
 * ADR-0399 staff step-up: the verified access token's authentication-context class (`acr`) and
 * the epoch second of the authentication it records (`auth_time`), for every action, so
 * `rest.rego` can decide whether a `rules.yaml: step_up.actions` entry was reached with a fresh
 * passkey assertion. Additive: a policy that does not read them is unaffected. An absent or
 * unreadable claim is simply omitted, which the policy treats as a step-up miss (fail closed).
 */
internal fun stepUpTokenAttributes(principal: java.security.Principal?): Map<String, Any?> {
    val jwt = principal as? JsonWebToken ?: return emptyMap()
    val acr = runCatching { jwt.getClaim<Any?>("acr") }.getOrNull()?.let(::stringClaimOf)
    val authTime = runCatching { jwt.getClaim<Any?>("auth_time") }.getOrNull()?.let(::epochSecondsOf)
    return buildMap {
        acr?.let { put(TOKEN_ACR_ATTRIBUTE, it) }
        authTime?.let { put(TOKEN_AUTH_TIME_ATTRIBUTE, it) }
    }
}

/** Identity attribute a service's elevation augmentor sets (ADR-0406 D3). */
const val ADMIN_ELEVATION_IDENTITY_ATTRIBUTE = "openbank.admin-elevation"

/**
 * ADR-0406 JIT admin elevation: when a service's augmentor has elevated this request from a
 * server-side record, forward that record's id, expiry (epoch seconds), roles and access to OPA so
 * `rest.rego` can veto an expired, machine-held, READ-only-violating or excluded-action use. The
 * attribute is set only by in-process code from the service's own database, never from a header or
 * a token claim, so a client cannot supply it. Absent ⇒ no keys (the policy's elevation rules are
 * then inert). A malformed attribute yields an `admin_elevation_id` with no expiry, which the policy
 * treats as expired (fail closed).
 */
internal fun adminElevationAttributes(identity: SecurityIdentity?): Map<String, Any?> {
    // Defensive: an identity implementation (or a test double) that cannot answer getAttribute is
    // simply not elevated. Absence of the attribute grants nothing, so failing open here is safe.
    val attribute = runCatching { identity?.getAttribute<Any?>(ADMIN_ELEVATION_IDENTITY_ATTRIBUTE) }.getOrNull()
        ?: return emptyMap()
    val raw = attribute as? Map<*, *> ?: return mapOf("admin_elevation_id" to null)
    val caseValue = raw["restricted_case_id"]
    val caseId = (caseValue as? String)?.takeIf { value ->
        runCatching { java.util.UUID.fromString(value).toString() == value }.getOrDefault(false)
    }
    // A restricted grant without a case, or a case on an ordinary grant, is malformed.
    val invalidCase = caseValue != null && caseId == null
    if (invalidCase || (raw["restricted"] == true) != (caseId != null)) {
        return mapOf("admin_elevation_id" to null)
    }
    return buildMap {
        put("admin_elevation_id", raw["id"] as? String)
        (raw["expires_at"] as? Long)?.let { put("admin_elevation_expires_at", it) }
        (raw["roles"] as? Collection<*>)?.takeIf { roles -> roles.all { it is String } }
            ?.let { put("admin_elevation_roles", it.toList()) }
        (raw["access"] as? String)?.let { put("admin_elevation_access", it) }
        // Restricted (tipping-off) scope, ADR-0406 D7: forwarded only as booleans/epoch seconds the
        // service read from its own row. Absent or malformed ⇒ not restricted (the policy then keeps
        // every tipping-off action vetoed), never "restricted by default".
        (raw["restricted"] as? Boolean)?.let { put("admin_elevation_restricted", it) }
        caseId?.let { put("admin_elevation_restricted_case_id", it) }
        (raw["approved"] as? Boolean)?.let { put("admin_elevation_approved", it) }
        (raw["granted_at"] as? Long)?.let { put("admin_elevation_granted_at", it) }
    }
}

/** smallrye-jwt may surface a string claim as a String or a JsonString. */
private fun stringClaimOf(raw: Any): String? = when (raw) {
    is String -> raw
    is jakarta.json.JsonString -> raw.string
    else -> null
}

/** smallrye-jwt may surface a numeric claim as a Number or a JsonNumber. */
private fun epochSecondsOf(raw: Any): Long? = when (raw) {
    is Number -> raw.toLong()
    is jakarta.json.JsonNumber -> raw.longValue()
    is String -> raw.toLongOrNull()
    else -> null
}

/**
 * Reads one property off [target] by name (ADR-0206 dotted-path resource extraction); its value may
 * be `null`. A failure covers both a property that does not exist and a parameter type Kotlin
 * reflection cannot read (`KotlinReflectionInternalError` is an `Error`), so the caller refuses both
 * the same way.
 */
private fun resourceField(target: Any, fieldName: String): Result<Any?> = runCatching {
    target::class.memberProperties.first { it.name == fieldName }.getter.call(target)
}

/** Keycloak's service-account username convention: `service-account-<clientId>`. */
internal const val SERVICE_ACCOUNT_PREFIX = ServiceAccountIdentity.PRINCIPAL_PREFIX

/**
 * #10486: the INFO line that proves, per request, WHICH machine identity an enforced decision was
 * about. The migration off the shared `openbank-services` client moves money-path writes to
 * per-service principals, and "the post now arrives as service-account-openbank-lending" was
 * otherwise observable only as a `reason` tag on a counter — never as a line an owner can grep
 * for one request after a deploy.
 *
 * Deliberately narrow, so it can sit at INFO on every money-path call:
 * - **machine principals only** (`service-account-*`); a human or AI-agent principal returns
 *   `null`, so no end-user subject id reaches the log (those stay at DEBUG above);
 * - **no resource**: a resource id is often an account or party UUID, which is exactly what this
 *   line must not carry; action + principal + reason is enough to attribute the call;
 * - never a token or claim — the principal id is the Keycloak client's service-account NAME,
 *   which is public in the realm template.
 */
internal fun m2mDecisionLine(action: String, principalId: String, outcome: String, reason: String?): String? {
    if (!principalId.startsWith(SERVICE_ACCOUNT_PREFIX)) return null
    return "authz m2m decision: outcome=$outcome action=$action principal=$principalId " +
        "reason=${reason ?: "unspecified"}"
}

/*
 * `awaitOffEventLoop` lived here until #9874: a `runBlocking { withContext(Dispatchers.IO) { … } }`
 * bridge used by the three suspending call sites above.
 *
 * Its KDoc's diagnosis of #5631 was right and is worth keeping: `Vertx.executeBlocking` propagates
 * the CALLING duplicated context into its own `Future`, so blocking on that future self-deadlocks
 * one hop later, and `Dispatchers.IO` avoids that because it is not a Vert.x construct and carries
 * no context to propagate.
 *
 * What that fix could not avoid is the OUTER `runBlocking`. It parks whichever thread the
 * interceptor runs on, and for a suspend endpoint that is a Vert.x event loop — of which there is
 * one per CPU. Measured with `-XX:ActiveProcessorCount=2`: two four-eyes requests park both loops
 * and the reactive Redis completion has nowhere left to run. [AuthorizeInterceptor.authorize] now
 * joins the caller's coroutine instead, so no thread is parked at all and the helper has no
 * remaining call site.
 */

/**
 * A supplied approval only unlocks THIS exact action, resource, original maker and request
 * ([requestFingerprint], see [ApprovalRequestBindings]). An approval with no fingerprint was not
 * issued by this interceptor and never satisfies it, and neither does one whose approver was shown a
 * cut summary ([hasCutSummary]).
 *
 * Top-level rather than a class member because it reads no interceptor state, and
 * [AuthorizeInterceptor] sits at detekt's `TooManyFunctions` bound — which fires AT the threshold,
 * not above it.
 */
private fun makerActorKind(query: AuthzQuery, authenticatedIdentity: SecurityIdentity): MakerActorKind {
    val verifiedServiceAccount = ServiceAccountIdentity.verifiedClientId(authenticatedIdentity) != null
    return when {
        query.principal.type == "AI_AGENT" -> MakerActorKind.AI_AGENT
        verifiedServiceAccount -> MakerActorKind.SERVICE_ACCOUNT
        !ServiceAccountIdentity.isVerifiedPerson(authenticatedIdentity) -> MakerActorKind.UNKNOWN
        query.principal.type == "HUMAN" && "ROLE_CUSTOMER" in query.principal.roles -> MakerActorKind.CUSTOMER_PARTY
        query.principal.type == "HUMAN" -> MakerActorKind.HUMAN
        else -> MakerActorKind.UNKNOWN
    }
}

internal fun PendingApproval?.satisfies(
    action: String,
    resourceId: String?,
    maker: String,
    requestFingerprint: String,
): Boolean = this != null &&
    status == ApprovalStatus.APPROVED &&
    this.action == action &&
    this.resourceId == resourceId &&
    makerId == maker &&
    this.requestFingerprint == requestFingerprint &&
    !hasCutSummary()
