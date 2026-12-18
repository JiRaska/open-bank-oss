// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.lending.application.port.out.LoanApplicationRepository
import com.openbank.lending.application.usecase.DeclineReviewRefusedException
import com.openbank.lending.application.usecase.DeclineReviewUseCase
import com.openbank.lending.domain.model.LoanApplication
import com.openbank.lending.domain.model.WithdrawApplicationRequest
import com.openbank.lending.infrastructure.intake.CustomerIntakeConfig
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.RequestFingerprints
import com.openbank.libs.lending.origination.CreditJourneyProjection
import com.openbank.libs.lending.origination.CreditJourneyView
import com.openbank.libs.lending.origination.CreditRequirement
import com.openbank.libs.lending.origination.OriginationState
import io.quarkus.security.identity.SecurityIdentity
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.util.UUID

/**
 * The customer-readable projection of an origination journey (ADR-0269 rule 3, ADR-0211 D1 states).
 *
 * This is the read half of the customer intake pair: `CustomerIntakeResource` files an application,
 * this route says where it got to. Without it the app's flow ends at submission, which is what it
 * did before this slice — a form into a void.
 *
 * ## What the projection deliberately does NOT carry
 *
 * No rate, no instalment, no APRC, no approval probability. Price is ADR-0269 rule 4 and arrives as
 * a server quote or a binding offer object, both of which are separate work (#6214). A number
 * invented here would be the exact defect the ADR exists to prevent — a customer plans a year
 * around an instalment.
 *
 * ## Caller and ownership
 *
 * Same shape as the intake POST: the edge's named principal is the only permitted caller, and the
 * party id comes from `X-Customer-Party-Id`, set by the edge from the customer JWT. A row whose
 * `partyId` does not match the header is not returned — a foreign application id must read as
 * "not found", never as someone else's credit history.
 */
@Path("/api/v1/lending/intake")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Lending", description = "Customer self-service origination intake")
@RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
class CustomerCreditJourneyResource(
    private val applications: LoanApplicationRepository,
    private val apply: com.openbank.lending.application.port.`in`.ApplyForLoanUseCase,
    private val config: CustomerIntakeConfig,
    private val identity: SecurityIdentity,
    private val idempotencyStore: IdempotencyStore,
    private val objectMapper: ObjectMapper,
    private val declineReviews: DeclineReviewUseCase,
) {
    @GET
    @Path("/applications")
    @Authorize(action = "lending.intake", resource = "")
    @Operation(summary = "The caller's own credit applications as customer-readable journeys (edge only)")
    fun list(@HeaderParam(CustomerIntakeResource.PARTY_HEADER) partyHeader: String?): Uni<Response> {
        if (!callerIsPermitted()) return Uni.createFrom().item(refusal())
        val partyId = scopeOf(partyHeader) ?: return Uni.createFrom().item(badParty())
        return applications.findByParty(partyId)
            .map { list -> Response.ok(list.map { it.toJourneyDto() }).build() }
    }

    @GET
    @Path("/applications/{id}")
    @Authorize(action = "lending.intake", resource = "")
    @Operation(summary = "One of the caller's own credit applications as a customer-readable journey")
    fun one(
        @HeaderParam(CustomerIntakeResource.PARTY_HEADER) partyHeader: String?,
        @PathParam("id") id: String,
    ): Uni<Response> {
        if (!callerIsPermitted()) return Uni.createFrom().item(refusal())
        val partyId = scopeOf(partyHeader) ?: return Uni.createFrom().item(badParty())
        val applicationId = runCatching { UUID.fromString(id) }.getOrNull()
            ?: return Uni.createFrom().item(notFound())
        return applications.findByParty(partyId).map { list ->
            // Filtered by owner, not fetched by id and then checked: a not-found and a
            // not-yours must be indistinguishable to the caller, or the id space leaks.
            list.firstOrNull { it.id.value == applicationId }
                ?.let { Response.ok(it.toJourneyDto()).build() }
                ?: notFound()
        }
    }

    /**
     * The customer's own pre-disbursement withdrawal (ADR-0211 D1: any pre-DISBURSED state the
     * graph permits → WITHDRAWN). The ownership check is the same owner-filtered read as `one`:
     * a foreign application id must read as "not found", never as someone else's credit history
     * — and the machine + CAS claim in the use case is what actually decides whether the state
     * may still be abandoned. The actor recorded in evidence is the edge's vouched principal,
     * the same attribution the intake POST uses.
     */
    @POST
    @Path("/applications/{id}/withdraw")
    @Authorize(action = "lending.intake", resource = "")
    @Operation(summary = "Withdraw one of the caller's own applications before disbursement (edge only)")
    suspend fun withdraw(
        @HeaderParam(CustomerIntakeResource.PARTY_HEADER) partyHeader: String?,
        @PathParam("id") id: String,
        request: WithdrawApplicationRequest,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        if (!callerIsPermitted()) return refusal()
        val partyId = scopeOf(partyHeader) ?: return badParty()
        // #8351 money-path POST: the replay key is REQUIRED; libs-runtime maps the
        // IllegalArgumentException to 400. A keyed retry replays the stored outcome instead of
        // re-running a transition the machine would now refuse (the edge contract differs from
        // the optional-key intake POST, where a second application is a legitimate call).
        require(!idempotencyKey.isNullOrBlank()) { "Idempotency-Key header is required" }
        val applicationId = runCatching { UUID.fromString(id) }.getOrNull() ?: return notFound()
        val requestHash = RequestFingerprints.of(
            objectMapper,
            "POST",
            "/api/v1/lending/intake/applications/$id/withdraw",
            request,
        )
        return idempotencyStore.submitOnce(
            "lending:intake-withdraw:$applicationId:${identity.principal?.name.orEmpty()}:$idempotencyKey",
            requestHash,
            INTAKE_WITHDRAW_KEY_TTL_SECONDS,
        ) {
            val owned = applications.findByParty(partyId).awaitSuspending()
                .firstOrNull { it.id.value == applicationId }
                ?: return@submitOnce notFound()
            try {
                val withdrawn = apply.withdraw(owned.id, request, identity.principal?.name.orEmpty()).awaitSuspending()
                Response.ok(objectMapper.writeValueAsString(withdrawn.toJourneyDto()))
                    .type(MediaType.APPLICATION_JSON).build()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                // The machine refused (terminal, or SIGNED and later): the customer's honest
                // answer is "this can no longer be withdrawn", keyed like the other refusals.
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }
        }
    }

    /**
     * The applicant's request for human review of a decision-engine decline. A person decides
     * it. The request takes no statement from the customer, and the answer carries the status without
     * a reason for the outcome. The party is the edge-vouched header, never a body field; a foreign
     * application id reads as not found. One review per application, so a repeat answers 200
     * with the existing review and the first request 201; the `Idempotency-Key` is required like the
     * neighbouring money-path POSTs and replays the stored answer for a retry.
     * Refusals are 409 with a stable code: NOT_ENGINE_DECLINE, REVIEW_WINDOW_ELAPSED.
     */
    @POST
    @Path("/applications/{id}/decline-review")
    @Authorize(action = "lending.intake", resource = "")
    @Operation(summary = "Request human review of an engine decline of one of the caller's applications (edge only)")
    suspend fun requestDeclineReview(
        @HeaderParam(CustomerIntakeResource.PARTY_HEADER) partyHeader: String?,
        @PathParam("id") id: String,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        if (!callerIsPermitted()) return refusal()
        val partyId = scopeOf(partyHeader) ?: return badParty()
        // #8351 money-path POST: the replay key is REQUIRED; libs-runtime maps the
        // IllegalArgumentException to 400.
        require(!idempotencyKey.isNullOrBlank()) { "Idempotency-Key header is required" }
        val applicationId = runCatching { UUID.fromString(id) }.getOrNull() ?: return notFound()
        val requestHash = RequestFingerprints.of(
            objectMapper,
            "POST",
            "/api/v1/lending/intake/applications/$id/decline-review",
            null,
        )
        return idempotencyStore.submitOnce(
            "lending:intake-decline-review:$partyId:$applicationId:${identity.principal?.name.orEmpty()}:$idempotencyKey",
            requestHash,
            INTAKE_WITHDRAW_KEY_TTL_SECONDS,
        ) {
            try {
                val result = declineReviews.requestReview(applicationId, partyId).awaitSuspending()
                Response.status(if (result.created) HTTP_CREATED else HTTP_OK)
                    .entity(objectMapper.writeValueAsString(result.review.toCustomerDto()))
                    .type(MediaType.APPLICATION_JSON).build()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DeclineReviewRefusedException) {
                if (e.code == DeclineReviewRefusedException.NOT_FOUND) {
                    notFound()
                } else {
                    Response.status(HTTP_CONFLICT).entity(mapOf("error" to e.code, "message" to e.message)).build()
                }
            }
        }
    }

    /**
     * Whether this CALLER may use the endpoint at all. Deliberately takes no request data: the
     * decision rests only on the authenticated principal and on configuration.
     *
     * Split from [scopeOf] on CodeQL's `java/tainted-permissions-check` finding, and the finding
     * was fair. The two questions really are different — "may you call this" is about the edge's
     * M2M identity, "whose rows do you get" is about a header — and answering them in one function
     * meant request data flowed into an authorization decision. It also read as though a
     * well-formed header could earn access, which was never the intent and is exactly the kind of
     * thing a later edit turns true by accident.
     */
    private fun callerIsPermitted(): Boolean {
        if (!config.enabled) return false
        return ServiceAccountIdentity.isPrincipal(identity, config.callerPrincipal.orElse(""))
    }

    /**
     * The party whose rows the (already-authorised) caller is asking for. A query SCOPE, never a
     * permission: by the time this runs, the caller has been admitted or refused on its own merits.
     */
    private fun scopeOf(partyHeader: String?): UUID? =
        partyHeader?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.takeIf { it != ZERO_UUID }

    private fun refusal(): Response =
        Response.status(HTTP_FORBIDDEN).entity(mapOf("error" to "caller is not the customer-edge intake principal"))
            .build()

    /**
     * A missing or malformed party header from an ALREADY-AUTHORISED caller is a bad request, not a
     * 403: the caller is permitted, the request is not well-formed. Keeping the two apart also
     * keeps the 403 meaning exactly one thing — "you are not the edge".
     */
    private fun badParty(): Response = Response.status(HTTP_BAD_REQUEST)
        .entity(mapOf("error" to "${'$'}{CustomerIntakeResource.PARTY_HEADER} is missing or not a UUID"))
        .build()

    private fun notFound(): Response =
        Response.status(HTTP_NOT_FOUND).entity(mapOf("error" to "application not found")).build()

    companion object {
        private val ZERO_UUID = UUID(0, 0)
        private const val HTTP_OK = 200
        private const val HTTP_CREATED = 201
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_CONFLICT = 409
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_UNPROCESSABLE = 422
        private const val INTAKE_WITHDRAW_KEY_TTL_SECONDS = 300L
    }
}

/**
 * The wire shape. Flat and stable: the app renders it directly, so a rename here is a client break.
 *
 * [requirements] is empty in this slice — the requirement list is written by the steps that collect
 * documents and valuations, and none of those exist yet. Empty is the honest value: it says "we are
 * not waiting on you", which is true of every application in the current unsecured-only book.
 */
data class CustomerCreditJourneyDto(
    val id: String,
    val productKind: String,
    val state: String,
    val steps: List<CustomerCreditStepDto>,
    val requirements: List<CustomerCreditRequirementDto>,
    val awaitingCustomer: List<String>,
    val outcomeReasonCode: String?,
    val submittedAt: String,
)

/**
 * What the customer sees of a review: where it stands and nothing the reviewer wrote. The reviewer's
 * reason is an officer's internal note and is deliberately not exposed (see [decisionOutcomeReasonCode]).
 */
data class CustomerDeclineReviewDto(
    val id: String,
    val applicationId: String,
    val status: String,
    val requestedAt: String,
)

private fun com.openbank.lending.domain.model.DeclineReview.toCustomerDto() =
    CustomerDeclineReviewDto(id.toString(), applicationId.toString(), status.name, requestedAt.toInstant().toString())

data class CustomerCreditStepDto(val code: String, val status: String)

data class CustomerCreditRequirementDto(
    val code: String,
    val status: String,
    val completedByCustomer: Boolean,
    val reason: String?,
)

private fun LoanApplication.toJourneyDto(): CustomerCreditJourneyDto {
    val view: CreditJourneyView = CreditJourneyProjection.project(
        productKind = productKind,
        state = status,
        requirements = requirementsOf(this),
        outcomeReasonCode = decisionOutcomeReasonCode(),
    )
    return CustomerCreditJourneyDto(
        id = id.value.toString(),
        productKind = view.productKind.name,
        state = view.state.name,
        steps = view.steps.map { CustomerCreditStepDto(it.code, it.status.name) },
        requirements = view.requirements.map {
            CustomerCreditRequirementDto(it.code, it.status.name, it.completedByCustomer, it.reason)
        },
        awaitingCustomer = view.awaitingCustomer.map { it.code },
        outcomeReasonCode = view.outcomeReasonCode,
        submittedAt = createdAt.toInstant().toString(),
    )
}

/** No requirement collection exists yet — see [CustomerCreditJourneyDto]. */
private fun requirementsOf(@Suppress("UNUSED_PARAMETER") application: LoanApplication): List<CreditRequirement> =
    emptyList()

/**
 * The decision engine's reason codes, passed through only for a refused application.
 *
 * `decisionReasons` is the engine's own machine-readable list (ADR-0213); the free-text
 * `decisionReason` written by a human checker is deliberately NOT exposed — a customer-facing
 * refusal must not surface an officer's internal note verbatim.
 */
private fun LoanApplication.decisionOutcomeReasonCode(): String? =
    decisionReasons?.takeIf { it.isNotBlank() && status == OriginationState.DECLINED }
