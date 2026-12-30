// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application.port.out

import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.Allocation
import com.openbank.factoring.domain.model.DebtorLimit
import com.openbank.factoring.domain.model.DebtorLimitReview
import com.openbank.factoring.domain.model.Facility
import com.openbank.factoring.domain.model.FactoringEvent
import com.openbank.factoring.domain.model.Receipt
import com.openbank.factoring.domain.model.Receivable
import java.time.Instant

data class CommandReservation(val acquired: Boolean, val resultRef: String? = null)

@Suppress("TooManyFunctions") // Cohesive store contract for this deliberately compact PoC.
interface FactoringStore {
    fun facility(id: String): Facility?
    fun facilityBySeller(sellerId: String): Facility?
    fun saveFacility(facility: Facility)
    fun debtorLimit(ico: String): DebtorLimit?

    /** Shares the debtor capacity lock with funding, including when there is no limit row yet. */
    fun lockDebtorLimit(ico: String): DebtorLimit?
    fun activeOfDebtor(ico: String): List<Receivable>
    fun saveLimitReview(review: DebtorLimitReview)
    fun limitReview(id: String): DebtorLimitReview?
    fun lockLimitReview(id: String): DebtorLimitReview?
    fun pendingLimitReviews(now: Instant, limit: Int): List<DebtorLimitReview>
    fun receivable(id: String): Receivable?
    fun receivableByInvoice(sellerId: String, debtorIco: String, invoiceNumber: String): Receivable?
    fun saveReceivable(receivable: Receivable)
    fun activeReceivables(): List<Receivable>
    fun allReceivables(): List<Receivable>
    fun lockReceivable(id: String) {}
    fun lockBorrowingBase(facilityId: String, debtorIco: String) {}
    fun receipt(id: String): Receipt?
    fun receiptByExternalId(externalId: String): Receipt?
    fun saveReceipt(receipt: Receipt)
    fun lockReceipt(id: String) {}
    fun allocationsForReceipt(receiptId: String): List<Allocation>
    fun saveAllocation(allocation: Allocation)
    fun allocation(id: String): Allocation?
    fun saveAccounting(operation: AccountingOperation)
    fun accounting(id: String): AccountingOperation?

    /** Locks the operation and returns its committed state, not one read earlier in this transaction. */
    fun lockAccounting(id: String): AccountingOperation?
    fun accountingFor(kind: String, aggregateId: String): AccountingOperation?
    fun pendingAccounting(): List<AccountingOperation>

    /** True while any operation of the receivable is not RECORDED; a FAILED one still needs an operator. */
    fun hasUnfinishedAccounting(receivableId: String): Boolean
    fun tryLockAccountingDispatch(): Boolean = true
    fun appendEvent(event: FactoringEvent)
    fun events(aggregateId: String): List<FactoringEvent>
    fun beginCommand(key: String, fingerprint: String): CommandReservation
    fun completeCommand(key: String, fingerprint: String, result: String)
    fun abandonCommand(key: String, fingerprint: String)
}
