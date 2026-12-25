// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.rest

import com.openbank.lending.application.port.`in`.RepayLoanUseCase
import com.openbank.lending.application.usecase.LoanExitIncompleteException
import com.openbank.lending.application.usecase.LoanRepaymentIncompleteException
import com.openbank.lending.application.usecase.LoanRepaymentRefusedException
import com.openbank.lending.domain.model.LoanRepayment
import com.openbank.lending.domain.model.RepaymentStatus
import com.openbank.libs.authz.Authorize
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.product.ir.RepaymentComponent
import io.quarkus.security.identity.SecurityIdentity
import io.smallrye.mutiny.Uni
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

data class LoanRepaymentRequest(val amount: Money)

data class LoanRepaymentAllocationDto(
    val installmentId: UUID,
    val installmentNumber: Int,
    val component: RepaymentComponent,
    val amount: Money,
)

/** The stored receipt and nothing that can change later, so a replay answers the same body. */
data class LoanRepaymentReceiptDto(
    val id: UUID,
    val loanId: UUID,
    val amount: Money,
    val status: RepaymentStatus,
    val allocationOrder: List<RepaymentComponent>,
    val allocations: List<LoanRepaymentAllocationDto>,
    val businessDate: LocalDate,
    val requestedAt: OffsetDateTime,
    val completedAt: OffsetDateTime?,
)

/** Repayment of an amount, split by the loan's pinned allocation order (ADR-0264 phase D). */
@Path("/api/v1/lending/loans/{id}/repayments")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Lending", description = "Loan origination, servicing, collateral and IFRS 9 provisioning")
@RolesAllowed("ROLE_LENDING_OFFICER", "ROLE_CREDIT_RISK", "ROLE_COMPLIANCE", "ROLE_ADMIN")
class LoanRepaymentResource(private val repayments: RepayLoanUseCase, private val identity: SecurityIdentity) {

    @POST
    @Operation(summary = "Repay an amount of what is due on a loan")
    @Authorize(action = "lending.repay", resource = "#id")
    fun repay(
        @PathParam("id") id: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        request: LoanRepaymentRequest?,
    ): Uni<Response> {
        require(!idempotencyKey.isNullOrBlank()) { "Idempotency-Key header is required" }
        requireNotNull(request) { "Request body is required" }
        return repayments.repay(LoanId(id), request.amount, idempotencyKey, identity.principal?.name.orEmpty())
            .map { result ->
                Response.status(Response.Status.CREATED).entity(result.repayment.toReceipt())
                    .apply { if (result.replayed) header("X-Idempotency-Replayed", "true") }
                    .build()
            }
            .onFailure(LoanRepaymentRefusedException::class.java).recoverWithItem { e ->
                repaymentRefusal(Response.Status.CONFLICT, (e as LoanRepaymentRefusedException).code, e.message)
            }
            .onFailure(LoanRepaymentIncompleteException::class.java).recoverWithItem { _ -> repaymentIncomplete() }
    }

    private fun LoanRepayment.toReceipt() = LoanRepaymentReceiptDto(
        id = id,
        loanId = loanId.value,
        amount = amount,
        status = status,
        allocationOrder = allocationOrder,
        allocations = lines.map { (part, _) ->
            LoanRepaymentAllocationDto(part.installmentId, part.installmentNumber, part.component, part.amount)
        },
        businessDate = businessDate,
        requestedAt = requestedAt,
        completedAt = finishedAt,
    )
}

private fun repaymentRefusal(status: Response.Status, code: String, message: String?): Response =
    Response.status(status).entity(mapOf("error" to code, "message" to message)).build()

/** The one answer of both repayment endpoints when the outcome is not known; the cause is in the log only. */
internal fun repaymentIncomplete(): Response = repaymentRefusal(
    Response.Status.SERVICE_UNAVAILABLE,
    LoanRepaymentIncompleteException.CODE,
    LoanRepaymentIncompleteException.MESSAGE,
)

private const val HTTP_UNPROCESSABLE_ENTITY = 422

/**
 * The refusal of a termination step (ADR-0215). An open settlement or withdrawal is a conflict the caller
 * ends by finishing it, an unfinished accrual one that ends by repeating the request, and an unfinished exit
 * may be partly posted; every other refusal stays a 422.
 */
internal fun terminationRefusal(e: Throwable): Response = when {
    e is LoanExitIncompleteException -> repaymentRefusal(Response.Status.SERVICE_UNAVAILABLE, e.code, e.message)
    e is LoanRepaymentRefusedException && e.code in RETRYABLE ->
        repaymentRefusal(Response.Status.CONFLICT, e.code, e.message)
    else -> Response.status(HTTP_UNPROCESSABLE_ENTITY).entity(mapOf("error" to e.message)).build()
}

private val RETRYABLE = setOf(
    LoanRepaymentRefusedException.SETTLEMENT_IN_PROGRESS,
    LoanRepaymentRefusedException.WITHDRAWAL_IN_PROGRESS,
    LoanRepaymentRefusedException.ACCRUAL_IN_PROGRESS,
)
