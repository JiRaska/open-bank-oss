// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application.port.out

import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.DebtorLimit
import com.openbank.factoring.domain.model.Facility
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receipt
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.model.ReceivableStatus
import java.time.Instant
import java.time.LocalDate

/** Exposure reads use either the debtor identifier or an independently verified company. */
interface CompanyExposureQueries {
    fun debtorUsage(identifiers: List<String>): Map<String, Money>
    fun company(verified: VerifiedCompany): CompanyUsage
}

/** Read-only lists for the operator console. Nothing here changes state. */
interface FactoringOverviewStore : CompanyExposureQueries {
    fun stages(): List<StageTotal>
    fun accountingToWatch(): AccountingWatch
    fun overdue(today: LocalDate): CountedAmount

    /** Receipts with cash that no allocation has claimed yet. */
    fun unallocatedCash(): CountedAmount

    fun receivables(filter: ReceivableFilter, page: PageRequest): List<Receivable>

    /** Operations that are not RECORDED, for the given receivables. */
    fun unfinishedAccounting(receivableIds: List<String>): List<AccountingOperation>
    fun accountingOf(receivableId: String): List<AccountingOperation>
    fun facilities(page: PageRequest): List<FacilityUsage>
    fun debtorLimits(page: PageRequest): List<DebtorUsage>
    fun receipts(onlyUnallocated: Boolean, search: String?, page: PageRequest): List<ReceiptUsage>
}

data class PageRequest(val offset: Int, val limit: Int)
data class Page<T>(val items: List<T>, val hasMore: Boolean)

data class ReceivableFilter(
    val status: ReceivableStatus? = null,
    val accountingFailed: Boolean = false,
    /** Only open funded receivables due before this day. */
    val dueBefore: LocalDate? = null,
    val search: String? = null,
    val facilityId: String? = null,
    val debtorIco: String? = null,
)

data class CountedAmount(val count: Long, val amount: Money)
data class StageTotal(
    val status: ReceivableStatus,
    val count: Long,
    val originalValue: Money,
    val outstanding: Money,
    val funded: Money,
)
data class AccountingWatch(val failed: Long, val inProgress: Long)
data class CompanyUsage(val facility: FacilityUsage?, val debtor: DebtorUsage?)
data class FacilityUsage(val facility: Facility, val used: Money)
data class DebtorUsage(val limit: DebtorLimit, val used: Money)

/** [reserved] is cash an allocation already claimed while its journal is not posted yet. */
data class ReceiptUsage(val receipt: Receipt, val reserved: Money, val receivedAt: Instant)
