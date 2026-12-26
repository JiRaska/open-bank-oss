// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.application.port.out.FactoringStore
import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.AccountingStatus
import com.openbank.factoring.domain.model.Allocation
import com.openbank.factoring.domain.model.DebtorLimit
import com.openbank.factoring.domain.model.Facility
import com.openbank.factoring.domain.model.FactoringEvent
import com.openbank.factoring.domain.model.FundingTerms
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receipt
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.model.ReceivableStatus
import com.openbank.factoring.domain.service.Availability
import com.openbank.factoring.domain.service.BorrowingBaseCalculator
import com.openbank.factoring.domain.service.FactoringCalculator
import com.openbank.factoring.domain.service.ReceivableLifecycle
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.error.ResourceNotFoundException
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.transaction.Transactional
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

data class AgingBucket(val bucket: String, val count: Int, val outstanding: Money)

class FactoringConflictException(message: String, cause: Throwable? = null) :
    ResourceConflictException(message, "FACTORING_CONFLICT", cause)

class FactoringNotFoundException(message: String) : ResourceNotFoundException(message)

private const val AGING_SHORT_MAX_DAYS = 30L
private const val AGING_MEDIUM_MAX_DAYS = 60L
private const val AGING_LONG_MAX_DAYS = 90L
private const val DILUTION_SCALE = 6
private const val WORKER = "accounting-worker"
private const val MAX_FAILURE_LENGTH = 500

/** A recourse has none only when the reserve covers it exactly. */
private val MAY_HAVE_NO_CUSTOMER_SIDE = setOf(AccountingKind.CREDIT_NOTE, AccountingKind.RECOURSE)
private val COMPLETED_FUNDING = setOf(
    ReceivableStatus.FUNDED,
    ReceivableStatus.RECOURSE_PENDING,
    ReceivableStatus.RECOURSED,
    ReceivableStatus.SETTLED,
)

@Suppress("TooManyFunctions") // Single application boundary for the compact factoring PoC workflow.
@ApplicationScoped
class FactoringService @Inject constructor(
    private val store: FactoringStore,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.factoring.recourse.enabled", defaultValue = "false")
    private val recourseEnabled: Boolean,
) {
    @Transactional
    fun createFacility(
        sellerId: String,
        limit: Money,
        advanceRate: BigDecimal,
        feeRate: BigDecimal,
        key: String,
        identity: String,
    ): Facility {
        val fingerprint = hash("FACILITY", sellerId, limit, advanceRate, feeRate, identity)
        return command(key, fingerprint, "FACILITY", store::facility) {
            if (store.facilityBySeller(sellerId) !=
                null
            ) {
                throw FactoringConflictException("Seller already has a facility")
            }
            val facility = Facility(id(), sellerId, limit, FundingTerms(advanceRate, feeRate))
            store.saveFacility(facility)
            record(facility.id, "FACILITY_CREATED", identity, "seller=$sellerId,limit=$limit")
            facility.id to facility
        }
    }

    @Transactional
    fun setDebtorLimit(ico: String, limit: Money, key: String, identity: String): DebtorLimit {
        val fingerprint = hash("DEBTOR_LIMIT", ico, limit, identity)
        return command(key, fingerprint, "DEBTOR_LIMIT", store::debtorLimit) {
            val saved = DebtorLimit(ico, limit)
            store.saveDebtorLimit(saved)
            record(ico, "DEBTOR_LIMIT_SET", identity, "limit=$limit")
            ico to saved
        }
    }

    @Suppress("ThrowsCount") // Each distinct missing or conflicting command input is rejected explicitly.
    @Transactional
    fun submitReceivable(
        facilityId: String,
        debtorIco: String,
        invoiceNumber: String,
        amount: Money,
        dueDate: LocalDate,
        key: String,
        identity: String,
    ): Receivable {
        val fingerprint = hash("RECEIVABLE", facilityId, debtorIco, invoiceNumber, amount, dueDate, identity)
        return command(key, fingerprint, "RECEIVABLE", store::receivable) {
            val facility = store.facility(facilityId) ?: throw FactoringNotFoundException("Facility not found")
            if (store.debtorLimit(debtorIco) == null) throw FactoringNotFoundException("Global debtor limit not found")
            if (store.receivableByInvoice(facility.sellerId, debtorIco, invoiceNumber) != null) {
                throw FactoringConflictException("Duplicate seller, debtor and invoice identity")
            }
            val receivable = Receivable.new(
                id(),
                facilityId,
                facility.sellerId,
                debtorIco,
                invoiceNumber,
                amount,
                dueDate,
            )
            store.saveReceivable(receivable)
            record(receivable.id, "RECEIVABLE_SUBMITTED", identity, "seller=${facility.sellerId},value=$amount")
            receivable.id to receivable
        }
    }

    @Transactional
    fun verify(receivableId: String, identity: String, key: String): Receivable =
        changeReceivable(receivableId, identity, key, "VERIFY") { ReceivableLifecycle.verify(it, identity) }

    @Transactional
    fun approve(receivableId: String, identity: String, key: String): Receivable =
        changeReceivable(receivableId, identity, key, "APPROVE") { ReceivableLifecycle.approve(it, identity) }

    @Transactional
    fun fund(receivableId: String, identity: String, key: String): Receivable {
        val fingerprint = hash("FUND", receivableId, identity)
        return command(key, fingerprint, "RECEIVABLE", store::receivable) {
            // Serialize the read-modify-write lifecycle before checking its state.
            store.lockReceivable(receivableId)
            val current = getReceivable(receivableId)
            store.lockBorrowingBase(current.facilityId, current.debtorIco)
            val facility = store.facility(current.facilityId) ?: throw FactoringNotFoundException("Facility not found")
            val limit =
                store.debtorLimit(current.debtorIco) ?: throw FactoringNotFoundException("Debtor limit not found")
            val active = store.activeReceivables()
            val funded = conflict {
                ReceivableLifecycle.fund(
                    current,
                    facility.terms,
                    facility.creditLimit,
                    exposure(active.filter { it.facilityId == facility.id }),
                    limit.creditLimit,
                    exposure(active.filter { it.debtorIco == current.debtorIco }),
                )
            }
            store.saveReceivable(funded)
            store.saveAccounting(
                accounting(AccountingKind.FUNDING, funded.id, funded.id, funded.fundedAmount, identity),
            )
            record(funded.id, "FUNDING_REQUESTED", identity, "advance=${funded.fundedAmount}")
            funded.id to funded
        }
    }

    @Transactional
    fun receiveCash(externalId: String, amount: Money, identity: String, key: String): Receipt {
        val fingerprint = hash("RECEIPT", externalId, amount, identity)
        return command(key, fingerprint, "RECEIPT", store::receipt) {
            if (store.receiptByExternalId(externalId) !=
                null
            ) {
                throw FactoringConflictException("Duplicate external payment ID")
            }
            val receipt = Receipt(id(), externalId, amount)
            store.saveReceipt(receipt)
            record(receipt.id, "CASH_RECEIVED", identity, "amount=$amount")
            receipt.id to receipt
        }
    }

    @Transactional
    fun allocateReceipt(
        receiptId: String,
        receivableId: String,
        identity: String,
        key: String,
        expectedAmount: Money? = null,
    ): Allocation {
        val fingerprint = if (expectedAmount == null) {
            hash("ALLOCATE", receiptId, receivableId, identity)
        } else {
            hash("ALLOCATE", receiptId, receivableId, identity, expectedAmount)
        }
        return command(key, fingerprint, "ALLOCATION", store::allocation) {
            store.lockReceipt(receiptId)
            store.lockReceivable(receivableId)
            val receipt = store.receipt(receiptId) ?: throw FactoringNotFoundException("Receipt not found")
            val current = getReceivable(receivableId)
            requireOpenForAccounting(current)
            val pending = store.allocationsForReceipt(receiptId).filter { it.journalId == null }
                .fold(Money.ZERO) { sum, item -> sum + item.amount }
            val available = receipt.unallocated - pending
            require(available > Money.ZERO) { "Receipt has no unallocated cash" }
            val amount = minOf(available, current.outstandingValue)
            require(amount > Money.ZERO) { "Receivable has no outstanding value" }
            if (expectedAmount != null && amount != expectedAmount) {
                throw FactoringConflictException("Allocation amount changed; refresh and confirm again")
            }
            val allocation = Allocation(id(), receiptId, receivableId, amount)
            store.saveAllocation(allocation)
            store.saveAccounting(accounting(AccountingKind.COLLECTION, allocation.id, receivableId, amount, identity))
            record(receivableId, "COLLECTION_REQUESTED", identity, "receipt=$receiptId,amount=$amount")
            allocation.id to allocation
        }
    }

    /** Accepted here, applied to the receivable only once the ledger has the journal. */
    @Transactional
    fun creditNote(receivableId: String, amount: Money, identity: String, key: String): Receivable {
        val fingerprint = hash("CREDIT_NOTE", receivableId, identity, amount)
        return command(key, fingerprint, "RECEIVABLE", store::receivable) {
            store.lockReceivable(receivableId)
            val current = getReceivable(receivableId)
            requireOpenForAccounting(current)
            require(amount > Money.ZERO) { "Credit note must be positive" }
            conflict { ReceivableLifecycle.creditNote(current, amount, reserveBalance(current)) }
            val operation = accounting(AccountingKind.CREDIT_NOTE, id(), receivableId, amount, identity)
            store.saveAccounting(operation)
            record(receivableId, "CREDIT_NOTE_REQUESTED", identity, "operation=${operation.id},amount=$amount")
            receivableId to current
        }
    }

    @Transactional
    fun recourse(receivableId: String, identity: String, key: String): Receivable {
        // The journal would be posted but its customer side refused, so refuse before posting anything.
        if (!recourseEnabled) throw FactoringConflictException("Recourse accounting is not enabled")
        val fingerprint = hash("RECOURSE", receivableId, identity)
        return command(key, fingerprint, "RECEIVABLE", store::receivable) {
            store.lockReceivable(receivableId)
            val current = getReceivable(receivableId)
            requireOpenForAccounting(current)
            val requested = conflict { ReceivableLifecycle.requestRecourse(current) }
            store.saveReceivable(requested)
            val operation =
                accounting(AccountingKind.RECOURSE, receivableId, receivableId, current.outstandingValue, identity)
            store.saveAccounting(operation)
            record(receivableId, "RECOURSE_REQUESTED", identity, "operation=${operation.id},amount=${operation.amount}")
            receivableId to requested
        }
    }

    /**
     * Applies one posted operation exactly once. [recordOnlyId] is absent only for a journal that
     * moves no customer account, so there was nothing to record in the transaction service.
     */
    @Transactional
    fun completeAccounting(operationId: String, journalId: String, recordOnlyId: String?) {
        val requested = findAccounting(operationId)
        // Same lock order as allocateReceipt: receipt first, then receivable.
        val allocation = if (requested.kind == AccountingKind.COLLECTION) {
            store.allocation(requested.aggregateId) ?: throw FactoringNotFoundException("Allocation not found")
        } else {
            null
        }
        allocation?.let { store.lockReceipt(it.receiptId) }
        store.lockReceivable(requested.receivableId)
        // Fresh under the lock: another attempt may have finished while this one waited.
        val operation = lockAccounting(operationId)
        conflict {
            require(operation.journalId == journalId && journalId.isNotBlank()) {
                "Accounting completion requires its recorded journal proof"
            }
            require(recordOnlyId == null || recordOnlyId == operation.transactionId) {
                "Record-only reference does not match the accounting transaction"
            }
            if (operation.status == AccountingStatus.RECORDED) {
                require(operation.recordOnlyId == recordOnlyId) { "Accounting replay differs from its stored proof" }
                return@conflict
            }
            // An explicit retry may be PENDING while retaining the proof of its previous posting.
            require(operation.status in setOf(AccountingStatus.PENDING, AccountingStatus.POSTED)) {
                "A stopped accounting operation requires an explicit retry"
            }
        }
        if (operation.status == AccountingStatus.RECORDED) return
        val current = getReceivable(operation.receivableId)
        val updated = conflict {
            require(recordOnlyId != null || operation.kind in MAY_HAVE_NO_CUSTOMER_SIDE) {
                "${operation.kind} needs its customer-side record"
            }
            applied(operation, current, journalId, recordOnlyId)
        }
        store.saveReceivable(updated)
        allocation?.let { completeReceipt(it, journalId, recordOnlyId) }
        store.saveAccounting(
            operation.copy(status = AccountingStatus.RECORDED, journalId = journalId, recordOnlyId = recordOnlyId),
        )
        record(current.id, completionEvent(operation.kind), WORKER, "journal=$journalId,recordOnly=$recordOnlyId")
        if (operation.kind != AccountingKind.RESERVE_RELEASE && updated.status == ReceivableStatus.SETTLED) {
            requestReserveRelease(updated)
        }
    }

    /** Keeps immutable ledger proof, including late success, without reopening an operation stopped for reconciliation. */
    @Transactional
    fun journalPosted(operationId: String, journalId: String, transactionId: String): AccountingOperation {
        val operation = lockAccounting(operationId)
        conflict {
            require(operation.transactionId == transactionId) { "Ledger returned another transaction id" }
            require(UUID.fromString(journalId).toString() == journalId) { "Ledger returned an invalid journal id" }
            require(operation.journalId == null || operation.journalId == journalId) {
                "Ledger returned a different journal for an already proven transaction"
            }
            require(operation.status != AccountingStatus.RECORDED || operation.journalId == journalId) {
                "Completed accounting operation has no matching journal proof"
            }
        }
        if (operation.status == AccountingStatus.RECORDED || operation.journalId == journalId) return operation
        val status = if (operation.status == AccountingStatus.FAILED) {
            AccountingStatus.FAILED
        } else {
            AccountingStatus.POSTED
        }
        return operation.copy(status = status, journalId = journalId).also(store::saveAccounting)
    }

    /** Stops an operation for an operator, with the reason in the receivable's event trail. */
    @Transactional
    fun failAccounting(operationId: String, reason: String) {
        val operation = lockAccounting(operationId)
        if (operation.status in setOf(AccountingStatus.RECORDED, AccountingStatus.FAILED)) return
        val failure = reason.take(MAX_FAILURE_LENGTH)
        store.saveAccounting(operation.copy(status = AccountingStatus.FAILED, failure = failure))
        record(operation.receivableId, "ACCOUNTING_FAILED", WORKER, "operation=${operation.id},reason=$failure")
    }

    private fun applied(
        operation: AccountingOperation,
        current: Receivable,
        journalId: String,
        recordOnlyId: String?,
    ): Receivable = when (operation.kind) {
        AccountingKind.FUNDING -> ReceivableLifecycle.completeFunding(current, journalId, recordOnlyId.orEmpty())

        AccountingKind.COLLECTION -> ReceivableLifecycle.applyPayment(current, operation.amount)

        AccountingKind.CREDIT_NOTE ->
            ReceivableLifecycle.creditNote(current, operation.amount, reserveBalance(current))

        AccountingKind.RECOURSE -> ReceivableLifecycle.completeRecourse(current)

        AccountingKind.RESERVE_RELEASE -> current
    }

    private fun completeReceipt(allocation: Allocation, journalId: String, recordOnlyId: String?) {
        val receipt = store.receipt(allocation.receiptId) ?: throw FactoringNotFoundException("Receipt not found")
        store.saveReceipt(receipt.copy(allocatedAmount = receipt.allocatedAmount + allocation.amount))
        store.saveAllocation(allocation.copy(journalId = journalId, recordOnlyId = recordOnlyId))
    }

    /** The seller gets the rest of the reserve once the invoice is fully paid. */
    private fun requestReserveRelease(settled: Receivable) {
        val amount = reserveBalance(settled)
        if (amount == Money.ZERO) return
        val operation = accounting(AccountingKind.RESERVE_RELEASE, settled.id, settled.id, amount, WORKER)
        store.saveAccounting(operation)
        record(settled.id, "RESERVE_RELEASE_REQUESTED", WORKER, "operation=${operation.id},amount=$amount")
    }

    private fun completionEvent(kind: AccountingKind) = when (kind) {
        AccountingKind.FUNDING -> "RECEIVABLE_FUNDED"
        AccountingKind.COLLECTION -> "CASH_ALLOCATED"
        AccountingKind.CREDIT_NOTE -> "RECEIVABLE_CREDIT_NOTE"
        AccountingKind.RECOURSE -> "RECEIVABLE_RECOURSE"
        AccountingKind.RESERVE_RELEASE -> "RESERVE_RELEASED"
    }

    /**
     * A posted journal cannot be taken back, so nothing may be posted that could fail to complete:
     * the receivable must be funded and have no other operation in flight.
     */
    private fun requireOpenForAccounting(receivable: Receivable) {
        if (receivable.status != ReceivableStatus.FUNDED) {
            throw FactoringConflictException("The receivable is not funded")
        }
        if (store.hasUnfinishedAccounting(receivable.id)) {
            throw FactoringConflictException("Another accounting operation on this receivable is not finished")
        }
        reserveBalance(receivable)
    }

    private fun reserveBalance(receivable: Receivable): Money {
        val facility = store.facility(receivable.facilityId) ?: throw FactoringNotFoundException("Facility not found")
        return conflict { FactoringCalculator.reserveBalance(receivable, facility.terms) }
    }

    private fun lockAccounting(id: String) =
        store.lockAccounting(id) ?: throw FactoringNotFoundException("Accounting operation not found")

    private fun findAccounting(id: String) =
        store.accounting(id) ?: throw FactoringNotFoundException("Accounting operation not found")

    @Transactional
    fun retryAccounting(id: String, identity: String, key: String): AccountingOperation {
        val fingerprint = hash("RETRY_ACCOUNTING", id, identity)
        return command(key, fingerprint, "ACCOUNTING", store::accounting) {
            val current = lockAccounting(id)
            if (current.status != AccountingStatus.FAILED) {
                throw FactoringConflictException("Only a FAILED accounting operation can be retried")
            }
            val retried = current.copy(status = AccountingStatus.PENDING, failure = null)
            store.saveAccounting(retried)
            record(current.receivableId, "ACCOUNTING_RETRY_REQUESTED", identity, "operation=${current.id}")
            current.id to retried
        }
    }

    fun accounting(id: String): AccountingOperation? = store.accounting(id)

    private fun accounting(
        kind: AccountingKind,
        aggregateId: String,
        receivableId: String,
        amount: Money,
        actor: String,
    ): AccountingOperation {
        val key = "factoring:${kind.name.lowercase()}:$aggregateId"
        // FUNDING and COLLECTION keep the id they always had; later operations need their own.
        val transactionId = UUID.nameUUIDFromBytes(key.toByteArray()).toString()
        val sharesReceivableId = kind == AccountingKind.RECOURSE || kind == AccountingKind.RESERVE_RELEASE
        return AccountingOperation(
            id = if (sharesReceivableId) transactionId else aggregateId,
            kind = kind,
            aggregateId = aggregateId,
            receivableId = receivableId,
            amount = amount,
            actor = actor,
            entryDate = businessDate(),
            transactionId = transactionId,
            idempotencyKey = key,
        )
    }

    fun businessDate(): LocalDate = AccountingClock.bank(clock).today()

    @Transactional
    fun receivable(id: String): Receivable = getReceivable(id)

    @Transactional
    fun receipt(id: String): Receipt = store.receipt(id) ?: throw FactoringNotFoundException("Receipt not found")

    @Transactional
    fun events(receivableId: String): List<FactoringEvent> {
        getReceivable(receivableId)
        return store.events(receivableId)
    }

    @Transactional
    fun availability(facilityId: String, debtorIco: String, invoiceValue: Money): Availability {
        val facility = store.facility(facilityId) ?: throw FactoringNotFoundException("Facility not found")
        val limit = store.debtorLimit(debtorIco) ?: throw FactoringNotFoundException("Debtor limit not found")
        val active = store.activeReceivables()
        return BorrowingBaseCalculator.availability(
            facility.creditLimit,
            exposure(active.filter { it.facilityId == facilityId }),
            limit.creditLimit,
            exposure(active.filter { it.debtorIco == debtorIco }),
            invoiceValue,
            facility.terms,
        )
    }

    @Transactional
    fun aging(asOf: LocalDate, facilityId: String? = null): List<AgingBucket> = store.activeReceivables()
        .filter { facilityId == null || it.facilityId == facilityId }.groupBy {
            val overdue = java.time.temporal.ChronoUnit.DAYS.between(it.dueDate, asOf)
            when {
                overdue <= 0 -> "CURRENT"
                overdue <= AGING_SHORT_MAX_DAYS -> "DAYS_1_30"
                overdue <= AGING_MEDIUM_MAX_DAYS -> "DAYS_31_60"
                overdue <= AGING_LONG_MAX_DAYS -> "DAYS_61_90"
                else -> "OVER_90"
            }
        }.map { (bucket, items) ->
            AgingBucket(
                bucket,
                items.size,
                items.fold(Money.ZERO) { sum, item ->
                    sum +
                        item.outstandingValue
                },
            )
        }

    @Transactional
    fun dilution(facilityId: String): BigDecimal {
        val completed = store.allReceivables().filter {
            it.facilityId == facilityId &&
                it.status in COMPLETED_FUNDING
        }
        val original = completed.fold(BigDecimal.ZERO) { sum, item -> sum + item.originalValue.amount }
        if (original.signum() == 0) return BigDecimal.ZERO
        return completed.fold(BigDecimal.ZERO) { sum, item -> sum + item.creditedAmount.amount }
            .divide(original, DILUTION_SCALE, java.math.RoundingMode.HALF_UP)
    }

    private fun changeReceivable(
        id: String,
        identity: String,
        key: String,
        action: String,
        change: (Receivable) -> Receivable,
    ): Receivable {
        val fingerprint = hash(action, id, identity, "")
        return command(key, fingerprint, "RECEIVABLE", store::receivable) {
            val updated = conflict { change(getReceivable(id)) }
            store.saveReceivable(updated)
            record(id, "RECEIVABLE_$action", identity, updated.status.name)
            id to updated
        }
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException") // Release the reservation, then propagate unchanged.
    private fun <T : Any> command(
        key: String,
        fingerprint: String,
        kind: String,
        find: (String) -> T?,
        create: () -> Pair<String, T>,
    ): T {
        require(key.isNotBlank()) { "Idempotency key is required" }
        val reservation = store.beginCommand(key, fingerprint)
        val replayed = reservation.resultRef
        if (!reservation.acquired && replayed != null) {
            require(replayed.startsWith("$kind:")) { "Idempotency replay has an invalid target" }
            return find(replayed.substringAfter(':')) ?: throw FactoringNotFoundException("Replay target is missing")
        }
        check(reservation.acquired) { "An identical command is already in progress" }
        try {
            val (resultId, result) = create()
            store.completeCommand(key, fingerprint, "$kind:$resultId")
            return result
        } catch (e: RuntimeException) {
            store.abandonCommand(key, fingerprint)
            throw e
        }
    }

    private fun getReceivable(id: String) =
        store.receivable(id) ?: throw FactoringNotFoundException("Receivable not found")
    private fun exposure(receivables: List<Receivable>): Money = receivables.fold(Money.ZERO) { sum, item ->
        sum +
            (item.fundedAmount - minOf(item.collectedAmount, item.fundedAmount))
    }
    private fun record(aggregateId: String, type: String, actor: String, details: String) =
        store.appendEvent(FactoringEvent(id(), aggregateId, type, actor, details, clock.instant()))
    private fun id() = Ids.newId().toString()
    private fun hash(vararg values: Any): String {
        val canonical = values.joinToString("") { value -> value.toString().let { "${it.length}:$it" } }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).joinToString("") {
            "%02x".format(it)
        }
    }
    private fun <T> conflict(block: () -> T): T = try {
        block()
    } catch (e: IllegalArgumentException) {
        throw FactoringConflictException(
            e.message ?: "Business rule rejected the operation",
            e,
        )
    }
}
