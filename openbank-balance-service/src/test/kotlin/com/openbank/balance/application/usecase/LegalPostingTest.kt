// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.application.usecase

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

class LegalPostingTest {
    private val account = UUID.randomUUID()
    private val tx = UUID.randomUUID()

    private fun leg(side: String, amount: String, sub: UUID?, currency: String = "CZK") = mapOf(
        "side" to side,
        "amount" to BigDecimal(amount),
        "baseAmount" to BigDecimal(amount),
        "currencyCode" to currency,
        "baseCurrencyCode" to currency,
        "subAccountId" to sub?.toString(),
    )

    private fun posting(vararg legs: Map<String, Any?>, transactionId: UUID = tx) = mapOf(
        "idempotencyKey" to tx.toString(),
        "transactionId" to transactionId.toString(),
        "lines" to legs.toList(),
    )

    private fun parse(p: Map<String, Any?>, amount: String = "100") =
        LegalPosting.parse(p, account, "CZK", BigDecimal(amount), tx)

    @Test
    fun `a posting debiting exactly the amount from the pocket is accepted with a stable digest`() {
        val a = parse(posting(leg("DEBIT", "100", account), leg("CREDIT", "100.00", null)))
        val b = parse(posting(leg("DEBIT", "100.0", account), leg("CREDIT", "100", null)))
        assertThat(a.sha256).isEqualTo(b.sha256).hasSize(64)
    }

    @Test
    fun `wrong transaction, wrong amount, a second debited customer or a foreign currency is rejected`() {
        val other = UUID.randomUUID()
        listOf(
            posting(leg("DEBIT", "100", account), leg("CREDIT", "100", null), transactionId = UUID.randomUUID()),
            posting(leg("DEBIT", "100", account), leg("CREDIT", "100", null)) + ("idempotencyKey" to "other"),
            posting(leg("DEBIT", "99", account), leg("CREDIT", "99", null)),
            posting(leg("DEBIT", "100", account), leg("DEBIT", "1", other), leg("CREDIT", "101", null)),
            posting(leg("DEBIT", "100", account, "EUR"), leg("CREDIT", "100", null, "EUR")),
            mapOf("transactionId" to tx.toString()),
        ).forEach { p -> assertThatThrownBy { parse(p) }.isInstanceOf(IllegalArgumentException::class.java) }
    }

    @Test
    fun `keys are escaped like values, so a crafted key cannot collide with another posting`() {
        val legs = listOf(leg("DEBIT", "100", account), leg("CREDIT", "100", null))
        // Unescaped, the crafted single key renders exactly like the two honest keys x and y.
        val honest = parse(
            mapOf(
                "idempotencyKey" to tx.toString(),
                "transactionId" to tx.toString(),
                "lines" to legs,
                "x" to "1",
                "y" to "2",
            ),
        )
        val crafted = parse(
            mapOf(
                "idempotencyKey" to tx.toString(),
                "transactionId" to tx.toString(),
                "lines" to legs,
                "x\":\"1\",\"y" to "2",
            ),
        )
        assertThat(crafted.sha256).isNotEqualTo(honest.sha256)
    }

    @Test
    fun `a different credited account changes the digest`() {
        val a = parse(posting(leg("DEBIT", "100", account), leg("CREDIT", "100", UUID.randomUUID())))
        val b = parse(posting(leg("DEBIT", "100", account), leg("CREDIT", "100", UUID.randomUUID())))
        assertThat(a.sha256).isNotEqualTo(b.sha256)
    }
}
