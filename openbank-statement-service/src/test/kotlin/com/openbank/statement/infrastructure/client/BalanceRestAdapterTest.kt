// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.infrastructure.client

import com.openbank.statement.domain.reconcile.ReconciliationPolicy
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.helpers.test.UniAssertSubscriber
import jakarta.ws.rs.WebApplicationException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * A never-posted pocket has no balance-service row, so `pocketBalance` answers 404 (#17802). That
 * must read as a zero booked balance, and only 404 - every other failure stays a failure, and a zero
 * anchor must still refuse a window whose entries do not net to zero.
 */
class BalanceRestAdapterTest {

    private val accountId: UUID = UUID.randomUUID()
    private val asOf: LocalDate = LocalDate.parse("2026-11-30")

    private class FailingClient(private val status: Int) : BalanceRestClient {
        override fun pocketBalance(accountId: UUID, currency: String, asOf: String): Uni<BalanceDto> =
            Uni.createFrom().failure(WebApplicationException(status))
    }

    @Test
    fun `404 for a never-posted pocket is a zero booked balance in the pocket currency`() {
        val anchor = BalanceRestAdapter(FailingClient(404)).closingBalance(accountId, "EUR", asOf)
            .subscribe().withSubscriber(UniAssertSubscriber.create()).awaitItem().item

        assertThat(anchor.amount).isEqualByComparingTo("0")
        assertThat(anchor.currency).isEqualTo("EUR")
        assertThat(anchor.date).isEqualTo(asOf)
    }

    @Test
    fun `any other upstream status still fails the read`() {
        listOf(401, 403, 500, 503).forEach { status ->
            BalanceRestAdapter(FailingClient(status)).closingBalance(accountId, "EUR", asOf)
                .subscribe().withSubscriber(UniAssertSubscriber.create())
                .awaitFailure()
                .assertFailedWith(WebApplicationException::class.java)
        }
    }

    @Test
    fun `a zero anchor still refuses a window whose entries do not net to zero`() {
        val r = ReconciliationPolicy.reconcile(BigDecimal.ZERO, BigDecimal("10.00"), BigDecimal.ZERO)
        assertThat(r).isInstanceOf(ReconciliationPolicy.Result.Mismatch::class.java)
    }
}
