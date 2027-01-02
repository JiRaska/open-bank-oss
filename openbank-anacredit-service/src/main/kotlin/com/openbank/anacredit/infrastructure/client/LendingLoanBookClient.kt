// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.infrastructure.client

import com.openbank.anacredit.application.port.out.LoanBookPort
import com.openbank.anacredit.application.port.out.LoanBookPosition
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.reactive.filter.OidcClientRequestReactiveFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** `GET /api/v1/lending/loan-book`, which answers with the whole book or fails. */
@RegisterRestClient(configKey = "lending-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@RegisterProvider(OidcClientRequestReactiveFilter::class)
@Path("/api/v1/lending")
@Produces(MediaType.APPLICATION_JSON)
interface LendingLoanBookRestClient {

    @GET
    @Path("/loan-book")
    fun loanBook(@QueryParam("asOf") asOf: String): Uni<LoanBookResponse>
}

/** Only what the return needs is bound. */
data class LoanBookResponse(val asOf: LocalDate, val loans: List<LoanBookEntryResponse>)

data class LoanBookEntryResponse(
    val loanId: UUID,
    val counterpartyRef: UUID,
    val currency: String,
    val outstandingPrincipal: BigDecimal,
    val disbursedOn: LocalDate,
    /** Null when the loan has no schedule, and then a zero principal means "unknown". */
    val maturityDate: LocalDate?,
    val remainingInstallments: List<RemainingInstallmentResponse>,
    /** Absent from a lending older than #9890, which then reads as "not assessed", never as "performing". */
    val assessmentAtAsOf: RecordedAssessmentResponse? = null,
)

data class RemainingInstallmentResponse(val dueDate: LocalDate, val principal: BigDecimal, val interest: BigDecimal)

data class RecordedAssessmentResponse(val stage: String)

/** Behind `openbank.anacredit.loan-book.enabled` (default off). */
@ApplicationScoped
class LendingLoanBookAdapter(
    @RestClient private val client: LendingLoanBookRestClient,
    @ConfigProperty(name = "openbank.anacredit.loan-book.enabled", defaultValue = "false")
    override val enabled: Boolean,
) : LoanBookPort {

    override suspend fun loanBook(asOf: LocalDate): List<LoanBookPosition> {
        val book = readSource(SOURCE) { client.loanBook(asOf.toString()).awaitSuspending() }
        if (book.asOf != asOf) throw unusable(SOURCE, "the answer is for ${book.asOf}, not the reference date")
        return book.loans.map { toPosition(it, asOf) }
    }

    companion object {
        private const val SOURCE = "lending"

        fun toPosition(loan: LoanBookEntryResponse, asOf: LocalDate) = LoanBookPosition(
            loanId = loan.loanId,
            debtorId = loan.counterpartyRef,
            currency = loan.currency,
            outstandingPrincipal = loan.outstandingPrincipal.takeIf { loan.maturityDate != null },
            arrearsAmount = loan.remainingInstallments.takeIf { loan.maturityDate != null }
                ?.filter { it.dueDate.isBefore(asOf) }
                ?.fold(BigDecimal.ZERO) { sum, due -> sum + due.principal + due.interest },
            disbursedOn = loan.disbursedOn,
            defaulted = loan.assessmentAtAsOf?.let { isDefaulted(it.stage) } ?: notYetAssessed(loan, asOf),
        )

        /**
         * Lending assesses once a day and never afterwards, so a loan paid out later that day has no record
         * and never will. Its default test is the days past due, and on its first day a loan has none.
         */
        private fun notYetAssessed(loan: LoanBookEntryResponse, asOf: LocalDate): Boolean? =
            false.takeIf { loan.disbursedOn == asOf }

        /** Lending puts a loan in stage 3 when it is in default (CRR Art. 178). */
        private fun isDefaulted(stage: String): Boolean = when (stage) {
            "STAGE_3" -> true
            "STAGE_1", "STAGE_2" -> false
            else -> throw unusable(SOURCE, "unknown IFRS 9 stage $stage")
        }
    }
}
