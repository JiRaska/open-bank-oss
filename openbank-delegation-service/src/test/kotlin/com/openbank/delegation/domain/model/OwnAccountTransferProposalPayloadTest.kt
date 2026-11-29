// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

class OwnAccountTransferProposalPayloadTest {
    private val proposal = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val party = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val source = UUID.fromString("33333333-3333-4333-8333-333333333333")
    private val destination = UUID.fromString("44444444-4444-4444-8444-444444444444")
    private val payload = OwnAccountTransferProposalPayload(source, destination, BigDecimal("250"), "CZK")

    @Test
    fun `the v2 vector uses the same fixed amount regardless of represented scale`() {
        val expected = "24756560c05e43b87cf8916a9556259da5a1b3f047dbc38390f938b02f50e856"
        assertThat(payload.canonicalSha256(proposal, party)).isEqualTo(expected)
        assertThat(payload.copy(amount = BigDecimal("250.00")).canonicalSha256(proposal, party)).isEqualTo(expected)
    }

    @Test
    fun `changing either account, amount, currency, party or proposal invalidates the hash`() {
        val expected = payload.canonicalSha256(proposal, party)
        val edited = listOf(
            payload.copy(debtorAccountId = UUID.randomUUID()),
            payload.copy(destinationAccountId = UUID.randomUUID()),
            payload.copy(debtorAccountId = destination, destinationAccountId = source),
            payload.copy(amount = BigDecimal("250.01")),
            payload.copy(currency = "EUR"),
        ).map { it.canonicalSha256(proposal, party) }
        assertThat(edited).doesNotContain(expected)
        assertThat(payload.canonicalSha256(UUID.randomUUID(), party)).isNotEqualTo(expected)
        assertThat(payload.canonicalSha256(proposal, UUID.randomUUID())).isNotEqualTo(expected)
    }

    @Test
    fun `drafts reject identical accounts and invalid amounts and currencies`() {
        assertThatThrownBy {
            payload.copy(destinationAccountId = source)
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { payload.copy(amount = BigDecimal.ZERO) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            payload.copy(amount = BigDecimal("0.001"))
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { payload.copy(amount = BigDecimal("1000000.01")) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { payload.copy(currency = "JPY") }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
