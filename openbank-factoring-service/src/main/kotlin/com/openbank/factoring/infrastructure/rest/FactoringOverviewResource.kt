// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.factoring.application.FactoringOverview
import com.openbank.factoring.application.FactoringOverviewService
import com.openbank.factoring.application.port.out.Page
import com.openbank.factoring.application.port.out.PageRequest
import com.openbank.factoring.application.port.out.VerifiedCompanyDirectory
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.ReceivableStatus
import com.openbank.factoring.infrastructure.security.FactoringAuthorize
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Read-only lists for the operator console. Every command stays in [FactoringResource]. */
@RolesAllowed("ROLE_OPERATOR", "ROLE_CREDIT_RISK", "ROLE_ADMIN", "ROLE_VIEWER")
@Path("/api/v1/factoring")
@Produces(MediaType.APPLICATION_JSON)
class FactoringOverviewResource @Inject constructor(
    private val service: FactoringOverviewService,
    private val companies: VerifiedCompanyDirectory,
) {
    @GET
    @FactoringAuthorize
    @Path("/overview")
    fun overview(): OverviewResponse = service.overview().toResponse()

    @GET
    @FactoringAuthorize("factoring.receivableList")
    @Path("/receivables")
    fun receivables(
        @QueryParam("facilityId") facilityId: String?,
        @QueryParam("debtorIco") debtorIco: String?,
        @QueryParam("status") status: String?,
        @QueryParam("accountingFailed") @DefaultValue("false") accountingFailed: Boolean,
        @QueryParam("overdue") @DefaultValue("false") overdue: Boolean,
        @QueryParam("search") search: String?,
        @QueryParam("offset") @DefaultValue("0") offset: Int,
        @QueryParam("limit") @DefaultValue("25") limit: Int,
    ): PageResponse<ReceivableRowResponse> = service.receivables(
        status?.let(::receivableStatus),
        accountingFailed,
        overdue,
        search,
        PageRequest(offset, limit),
        facilityId,
        debtorIco,
    ).toResponse { row ->
        ReceivableRowResponse(row.receivable.toResponse(), row.accounting?.toResponse())
    }

    @GET
    @FactoringAuthorize("factoring.accountingList")
    @Path("/receivables/{id}/accounting-operations")
    fun accounting(@PathParam("id") id: String): List<AccountingOperationResponse> =
        service.accountingOf(id).map { it.toResponse() }

    @GET
    @Path("/companies/{partyId}")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_VIEWER")
    @FactoringAuthorize("factoring.company")
    fun company(@PathParam("partyId") partyId: UUID): Response {
        // Perform the authority call outside the DB transaction. A 404 withdraws both relationships.
        val identity = companies.resolve(partyId)
        if (identity == null) return privateView(CompanyFactoringResponse(partyId.toString(), null, null))
        check(identity.partyId == partyId)
        val company = service.company(identity)
        val result = CompanyFactoringResponse(
            partyId.toString(),
            company.facility?.let { CompanyFacility(it.facility.id, it.facility.creditLimit.text(), it.used.text()) },
            company.debtor?.let {
                DebtorUsageResponse(it.limit.debtorIco, it.limit.creditLimit.text(), it.used.text())
            },
        )
        return privateView(result)
    }

    private fun privateView(result: CompanyFactoringResponse) =
        Response.ok(result).header("Cache-Control", "private, no-store").build()

    @GET
    @FactoringAuthorize("factoring.facilityList")
    @Path("/facilities")
    fun facilities(
        @QueryParam("offset") @DefaultValue("0") offset: Int,
        @QueryParam("limit") @DefaultValue("25") limit: Int,
    ): PageResponse<FacilityUsageResponse> = service.facilities(PageRequest(offset, limit)).toResponse {
        FacilityUsageResponse(
            it.facility.id,
            it.facility.sellerId,
            it.facility.creditLimit.text(),
            it.used.text(),
            it.facility.terms.advanceRate,
            it.facility.terms.feeRate,
        )
    }

    @GET
    @FactoringAuthorize("factoring.debtorLimitList")
    @Path("/debtor-limits")
    fun debtorLimits(
        @QueryParam("offset") @DefaultValue("0") offset: Int,
        @QueryParam("limit") @DefaultValue("25") limit: Int,
    ): PageResponse<DebtorUsageResponse> = service.debtorLimits(PageRequest(offset, limit)).toResponse {
        DebtorUsageResponse(it.limit.debtorIco, it.limit.creditLimit.text(), it.used.text())
    }

    @GET
    @FactoringAuthorize("factoring.receiptList")
    @Path("/receipts")
    fun receipts(
        @QueryParam("unallocatedOnly") @DefaultValue("false") unallocatedOnly: Boolean,
        @QueryParam("search") search: String?,
        @QueryParam("offset") @DefaultValue("0") offset: Int,
        @QueryParam("limit") @DefaultValue("25") limit: Int,
    ): PageResponse<ReceiptUsageResponse> = service.receipts(
        unallocatedOnly,
        search,
        PageRequest(offset, limit),
    ).toResponse {
        ReceiptUsageResponse(
            it.receipt.id,
            it.receipt.externalId,
            it.receipt.amount.text(),
            it.receipt.allocatedAmount.text(),
            it.reserved.text(),
            (it.receipt.unallocated - it.reserved).text(),
            it.receivedAt,
        )
    }

    private fun receivableStatus(value: String): ReceivableStatus =
        requireNotNull(ReceivableStatus.entries.find { it.name == value }) { "Unknown status" }
}

data class PageResponse<T>(val items: List<T>, val hasMore: Boolean)
data class CountedAmountResponse(val count: Long, val amount: String)
data class StageResponse(
    val status: String,
    val count: Long,
    val originalValue: String,
    val outstandingValue: String,
    val fundedAmount: String,
)
data class OverviewResponse(
    val businessDate: LocalDate,
    val stages: List<StageResponse>,
    val accountingFailed: Long,
    val accountingInProgress: Long,
    val overdue: CountedAmountResponse,
    val unallocatedCash: CountedAmountResponse,
)

/** [accounting] is the unfinished operation that blocks the receivable, or null. */
data class ReceivableRowResponse(val receivable: ReceivableResponse, val accounting: AccountingOperationResponse?)
data class FacilityUsageResponse(
    val id: String,
    val sellerId: String,
    val creditLimit: String,
    val used: String,
    val advanceRate: BigDecimal,
    val feeRate: BigDecimal,
)
data class CompanyFacility(val id: String, val creditLimit: String, val used: String)

@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
data class CompanyFactoringResponse(
    val partyId: String,
    val facility: CompanyFacility?,
    val debtor: DebtorUsageResponse?,
)

data class DebtorUsageResponse(val debtorIco: String, val creditLimit: String, val used: String)
data class ReceiptUsageResponse(
    val id: String,
    val externalId: String,
    val amount: String,
    val allocatedAmount: String,
    val reservedAmount: String,
    val availableAmount: String,
    val receivedAt: Instant,
)

private fun Money.text() = amount.toPlainString()
private fun <T, R> Page<T>.toResponse(map: (T) -> R) = PageResponse(items.map(map), hasMore)
private fun FactoringOverview.toResponse() = OverviewResponse(
    businessDate = businessDate,
    stages = stages.map {
        StageResponse(it.status.name, it.count, it.originalValue.text(), it.outstanding.text(), it.funded.text())
    },
    accountingFailed = accounting.failed,
    accountingInProgress = accounting.inProgress,
    overdue = CountedAmountResponse(overdue.count, overdue.amount.text()),
    unallocatedCash = CountedAmountResponse(unallocated.count, unallocated.amount.text()),
)
