// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import com.openbank.factoring.application.DebtorLimitReviewService
import com.openbank.factoring.application.FactoringService
import com.openbank.factoring.application.approveFixtureLimit
import com.openbank.factoring.application.completeFixtureAccounting
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.infrastructure.rest.FactoringPostgresResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.transaction.Transactional
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(FactoringPostgresResource::class)
class FactoringTimestampIT {
    @Inject lateinit var service: FactoringService

    @Inject lateinit var reviews: DebtorLimitReviewService

    @Inject lateinit var em: EntityManager

    @Test
    fun `lifecycle changes preserve original business timestamps`() {
        val seed = UUID.randomUUID().toString()
        val facility = service.createFacility(
            "timestamp-$seed",
            Money.czk("100000"),
            BigDecimal("0.8"),
            BigDecimal.ZERO,
            "timestamp-facility-$seed",
            "alice",
        )
        reviews.approveFixtureLimit("12345678", Money.czk("100000"), "timestamp-limit-$seed", "alice")
        val invoice = service.submitReceivable(
            facility.id,
            "12345678",
            "TIMESTAMP-$seed",
            Money.czk("100000"),
            LocalDate.parse("2027-01-31"),
            "timestamp-submit-$seed",
            "alice",
        )
        val createdAt = timestamp("factoring_receivables", invoice.id, "created_at")

        service.verify(invoice.id, "alice", "timestamp-verify-$seed")

        assertEquals(createdAt, timestamp("factoring_receivables", invoice.id, "created_at"))

        service.approve(invoice.id, "bob", "timestamp-approve-$seed")
        service.fund(invoice.id, "bob", "timestamp-fund-$seed")
        val accountingCreatedAt = timestamp("factoring_accounting_operations", invoice.id, "created_at")
        service.completeFixtureAccounting(invoice.id)
        // Read back from the database: where the reserve was posted must survive the transaction.
        assertTrue(service.receivable(invoice.id).reserveOnPayable)
        assertEquals(
            accountingCreatedAt,
            timestamp("factoring_accounting_operations", invoice.id, "created_at"),
        )

        val receipt = service.receiveCash(
            "timestamp-receipt-$seed",
            Money.czk("100000"),
            "bank",
            "timestamp-receipt-key-$seed",
        )
        val receivedAt = timestamp("factoring_receipts", receipt.id, "received_at")
        val allocation = service.allocateReceipt(receipt.id, invoice.id, "bank", "timestamp-allocation-$seed")
        val allocationCreatedAt = timestamp("factoring_allocations", allocation.id, "created_at")
        service.completeFixtureAccounting(allocation.id)

        assertEquals(receivedAt, timestamp("factoring_receipts", receipt.id, "received_at"))
        assertEquals(allocationCreatedAt, timestamp("factoring_allocations", allocation.id, "created_at"))
    }

    @Transactional
    fun timestamp(table: String, id: String, column: String): Instant {
        require(
            table in
                setOf(
                    "factoring_receivables",
                    "factoring_receipts",
                    "factoring_allocations",
                    "factoring_accounting_operations",
                ),
        )
        require(column in setOf("created_at", "received_at"))
        val value = em.createNativeQuery("SELECT $column FROM $table WHERE id = ?1")
            .setParameter(1, id).singleResult
        return when (value) {
            is Instant -> value
            is java.sql.Timestamp -> value.toInstant()
            else -> error("Unexpected timestamp type ${value.javaClass}")
        }
    }
}
