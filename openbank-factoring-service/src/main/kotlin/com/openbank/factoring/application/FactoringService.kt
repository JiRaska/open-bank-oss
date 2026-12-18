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
import com.openbank.factoring.domain.service.ReceivableLifecycle
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.error.ResourceNotFoundException
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.transaction.Transactional
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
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

@Suppress("TooManyFunctions") // Single application boundary for the compact factoring PoC workflow.
@ApplicationScoped
class FactoringService @Inject constructor(private val store: FactoringStore) {
    @Transactional
    fun createFacility(
        sellerId: String,
        limit: Money,
        advanceRate: BigDecimal,
        feeRate: BigDecimal,
        key: String,
    ): Facility {
        val fingerprint = hash("FACILITY", sellerId, limit, advanceRate, feeRate)
        return command(key, fingerprint, "FACILITY", store::facility) {
            if (store.facilityBySeller(sellerId) !=
                null
            ) {
                throw FactoringConflictException("Seller already has a facility")
            }
            val facility = Facility(id(), sellerId, limit, FundingTerms(advanceRate, feeRate))
            store.saveFacility(facility)
            record(facility.id, "FACILITY_CREATED", sellerId, "limit=$limit")
            facility.id to facility
        }
    }

    @Transactional
    fun setDebtorLimit(ico: String, limit: Money, key: String, identity: String = "system"): DebtorLimit {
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
    ): Receivable {
        val fingerprint = hash("RECEIVABLE", facilityId, debtorIco, invoiceNumber, amount, dueDate)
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
            record(receivable.id, "RECEIVABLE_SUBMITTED", facility.sellerId, "value=$amount")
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
    fun allocateReceipt(receiptId: String, receivableId: String, identity: String, key: String): Allocation {
        val fingerprint = hash("ALLOCATE", receiptId, receivableId, identity)
        return command(key, fingerprint, "ALLOCATION", store::allocation) {
            store.lockReceipt(receiptId)
            store.lockReceivable(receivableId)
            val receipt = store.receipt(receiptId) ?: throw FactoringNotFoundException("Receipt not found")
            val current = getReceivable(receivableId)
            val pending = store.allocationsForReceipt(receiptId).filter { it.journalId == null }
                .fold(Money.ZERO) { sum, item -> sum + item.amount }
            val available = receipt.unallocated - pending
            require(available > Money.ZERO) { "Receipt has no unallocated cash" }
            val amount = minOf(available, current.outstandingValue)
            require(amount > Money.ZERO) { "Receivable has no outstanding value" }
            val allocation = Allocation(id(), receiptId, receivableId, amount)
            store.saveAllocation(allocation)
            store.saveAccounting(accounting(AccountingKind.COLLECTION, allocation.id, receivableId, amount, identity))
            record(receivableId, "COLLECTION_REQUESTED", identity, "receipt=$receiptId,amount=$amount")
            allocation.id to allocation
        }
    }

    @Transactional
    fun creditNote(receivableId: String, amount: Money, identity: String, key: String): Receivable =
        changeReceivable(receivableId, identity, key, "CREDIT_NOTE", amount) {
            ReceivableLifecycle.creditNote(it, amount)
        }

    @Transactional
    fun recourse(receivableId: String, identity: String, key: String): Receivable =
        changeReceivable(receivableId, identity, key, "RECOURSE") { ReceivableLifecycle.recourse(it) }

    @Transactional
    fun completeFunding(receivableId: String, journalId: String, recordOnlyId: String) {
        val completed =
            conflict { ReceivableLifecycle.completeFunding(getReceivable(receivableId), journalId, recordOnlyId) }
        store.saveReceivable(completed)
        store.saveAccounting(
            requireNotNull(store.accounting(receivableId)).copy(
                status = AccountingStatus.RECORDED,
                journalId = journalId,
                recordOnlyId = recordOnlyId,
            ),
        )
        record(receivableId, "RECEIVABLE_FUNDED", "accounting-worker", "journal=$journalId,recordOnly=$recordOnlyId")
    }

    @Transactional
    fun completeAllocation(allocationId: String, journalId: String, recordOnlyId: String) {
        val allocation = store.allocation(allocationId) ?: throw FactoringNotFoundException("Allocation not found")
        val receipt = store.receipt(allocation.receiptId) ?: throw FactoringNotFoundException("Receipt not found")
        val current = getReceivable(allocation.receivableId)
        val updated = conflict { ReceivableLifecycle.applyPayment(current, allocation.amount) }
        store.saveReceivable(updated)
        store.saveReceipt(receipt.copy(allocatedAmount = receipt.allocatedAmount + allocation.amount))
        store.saveAllocation(allocation.copy(journalId = journalId, recordOnlyId = recordOnlyId))
        store.saveAccounting(
            requireNotNull(store.accounting(allocationId)).copy(
                status = AccountingStatus.RECORDED,
                journalId = journalId,
                recordOnlyId = recordOnlyId,
            ),
        )
        record(current.id, "CASH_ALLOCATED", "accounting-worker", "journal=$journalId,recordOnly=$recordOnlyId")
    }

    @Transactional
    fun retryAccounting(id: String, identity: String, key: String): AccountingOperation {
        val fingerprint = hash("RETRY_ACCOUNTING", id, identity)
        return command(key, fingerprint, "ACCOUNTING", store::accounting) {
            val current = store.accounting(id) ?: throw FactoringNotFoundException("Accounting operation not found")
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
        return AccountingOperation(
            id = aggregateId, kind = kind, aggregateId = aggregateId, receivableId = receivableId,
            amount = amount, actor = actor, entryDate = LocalDate.now(),
            transactionId = UUID.nameUUIDFromBytes(key.toByteArray()).toString(), idempotencyKey = key,
        )
    }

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
                it.status in setOf(ReceivableStatus.FUNDED, ReceivableStatus.RECOURSED, ReceivableStatus.SETTLED)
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
        amount: Money? = null,
        change: (Receivable) -> Receivable,
    ): Receivable {
        val fingerprint = hash(action, id, identity, amount ?: "")
        return command(key, fingerprint, "RECEIVABLE", store::receivable) {
            val updated = conflict { change(getReceivable(id)) }
            store.saveReceivable(updated)
            record(id, "RECEIVABLE_$action", identity, amount?.toString() ?: updated.status.name)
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
        store.appendEvent(FactoringEvent(id(), aggregateId, type, actor, details, Instant.now()))
    private fun id() = UUID.randomUUID().toString()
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
