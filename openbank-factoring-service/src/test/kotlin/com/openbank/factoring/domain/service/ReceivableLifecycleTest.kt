// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.domain.service

import com.openbank.factoring.domain.model.FundingTerms
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.model.ReceivableStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.LocalDate

class ReceivableLifecycleTest {
    private val submitted = Receivable.new(
        "r-1",
        "f-1",
        "seller-1",
        "12345678",
        "INV-1",
        Money.czk("100000"),
        LocalDate.parse("2027-01-31"),
    )

    @Test
    fun `maker cannot approve own verification`() {
        val verified = ReceivableLifecycle.verify(submitted, "alice")
        assertThrows<IllegalArgumentException> { ReceivableLifecycle.approve(verified, "alice") }
        assertEquals(ReceivableStatus.APPROVED, ReceivableLifecycle.approve(verified, "bob").status)
    }

    @Test
    fun `cannot fund unapproved or exceed debtor headroom`() {
        assertThrows<IllegalArgumentException> {
            ReceivableLifecycle.fund(
                submitted,
                FundingTerms(BigDecimal("0.8"), BigDecimal("0.01")),
                Money.czk("80000"),
                Money.ZERO,
                Money.czk("80000"),
                Money.ZERO,
            )
        }
        val approved = ReceivableLifecycle.approve(ReceivableLifecycle.verify(submitted, "alice"), "bob")
        assertThrows<IllegalArgumentException> {
            ReceivableLifecycle.fund(
                approved,
                FundingTerms(BigDecimal("0.8"), BigDecimal("0.01")),
                Money.czk("100000"),
                Money.ZERO,
                Money.czk("100000"),
                Money.czk("30000"),
            )
        }
    }

    @Test
    fun `cash and credit reduce the invoice and recourse hands the rest back`() {
        var current = ReceivableLifecycle.approve(ReceivableLifecycle.verify(submitted, "alice"), "bob")
        current =
            ReceivableLifecycle.fund(
                current,
                FundingTerms(BigDecimal("0.8"), BigDecimal("0.01")),
                Money.czk("100000"),
                Money.ZERO,
                Money.czk("100000"),
                Money.ZERO,
            )
        current =
            ReceivableLifecycle.completeFunding(
                current,
                java.util.UUID.randomUUID().toString(),
                java.util.UUID.randomUUID().toString(),
            )
        current = ReceivableLifecycle.applyPayment(current, Money.czk("20000"))
        assertEquals(Money.czk("80000"), current.outstandingValue)
        current = ReceivableLifecycle.creditNote(current, Money.czk("10000"), reserveBalance = Money.czk("19000"))
        assertEquals(Money.czk("70000"), current.outstandingValue)
        val fundedReceivable = current
        assertThrows<IllegalArgumentException> {
            ReceivableLifecycle.creditNote(fundedReceivable, Money.czk("9000.01"), reserveBalance = Money.czk("9000"))
        }
        current = ReceivableLifecycle.completeRecourse(ReceivableLifecycle.requestRecourse(current))
        assertEquals(ReceivableStatus.RECOURSED, current.status)
        assertEquals(Money.czk("70000"), current.recourseAmount)
        assertEquals(Money.ZERO, current.outstandingValue)
        val recoursed = current
        assertThrows<IllegalArgumentException> { ReceivableLifecycle.applyPayment(recoursed, Money.czk("1")) }
    }

    @Test
    fun `rejects cash above remaining invoice value`() {
        val approved = ReceivableLifecycle.approve(ReceivableLifecycle.verify(submitted, "alice"), "bob")
        val funded = ReceivableLifecycle.fund(
            approved,
            FundingTerms(BigDecimal("0.8"), BigDecimal("0.01")),
            Money.czk("100000"),
            Money.ZERO,
            Money.czk("100000"),
            Money.ZERO,
        )
        assertThrows<IllegalArgumentException> { ReceivableLifecycle.applyPayment(funded, Money.czk("100001")) }
    }
}
