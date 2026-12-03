// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.rest

import com.openbank.balance.application.port.out.ProceedingsOutcome
import com.openbank.balance.application.port.out.ProceedingsSnapshot
import com.openbank.balance.application.usecase.LegalDebitCommand
import com.openbank.balance.application.usecase.LegalDebitOutcome
import com.openbank.balance.application.usecase.LegalFundsService
import com.openbank.balance.domain.legal.UnverifiedLegalParameterException
import com.openbank.libs.authz.Authorize
import com.openbank.libs.domain.money.Money
import com.openbank.libs.security.Roles
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Every field nullable: an absent one is a 400, never a 500. */
data class ProceedingsRequest(
    val revision: Long? = null,
    val debtorPartyId: UUID? = null,
    val currency: String? = null,
    val deliveredOn: LocalDate? = null,
    val claimAmount: BigDecimal? = null,
    val claimDueOn: LocalDate? = null,
    val legalForceNoticeOn: LocalDate? = null,
    val ended: Boolean? = null,
    /** The internal account a remittance may credit; once recorded it never changes. */
    val creditorAccountId: UUID? = null,
    val accountIds: List<UUID?>? = null,
)

data class ProceedingsResponse(val proceedingsId: UUID, val outcome: String)

data class LegalDebitRequest(
    val accountId: UUID? = null,
    val currency: String? = null,
    val amount: BigDecimal? = null,
    val transactionId: UUID? = null,
    /** Set for a creditor remittance; absent for the debtor's own withdrawal. */
    val proceedingsId: UUID? = null,
    /** The exact ledger posting (POST /api/v1/journals body) the permit will be bound to. */
    val posting: Map<String, Any?>? = null,
)

data class LegalDebitResponse(
    val permitted: Boolean,
    val reservationRef: UUID? = null,
    val fromAllowance: BigDecimal? = null,
    val expiresAt: String? = null,
    val reason: String? = null,
)

/**
 * Protected funds and creditor remittance for attached accounts (ADR-0395, ADR-0397). The
 * legal-process owner PUTs proceedings snapshots; a payment initiator asks before posting a debit
 * from an attached pocket and receives a ledger permit or a refusal. No OPA grant exists yet: the
 * intended callers' machine identities are not provisioned (see the threat model).
 */
@Path("/api/v1/balances/legal")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Legal funds", description = "Protected amounts and creditor remittance under a legal order")
class LegalFundsResource(private val service: LegalFundsService, private val identity: SecurityIdentity) {

    @PUT
    @Path("/proceedings/{proceedingsId}")
    @RolesAllowed(Roles.API)
    @Authorize(action = "balance.legal.apply", resource = "#proceedingsId")
    @Operation(summary = "Apply one revisioned proceedings snapshot")
    suspend fun applyProceedings(@PathParam("proceedingsId") proceedingsId: UUID, body: ProceedingsRequest?): Response {
        val b = requireNotNull(body) { "request body is required" }
        val currency = requireNotNull(b.currency) { "currency is required" }
        val snapshot = ProceedingsSnapshot(
            proceedingsId = proceedingsId,
            revision = requireNotNull(b.revision) { "revision is required" },
            debtorPartyId = requireNotNull(b.debtorPartyId) { "debtorPartyId is required" },
            currency = currency,
            deliveredOn = requireNotNull(b.deliveredOn) { "deliveredOn is required" },
            claimAmount = Money.parseInbound(requireNotNull(b.claimAmount) { "claimAmount is required" }, currency, "claimAmount").amount,
            claimDueOn = b.claimDueOn,
            legalForceNoticeOn = b.legalForceNoticeOn,
            ended = b.ended ?: false,
            creditorAccountId = b.creditorAccountId,
            accountIds = requireNotNull(b.accountIds) { "accountIds is required" }
                .mapIndexed { i, id -> requireNotNull(id) { "accountIds[$i] must not be null" } }.toSet(),
        )
        val outcome = try {
            service.applyProceedings(snapshot)
        } catch (e: UnverifiedLegalParameterException) {
            return Response.status(Response.Status.CONFLICT).entity(mapOf("reason" to e.message)).build()
        }
        val status = if (outcome == ProceedingsOutcome.CONFLICT) Response.Status.CONFLICT else Response.Status.OK
        return Response.status(status).entity(ProceedingsResponse(proceedingsId, outcome.name)).build()
    }

    @POST
    @Path("/debits")
    @RolesAllowed(Roles.API)
    @Authorize(action = "balance.legal.authorize", resource = "")
    @Operation(summary = "Authorise one debit from an attached pocket and obtain its ledger permit")
    suspend fun authorize(body: LegalDebitRequest?): Response {
        val b = requireNotNull(body) { "request body is required" }
        val currency = requireNotNull(b.currency) { "currency is required" }
        val command = LegalDebitCommand(
            accountId = requireNotNull(b.accountId) { "accountId is required" },
            currency = currency,
            amount = Money.parseInbound(requireNotNull(b.amount) { "amount is required" }, currency, "amount").amount,
            transactionId = requireNotNull(b.transactionId) { "transactionId is required" },
            // The actor is the verified caller, never a body field.
            actor = identity.principal.name,
            posting = requireNotNull(b.posting) { "posting is required" },
            proceedingsId = b.proceedingsId,
        )
        return when (val outcome = service.authorize(command)) {
            is LegalDebitOutcome.Permitted -> Response.ok(
                LegalDebitResponse(true, outcome.reservationRef, outcome.fromAllowance, outcome.expiresAt.toString()),
            ).build()
            is LegalDebitOutcome.Refused ->
                Response.status(Response.Status.CONFLICT).entity(LegalDebitResponse(false, reason = outcome.reason)).build()
        }
    }
}
