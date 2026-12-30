// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.factoring.application.port.out.Page
import com.openbank.factoring.domain.model.FundingTerms
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.ReceivableStatus
import com.openbank.factoring.domain.service.FactoringCalculator
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.EntityManager
import jakarta.persistence.Tuple
import jakarta.transaction.Transactional
import java.math.BigDecimal

/** Apply the verified seller restriction before pagination. Never load the portfolio or staff events. */
@ApplicationScoped
class CustomerReceivablesQuery(private val em: EntityManager) {
    @Transactional
    fun page(facilityId: String, seller: String, offset: Int): Page<CustomerReceivable> {
        require(facilityId.isNotBlank() && seller.isNotBlank() && offset in 0..MAX_OFFSET)
        val rows = em.createQuery(
            "SELECT r $VERIFIED_SCOPE ORDER BY r.dueDate, r.id",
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

    /** One read snapshot. An indicative price never reserves capacity or probes a shared debtor limit. */
    @Transactional
    fun estimate(facilityId: String, seller: String, id: String): CustomerFactoringEstimate? {
        require(facilityId.isNotBlank() && seller.isNotBlank())
        val row = em.createQuery(
            "SELECT r, f, (SELECT $USED_EXPOSURE FROM ReceivableEntity r " +
                "WHERE r.facilityId = :facility AND r.sellerId = :seller AND $ACTIVE_EXPOSURE), " +
                "(SELECT COUNT(r.id) FROM ReceivableEntity r " +
                "WHERE r.facilityId = :facility AND r.sellerId <> :seller AND $ACTIVE_EXPOSURE) " +
                "$VERIFIED_SCOPE AND r.id = :id",
            Tuple::class.java,
        ).setParameter("facility", facilityId)
            .setParameter("seller", seller)
            .setParameter("id", id)
            .resultList
            .singleOrNull() ?: return null
        // A mismatched active row invalidates the seller-only usage total. Reveal no foreign balance.
        if (row.get(OWNERSHIP_CONFLICT_INDEX, Long::class.javaObjectType) != 0L) return CustomerFactoringEstimate(false)
        return customerEstimate(
            row.get(0, ReceivableEntity::class.java),
            row.get(1, FacilityEntity::class.java),
            row.get(2, BigDecimal::class.java),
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
        private const val OWNERSHIP_CONFLICT_INDEX = 3
        private const val VERIFIED_SCOPE = "FROM ReceivableEntity r JOIN FacilityEntity f ON r.facilityId = f.id " +
            "WHERE f.id = :facility AND r.sellerId = :seller AND f.sellerId = :seller"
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

/** A price illustration, never an approval, signed offer or instruction to fund. */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class CustomerFactoringEstimate(
    val available: Boolean,
    val advance: String? = null,
    val fee: String? = null,
    val reserveRelease: String? = null,
    val currency: String = "CZK",
)

internal fun customerEstimate(
    invoice: ReceivableEntity,
    facility: FacilityEntity,
    used: BigDecimal,
): CustomerFactoringEstimate {
    val unavailable = CustomerFactoringEstimate(false)
    if (invoice.status !in PRICEABLE || invoice.fundedAmount.signum() != 0) return unavailable
    if (invoice.originalValue.compareTo(invoice.outstandingValue) != 0) return unavailable
    return try {
        val value = Money.czk(invoice.originalValue.toPlainString())
        val terms = FundingTerms(facility.advanceRate, facility.feeRate)
        val quote = FactoringCalculator.quote(value, terms)
        val exposure = Money.czk(used.toPlainString())
        val limit = Money.czk(facility.creditLimit.toPlainString())
        if (quote.advance == Money.ZERO || exposure + quote.advance > limit) {
            unavailable
        } else {
            CustomerFactoringEstimate(
                true,
                quote.advance.amount.toPlainString(),
                quote.fee.amount.toPlainString(),
                quote.reserveRelease.amount.toPlainString(),
            )
        }
    } catch (_: IllegalArgumentException) {
        // Invalid terms, invalid monetary data or incompatible rounding cannot produce a partial price.
        unavailable
    }
}

private val PRICEABLE = setOf("SUBMITTED", "VERIFIED", "APPROVED")
