// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.application.port.out.McpSpendingMandateConflictException
import com.openbank.delegation.application.usecase.McpMandateGrantNotFoundException
import com.openbank.delegation.application.usecase.McpSpendingMandateService
import com.openbank.delegation.application.usecase.McpSpendingMandateSpec
import com.openbank.delegation.domain.model.MandatePayeePolicy
import com.openbank.delegation.domain.model.MandateWideningRequiresScaException
import com.openbank.delegation.domain.model.McpSpendingMandate
import com.openbank.delegation.domain.model.canonicalSha256
import com.openbank.libs.authz.Authorize
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/**
 * ADR-0400 D4 — the customer's spending mandate for one MCP grant, reachable only from the
 * verified customer edge (same gate as the connect routes). Widening and removal carry an SCA
 * challenge id that THIS service consumes, linked to the new mandate's canonical hash.
 */
@Path("/api/v1/delegations/mcp/grants/{grantId}/spending-mandate")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_OPERATOR")
class McpSpendingMandateResource(
    private val customerAccess: McpConnectCustomerAccess,
    private val mandates: McpSpendingMandateService,
) {
    @GET
    @Authorize(action = "delegation.mcp-mandate.customer.read")
    suspend fun get(
        @PathParam("grantId") grantId: UUID,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
    ): MandateView = mandates.get(customerAccess.requireCustomer(customerPartyId), grantId)
        ?.let(MandateView::of) ?: throw NotFoundException()

    @PUT
    @Authorize(action = "delegation.mcp-mandate.customer.write")
    suspend fun put(
        @PathParam("grantId") grantId: UUID,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
        body: MandateRequest?,
    ): MandateView {
        val party = customerAccess.requireCustomer(customerPartyId)
        val request = requireNotNull(body) { "body is required" }
        return MandateView.of(mandates.put(party, grantId, request.toSpec(), request.scaChallengeId))
    }

    @DELETE
    @Authorize(action = "delegation.mcp-mandate.customer.write")
    suspend fun delete(
        @PathParam("grantId") grantId: UUID,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
        @HeaderParam(SCA_CHALLENGE_HEADER) scaChallengeId: UUID?,
    ): Response {
        mandates.delete(customerAccess.requireCustomer(customerPartyId), grantId, scaChallengeId)
        return Response.noContent().build()
    }

    data class MandateRequest(
        val currency: String?,
        val maxPerPayment: BigDecimal? = null,
        val maxPerPeriod: BigDecimal? = null,
        val periodDays: Int? = null,
        val payeePolicy: MandatePayeePolicy?,
        val listedPayeeIbans: List<String>? = null,
        val expiresAt: OffsetDateTime? = null,
        val scaChallengeId: UUID? = null,
    ) {
        fun toSpec() = McpSpendingMandateSpec(
            currency = requireNotNull(currency) { "currency is required" },
            maxPerPayment = maxPerPayment,
            maxPerPeriod = maxPerPeriod,
            period = periodDays?.let { Duration.ofDays(it.toLong()) },
            payeePolicy = requireNotNull(payeePolicy) { "payeePolicy is required" },
            listedPayeeIbans = listedPayeeIbans.orEmpty().toSet(),
            expiresAt = expiresAt,
        )
    }

    data class MandateView(
        val grantId: UUID,
        val currency: String,
        val maxPerPayment: BigDecimal?,
        val maxPerPeriod: BigDecimal?,
        val periodDays: Long?,
        val payeePolicy: MandatePayeePolicy,
        val listedPayeeIbans: List<String>,
        val expiresAt: OffsetDateTime?,
        val revision: Long,
        /** What a widening SCA must be linked to (`mcp-mandate:` + this). */
        val mandateSha256: String,
    ) {
        companion object {
            fun of(m: McpSpendingMandate) = MandateView(
                m.grantId, m.currency, m.maxPerPayment, m.maxPerPeriod, m.period?.toDays(), m.payeePolicy,
                m.listedPayeeIbans.sorted(), m.expiresAt, m.revision, m.canonicalSha256(),
            )
        }
    }

    private companion object {
        const val SCA_CHALLENGE_HEADER = "X-SCA-Challenge-Id"
    }
}

@Provider
class McpMandateGrantNotFoundMapper : ExceptionMapper<McpMandateGrantNotFoundException> {
    override fun toResponse(exception: McpMandateGrantNotFoundException): Response = mandateError(404, "GRANT_NOT_FOUND")
}

@Provider
class MandateWideningRequiresScaMapper : ExceptionMapper<MandateWideningRequiresScaException> {
    override fun toResponse(exception: MandateWideningRequiresScaException): Response =
        mandateError(403, "MANDATE_WIDENING_REQUIRES_SCA")
}

@Provider
class McpSpendingMandateConflictMapper : ExceptionMapper<McpSpendingMandateConflictException> {
    override fun toResponse(exception: McpSpendingMandateConflictException): Response =
        mandateError(409, "MANDATE_CHANGED")
}

private fun mandateError(status: Int, code: String): Response = Response.status(status)
    .type(MediaType.APPLICATION_JSON)
    .entity(mapOf("status" to status, "code" to code))
    .build()
