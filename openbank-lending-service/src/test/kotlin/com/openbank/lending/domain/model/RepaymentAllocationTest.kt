// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain.model

import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.product.ir.RepaymentComponent
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

class RepaymentAllocationTest {
    private val loanId = LoanId.random()
    private val today = LocalDate.parse("2026-03-31")
    private val at = OffsetDateTime.parse("2026-03-31T10:00:00Z")

    private fun eur(v: String) = Money.of(v, "EUR")

    private fun row(number: Int, due: LocalDate, principal: String, interest: String, opening: String = "1000.00") =
        LoanInstallment(
            id = UUID(0, number.toLong()), loanId = loanId, number = number, dueDate = due,
            openingBalance = eur(opening), principal = eur(principal), interest = eur(interest),
            payment = eur(principal) + eur(interest), closingBalance = eur(opening) - eur(principal),
        )

    private val first = row(1, today.minusMonths(1), "100.00", "10.00")
    private val second = row(2, today, "110.00", "9.00", "900.00")
    private val future = row(3, today.plusDays(1), "120.00", "8.00", "790.00")
    private val schedule = listOf(second, future, first)

    private fun allocate(amount: String, order: List<RepaymentComponent> = RepaymentAllocation.DEFAULT_ORDER) =
        RepaymentAllocation.allocate(eur(amount), RepaymentAllocation.dueOn(today, schedule), order)
            .map { Triple(it.installmentNumber, it.component, it.amount.amount.toPlainString()) }

    @Test
    fun `due is the unpaid part of installments due today or earlier`() {
        val partly = first.settle(eur("30.00"), eur("10.00"), at)

        val due = RepaymentAllocation.dueOn(today, listOf(partly, second, future))

        assertThat(due.map { Triple(it.installmentNumber, it.component, it.outstanding) }).containsExactlyInAnyOrder(
            Triple(1, RepaymentComponent.PRINCIPAL, eur("70.00")),
            Triple(2, RepaymentComponent.INTEREST, eur("9.00")),
            Triple(2, RepaymentComponent.PRINCIPAL, eur("110.00")),
        )
    }

    @Test
    fun `a component is settled across all due installments, oldest first, before the next one`() {
        assertThat(allocate("119.50")).containsExactly(
            Triple(1, RepaymentComponent.INTEREST, "10.00"),
            Triple(2, RepaymentComponent.INTEREST, "9.00"),
            Triple(1, RepaymentComponent.PRINCIPAL, "100.00"),
            Triple(2, RepaymentComponent.PRINCIPAL, "0.50"),
        )
    }

    @Test
    fun `the given order decides`() {
        assertThat(allocate("215.00", listOf(RepaymentComponent.PRINCIPAL, RepaymentComponent.INTEREST)))
            .containsExactly(
                Triple(1, RepaymentComponent.PRINCIPAL, "100.00"),
                Triple(2, RepaymentComponent.PRINCIPAL, "110.00"),
                Triple(1, RepaymentComponent.INTEREST, "5.00"),
            )
    }

    @Test
    fun `a component missing from the order is never paid`() {
        val onlyInterest = listOf(RepaymentComponent.INTEREST)

        assertThat(allocate("19.00", onlyInterest)).hasSize(2)
        assertThatThrownBy { allocate("19.01", onlyInterest) }.isInstanceOf(RepaymentExceedsDueException::class.java)
    }

    @Test
    fun `exactly what is due is accepted and one cent more is not`() {
        assertThat(allocate("229.00")).hasSize(4)
        assertThatThrownBy { allocate("229.01") }.isInstanceOfSatisfying(RepaymentExceedsDueException::class.java) {
            assertThat(it.payable).isEqualTo(eur("229.00"))
        }
    }

    @Test
    fun `fees and penalties are allocated like any other component once something is due`() {
        val fee = DueComponent(first.id, 1, first.dueDate, RepaymentComponent.FEES, eur("5.00"))
        val penalty = fee.copy(component = RepaymentComponent.PENALTY, outstanding = eur("2.00"))

        val split = RepaymentAllocation.allocate(eur("6.00"), listOf(penalty, fee), RepaymentAllocation.DEFAULT_ORDER)

        assertThat(split.map { it.component to it.amount }).containsExactly(
            RepaymentComponent.FEES to eur("5.00"),
            RepaymentComponent.PENALTY to eur("1.00"),
        )
    }

    @Test
    fun `a non-positive amount is not a repayment`() {
        assertThatThrownBy { allocate("0.00") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { allocate("-1.00") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `an order is a non-empty list of distinct known components`() {
        assertThat(RepaymentAllocation.orderOf(listOf("INTEREST", "PRINCIPAL")))
            .containsExactly(RepaymentComponent.INTEREST, RepaymentComponent.PRINCIPAL)
        listOf(emptyList(), listOf("INTEREST", "INTEREST"), listOf("interest"), listOf("TIPS")).forEach {
            assertThatThrownBy { RepaymentAllocation.orderOf(it) }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `an installment is paid when both parts are fully settled and not before`() {
        val interestOnly = first.settle(eur("0.00"), eur("10.00"), at)
        assertThat(interestOnly.paid).isFalse()
        assertThat(interestOnly.paidAt).isNull()
        assertThat(interestOnly.isPartlySettled()).isTrue()

        val full = interestOnly.settle(eur("100.00"), eur("0.00"), at)
        assertThat(full.paid).isTrue()
        assertThat(full.paidAt).isEqualTo(at)
        assertThatThrownBy { full.settle(eur("0.01"), eur("0.00"), at) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { interestOnly.settle(eur("100.01"), eur("0.00"), at) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `principal still owed counts partial payments and installments paid out of turn`() {
        val partly = first.settle(eur("30.00"), eur("10.00"), at)
        val paidEarly = future.settle(eur("120.00"), eur("8.00"), at)

        assertThat(schedule.outstandingPrincipal("EUR")).isEqualTo(eur("1000.00"))
        assertThat(listOf(partly, second, paidEarly).outstandingPrincipal("EUR")).isEqualTo(eur("850.00"))
        assertThat(listOf(paidEarly).outstandingPrincipal("EUR")).isEqualTo(eur("0.00"))
    }
}
