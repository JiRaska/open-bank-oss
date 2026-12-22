// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.rest

import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.ForbiddenException
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.util.Optional
import java.util.UUID

class SyntheticTransferJournalScopeTest {
    private val source = UUID.randomUUID()
    private val target = UUID.randomUUID()
    private val transaction = workload("openbank-transaction")
    private val scope = SyntheticTransferJournalScope(true, Optional.of(source), Optional.of(target))

    @Test
    fun `both directions accept only the fixture pair and the exact native and base amount`() {
        scope.requireRelayedJournal(transaction, request(source, target))
        scope.requireRelayedJournal(transaction, request(target, source))
        val sameNumericValue = SyntheticTransferJournalScope.isFixtureAmount(
            BigDecimal("0.010"),
            "CZK",
            BigDecimal("0.01"),
            "CZK",
        )
        assertThat(sameNumericValue).isTrue()
    }

    @Test
    fun `the transaction relay rejects an unconfigured pair and wrong native or base values`() {
        val valid = request(source, target)
        val debit = requireNotNull(valid.lines[0])
        val credit = requireNotNull(valid.lines[1])
        val outsidePair = valid.copy(lines = listOf(debit.copy(subAccountId = UUID.randomUUID()), credit))
        val wrongNative = valid.copy(lines = listOf(debit.copy(amount = BigDecimal("0.02")), credit))
        val wrongBase = valid.copy(lines = listOf(debit, credit.copy(baseAmount = BigDecimal("0.02"))))
        val wrongCurrency = valid.copy(lines = listOf(debit.copy(currencyCode = "EUR"), credit))
        val extraLine = valid.copy(lines = listOf(debit, credit, credit))
        listOf(outsidePair, wrongNative, wrongBase, wrongCurrency, extraLine).forEach { invalid ->
            assertThrows<ForbiddenException> { scope.requireRelayedJournal(transaction, invalid) }
        }
    }

    @Test
    fun `the opt-in fence is default off and does not change other callers`() {
        val unbound = SyntheticTransferJournalScope(false, Optional.of(source), Optional.of(target))
        assertThrows<ForbiddenException> { unbound.requireRelayedJournal(transaction, request(source, target)) }
        scope.requireRelayedJournal(workload("openbank-synthetic-ledger-seed"), request(source, UUID.randomUUID()))
    }

    private fun workload(clientId: String): SecurityIdentity = mockk {
        every { principal } returns mockk<JsonWebToken> {
            every { getName() } returns "service-account-$clientId"
            every { subject } returns "fixture-subject"
            every { getClaim<String>("azp") } returns clientId
            every { getClaim<String>("preferred_username") } returns "service-account-$clientId"
        }
    }

    private fun request(debit: UUID, credit: UUID): PostJournalRequest {
        val amount = BigDecimal("0.01")
        val lines = listOf(debit, credit).mapIndexed { index, account ->
            PostJournalLineRequest(
                glAccountId = UUID.randomUUID(),
                side = if (index == 0) "DEBIT" else "CREDIT",
                amount = amount,
                currencyCode = "CZK",
                baseAmount = amount,
                baseCurrencyCode = "CZK",
                subAccountId = account,
            )
        }
        return PostJournalRequest(
            idempotencyKey = "fixture",
            transactionId = UUID.randomUUID(),
            entryDate = "2026-01-01",
            valueDate = "2026-01-01",
            createdBy = debit,
            lines = lines,
        )
    }
}
