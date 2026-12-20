// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.factoring.application.FactoringService
import com.openbank.factoring.application.port.out.FactoringWorkflowPort
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.AccountingStatus
import com.openbank.factoring.domain.model.Allocation
import com.openbank.factoring.domain.model.Facility
import com.openbank.factoring.domain.model.FactoringEvent
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receipt
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.infrastructure.security.FactoringAuthorize
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import java.math.BigDecimal
import java.time.LocalDate

@Suppress("TooManyFunctions") // Thin REST boundary; business behavior remains in FactoringService.
@ApplicationScoped
@RolesAllowed("ROLE_OPERATOR", "ROLE_CREDIT_RISK", "ROLE_ADMIN", "ROLE_VIEWER")
@Path("/api/v1/factoring")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
class FactoringResource @Inject constructor(
    private val service: FactoringService,
    private val workflow: FactoringWorkflowPort,
) {
    @Inject
    lateinit var securityIdentity: SecurityIdentity

    @POST
    @FactoringAuthorize
    @Path("/facilities")
    fun createFacility(request: FacilityRequest, @HeaderParam("Idempotency-Key") key: String?): FacilityResponse =
        service.createFacility(
            request.sellerId,
            money(request.creditLimit),
            request.advanceRate,
            request.feeRate,
            requiredKey(key),
            actor(),
        ).toResponse()

    @POST
    @FactoringAuthorize
    @Path("/debtor-limits")
    fun setDebtorLimit(request: DebtorLimitRequest, @HeaderParam("Idempotency-Key") key: String?) =
        service.setDebtorLimit(request.debtorIco, money(request.creditLimit), requiredKey(key), actor())
            .let { DebtorLimitResponse(it.debtorIco, it.creditLimit.amount.toPlainString()) }

    @POST
    @FactoringAuthorize
    @Path("/receivables")
    fun submit(request: ReceivableRequest, @HeaderParam("Idempotency-Key") key: String?): ReceivableResponse =
        service.submitReceivable(
            request.facilityId,
            request.debtorIco,
            request.invoiceNumber,
            money(request.amount),
            LocalDate.parse(request.dueDate),
            requiredKey(key),
            actor(),
        ).also { workflow.stateEntered(it.id, it.status.name) }.toResponse()

    @GET
    @FactoringAuthorize
    @Path("/receivables/{id}")
    fun receivable(@PathParam("id") id: String) = service.receivable(id).toResponse()

    @GET
    @FactoringAuthorize
    @Path("/receivables/{id}/events")
    fun receivableEvents(@PathParam("id") id: String) = service.events(id).map { it.toResponse() }

    @POST
    @FactoringAuthorize
    @Path("/receivables/{id}/verification")
    fun verify(@PathParam("id") id: String, @HeaderParam("Idempotency-Key") key: String?) =
        service.verify(id, actor(), requiredKey(key))
            .also { workflow.stateEntered(id, it.status.name) }.toResponse()

    @POST
    @FactoringAuthorize
    @Path("/receivables/{id}/approval")
    fun approve(@PathParam("id") id: String, @HeaderParam("Idempotency-Key") key: String?) =
        service.approve(id, actor(), requiredKey(key))
            .also { workflow.stateEntered(id, it.status.name) }.toResponse()

    @POST
    @FactoringAuthorize
    @Path("/receivables/{id}/funding")
    fun fund(@PathParam("id") id: String, @HeaderParam("Idempotency-Key") key: String?) =
        service.fund(id, actor(), requiredKey(key))
            .also { signalAccountingIfRecoverable(id) }.toResponse()

    @POST
    @FactoringAuthorize("factoring.retryAccounting")
    @Path("/accounting-operations/{id}/retry")
    fun retryAccounting(@PathParam("id") id: String, @HeaderParam("Idempotency-Key") key: String?) =
        service.retryAccounting(id, actor(), requiredKey(key))
            .also { workflow.accountingRequested(it.receivableId, it.id) }
            .toResponse()

    @POST
    @FactoringAuthorize
    @Path("/receivables/{id}/credit-notes")
    fun creditNote(@PathParam("id") id: String, request: AmountRequest, @HeaderParam("Idempotency-Key") key: String?) =
        service.creditNote(id, money(request.amount), actor(), requiredKey(key))
            .also { workflow.stateEntered(id, it.status.name) }.toResponse()

    @POST
    @FactoringAuthorize
    @Path("/receivables/{id}/recourse")
    fun recourse(@PathParam("id") id: String, @HeaderParam("Idempotency-Key") key: String?) =
        service.recourse(id, actor(), requiredKey(key))
            .also { workflow.stateEntered(id, it.status.name) }.toResponse()

    @POST
    @FactoringAuthorize("factoring.receiveCash")
    @Path("/receipts")
    fun receipt(request: ReceiptRequest, @HeaderParam("Idempotency-Key") key: String?) =
        service.receiveCash(request.externalId, money(request.amount), actor(), requiredKey(key)).toResponse()

    @GET
    @FactoringAuthorize("factoring.receiptRead")
    @Path("/receipts/{id}")
    fun receipt(@PathParam("id") id: String) = service.receipt(id).toResponse()

    @POST
    @FactoringAuthorize
    @Path("/receipts/{id}/allocations")
    fun allocate(
        @PathParam("id") id: String,
        request: AllocationRequest,
        @HeaderParam("Idempotency-Key") key: String?,
    ) = service.allocateReceipt(
        id,
        request.receivableId,
        actor(),
        requiredKey(key),
        request.expectedAmount?.let(::money),
    ).also { signalAccountingIfRecoverable(it.id) }
        .let { it.toResponse(service.accounting(it.id)?.status?.name ?: "PENDING") }

    @GET
    @FactoringAuthorize
    @Path("/facilities/{id}/availability")
    fun availability(
        @PathParam("id") id: String,
        @QueryParam("debtorIco") debtorIco: String?,
        @QueryParam("invoiceValue") invoiceValue: String?,
    ) = service.availability(
        id,
        requireNotNull(debtorIco) {
            "Query parameter debtorIco is required"
        },
        money(requireNotNull(invoiceValue) { "Query parameter invoiceValue is required" }),
    )
        .let {
            AvailabilityResponse(
                it.facilityHeadroom.amount.toPlainString(),
                it.debtorHeadroom.amount.toPlainString(),
                it.eligibleAdvance.amount.toPlainString(),
                it.availableAdvance.amount.toPlainString(),
            )
        }

    @GET
    @FactoringAuthorize
    @Path("/reports/aging")
    fun aging(@QueryParam("asOf") asOf: String?, @QueryParam("facilityId") facilityId: String?) =
        service.aging(asOf?.let(LocalDate::parse) ?: service.businessDate(), facilityId)
            .map { AgingResponse(it.bucket, it.count, it.outstanding.amount.toPlainString()) }

    @GET
    @FactoringAuthorize
    @Path("/facilities/{id}/dilution")
    fun dilution(@PathParam("id") id: String) = mapOf(
        "facilityId" to id,
        "dilutionRate" to service.dilution(id).toPlainString(),
    )

    private fun signalAccountingIfRecoverable(operationId: String) {
        val operation = service.accounting(operationId) ?: return
        if (operation.status in setOf(AccountingStatus.PENDING, AccountingStatus.POSTED)) {
            workflow.accountingRequested(operation.receivableId, operation.id)
        }
    }

    private fun actor(): String = securityIdentity.principal?.name ?: "anonymous-local-poc"
    private fun requiredKey(key: String?) = requireNotNull(key) { "Idempotency-Key header is required" }
    private fun money(value: String) = Money(value, "CZK")
}

data class FacilityRequest(
    val sellerId: String = "",
    val creditLimit: String = "0",
    val advanceRate: BigDecimal = BigDecimal.ZERO,
    val feeRate: BigDecimal = BigDecimal.ZERO,
)
data class DebtorLimitRequest(val debtorIco: String = "", val creditLimit: String = "0")
data class ReceivableRequest(
    val facilityId: String = "",
    val debtorIco: String = "",
    val invoiceNumber: String = "",
    val amount: String = "0",
    val dueDate: String = "",
)
data class AmountRequest(val amount: String = "0")
data class ReceiptRequest(val externalId: String = "", val amount: String = "0")
data class AllocationRequest(val receivableId: String = "", val expectedAmount: String? = null)
data class AccountingOperationResponse(
    val id: String,
    val kind: String,
    val aggregateId: String,
    val receivableId: String,
    val amount: String,
    val actor: String,
    val entryDate: LocalDate,
    val transactionId: String,
    val idempotencyKey: String,
    val status: String,
    val journalId: String?,
    val recordOnlyId: String?,
    val failure: String?,
)
data class AgingResponse(val bucket: String, val count: Int, val outstanding: String)
data class DebtorLimitResponse(val debtorIco: String, val creditLimit: String)
data class AvailabilityResponse(
    val facilityHeadroom: String,
    val debtorHeadroom: String,
    val eligibleAdvance: String,
    val availableAdvance: String,
)
data class FacilityResponse(
    val id: String,
    val sellerId: String,
    val creditLimit: String,
    val advanceRate: BigDecimal,
    val feeRate: BigDecimal,
)
data class ReceivableResponse(
    val id: String,
    val facilityId: String,
    val sellerId: String,
    val debtorIco: String,
    val invoiceNumber: String,
    val originalValue: String,
    val outstandingValue: String,
    val fundedAmount: String,
    val collectedAmount: String,
    val creditedAmount: String,
    val recourseAmount: String,
    val dueDate: LocalDate,
    val status: String,
    val verifiedBy: String?,
    val approvedBy: String?,
    val fundingJournalId: String?,
    val fundingRecordOnlyId: String?,
)
data class ReceiptResponse(
    val id: String,
    val externalId: String,
    val amount: String,
    val allocatedAmount: String,
    val unallocated: String,
)
data class AllocationResponse(
    val id: String,
    val receiptId: String,
    val receivableId: String,
    val amount: String,
    val journalId: String?,
    val recordOnlyId: String?,
    val accountingStatus: String,
)
data class FactoringEventResponse(
    val id: String,
    val aggregateId: String,
    val type: String,
    val actor: String,
    val details: String,
    val occurredAt: String,
)

private fun Facility.toResponse() =
    FacilityResponse(id, sellerId, creditLimit.amount.toPlainString(), terms.advanceRate, terms.feeRate)
internal fun Receivable.toResponse() = ReceivableResponse(
    id = id,
    facilityId = facilityId,
    sellerId = sellerId,
    debtorIco = debtorIco,
    invoiceNumber = invoiceNumber,
    originalValue = originalValue.amount.toPlainString(),
    outstandingValue = outstandingValue.amount.toPlainString(),
    fundedAmount = fundedAmount.amount.toPlainString(),
    collectedAmount = collectedAmount.amount.toPlainString(),
    creditedAmount = creditedAmount.amount.toPlainString(),
    recourseAmount = recourseAmount.amount.toPlainString(),
    dueDate = dueDate,
    status = status.name,
    verifiedBy = verifiedBy,
    approvedBy = approvedBy,
    fundingJournalId = fundingJournalId,
    fundingRecordOnlyId = fundingRecordOnlyId,
)
private fun Receipt.toResponse() = ReceiptResponse(
    id,
    externalId,
    amount.amount.toPlainString(),
    allocatedAmount.amount.toPlainString(),
    unallocated.amount.toPlainString(),
)
internal fun AccountingOperation.toResponse() = AccountingOperationResponse(
    id, kind.name, aggregateId, receivableId, amount.amount.toPlainString(), actor, entryDate,
    transactionId, idempotencyKey, status.name, journalId, recordOnlyId, failure,
)
private fun Allocation.toResponse(status: String) = AllocationResponse(
    id,
    receiptId,
    receivableId,
    amount.amount.toPlainString(),
    journalId,
    recordOnlyId,
    status,
)
private fun FactoringEvent.toResponse() =
    FactoringEventResponse(id, aggregateId, type, actor, details, occurredAt.toString())
