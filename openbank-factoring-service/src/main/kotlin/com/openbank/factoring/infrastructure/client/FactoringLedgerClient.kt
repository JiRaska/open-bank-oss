// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.Facility
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.service.FactoringCalculator
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientRequestFilter
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import java.math.BigDecimal
import java.util.UUID

class FactoringSyntheticRequestFilter : ClientRequestFilter {
    override fun filter(context: ClientRequestContext) {
        context.headers.putSingle("x-openbank-synthetic", "true")
    }
}

@RegisterRestClient(configKey = "ledger-service")
@RegisterProvider(FactoringSyntheticRequestFilter::class)
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface FactoringLedgerClient {
    @POST
    @Path("/journals/factoring")
    fun postJournal(request: FactoringJournalRequest): Uni<FactoringJournalResponse>
}

/** Separate REST roots keep one verified M2M identity and two explicit server config keys. */
@RegisterRestClient(configKey = "transaction-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/transactions/record-only")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface FactoringRecordOnlyClient {
    @POST
    fun record(request: RecordOnlyRequest): Uni<RecordOnlyResponse>
}

data class FactoringJournalRequest(
    val idempotencyKey: String,
    val transactionId: UUID,
    val entryDate: String,
    val valueDate: String,
    val description: String,
    val createdBy: UUID,
    val lines: List<FactoringJournalLine>,
    val origin: FactoringJournalOrigin,
)

data class FactoringJournalOrigin(val kind: String, val sourceRecordId: UUID)
data class FactoringJournalLine(
    val glAccountId: UUID,
    val side: String,
    val amount: BigDecimal,
    val currencyCode: String,
    val baseAmount: BigDecimal,
    val baseCurrencyCode: String,
    val subAccountId: UUID? = null,
)
data class FactoringJournalResponse(val id: UUID, val transactionId: UUID, val status: String)
data class RecordOnlyRequest(
    val transactionId: UUID,
    val journalId: UUID,
    val accountId: UUID,
    val side: String,
    val amount: BigDecimal,
    val currencyCode: String,
    val type: String,
    val description: String,
)
data class RecordOnlyResponse(val id: UUID, val journalId: UUID, val status: String)

data class FactoringLedgerConfig(
    val receivable: UUID,
    val feeIncome: UUID,
    val depositControl: UUID,
    val reservePayable: UUID,
    val sellerAccount: UUID,
    val debtorAccount: UUID,
    val systemActor: UUID,
) {
    init {
        val accounts = setOf(receivable, feeIncome, depositControl, reservePayable)
        require(accounts.size == REQUIRED_GL_ACCOUNT_COUNT && UUID(0, 0) !in accounts) {
            "Factoring requires separate receivable, fee, deposit-control and reserve-payable GL accounts"
        }
    }

    private companion object {
        const val REQUIRED_GL_ACCOUNT_COUNT = 4
    }
}

object FactoringJournalFactory {
    fun journal(
        operation: AccountingOperation,
        receivable: Receivable,
        facility: Facility,
        config: FactoringLedgerConfig,
    ): FactoringJournalRequest = when (operation.kind) {
        AccountingKind.FUNDING -> funding(operation, receivable, facility, config)
        AccountingKind.COLLECTION -> collection(operation, receivable, config)
        AccountingKind.CREDIT_NOTE -> creditNote(operation, receivable, config)
        AccountingKind.RECOURSE -> recourse(operation, receivable, facility, config)
        AccountingKind.RESERVE_RELEASE -> reserveRelease(operation, receivable, config)
    }

    fun funding(
        operation: AccountingOperation,
        receivable: Receivable,
        facility: Facility,
        config: FactoringLedgerConfig,
    ): FactoringJournalRequest {
        val quote = FactoringCalculator.quote(receivable.originalValue, facility.terms)
        require(quote.advance == operation.amount) { "Stored funding amount differs from its terms" }
        return request(
            operation,
            "Factoring funding ${receivable.invoiceNumber}",
            config,
            listOfNotNull(
                line(config.receivable, "DEBIT", receivable.originalValue.amount),
                line(config.depositControl, "CREDIT", quote.advance.amount, config.sellerAccount),
                line(config.feeIncome, "CREDIT", quote.fee.amount),
                line(config.reservePayable, "CREDIT", quote.reserveRelease.amount),
            ),
        )
    }

    fun collection(
        operation: AccountingOperation,
        receivable: Receivable,
        config: FactoringLedgerConfig,
    ): FactoringJournalRequest = request(
        operation,
        "Factoring collection ${receivable.invoiceNumber}",
        config,
        listOfNotNull(
            line(config.depositControl, "DEBIT", operation.amount.amount, config.debtorAccount),
            line(config.receivable, "CREDIT", operation.amount.amount),
        ),
    )

    /** The invoice is worth less, and the seller bears it from the reserve. No customer account moves. */
    private fun creditNote(operation: AccountingOperation, receivable: Receivable, config: FactoringLedgerConfig) =
        request(
            operation,
            "Factoring credit note ${receivable.invoiceNumber}",
            config,
            listOfNotNull(
                line(config.reservePayable, "DEBIT", operation.amount.amount),
                line(config.receivable, "CREDIT", operation.amount.amount),
            ),
        )

    private fun reserveRelease(operation: AccountingOperation, receivable: Receivable, config: FactoringLedgerConfig) =
        request(
            operation,
            "Factoring reserve release ${receivable.invoiceNumber}",
            config,
            listOfNotNull(
                line(config.reservePayable, "DEBIT", operation.amount.amount),
                line(config.depositControl, "CREDIT", operation.amount.amount, config.sellerAccount),
            ),
        )

    /**
     * The seller takes the unpaid invoice back. The reserve pays first and the seller the rest; if the
     * debtor already paid more than advance and fee, the seller is owed the difference instead.
     */
    private fun recourse(
        operation: AccountingOperation,
        receivable: Receivable,
        facility: Facility,
        config: FactoringLedgerConfig,
    ): FactoringJournalRequest {
        val reserve = FactoringCalculator.reserveBalance(receivable, facility.terms).amount
        val sellerOwes = operation.amount.amount - reserve
        return request(
            operation,
            "Factoring recourse ${receivable.invoiceNumber}",
            config,
            listOfNotNull(
                line(config.reservePayable, "DEBIT", reserve),
                line(config.depositControl, "DEBIT", sellerOwes, config.sellerAccount),
                line(config.depositControl, "CREDIT", sellerOwes.negate(), config.sellerAccount),
                line(config.receivable, "CREDIT", operation.amount.amount),
            ),
        )
    }

    private fun request(
        operation: AccountingOperation,
        description: String,
        config: FactoringLedgerConfig,
        lines: List<FactoringJournalLine>,
    ): FactoringJournalRequest {
        require(lines.size >= 2) { "A journal needs at least two nonzero lines" }
        require(
            lines.filter { it.side == "DEBIT" }.sumOf { it.amount }.compareTo(
                lines.filter { it.side == "CREDIT" }.sumOf { it.amount },
            ) == 0,
        ) { "Journal must balance" }
        return FactoringJournalRequest(
            operation.idempotencyKey,
            UUID.fromString(operation.transactionId),
            operation.entryDate.toString(),
            operation.entryDate.toString(),
            description,
            config.systemActor,
            lines,
            FactoringJournalOrigin("OTHER", UUID.fromString(operation.transactionId)),
        )
    }

    private fun line(account: UUID, side: String, amount: BigDecimal, subAccount: UUID? = null) =
        amount.takeIf { it.signum() > 0 }?.let {
            FactoringJournalLine(account, side, it, "CZK", it, "CZK", subAccount)
        }
}
