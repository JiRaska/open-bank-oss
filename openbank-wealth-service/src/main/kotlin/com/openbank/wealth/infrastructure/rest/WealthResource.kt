// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.wealth.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.libs.authz.CustomerScope
import com.openbank.libs.security.Roles
import com.openbank.libs.web.SYNTHETIC_TAINT_PROPERTY
import com.openbank.wealth.application.port.`in`.DeclareHoldingCommand
import com.openbank.wealth.application.port.`in`.DeclaredHoldingUseCase
import com.openbank.wealth.application.port.`in`.RevalueHoldingCommand
import com.openbank.wealth.application.port.out.HoldingNotFoundException
import com.openbank.wealth.domain.model.DeclaredHolding
import com.openbank.wealth.domain.model.Valuation
import com.openbank.wealth.infrastructure.rest.dto.DeclareHoldingRequest
import com.openbank.wealth.infrastructure.rest.dto.HoldingResponse
import com.openbank.wealth.infrastructure.rest.dto.RecordedValuationResponse
import com.openbank.wealth.infrastructure.rest.dto.RevalueHoldingRequest
import com.openbank.wealth.infrastructure.rest.dto.ValuationDto
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.util.UUID

/**
 * Declared off-platform holdings (ADR-0301 D1).
 *
 * The owner is the customer scope from the verified caller (#17843), not the mere presence of a
 * header. A customer-acting caller without the party header is refused. A by-id call whose scope
 * does not own the holding answers 404, the same answer as an unknown id.
 *
 * NOTE the annotation order: `@Path` must sit immediately above `class`, with no top-level
 * declaration between them. A Kotlin annotation binds to the NEXT declaration, so a helper
 * function slipped in there silently steals the `@Path` — the resource is then never registered
 * and every call answers 404 on a running pod while the class still compiles, still is a CDI bean
 * and still passes any unit test that calls it directly (#3371).
 */
@Tag(name = "Wealth", description = "Customer-declared off-platform holdings (ADR-0301)")
@Path("/api/v1/holdings")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
class WealthResource {

    // Field injection, not constructor: `LongParameterList` fires AT detekt's threshold of 9, and
    // a resource that later gains a metrics port would trip it on the constructor.
    @Inject
    lateinit var holdings: DeclaredHoldingUseCase

    @Inject
    lateinit var customerContext: CustomerContextResolver

    /**
     * The header is declared NULLABLE and checked in the body, and that is the only shape that
     * works. JAX-RS injects `null` for an absent parameter; on a plain `fun` Kotlin emits
     * `checkNotNullParameter` at offset 0, so a `require` in the body is dead code and the absent
     * header is a 500 — the exact case the guard was written for. `requireNotNull` then maps to
     * 400 through libs-runtime (#3104).
     */
    @POST
    @Operation(summary = "Declare a holding the bank does not hold")
    @Authorize(action = "wealth.holding.declare")
    suspend fun declare(
        @HeaderParam(CustomerContext.HEADER) ownerPartyId: String?,
        request: DeclareHoldingRequest,
        @Context requestContext: ContainerRequestContext,
    ): Response {
        val holding = holdings.declare(
            DeclareHoldingCommand(
                ownerPartyId = listedParty(customerContext.scope(partyUuid(ownerPartyId)), ownerPartyId),
                holdingType = request.holdingType,
                label = request.label,
                valuation = request.valuation.toDomain(),
                ownershipShare = request.ownershipShare,
                externalReference = request.externalReference,
                documentIds = request.documentIds.mapIndexed { index, documentId ->
                    requireNotNull(documentId) { "documentIds[$index] must not be null" }
                },
                // Set by SyntheticTaintRequestFilter, and only for a principal in
                // openbank.synthetic.trusted-principals; a raw header is never read here.
                synthetic = requestContext.getProperty(SYNTHETIC_TAINT_PROPERTY) == true,
            ),
        )
        return Response.status(Response.Status.CREATED).entity(HoldingResponse.from(holding)).build()
    }

    @GET
    @Operation(summary = "List a party's active and pledged holdings")
    @Authorize(action = "wealth.holding.read")
    suspend fun list(@HeaderParam(CustomerContext.HEADER) ownerPartyId: String?): List<HoldingResponse> =
        holdings.listForParty(listedParty(customerContext.scope(partyUuid(ownerPartyId)), ownerPartyId))
            .map(HoldingResponse::from)

    @GET
    @Path("/{id}")
    @Operation(summary = "Read one holding")
    @Authorize(action = "wealth.holding.read", resource = "#id")
    suspend fun get(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) ownerPartyId: String?,
    ): HoldingResponse = HoldingResponse.from(owned(id, customerContext.scope(partyUuid(ownerPartyId))))

    @GET
    @Path("/{id}/valuations")
    @Operation(summary = "Every value ever asserted for this holding, newest first")
    @Authorize(action = "wealth.holding.read", resource = "#id")
    suspend fun valuationHistory(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) ownerPartyId: String?,
    ): List<RecordedValuationResponse> {
        owned(id, customerContext.scope(partyUuid(ownerPartyId)))
        return holdings.valuationHistory(id).map(RecordedValuationResponse::from)
    }

    @PUT
    @Path("/{id}/valuation")
    @Operation(summary = "Restate a holding's value; does not move any loan's ECL")
    @Authorize(action = "wealth.holding.revalue", resource = "#id")
    suspend fun revalue(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) ownerPartyId: String?,
        request: RevalueHoldingRequest,
    ): HoldingResponse {
        owned(id, customerContext.scope(partyUuid(ownerPartyId)))
        return HoldingResponse.from(holdings.revalue(RevalueHoldingCommand(id, request.valuation.toDomain())))
    }

    @DELETE
    @Path("/{id}")
    @Operation(summary = "Withdraw a holding; refused while pledged as lending collateral")
    @Authorize(action = "wealth.holding.withdraw", resource = "#id")
    suspend fun withdraw(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) ownerPartyId: String?,
    ): HoldingResponse {
        owned(id, customerContext.scope(partyUuid(ownerPartyId)))
        return HoldingResponse.from(holdings.withdraw(id))
    }

    /** Missing or non-owning customer scope answers 404, so existence is not disclosed. */
    private suspend fun owned(id: UUID, scope: CustomerScope): DeclaredHolding {
        val holding = holdings.findById(id) ?: throw HoldingNotFoundException(id)
        scope.requireOwnership(holding.ownerPartyId)
        return holding
    }
}

/**
 * Declare and list still name one party. A customer-acting caller without the header is
 * [CustomerScope.MissingCustomer]; staff without the header stays [CustomerScope.Unscoped].
 * Both are a 400, the answer this contract already gave for an absent header.
 */
private fun listedParty(scope: CustomerScope, header: String?): UUID = when (scope) {
    is CustomerScope.Customer -> scope.partyId
    CustomerScope.Unscoped, CustomerScope.MissingCustomer ->
        requireNotNull(partyUuid(header)) { "party header is required" }
}

private fun partyUuid(header: String?): UUID? = header?.let(UUID::fromString)

private fun ValuationDto.toDomain() = Valuation(
    amount = amount,
    currency = currency,
    valuedAt = valuedAt,
    source = source,
    appraiserReference = appraiserReference,
)
