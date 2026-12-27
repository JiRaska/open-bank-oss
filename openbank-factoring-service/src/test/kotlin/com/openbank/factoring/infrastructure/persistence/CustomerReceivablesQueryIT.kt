// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import com.openbank.factoring.infrastructure.rest.FactoringPostgresResource
import io.quarkus.test.TestTransaction
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(FactoringPostgresResource::class)
class CustomerReceivablesQueryIT {
    @Inject
    lateinit var em: EntityManager

    @Inject
    lateinit var read: CustomerReceivablesQuery

    @Test
    @TestTransaction
    fun `other sellers and inconsistent ownership cannot fill a page or change hasMore`() {
        val own = facility()
        val other = facility()
        val debtor = "12345678"
        em.merge(DebtorLimitEntity(debtor, BigDecimal("20000.00")))
        val ids = List(21) { invoice(own, own.sellerId, "INV-$it", debtor) }.sorted()
        invoice(other, other.sellerId, "INV-0", debtor)
        invoice(other, own.sellerId, "MISMATCH-A", debtor)
        invoice(own, other.sellerId, "MISMATCH-B", debtor)
        em.flush()
        em.clear()

        val first = read.page(own.id, own.sellerId, 0)
        val last = read.page(own.id, own.sellerId, 20)
        assertEquals(20, first.items.size)
        assertEquals(1, last.items.size)
        assertTrue(first.hasMore)
        assertFalse(last.hasMore)
        assertEquals(ids, (first.items + last.items).map { it.id })
        assertEquals(1, read.page(other.id, other.sellerId, 0).items.size)
        assertTrue(read.page(other.id, own.sellerId, 0).items.isEmpty())
        assertTrue(read.page(own.id, other.sellerId, 0).items.isEmpty())
    }

    @Test
    @TestTransaction
    fun `estimate binds both ownership keys and uses current facility capacity without cross seller exposure`() {
        val own = facility()
        val other = facility()
        val debtor = "12345678"
        em.merge(DebtorLimitEntity(debtor, BigDecimal("20000.00")))
        val mine = invoice(own, own.sellerId, "INV-1", debtor)
        val foreign = invoice(other, other.sellerId, "INV-1", debtor)
        val mismatch = invoice(other, own.sellerId, "INCORRECT", debtor)
        val used = invoice(own, own.sellerId, "INV-2", debtor)
        recordExposure(foreign, "9900.00", "0.00")
        recordExposure(used, "9200.00", "0.00")
        em.flush()
        em.clear()

        assertNull(read.estimate(own.id, own.sellerId, foreign))
        assertNull(read.estimate(other.id, other.sellerId, mine))
        assertNull(read.estimate(other.id, own.sellerId, mismatch))
        assertNull(read.estimate(own.id, own.sellerId, UUID.randomUUID().toString()))
        assertEquals(CustomerFactoringEstimate(false), read.estimate(own.id, own.sellerId, mine))
        // One posted collection restores exactly enough for this invoice. The other seller's usage stays private.
        recordExposure(used, "9200.00", "0.16")
        em.flush()
        em.clear()
        assertEquals(
            CustomerFactoringEstimate(true, "800.16", "0.00", "200.04"),
            read.estimate(own.id, own.sellerId, mine),
        )
        assertEquals(CustomerFactoringEstimate(false), read.estimate(own.id, own.sellerId, used))

        val contradictory = invoice(own, other.sellerId, "UNBOUND", debtor)
        recordExposure(contradictory, "10.00", "0.00")
        em.flush()
        em.clear()
        assertNull(read.estimate(own.id, own.sellerId, contradictory))
        assertEquals(CustomerFactoringEstimate(false), read.estimate(own.id, own.sellerId, mine))
    }

    private fun recordExposure(id: String, funded: String, collected: String) {
        val invoice = em.find(ReceivableEntity::class.java, id)
        invoice.status = "FUNDED"
        invoice.originalValue = BigDecimal("10000.00")
        invoice.outstandingValue = invoice.originalValue - BigDecimal(collected)
        invoice.fundedAmount = BigDecimal(funded)
        invoice.collectedAmount = BigDecimal(collected)
    }

    private fun facility() = FacilityEntity(
        id = UUID.randomUUID().toString(),
        sellerId = "verified-${UUID.randomUUID()}",
        creditLimit = BigDecimal("10000.00"),
        advanceRate = BigDecimal("0.80"),
    ).also(em::persist)

    private fun invoice(facility: FacilityEntity, seller: String, number: String, debtor: String): String {
        val invoice = ReceivableEntity(
            id = UUID.randomUUID().toString(),
            facilityId = facility.id,
            sellerId = seller,
            debtorIco = debtor,
            invoiceNumber = number,
            invoiceKey = number,
            dueDate = LocalDate.parse("2027-01-31"),
            originalValue = BigDecimal("1000.20"),
            outstandingValue = BigDecimal("1000.20"),
        )
        em.persist(invoice)
        return invoice.id
    }
}
