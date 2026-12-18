// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.ledger.infrastructure.rest

import com.openbank.ledger.application.usecase.BillingFeeCharge
import com.openbank.ledger.application.usecase.BillingFeePostingService
import com.openbank.ledger.application.usecase.BillingFeePostingService.Companion.BILLING_PRINCIPAL
import com.openbank.ledger.domain.model.JournalEntry
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.Roles
import com.openbank.libs.web.SyntheticTaintContext
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.math.BigDecimal
import java.net.URI
import java.util.UUID

data class PostBillingFeeRequest(
    val pocketId: UUID?,
    val accountingClass: String?,
    val amount: BigDecimal?,
    val currency: String?,
)

@Path("/api/v1/journals/billing-fees")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed(Roles.API)
class BillingFeePostingResource(
    private val billing: BillingFeePostingService,
    private val identity: SecurityIdentity,
    private val taint: SyntheticTaintContext,
    @ConfigProperty(name = "openbank.ledger.billing-fee-endpoint.enabled", defaultValue = "false")
    private val enabled: Boolean,
) {
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "ledger.billing.fee", resource = "")
    suspend fun post(request: PostBillingFeeRequest?, @HeaderParam("Idempotency-Key") key: String?): Response {
        requireBilling()
        val body = requireNotNull(request) { "a request body is required" }
        return response(
            billing.charge(
                BillingFeeCharge(
                    requireNotNull(key) { "Idempotency-Key is required" },
                    requireNotNull(body.pocketId) { "pocketId is required" },
                    requireNotNull(body.accountingClass) { "accountingClass is required" },
                    requireNotNull(body.amount) { "amount is required" },
                    requireNotNull(body.currency) { "currency is required" },
                ),
                taint.tainted,
            ),
        )
    }

    @POST
    @Path("/{journalId}/reversal")
    @Authorize(action = "ledger.billing.fee", resource = "#journalId")
    suspend fun reverse(
        @PathParam("journalId") journalId: UUID,
        @HeaderParam("Idempotency-Key") key: String?,
    ): Response {
        requireBilling()
        return response(
            billing.reverse(
                requireNotNull(key) {
                    "Idempotency-Key is required"
                },
                journalId,
                taint.tainted,
            ),
        )
    }

    private fun requireBilling() {
        if (!enabled) throw NotFoundException()
        if (ServiceAccountIdentity.verifiedPrincipalName(identity) != BILLING_PRINCIPAL) {
            throw ForbiddenException("Fee source must be billing-service's verified client")
        }
    }

    private fun response(entry: JournalEntry): Response =
        Response.created(URI.create("/api/v1/journals/${entry.id}")).entity(entry.toResponse()).build()
}
