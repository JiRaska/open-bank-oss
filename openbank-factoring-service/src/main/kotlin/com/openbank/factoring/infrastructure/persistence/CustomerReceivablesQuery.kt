// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import com.openbank.factoring.application.port.out.Page
import com.openbank.factoring.domain.model.ReceivableStatus
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.EntityManager
import jakarta.transaction.Transactional

/** Apply the verified seller restriction before pagination. Never load the portfolio or staff events. */
@ApplicationScoped
class CustomerReceivablesQuery(private val em: EntityManager) {
    @Transactional
    fun page(facilityId: String, seller: String, offset: Int): Page<CustomerReceivable> {
        require(facilityId.isNotBlank() && seller.isNotBlank() && offset in 0..MAX_OFFSET)
        val rows = em.createQuery(
            "SELECT r FROM ReceivableEntity r JOIN FacilityEntity f ON r.facilityId = f.id " +
                "WHERE f.id = :facility AND r.sellerId = :seller AND f.sellerId = :seller ORDER BY r.dueDate, r.id",
            ReceivableEntity::class.java,
        ).setParameter("facility", facilityId)
            .setParameter("seller", seller)
            .setFirstResult(offset)
            .setMaxResults(PAGE_SIZE + 1)
            .resultList
        return Page(
            rows.take(PAGE_SIZE).map {
                CustomerReceivable(
                    it.id,
                    it.invoiceNumber,
                    it.dueDate.toString(),
                    it.originalValue.toPlainString(),
                    it.fundedAmount.toPlainString(),
                    customerStatus(it.status),
                )
            },
            rows.size > PAGE_SIZE && offset <= MAX_OFFSET - PAGE_SIZE,
        )
    }

    // Keep this list explicit. A future staff workflow state needs a separate customer disclosure decision.
    private fun customerStatus(raw: String): String {
        val status = checkNotNull(ReceivableStatus.entries.singleOrNull { it.name == raw }) {
            "Unsupported receivable state"
        }
        return when (status) {
            ReceivableStatus.SUBMITTED,
            ReceivableStatus.VERIFIED,
            ReceivableStatus.APPROVED,
            ReceivableStatus.FUNDING_PENDING,
            ReceivableStatus.FUNDED,
            ReceivableStatus.RECOURSE_PENDING,
            ReceivableStatus.RECOURSED,
            ReceivableStatus.SETTLED,
            -> status.name
        }
    }

    companion object {
        const val MAX_OFFSET = 100_000
        private const val PAGE_SIZE = 20
    }
}

data class CustomerReceivable(
    val id: String,
    val invoiceNumber: String,
    val dueDate: String,
    val originalValue: String,
    val fundedAmount: String,
    val status: String,
    val currency: String = "CZK",
)
