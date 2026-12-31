// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.application.usecase

import com.openbank.dispute.domain.model.CorrectClaimRequest
import com.openbank.dispute.domain.model.DisputeType
import com.openbank.dispute.domain.model.OpenDisputeRequest
import com.openbank.dispute.domain.model.RemediationOutcome
import com.openbank.dispute.domain.model.ResolveDisputeRequest
import com.openbank.dispute.domain.model.UpdateDisputeRequest
import com.openbank.dispute.domain.model.requireDisputeAmount
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/** Every amount a request brings is checked before a dispute is read or written: the mocks are strict. */
class DisputeAmountBoundsTest {
    private val id = UUID.randomUUID()
    private val clock = Clock.systemUTC()
    private val service = DisputeService(mockk(), mockk(), mockk(), SLA_DAYS, WINDOW_DAYS, clock)
    private val refunds = DisputeRefundService(mockk(), clock)

    @Test
    fun `the claimed amount`() = refused("amount") {
        service.open(
            OpenDisputeRequest(
                transactionId = id,
                accountId = id,
                partyId = id,
                disputeType = DisputeType.DUPLICATE,
                amount = it,
                transactionDate = LocalDate.now(clock),
            ),
        )
    }

    @Test
    fun `the chargeback amount`() = refused("chargebackAmount") {
        service.update(id, UpdateDisputeRequest(chargebackAmount = it))
    }

    @Test
    fun `the partial amount of a decision`() = refused("remediationAmount") {
        service.resolve(id, ResolveDisputeRequest(RemediationOutcome.PARTIAL, it, "operator"), "operator")
    }

    @Test
    fun `the corrected claim`() = refused("amount") {
        refunds.correctClaim(id, CorrectClaimRequest(it, "CZK"), "operator")
    }

    @Test
    fun `the partial amount of a corrected claim`() = refused("remediationAmount") {
        refunds.correctClaim(id, CorrectClaimRequest(BigDecimal.TEN, "CZK", it), "operator")
    }

    @Test
    fun `a corrected claim names a real currency`() {
        listOf("czk", "XYZ", "CZ", "").forEach {
            assertThatThrownBy { refunds.correctClaim(id, CorrectClaimRequest(BigDecimal.TEN, it), "operator") }
                .`as`(it)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessage("currency must be an ISO 4217 code")
        }
    }

    @Test
    fun `amounts the database keeps exactly are accepted`() {
        listOf("0.0001", "25", "129.90", "1E15", "9999999999999999.9999").forEach {
            assertThatCode { requireDisputeAmount("amount", BigDecimal(it)) }.`as`(it).doesNotThrowAnyException()
        }
    }

    private fun refused(field: String, call: (BigDecimal) -> Unit) {
        listOf("0", "-1", "1E16", "1E400", "10000000000000000", "0.00001", "1E-400").forEach {
            assertThatThrownBy { call(BigDecimal(it)) }.`as`(it)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageStartingWith("$field must be positive")
        }
    }

    private companion object {
        const val SLA_DAYS = 45L
        const val WINDOW_DAYS = 120L
    }
}
