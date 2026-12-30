// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.application.port.out.AccountingWatch
import com.openbank.factoring.application.port.out.CountedAmount
import com.openbank.factoring.application.port.out.DebtorUsage
import com.openbank.factoring.application.port.out.FacilityUsage
import com.openbank.factoring.application.port.out.FactoringOverviewStore
import com.openbank.factoring.application.port.out.Page
import com.openbank.factoring.application.port.out.PageRequest
import com.openbank.factoring.application.port.out.ReceiptUsage
import com.openbank.factoring.application.port.out.ReceivableFilter
import com.openbank.factoring.application.port.out.StageTotal
import com.openbank.factoring.application.port.out.VerifiedCompany
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.AccountingStatus
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.model.ReceivableStatus
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.transaction.Transactional
import java.time.LocalDate
import java.util.UUID

private const val MAX_PAGE_SIZE = 100
private const val MAX_SEARCH_LENGTH = 64

data class FactoringOverview(
    val businessDate: LocalDate,
    val stages: List<StageTotal>,
    val accounting: AccountingWatch,
    val overdue: CountedAmount,
    val unallocated: CountedAmount,
)

/** [accounting] is the unfinished operation that blocks the receivable, a failed one first. */
data class ReceivableRow(val receivable: Receivable, val accounting: AccountingOperation?)

/** What the operator console needs to show the portfolio without anybody knowing an id. */
@ApplicationScoped
class FactoringOverviewService @Inject constructor(
    private val store: FactoringOverviewStore,
    private val factoring: FactoringService,
) {
    @Transactional
    fun overview(): FactoringOverview {
        val today = factoring.businessDate()
        val found = store.stages().associateBy { it.status }
        return FactoringOverview(
            businessDate = today,
            stages = ReceivableStatus.entries.mapNotNull { found[it] },
            accounting = store.accountingToWatch(),
            overdue = store.overdue(today),
            unallocated = store.unallocatedCash(),
        )
    }

    @Transactional
    fun receivables(
        status: ReceivableStatus?,
        accountingFailed: Boolean,
        overdue: Boolean,
        search: String?,
        page: PageRequest,
        facilityId: String? = null,
        debtorIco: String? = null,
    ): Page<ReceivableRow> {
        require(facilityId == null || debtorIco == null) { "Select one relationship" }
        require(facilityId == null || UUID.fromString(facilityId).toString() == facilityId) { "Invalid facility" }
        require(debtorIco == null || debtorIco.matches(Regex("[0-9]{8}"))) { "Invalid debtor" }
        val filter = ReceivableFilter(
            status,
            accountingFailed,
            if (overdue) factoring.businessDate() else null,
            text(search),
            facilityId,
            debtorIco,
        )
        val found = paged(page) { store.receivables(filter, it) }
        val blocking = store.unfinishedAccounting(found.items.map { it.id })
            .sortedByDescending { it.status == AccountingStatus.FAILED }
            .groupBy { it.receivableId }
        return Page(found.items.map { ReceivableRow(it, blocking[it.id]?.first()) }, found.hasMore)
    }

    @Transactional
    fun accountingOf(receivableId: String): List<AccountingOperation> {
        factoring.receivable(receivableId)
        return store.accountingOf(receivableId)
    }

    @Transactional
    fun debtorUsage(identifiers: List<String>) = store.debtorUsage(identifiers)

    @Transactional
    fun company(verified: VerifiedCompany) = store.company(verified)

    @Transactional
    fun facilities(page: PageRequest): Page<FacilityUsage> = paged(page, store::facilities)

    @Transactional
    fun debtorLimits(page: PageRequest): Page<DebtorUsage> = paged(page, store::debtorLimits)

    @Transactional
    fun receipts(onlyUnallocated: Boolean, search: String?, page: PageRequest): Page<ReceiptUsage> {
        val text = text(search)
        return paged(page) { store.receipts(onlyUnallocated, text, it) }
    }

    private fun text(search: String?): String? {
        val text = search?.trim()?.ifEmpty { null }
        require(text == null || text.length <= MAX_SEARCH_LENGTH) {
            "search is limited to $MAX_SEARCH_LENGTH characters"
        }
        return text
    }

    /** Reads one row more than asked, so the caller knows whether another page exists. */
    private fun <T> paged(page: PageRequest, read: (PageRequest) -> List<T>): Page<T> {
        require(page.offset >= 0) { "offset cannot be negative" }
        require(page.limit in 1..MAX_PAGE_SIZE) { "limit must be between 1 and $MAX_PAGE_SIZE" }
        val rows = read(page.copy(limit = page.limit + 1))
        return Page(rows.take(page.limit), rows.size > page.limit)
    }
}
