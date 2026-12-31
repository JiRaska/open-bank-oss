// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import com.openbank.factoring.application.port.out.AccountingWatch
import com.openbank.factoring.application.port.out.CompanyUsage
import com.openbank.factoring.application.port.out.CountedAmount
import com.openbank.factoring.application.port.out.DebtorUsage
import com.openbank.factoring.application.port.out.FacilityUsage
import com.openbank.factoring.application.port.out.FactoringOverviewStore
import com.openbank.factoring.application.port.out.FactoringStore
import com.openbank.factoring.application.port.out.PageRequest
import com.openbank.factoring.application.port.out.ReceiptUsage
import com.openbank.factoring.application.port.out.ReceivableFilter
import com.openbank.factoring.application.port.out.StageTotal
import com.openbank.factoring.application.port.out.VerifiedCompany
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.model.ReceivableStatus
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.persistence.TypedQuery
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate

/** The same exposure the service compares with the limits before funding. */
internal const val USED_EXPOSURE = "COALESCE(SUM(r.fundedAmount - " +
    "CASE WHEN r.collectedAmount < r.fundedAmount THEN r.collectedAmount ELSE r.fundedAmount END), 0)"
internal const val ACTIVE_EXPOSURE = "r.status IN ('FUNDING_PENDING', 'FUNDED', 'RECOURSE_PENDING')"
private const val RESERVED = "(SELECT COALESCE(SUM(a.amount), 0) FROM AllocationEntity a " +
    "WHERE a.receiptId = c.id AND a.journalId IS NULL)"

/**
 * Queries select entities and map them through [FactoringStore], which finds them in the persistence
 * context of the same transaction, so one mapping serves both stores.
 */
@ApplicationScoped
@Suppress("TooManyFunctions") // One read query per FactoringOverviewStore method plus small mapping helpers.
class JpaFactoringOverviewStore @Inject constructor(
    private val em: EntityManager,
    private val store: FactoringStore,
    private val clock: Clock,
) : FactoringOverviewStore {
    override fun stages(): List<StageTotal> = rows(
        "SELECT r.status, COUNT(r), SUM(r.originalValue), SUM(r.outstandingValue), SUM(r.fundedAmount) " +
            "FROM ReceivableEntity r GROUP BY r.status",
    ).map { row ->
        val (original, outstanding, funded) = row.drop(2).map(::money)
        StageTotal(ReceivableStatus.valueOf(row[0] as String), row[1] as Long, original, outstanding, funded)
    }

    override fun accountingToWatch(): AccountingWatch {
        val counts = rows(
            "SELECT a.status, COUNT(a) FROM AccountingOperationEntity a WHERE a.status <> 'RECORDED' GROUP BY a.status",
        ).associate { (status, count) -> status as String to count as Long }
        val failed = counts["FAILED"] ?: 0
        return AccountingWatch(failed = failed, inProgress = counts.values.sum() - failed)
    }

    override fun overdue(today: LocalDate): CountedAmount = counted(
        "SELECT COUNT(r), COALESCE(SUM(r.outstandingValue), 0) FROM ReceivableEntity r " +
            "WHERE r.status = 'FUNDED' AND r.dueDate < :today",
        mapOf("today" to today),
    )

    override fun unallocatedCash(): CountedAmount = counted(
        "SELECT COUNT(c), COALESCE(SUM(c.amount - c.allocatedAmount - $RESERVED), 0) FROM ReceiptEntity c " +
            "WHERE c.amount - c.allocatedAmount - $RESERVED > 0",
    )

    override fun receivables(filter: ReceivableFilter, page: PageRequest): List<Receivable> {
        val conditions = mutableListOf("1 = 1")
        val parameters = mutableMapOf<String, Any>()
        filter.facilityId?.let {
            conditions += "r.facilityId = :facility"
            parameters["facility"] = it
        }
        filter.debtorIco?.let {
            conditions += "r.debtorIco = :debtor"
            parameters["debtor"] = it
        }
        filter.status?.let {
            conditions += "r.status = :status"
            parameters["status"] = it.name
        }
        if (filter.accountingFailed) {
            conditions += "EXISTS (SELECT 1 FROM AccountingOperationEntity a " +
                "WHERE a.receivableId = r.id AND a.status = 'FAILED')"
        }
        filter.dueBefore?.let {
            conditions += "r.status = 'FUNDED' AND r.dueDate < :today"
            parameters["today"] = it
        }
        filter.search?.let {
            conditions +=
                "(${lower("r.invoiceNumber")} LIKE :search ESCAPE '!' OR r.debtorIco LIKE :search ESCAPE '!' " +
                "OR ${lower("r.sellerId")} LIKE :search ESCAPE '!')"
            parameters["search"] = containing(it)
        }
        // Open work first, then by due date; the id keeps the pages stable.
        val query = em.createQuery(
            "SELECT r FROM ReceivableEntity r WHERE ${conditions.joinToString(" AND ")} " +
                "ORDER BY CASE WHEN r.status IN ('SETTLED', 'RECOURSED') THEN 1 ELSE 0 END, r.dueDate, r.id",
            ReceivableEntity::class.java,
        )
        parameters.forEach { (name, value) -> query.setParameter(name, value) }
        return query.page(page).mapNotNull { store.receivable(it.id) }
    }

    override fun unfinishedAccounting(receivableIds: List<String>): List<AccountingOperation> {
        if (receivableIds.isEmpty()) return emptyList()
        return em.createQuery(
            "SELECT a FROM AccountingOperationEntity a " +
                "WHERE a.receivableId IN :ids AND a.status <> 'RECORDED' ORDER BY a.createdAt, a.id",
            AccountingOperationEntity::class.java,
        ).setParameter("ids", receivableIds).resultList.mapNotNull { store.accounting(it.id) }
    }

    override fun accountingOf(receivableId: String): List<AccountingOperation> = em.createQuery(
        "SELECT a FROM AccountingOperationEntity a WHERE a.receivableId = :receivable ORDER BY a.createdAt, a.id",
        AccountingOperationEntity::class.java,
    ).setParameter("receivable", receivableId).resultList.mapNotNull { store.accounting(it.id) }

    override fun debtorUsage(identifiers: List<String>): Map<String, Money> = used("debtorIco", identifiers.distinct())

    override fun company(verified: VerifiedCompany): CompanyUsage {
        val asOf = clock.instant()
        if (verified.verifiedAt.isAfter(asOf)) return CompanyUsage(null, null)
        val linked = em.createQuery(
            "SELECT p FROM FactoringPartyLinkEntity p WHERE p.partyId = :party OR p.debtorIco = :ico",
            FactoringPartyLinkEntity::class.java,
        ).setParameter("party", verified.partyId).setParameter("ico", verified.debtorIco).setMaxResults(2).resultList
        // Never follow a conflicting or reassigned identifier into a different firm's portfolio.
        val link = linked.singleOrNull()
        if (linked.size > 1 || (link != null && !link.matchesEvidence(verified))) {
            return CompanyUsage(null, null)
        }
        val seller = link?.takeIf {
            it.evidenceVersion == verified.version && !verified.verifiedAt.isAfter(it.verifiedAt) && it.isCurrent(asOf)
        }?.facilityId?.let { id ->
            val facility = requireNotNull(store.facility(id))
            FacilityUsage(facility, used("facilityId", listOf(id))[id] ?: Money.ZERO)
        }
        val buyer = store.debtorLimit(verified.debtorIco)?.let { limit ->
            DebtorUsage(limit, used("debtorIco", listOf(verified.debtorIco))[verified.debtorIco] ?: Money.ZERO)
        }
        return CompanyUsage(seller, buyer)
    }

    private fun FactoringPartyLinkEntity.matchesEvidence(company: VerifiedCompany): Boolean =
        partyId == company.partyId &&
            evidenceId == company.evidenceId &&
            (debtorIco == null || debtorIco == company.debtorIco)

    override fun facilities(page: PageRequest): List<FacilityUsage> {
        val found = em.createQuery(
            "SELECT f FROM FacilityEntity f ORDER BY f.sellerId, f.id",
            FacilityEntity::class.java,
        ).page(page)
        val used = used("facilityId", found.map { it.id })
        return found.mapNotNull { row ->
            store.facility(row.id)?.let { FacilityUsage(it, used[row.id] ?: Money.ZERO) }
        }
    }

    override fun debtorLimits(page: PageRequest): List<DebtorUsage> {
        val found = em.createQuery(
            "SELECT d FROM DebtorLimitEntity d ORDER BY d.debtorIco",
            DebtorLimitEntity::class.java,
        ).page(page)
        val used = used("debtorIco", found.map { it.debtorIco })
        return found.mapNotNull { row ->
            store.debtorLimit(row.debtorIco)?.let { DebtorUsage(it, used[row.debtorIco] ?: Money.ZERO) }
        }
    }

    override fun receipts(onlyUnallocated: Boolean, search: String?, page: PageRequest): List<ReceiptUsage> {
        val conditions = mutableListOf("1 = 1")
        if (onlyUnallocated) conditions += "c.amount - c.allocatedAmount - $RESERVED > 0"
        if (search != null) conditions += "${lower("c.externalId")} LIKE :search ESCAPE '!'"
        val query = em.createQuery(
            "SELECT c FROM ReceiptEntity c WHERE ${conditions.joinToString(" AND ")} ORDER BY c.receivedAt DESC, c.id",
            ReceiptEntity::class.java,
        )
        search?.let { query.setParameter("search", containing(it)) }
        val found = query.page(page)
        return found.mapNotNull { row ->
            store.receipt(row.id)?.let { receipt ->
                val reserved = store.allocationsForReceipt(row.id).filter { it.journalId == null }
                    .fold(Money.ZERO) { sum, item -> sum + item.amount }
                ReceiptUsage(receipt, reserved, row.receivedAt)
            }
        }
    }

    /** The database locale is C, whose LOWER leaves Czech capitals alone, so the collation is named here. */
    private fun lower(field: String) = "CAST(sql('LOWER(? COLLATE \"und-x-icu\")', $field) AS String)"

    private fun containing(text: String) =
        "%${text.lowercase().replace(Regex("[!%_]")) { match -> "!${match.value}" }}%"

    /** [field] is one of two constants in this file, never caller input. */
    private fun used(field: String, values: List<String>): Map<String, Money> {
        if (values.isEmpty()) return emptyMap()
        return em.createQuery(
            "SELECT r.$field, $USED_EXPOSURE FROM ReceivableEntity r " +
                "WHERE $ACTIVE_EXPOSURE AND r.$field IN :values GROUP BY r.$field",
            Array<Any>::class.java,
        ).setParameter("values", values).resultList.associate { (key, used) -> key as String to money(used) }
    }

    private fun rows(query: String): List<Array<Any>> = em.createQuery(query, Array<Any>::class.java).resultList

    private fun counted(query: String, parameters: Map<String, Any> = emptyMap()): CountedAmount {
        val typed = em.createQuery(query, Array<Any>::class.java)
        parameters.forEach { (name, value) -> typed.setParameter(name, value) }
        val (count, amount) = typed.singleResult
        return CountedAmount(count as Long, money(amount))
    }

    private fun <T> TypedQuery<T>.page(page: PageRequest): List<T> =
        setFirstResult(page.offset).setMaxResults(page.limit).resultList

    private fun money(value: Any) = Money.czk(BigDecimal(value.toString()).toPlainString())
}
