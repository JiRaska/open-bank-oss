// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest.dto

import com.openbank.delegation.application.usecase.BusinessSigningService
import com.openbank.delegation.domain.model.SigningAmount
import com.openbank.delegation.infrastructure.rest.BusinessSigningResource
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

/** An amount from a request is bounded before anything is computed with it; a stored one still loads. */
class SigningAmountBoundsTest {
    private val service = mockk<BusinessSigningService>(relaxed = true)
    private val resource = BusinessSigningResource(service, mockk(), mockk(), mockk())
    private val entity = UUID.randomUUID()

    @Test
    fun `a policy proposal with an amount outside the bounds is refused before the service sees it`() {
        OUTSIDE.map { MoneyBody(BigDecimal(it), "CZK") }.forEach { money ->
            listOf(
                ProposePolicyRequest(entity, listOf(RuleBody(minAmount = money, requiredSignatures = 2))),
                ProposePolicyRequest(entity, listOf(RuleBody(maxAmount = money, requiredSignatures = 2))),
                ProposePolicyRequest(entity, listOf(RuleBody(requiredSignatures = 2)), trustedPayeeCap = money),
            ).forEach { proposal ->
                refused { resource.proposePolicy(entity, proposal) }
            }
        }
        coVerify(exactly = 0) { service.proposePolicy(any(), any(), any(), any()) }
    }

    @Test
    fun `an evaluation with an amount outside the bounds is refused before the service sees it`() {
        OUTSIDE.forEach { amount ->
            val request = EvaluateRequest(BigDecimal(amount), "CZK", "CZ6508000000192000145399", "DOMESTIC")
            refused { resource.evaluate(entity, request) }
        }
        coVerify(exactly = 0) { service.evaluateFor(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an amount text of a payload is measured before it is parsed`() {
        val longest = "0".repeat(37) + "1.5"
        assertThat(MoneyBody.ofPayload(longest, "CZK").amount).isEqualByComparingTo("1.5")
        assertThat(MoneyBody.ofPayload(BigDecimal("12.50"), "CZK").amount).isEqualTo(BigDecimal("12.50"))
        assertThat(MoneyBody.ofPayload(null, "CZK").amount).isNull()
        assertThat(MoneyBody.ofPayload("ten", "CZK").amount).isNull()
        assertThatThrownBy { MoneyBody.ofPayload("0$longest", "CZK") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("payload.amount is out of range")
    }

    @Test
    fun `ordinary amounts pass unchanged`() {
        listOf("0", "0.01", "1E+3", "50000.0000", "999999999999999999.99").map(::BigDecimal).forEach {
            assertThat(MoneyBody(it, "czk").toDomain("minAmount")).isEqualTo(SigningAmount(it, "CZK"))
        }
    }

    @Test
    fun `a stored rule outside the bounds still loads`() {
        OUTSIDE.forEach { amount ->
            val stored = mapOf(
                "minAmount" to mapOf("amount" to amount, "currency" to "CZK"),
                "requiredSignatures" to 2,
            )
            assertThat(BusinessSigningService.ruleFromMap(stored).minAmount?.amount).isEqualTo(BigDecimal(amount))
        }
    }

    private fun refused(call: suspend () -> Unit) {
        assertThatThrownBy { runBlocking { call() } }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("amount is out of range")
    }

    private companion object {
        /** Small enough to be harmless where the check is missing. */
        val OUTSIDE = listOf("1E+400", "1E-400", "0E+400", "1E+18", "1".repeat(31))
    }
}
