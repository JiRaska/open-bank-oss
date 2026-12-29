// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class CustomerEstimateTest {
    private val invoice = ReceivableEntity(
        originalValue = BigDecimal("100000.00"),
        outstandingValue = BigDecimal("100000.00"),
    )
    private val facility = FacilityEntity(
        advanceRate = BigDecimal("0.90"),
        feeRate = BigDecimal("0.012"),
        creditLimit = BigDecimal("100000.00"),
    )

    private fun estimate(used: String = "0.00") = customerEstimate(invoice, facility, BigDecimal(used))

    @Test
    fun `a price on a submitted invoice does not approve it or reserve funds`() {
        assertEquals(CustomerFactoringEstimate(true, "90000.00", "1200.00", "8800.00"), estimate("10000.00"))
        assertEquals("SUBMITTED", invoice.status)
        assertEquals(0, invoice.fundedAmount.signum())
        assertEquals("100000.00", facility.creditLimit.toPlainString())
    }

    @Test
    fun `the real seller limit permits an exact fit but never a partial or excess advance`() {
        assertTrue(estimate("10000.00").available)
        assertEquals(CustomerFactoringEstimate(false), estimate("10000.01"))
        assertEquals(CustomerFactoringEstimate(false), estimate("100001"))
        assertEquals(CustomerFactoringEstimate(false), estimate("-1"))
        facility.creditLimit = BigDecimal.ZERO
        assertEquals(CustomerFactoringEstimate(false), estimate())
    }

    @Test
    fun `half up rounding happens before subtracting the fee from the seller reserve`() {
        invoice.originalValue = BigDecimal("100.05")
        invoice.outstandingValue = invoice.originalValue
        facility.advanceRate = BigDecimal("0.80")
        facility.feeRate = BigDecimal("0.01")
        assertEquals(CustomerFactoringEstimate(true, "80.04", "1.00", "19.01"), estimate())
        invoice.originalValue = BigDecimal("0.05")
        invoice.outstandingValue = invoice.originalValue
        facility.advanceRate = BigDecimal("0.50")
        facility.feeRate = BigDecimal.ZERO
        assertEquals(CustomerFactoringEstimate(true, "0.03", "0.00", "0.02"), estimate())
    }

    @Test
    fun `zero advance incompatible rounded amounts and malformed money carry no price`() {
        for (invalid in listOf("-1.00", "0.00", "0.001", "100000000000000000.00")) {
            invoice.originalValue = BigDecimal(invalid)
            invoice.outstandingValue = invoice.originalValue
            assertEquals(CustomerFactoringEstimate(false), estimate())
        }
        invoice.originalValue = BigDecimal("0.01")
        invoice.outstandingValue = invoice.originalValue
        facility.advanceRate = BigDecimal("0.20")
        assertEquals(CustomerFactoringEstimate(false), estimate())
        facility.advanceRate = BigDecimal("0.50")
        facility.feeRate = BigDecimal("0.50")
        assertEquals(CustomerFactoringEstimate(false), estimate())
    }

    @Test
    fun `invalid rates and an inconsistent funded state cannot yield a price`() {
        for (invalid in listOf("0", "-0.03", "1.05")) {
            facility.advanceRate = BigDecimal(invalid)
            assertFalse(estimate().available)
        }
        facility.advanceRate = BigDecimal("0.90")
        for (invalid in listOf("-0.01", "0.11", "1")) {
            facility.feeRate = BigDecimal(invalid)
            assertFalse(estimate().available)
        }
        facility.feeRate = BigDecimal.ZERO
        invoice.fundedAmount = BigDecimal("0.01")
        assertFalse(estimate().available)
    }

    @Test
    fun `only pre-funding states can be illustrated and internal states stay hidden`() {
        for (state in listOf("SUBMITTED", "VERIFIED", "APPROVED")) {
            invoice.status = state
            assertTrue(estimate().available)
        }
        for (state in listOf("FUNDING_PENDING", "FUNDED", "SETTLED", "STAFF_ESCALATION")) {
            invoice.status = state
            assertEquals(CustomerFactoringEstimate(false), estimate())
        }
    }
}
