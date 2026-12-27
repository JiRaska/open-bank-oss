// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest

import com.openbank.domestic.application.port.`in`.DomesticPaymentUseCase
import com.openbank.domestic.application.port.`in`.ListDomesticPaymentsQuery
import com.openbank.domestic.application.port.`in`.PaymentConfirmationUseCase
import com.openbank.domestic.application.usecase.DomesticPaymentNotFoundException
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.InitiatorScope
import com.openbank.domestic.infrastructure.rest.dto.CreateDomesticPaymentRequest
import com.openbank.domestic.infrastructure.rest.dto.DomesticPaymentResponse
import com.openbank.domestic.infrastructure.rest.dto.DomesticPaymentSubmissionLookup
import com.openbank.domestic.infrastructure.rest.dto.TransitionDomesticPaymentStatusRequest
import com.openbank.domestic.infrastructure.rest.dto.toResponse
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.FourEyesConsumption
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.web.SYNTHETIC_TAINT_PROPERTY
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.net.URI
import java.util.UUID

@Path("/api/v1/domestic-payments")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Domestic Payments", description = "Domestic CZK payment lifecycle")
class DomesticPaymentResource(
    private val paymentUseCase: DomesticPaymentUseCase,
    private val confirmationUseCase: PaymentConfirmationUseCase,
    private val initiatorScopes: InitiatorScopes,
) {

    // OIDC identity is taken from the CDI request-scoped SecurityIdentity, NOT the
    // JAX-RS @Context SecurityContext — consistent with how account-service resolves identity
    // in suspend resource methods (smallrye-context-propagation carries it across dispatches).
    @Inject
    lateinit var identity: SecurityIdentity

    /** Which four-eyes approval `@Authorize` consumed for this request, if any. */
    @Inject
    lateinit var fourEyesConsumption: Instance<FourEyesConsumption>

    private val actorId: UUID?
        get() = (identity.principal as? JsonWebToken)?.subject?.let {
            runCatching { UUID.fromString(it) }.getOrNull()
        }

    /** Issuer-qualified when a JWT supplies one, so equal subjects from different realms never share a key. */
    private val actorScope: String
        get() {
            val principal = identity.principal
            val jwt = principal as? JsonWebToken
            val issuer = jwt?.getClaim<Any>("iss")?.toString()?.trim()?.ifBlank { null }
            val subject = jwt?.subject?.trim()?.ifBlank { null }
                ?: principal.name.trim().ifBlank { error("Authenticated principal has no stable scope") }
            return listOfNotNull(issuer, subject).joinToString("\u001f")
        }

    @POST
    // ROLE_API admits a machine to the method; InitiatorScopes then confines it (ADR-0335 D5): a
    // declared scoped initiator pays only from its configured account, any other ROLE_API-only
    // caller from none — independently of the OPA decision.
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS", "ROLE_API")
    @Authorize(action = "domestic-payment.create")
    @Operation(summary = "Create a domestic payment")
    suspend fun createPayment(
        request: CreateDomesticPaymentRequest,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @Context requestContext: ContainerRequestContext,
        @HeaderParam(ORIGINAL_SUBMISSION_KEY_DIGEST_HEADER) originalSubmissionKeyDigest: String? = null,
    ): Response = submitPayment(request, idempotencyKey, requestContext, originalSubmissionKeyDigest)

    @POST
    @Path("/approval-releases")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_API")
    @Authorize(action = "domestic-payment.create")
    @Operation(summary = "Release a mode-bound domestic approval from verified customer edge")
    suspend fun releaseApproval(
        request: CreateDomesticPaymentRequest,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(ORIGINAL_SUBMISSION_KEY_DIGEST_HEADER) originalSubmissionKeyDigest: String?,
        @Context requestContext: ContainerRequestContext,
    ): Response {
        requireCustomerEdge()
        requireNotNull(originalSubmissionKeyDigest) { "$ORIGINAL_SUBMISSION_KEY_DIGEST_HEADER is required" }
        return submitPayment(request, idempotencyKey, requestContext, originalSubmissionKeyDigest)
    }

    private suspend fun submitPayment(
        request: CreateDomesticPaymentRequest,
        idempotencyKey: String?,
        requestContext: ContainerRequestContext,
        originalSubmissionKeyDigest: String?,
    ): Response {
        // #3104 — the guard below could not run when the header was ABSENT: JAX-RS injected null,
        // and `null.isNotBlank()` threw NPE, so the very case it exists for answered 500. `suspend`
        // hid it further, since Kotlin emits no checkNotNullParameter intrinsic for a suspend
        // function — the null reached the first dereference instead of failing at the boundary.
        require(!idempotencyKey.isNullOrBlank()) { "Idempotency-Key header is required" }
        val customerScope = request.customerSubmissionScope?.let {
            requireCustomerEdge()
            validatedDigest(it, "customer submission scope")
        }
        val originalDigest = originalSubmissionKeyDigest?.let {
            requireCustomerEdge()
            validatedDigest(it, "original submission digest")
        }
        // ADR-0400 D7: only the verified customer-edge workload may say a payment came from an MCP
        // proposal; anyone else naming an origin is refused, never silently ignored.
        val origin = request.initiationOrigin?.let {
            requireCustomerEdge()
            it.toDomain()
        }

        // SyntheticTaintRequestFilter accepts this flag only after authenticating a configured
        // canary principal. Read its request property, never the caller's header or coroutine MDC,
        // then persist it through the outbox boundary for asynchronous consumers.
        val result = paymentUseCase.createPayment(
            request.toCommand(
                idempotencyKey,
                actorId,
                actorScope,
                requestContext.getProperty(SYNTHETIC_TAINT_PROPERTY) == true,
            ).copy(
                initiatorScope = initiatorScopes.of(identity),
                customerSubmissionScope = customerScope,
                originalSubmissionKeyDigest = originalDigest,
                initiationOrigin = origin,
                initiator = identity.initiator(),
            ),
        )
        val responseBody = result.payment.forCaller(identity)

        val response = Response.created(URI.create("/api/v1/domestic-payments/${result.payment.id}"))
            .entity(responseBody)
        if (result.replayed) response.header("X-Idempotency-Replayed", "true")
        return response.build()
    }

    @POST
    @Path("/submissions/lookup")
    @RolesAllowed("ROLE_OPERATOR")
    @Authorize(action = "domestic-payment.read")
    @Operation(summary = "Reconcile a customer submission by its original idempotency key")
    suspend fun lookupDomesticPaymentSubmission(
        request: DomesticPaymentSubmissionLookup?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        requireCustomerEdge()
        require(!idempotencyKey.isNullOrBlank() && idempotencyKey.length <= IDEMPOTENCY_KEY_MAX_LENGTH) {
            "Idempotency-Key must be between 1 and 128 characters"
        }
        val lookup = requireNotNull(request) { "A submission lookup is required" }
        val accountId = requireNotNull(lookup.debtorAccountId) { "debtorAccountId is required" }
        val scope = validatedDigest(lookup.customerSubmissionScope, "customer submission scope")
        val originalDigest = lookup.originalSubmissionKeyDigest?.let {
            validatedDigest(it, "original submission digest")
        }
        val payment = paymentUseCase.findCustomerSubmission(idempotencyKey, accountId, scope, originalDigest)
        val result = if (payment == null) {
            mapOf("outcome" to "UNKNOWN")
        } else {
            buildMap {
                put("outcome", "FOUND")
                put("paymentId", payment.id.toString())
                // The one customer-edge read of a status on this rail: a hold is not shown as one.
                put("status", payment.status.customerFacing.name)
                payment.originalSubmissionKeyDigest?.let { put("originalSubmissionKeyDigest", it) }
            }
        }
        return Response.ok(result).header("Cache-Control", "no-store").build()
    }

    private fun requireNonThirdParty() {
        if (initiatorScopes.of(identity) is InitiatorScope.ThirdParty) {
            throw ForbiddenException("Caller may not access this payment operation")
        }
    }

    private fun requireCustomerEdge() {
        if (!ServiceAccountIdentity.isPrincipal(identity, CUSTOMER_EDGE)) {
            throw ForbiddenException("Customer submission scope is restricted to customer-edge")
        }
    }

    private fun validatedDigest(digest: String?, field: String): String {
        require(digest != null && SUBMISSION_DIGEST.matches(digest)) { "Invalid $field" }
        return digest
    }

    @GET
    @Path("/{paymentId}")
    // ROLE_API is admitted for psd2-service only, and only to payments it initiated (#15016).
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS", "ROLE_API")
    @Authorize(action = "domestic-payment.read", resource = "#paymentId")
    @Operation(summary = "Get a domestic payment by ID")
    suspend fun getPayment(@PathParam("paymentId") paymentId: UUID): Response {
        val thirdParty = initiatorScopes.of(identity) is InitiatorScope.ThirdParty
        if (!thirdParty && PAYMENT_READ_ROLES.none(identity::hasRole)) {
            throw ForbiddenException("Caller may not read payments")
        }
        val payment = paymentUseCase.getPayment(paymentId)
        // Answered as absent, so another customer's payment is not even confirmed to exist.
        if (thirdParty && (!payment.initiatedByPsd2 || !InitiatorScope.ThirdParty.permitsKey(payment.idempotencyKey))) {
            throw DomesticPaymentNotFoundException(paymentId)
        }
        return Response.ok(payment.forCaller(identity)).build()
    }

    @GET
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS", "ROLE_API")
    @Authorize(action = "domestic-payment.list")
    @Operation(summary = "List domestic payments")
    suspend fun listPayments(
        @QueryParam("status") status: String?,
        @QueryParam("debtorAccountId") debtorAccountId: UUID?,
        @QueryParam("limit") @DefaultValue("50") limit: Int,
        @QueryParam("offset") @DefaultValue("0") offset: Int,
    ): Response {
        requireNonThirdParty()
        val payments = paymentUseCase.listPayments(
            ListDomesticPaymentsQuery(
                status = status?.let(DomesticPaymentStatus::valueOf),
                debtorAccountId = debtorAccountId,
                limit = limit,
                offset = offset,
            ),
        )
        return Response.ok(payments.map { it.forCaller(identity) }).build()
    }

    /**
     * Customer-facing "download confirmation" action (ADR-0248 #3). Strictly additive and
     * read-only: renders synchronously, on request only, off the payment's own persisted status
     * record — no pre-generation, no caching, nothing written here or in document-service. Only
     * meaningful once a payment has SETTLED (409 otherwise, mapped from [PaymentNotSettledMapper]).
     */
    @GET
    @Path("/{paymentId}/confirmation")
    @Produces(MediaType.TEXT_HTML)
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS")
    @Authorize(action = "domestic-payment.confirmation.read", resource = "#paymentId")
    @Operation(summary = "Download the payment confirmation document for a SETTLED payment")
    suspend fun getConfirmation(@PathParam("paymentId") paymentId: UUID, @QueryParam("lang") lang: String?): Response {
        requireNonThirdParty()
        val html = confirmationUseCase.getConfirmation(paymentId, lang)
        return Response.ok(html, MediaType.TEXT_HTML_TYPE).build()
    }

    @PATCH
    @Path("/{paymentId}/status")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS")
    // Action namespace is the money-path scope (`domestic-payment.`, rules.yaml
    // money_path_services normalised) — NOT camelCase — so the base rest.rego
    // four_eyes rule can flag any future four-eyes verb (transfer/release/...)
    // on this rail. Renamed from `domesticPayment.transitionStatus` while the
    // service was still advisory-only (no behavioral change, ADR-0034 Phase 5).
    @Authorize(action = "domestic-payment.transitionStatus", resource = "#paymentId")
    @Operation(summary = "Transition domestic payment status")
    suspend fun transitionStatus(
        @PathParam("paymentId") paymentId: UUID,
        request: TransitionDomesticPaymentStatusRequest,
    ): Response {
        requireNonThirdParty()
        // Never a reason to refuse: the approval is already spent, so an id this service cannot
        // record must cost the reconciliation evidence and not the transition itself.
        val consumedApprovalId = fourEyesConsumption.get().consumedApprovalId
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val payment = paymentUseCase.transitionStatus(request.toCommand(paymentId, consumedApprovalId))
        return Response.ok(payment.toResponse()).build()
    }

    private companion object {
        const val CUSTOMER_EDGE = CUSTOMER_EDGE_PRINCIPAL
        val PAYMENT_READ_ROLES = listOf("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS")
        const val ORIGINAL_SUBMISSION_KEY_DIGEST_HEADER = "X-OpenBank-Original-Submission-Key-Digest"
        const val IDEMPOTENCY_KEY_MAX_LENGTH = 128
        val SUBMISSION_DIGEST = Regex("[0-9a-f]{64}")
    }
}

/**
 * The payment as this caller may see it. The customer edge serves the customer, who is not
 * shown that a payment is held (ADR-0374 D13): it reads a hold as RECEIVED on every read of this
 * resource, as on the submission lookup. Nor is the customer told which control rejected a
 * payment: a reason that names one reads as the neutral DECLINED, and the detail is always withheld
 * ([com.openbank.domestic.domain.model.CustomerFacingRejectReason]). Every other caller reads
 * the real status, reason and detail.
 */
internal fun DomesticPayment.forCaller(identity: SecurityIdentity): DomesticPaymentResponse {
    val response = toResponse()
    return if (ServiceAccountIdentity.isOneOf(identity, CUSTOMER_VIEW_PRINCIPALS)) {
        val shown = rejectReason?.customerFacing
        response.copy(
            status = status.customerFacing.asRailStatus,
            rejectReason = shown?.asRailReason,
            // It explains the real reason and can carry the scheme's own code, also next to a reason that is shown.
            rejectDetail = null,
        )
    } else {
        response
    }
}

/** The customer edge's service account. */
internal const val CUSTOMER_EDGE_PRINCIPAL = "service-account-openbank-edge"

/** Callers shown the customer view of a payment. A third party must not learn of a hold either (#15016). */
private val CUSTOMER_VIEW_PRINCIPALS = setOf(CUSTOMER_EDGE_PRINCIPAL, InitiatorScopes.PSD2_PRINCIPAL)
