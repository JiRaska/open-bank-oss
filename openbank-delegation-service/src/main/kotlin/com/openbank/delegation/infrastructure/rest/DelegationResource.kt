// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.application.port.`in`.CheckDelegationCommand
import com.openbank.delegation.application.port.`in`.CheckDelegationUseCase
import com.openbank.delegation.application.port.`in`.DelegationRecertificationUseCase
import com.openbank.delegation.application.port.`in`.GetDelegationUseCase
import com.openbank.delegation.application.port.`in`.OfferDelegationCommand
import com.openbank.delegation.application.port.`in`.OfferDelegationUseCase
import com.openbank.delegation.application.port.`in`.PreviewDelegationCommand
import com.openbank.delegation.application.port.`in`.PreviewDelegationUseCase
import com.openbank.delegation.application.port.`in`.RespondDelegationUseCase
import com.openbank.delegation.application.port.`in`.RevokeDelegationCommand
import com.openbank.delegation.application.port.`in`.RevokeDelegationUseCase
import com.openbank.delegation.application.port.`in`.SuspendDelegationCommand
import com.openbank.delegation.infrastructure.rest.dto.CheckDelegationRequest
import com.openbank.delegation.infrastructure.rest.dto.DelegationCheckResponse
import com.openbank.delegation.infrastructure.rest.dto.DelegationPreviewResponse
import com.openbank.delegation.infrastructure.rest.dto.DelegationRecertificationResponse
import com.openbank.delegation.infrastructure.rest.dto.DelegationResponse
import com.openbank.delegation.infrastructure.rest.dto.OfferDelegationRequest
import com.openbank.delegation.infrastructure.rest.dto.PreviewDelegationRequest
import com.openbank.delegation.infrastructure.rest.dto.RevokeDelegationRequest
import com.openbank.delegation.infrastructure.rest.dto.SuspendDelegationRequest
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.libs.authz.CustomerScope
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.idempotency.IdempotencyKeyReusedException
import com.openbank.libs.idempotency.IdempotencyRequestInProgressException
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.RequestFingerprints
import com.openbank.libs.idempotency.ReserveResult
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.UriInfo
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import org.jboss.logging.Logger
import java.util.UUID

private val log: Logger = Logger.getLogger("com.openbank.delegation.infrastructure.rest.IdempotencyReservation")

/**
 * `reserve` -> Reserved: run [block], then the fingerprinted `save`; any failure from [block]
 * releases the reservation and rethrows so a retry with the same body can succeed. Replay: the
 * stored response is returned verbatim. Mismatch/InFlight: throw the matching exception so
 * libs-runtime's mappers answer 409 IDEMPOTENCY_KEY_REUSED / IDEMPOTENCY_REQUEST_IN_PROGRESS.
 * Side effects never run before `reserve` returns [ReserveResult.Reserved]. Kept top-level (not a
 * class member) so it does not count against any resource class's detekt TooManyFunctions, and
 * `internal` because it is implementation plumbing shared by this module's REST classes, not
 * public API.
 */
internal suspend fun IdempotencyStore.withReservation(
    key: String,
    requestHash: String,
    ttlSeconds: Long = 86400,
    block: suspend () -> Triple<Int, String, java.net.URI?>,
): Response = when (val reservation = reserve(key, requestHash)) {
    is ReserveResult.Replay -> replayResponse(reservation.record.statusCode, reservation.record.responseBody)
    ReserveResult.Reserved -> {
        val (statusCode, body, location) = runCatching { block() }
            .onFailure {
                // Shielded from cancellation and never rethrows: a release failure must not mask
                // the ORIGINAL exception from block() (rethrown by getOrThrow() below), and a
                // cancelled caller must not abandon the release mid-flight and leave the key stuck
                // IN_PROGRESS for its full TTL.
                withContext(NonCancellable) {
                    runCatching { release(key, requestHash) }
                        .onFailure { releaseFailure ->
                            log.warn("Failed to release idempotency key after failure", releaseFailure)
                        }
                }
            }
            .getOrThrow()
        save(key, requestHash, statusCode, body, ttlSeconds)
        val builder = Response.status(statusCode).entity(body).type(MediaType.APPLICATION_JSON)
        location?.let { builder.location(it) }
        builder.build()
    }
    ReserveResult.Mismatch -> throw IdempotencyKeyReusedException()
    ReserveResult.InFlight -> throw IdempotencyRequestInProgressException()
}

private fun replayResponse(statusCode: Int, body: String): Response = Response.status(statusCode)
    .entity(body)
    .type(MediaType.APPLICATION_JSON)
    .header("X-Idempotency-Replayed", "true")
    .build()

@Tag(name = "Delegations", description = "Customer-to-party delegated access lifecycle (ADR-0232)")
@Path("/api/v1/delegations")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
class DelegationResource(
    private val offerDelegation: OfferDelegationUseCase,
    private val previewDelegation: PreviewDelegationUseCase,
    private val respondDelegation: RespondDelegationUseCase,
    private val revokeDelegation: RevokeDelegationUseCase,
    private val getDelegation: GetDelegationUseCase,
    private val checkDelegation: CheckDelegationUseCase,
    private val idempotencyStore: IdempotencyStore,
    private val objectMapper: ObjectMapper,
) {

    @Inject
    lateinit var recertification: DelegationRecertificationUseCase

    @Operation(summary = "Validate a delegation draft without consuming SCA or creating a grant")
    @POST
    @Path("/preview")
    @Authorize(action = "delegation.preview", resource = "#request.grantorPartyId")
    suspend fun preview(
        request: PreviewDelegationRequest?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
        @HeaderParam(CUSTOMER_ACTOR_PARTY_HEADER) customerActorPartyId: UUID?,
    ): DelegationPreviewResponse {
        requireNotNull(request) { "request body is required" }
        val callerPartyId = customerCaller(customerContext.scope(customerPartyId))
        val preview = previewDelegation.preview(
            PreviewDelegationCommand(
                callerPartyId = callerPartyId,
                actorPartyId = customerActorPartyId,
                grantorPartyId = request.grantorPartyId,
                granteePartyId = request.granteePartyId,
                resourceType = request.resourceType,
                resourceId = request.resourceId,
                capabilities = request.capabilities,
                approvalPolicy = request.approvalPolicy,
                requiredApprovals = request.requiredApprovals,
                approvalGroupId = request.approvalGroupId,
                perTransactionLimit = request.perTransactionLimit?.toDomain(),
                dailyLimit = request.dailyLimit?.toDomain(),
                monthlyLimit = request.monthlyLimit?.toDomain(),
                exposure = request.exposure?.toDomain(),
                recertificationAudience = request.recertificationAudience,
                validTo = request.validTo,
            ),
        )
        return DelegationPreviewResponse(
            scaReference = preview.scaReference,
            approvalGroupId = preview.approvalGroupId,
            approvalGroupRevision = preview.approvalGroupRevision,
            requiredApprovals = preview.requiredApprovals,
        )
    }

    // SecurityIdentity, not @Context SecurityContext: in a Kotlin `suspend` resource method the
    // @Context principal does not reliably resolve to the bearer token — the same reason
    // AccountResource and ApprovalResource inject it this way.
    @Inject
    lateinit var identity: SecurityIdentity

    @Inject
    lateinit var customerContext: CustomerContextResolver

    /**
     * Bank-side actor. NOTE the known limitation: every backend service authenticates on the
     * shared `openbank-services` Keycloak client whose service account carries ROLE_OPERATOR
     * (documented at length in consent_rest_ext.rego), so this predicate alone does not
     * distinguish staff from any other service. Narrowing that is delegation_rest_ext.rego's job
     * — it excludes `service-account-openbank-services` from the operator write rules. This
     * check is the defence-in-depth half, not the whole gate.
     */
    private fun isBankOperator(): Boolean = identity.roles.any { it == "ROLE_OPERATOR" || it == "ROLE_ADMIN" }

    @Operation(summary = "Offer a delegation grant (OFFERED); idempotent via X-Request-ID")
    @POST
    @Authorize(action = "delegation.offer", resource = "#request.grantorPartyId")
    suspend fun offer(
        request: OfferDelegationRequest?,
        @HeaderParam("X-Request-ID") xRequestId: String?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
        @HeaderParam(CUSTOMER_ACTOR_PARTY_HEADER) customerActorPartyId: UUID?,
        @Context uriInfo: UriInfo,
    ): Response {
        requireNotNull(request) { "request body is required" }
        val callerPartyId = customerCaller(customerContext.scope(customerPartyId))
        val idempotencyKey = xRequestId?.takeIf { it.isNotBlank() }

        suspend fun runOffer(): DelegationResponse {
            val grant = offerDelegation.offer(
                OfferDelegationCommand(
                    callerPartyId = callerPartyId,
                    actorPartyId = customerActorPartyId,
                    grantorPartyId = request.grantorPartyId,
                    granteePartyId = request.granteePartyId,
                    resourceType = request.resourceType,
                    resourceId = request.resourceId,
                    capabilities = request.capabilities,
                    approvalPolicy = request.approvalPolicy,
                    requiredApprovals = request.requiredApprovals,
                    approvalGroupId = request.approvalGroupId,
                    perTransactionLimit = request.perTransactionLimit?.toDomain(),
                    dailyLimit = request.dailyLimit?.toDomain(),
                    monthlyLimit = request.monthlyLimit?.toDomain(),
                    exposure = request.exposure?.toDomain(),
                    recertificationAudience = request.recertificationAudience,
                    validTo = request.validTo,
                    grantScaSessionId = request.grantScaSessionId,
                    note = request.note,
                ),
            )
            return DelegationResponse.from(grant)
        }

        if (idempotencyKey == null) {
            val responseBody = runOffer()
            return Response.created(uriInfo.absolutePathBuilder.path(responseBody.id.toString()).build())
                .entity(responseBody).build()
        }

        val hash = RequestFingerprints.of(objectMapper, "POST", "/api/v1/delegations", request)
        return idempotencyStore.withReservation(offerKey(request.grantorPartyId, idempotencyKey), hash) {
            val responseBody = runOffer()
            val location = uriInfo.absolutePathBuilder.path(responseBody.id.toString()).build()
            Triple(201, objectMapper.writeValueAsString(responseBody), location)
        }
    }

    @Operation(summary = "Get delegation grant by ID")
    @GET
    @Path("/{id}")
    @Authorize(action = "delegation.read", resource = "#id")
    suspend fun getById(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): DelegationResponse {
        val callerPartyId = customerCaller(customerContext.scope(customerPartyId), read = true)
        return DelegationResponse.from(getDelegation.getDelegation(id, callerPartyId))
    }

    @Operation(summary = "List grants offered BY a party (Shared by me)")
    @GET
    @Path("/grantor/{partyId}")
    @Authorize(action = "delegation.list", resource = "#partyId")
    suspend fun listByGrantor(
        @PathParam("partyId") partyId: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): List<DelegationResponse> {
        val callerPartyId = customerCaller(customerContext.scope(customerPartyId), read = true)
        return getDelegation.listByGrantor(partyId, callerPartyId).map { DelegationResponse.from(it) }
    }

    @Operation(summary = "List grants offered TO a party (Shared with me)")
    @GET
    @Path("/grantee/{partyId}")
    @Authorize(action = "delegation.list", resource = "#partyId")
    suspend fun listByGrantee(
        @PathParam("partyId") partyId: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): List<DelegationResponse> {
        val callerPartyId = customerCaller(customerContext.scope(customerPartyId), read = true)
        return getDelegation.listByGrantee(partyId, callerPartyId).map { DelegationResponse.from(it) }
    }

    @Operation(summary = "List pending customer recertification tasks for grants issued by a party")
    @GET
    @Path("/recertifications/grantor/{partyId}")
    @Authorize(action = "delegation.recertification.read", resource = "#partyId")
    suspend fun pendingRecertifications(
        @PathParam("partyId") partyId: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): List<DelegationRecertificationResponse> {
        val callerPartyId = customerCaller(customerContext.scope(customerPartyId), read = true)
        return recertification.listPending(partyId, callerPartyId).map { DelegationRecertificationResponse.from(it) }
    }

    @Operation(summary = "Confirm that the grantor reviewed a pending delegation recertification task")
    @POST
    @Path("/recertifications/{id}/confirm")
    @Authorize(action = "delegation.recertification.confirm", resource = "#id")
    suspend fun confirmRecertification(
        @PathParam("id") id: UUID,
        @QueryParam("grantorPartyId") grantorPartyId: UUID?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): DelegationRecertificationResponse {
        requireNotNull(grantorPartyId) { "query parameter 'grantorPartyId' is required" }
        require(!idempotencyKey.isNullOrBlank()) { "Idempotency-Key header is required" }
        val callerPartyId = customerCaller(customerContext.scope(customerPartyId))
        // Authenticate the customer scope before returning even an already recorded confirmation.
        // #12448: the edge is recognised by its CLIENT identity (azp + its own service-account), never
        // by the principal name, which Quarkus takes from a username claim.
        if (!ServiceAccountIdentity.isPrincipal(identity, CUSTOMER_EDGE_PRINCIPAL) ||
            callerPartyId != grantorPartyId
        ) {
            throw ForbiddenException("recertification confirmation requires the grantor's customer session")
        }
        val cacheKey = recertificationConfirmKey(id, grantorPartyId, idempotencyKey)
        // The fingerprint covers only the ids already present in the cache key (method + path +
        // grantorPartyId query param, no body) — there is no further request-specific content to
        // bind to, so IDEMPOTENCY_KEY_REUSED is never documented for this operation in
        // openapi.yaml (only IDEMPOTENCY_REQUEST_IN_PROGRESS is reachable/claimed).
        val hash = RequestFingerprints.of(
            objectMapper,
            "POST",
            "/api/v1/delegations/recertifications/$id/confirm?grantorPartyId=$grantorPartyId",
            null,
        )
        val httpResponse = idempotencyStore.withReservation(cacheKey, hash) {
            val response = DelegationRecertificationResponse.from(
                recertification.confirm(id, grantorPartyId, callerPartyId),
            )
            Triple(Response.Status.OK.statusCode, objectMapper.writeValueAsString(response), null)
        }
        return objectMapper.readValue(
            httpResponse.entity as String,
            DelegationRecertificationResponse::class.java,
        )
    }

    @Operation(summary = "Accept an OFFERED grant after the grantee's SCA challenge completes")
    @POST
    @Path("/{id}/accept")
    @Authorize(action = "delegation.accept", resource = "#id")
    suspend fun accept(
        @PathParam("id") id: UUID,
        @QueryParam("granteePartyId") granteePartyId: UUID?,
        @QueryParam("scaSessionId") scaSessionId: UUID?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
        @HeaderParam(CUSTOMER_ACTOR_PARTY_HEADER) customerActorPartyId: UUID? = null,
    ): DelegationResponse {
        // #3104 — both identify WHO is accepting and under which SCA session. Absent, they used to
        // reach the use case as null and answer 500.
        requireNotNull(granteePartyId) { "query parameter 'granteePartyId' is required" }
        requireNotNull(scaSessionId) { "query parameter 'scaSessionId' is required" }
        val callerPartyId = customerCaller(customerContext.scope(customerPartyId))
        if (customerActorPartyId != null &&
            (callerPartyId == null || !ServiceAccountIdentity.isPrincipal(identity, CUSTOMER_EDGE_PRINCIPAL))
        ) {
            throw ForbiddenException("an accepting actor must be authenticated by the customer edge")
        }
        return DelegationResponse.from(
            respondDelegation.accept(id, granteePartyId, scaSessionId, callerPartyId, customerActorPartyId),
        )
    }

    @Operation(summary = "Decline an OFFERED grant (grantee)")
    @POST
    @Path("/{id}/decline")
    @Authorize(action = "delegation.decline", resource = "#id")
    suspend fun decline(
        @PathParam("id") id: UUID,
        @QueryParam("granteePartyId") granteePartyId: UUID?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): DelegationResponse {
        // #3104
        requireNotNull(granteePartyId) { "query parameter 'granteePartyId' is required" }
        val callerPartyId = customerCaller(customerContext.scope(customerPartyId))
        return DelegationResponse.from(respondDelegation.decline(id, granteePartyId, callerPartyId))
    }

    @Operation(summary = "Renounce an ACTIVE grant (grantee gives the access back)")
    @POST
    @Path("/{id}/renounce")
    @Authorize(action = "delegation.renounce", resource = "#id")
    suspend fun renounce(
        @PathParam("id") id: UUID,
        @QueryParam("granteePartyId") granteePartyId: UUID?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): DelegationResponse {
        // #3104
        requireNotNull(granteePartyId) { "query parameter 'granteePartyId' is required" }
        val callerPartyId = customerCaller(customerContext.scope(customerPartyId))
        return DelegationResponse.from(respondDelegation.renounce(id, granteePartyId, callerPartyId))
    }

    /**
     * `revokedBy` used to come from the query string and was both the authorisation ("you may
     * revoke this") and the audit record (`closedBy`). Any authenticated caller could therefore
     * revoke anyone's grant and sign it with someone else's party id. It is now DERIVED: a
     * customer-scoped call revokes as the party the edge authenticated, and the query parameter
     * survives only for the bank-initiated path (role-gated, and narrowed further by
     * delegation_rest_ext.rego).
     */
    @Operation(summary = "Revoke a grant (grantor or bank); transitions to REVOKED and enqueues DelegationRevoked")
    @DELETE
    @Path("/{id}")
    @Authorize(action = "delegation.revoke", resource = "#id")
    suspend fun revoke(
        @PathParam("id") id: UUID,
        @QueryParam("revokedBy") revokedBy: UUID?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
        request: RevokeDelegationRequest?,
    ): DelegationResponse {
        requireNotNull(request) { "request body is required" }
        val callerPartyId = customerCaller(customerContext.scope(customerPartyId))
        val bankInitiated = callerPartyId == null && isBankOperator()
        val actor = callerPartyId
            ?: revokedBy?.takeIf { bankInitiated }
            ?: throw ForbiddenException("revoke requires a customer-scoped caller or a bank operator")
        return DelegationResponse.from(
            revokeDelegation.revoke(RevokeDelegationCommand(id, actor, request.reason, bankInitiated)),
        )
    }

    /**
     * Bank-side only (ADR-0232 D4: fraud/AML signal). Role-narrowed here rather than left to the
     * class-level ROLE_API: suspending someone else's grant is not a customer act, and a
     * customer-scoped call is refused outright rather than silently treated as staff.
     */
    @Operation(summary = "Suspend an ACTIVE grant (bank / fraud-AML signal)")
    @POST
    @Path("/{id}/suspend")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "delegation.suspend", resource = "#id")
    suspend fun suspend(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
        request: SuspendDelegationRequest?,
    ): DelegationResponse {
        requireNotNull(request) { "request body is required" }
        requireBankCaller(customerContext.scope(customerPartyId))
        return DelegationResponse.from(revokeDelegation.suspend(SuspendDelegationCommand(id, request.reason)))
    }

    @Operation(summary = "Reinstate a SUSPENDED grant")
    @POST
    @Path("/{id}/reinstate")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "delegation.reinstate", resource = "#id")
    suspend fun reinstate(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): DelegationResponse {
        requireBankCaller(customerContext.scope(customerPartyId))
        return DelegationResponse.from(revokeDelegation.reinstate(id))
    }

    @Operation(
        summary = "Whether an active grant covers a capability on a resource (services without a local projection)",
    )
    @POST
    @Path("/check")
    @Authorize(action = "delegation.check")
    suspend fun check(request: CheckDelegationRequest?): DelegationCheckResponse {
        requireNotNull(request) { "request body is required" }
        return DelegationCheckResponse.from(
            checkDelegation.check(
                CheckDelegationCommand(
                    granteePartyId = request.granteePartyId,
                    resourceType = request.resourceType,
                    resourceId = request.resourceId,
                    capability = request.capability,
                    amount = request.amount?.toDomain(),
                ),
            ),
        )
    }

    private fun requireBankCaller(scope: CustomerScope) {
        if (scope != CustomerScope.Unscoped || !isBankOperator()) {
            throw ForbiddenException("this operation is bank-initiated only")
        }
    }

    /**
     * The party this call acts for. A customer-acting token with no header is refused (#17843):
     * the edge holds ROLE_OPERATOR, so treating a missing header as staff reach would let that
     * token read, accept, or revoke any grant. Staff and other machine callers stay unscoped.
     */
    private fun customerCaller(scope: CustomerScope, read: Boolean = false): UUID? = when (scope) {
        is CustomerScope.Customer -> scope.partyId
        CustomerScope.Unscoped -> null
        CustomerScope.MissingCustomer ->
            if (read) throw NotFoundException() else throw ForbiddenException("customer party header is required")
    }

    private fun offerKey(grantorPartyId: UUID, requestId: String) = "delegation:offer:$grantorPartyId:$requestId"

    private fun recertificationConfirmKey(id: UUID, grantorPartyId: UUID, key: String) =
        "delegation:recertification-confirm:$id:$grantorPartyId:$key"

    companion object {
        /**
         * Contract: matches customer-edge UpstreamClient.PARTY_HEADER and
         * AccountResource.CUSTOMER_PARTY_HEADER. The edge stamps every customer-scoped upstream
         * call with the caller's validated party id under this header.
         */
        const val CUSTOMER_PARTY_HEADER = "X-Customer-Party-Id"
        const val CUSTOMER_ACTOR_PARTY_HEADER = "X-Customer-Actor-Party-Id"
    }
}

/** The customer-edge workload, by Keycloak service-account name (`service-account-<clientId>`). */
private const val CUSTOMER_EDGE_PRINCIPAL = "service-account-openbank-edge"
