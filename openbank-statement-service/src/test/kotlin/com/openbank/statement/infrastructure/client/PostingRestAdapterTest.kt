// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.infrastructure.client

import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.helpers.test.UniAssertSubscriber
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The diagnostic posting read fails closed: no defaulted field, no truncated window. */
class PostingRestAdapterTest {

    private val acct = UUID.randomUUID()
    private val from = LocalDate.parse("2026-11-01")
    private val to = LocalDate.parse("2026-11-30")

    private class Fake(private val rows: List<BalanceMovementDto>) : BalanceMovementRestClient {
        val offsets = mutableListOf<Int>()
        override fun movements(accountId: UUID, currency: String, from: String, to: String, limit: Int, offset: Int) =
            Uni.createFrom().item(BalanceMovementsResponse(rows.drop(offset).take(limit))).also { offsets += offset }
    }

    private fun row(i: Int, date: String? = "2026-11-15") =
        BalanceMovementDto("j-$i", "t-$i", date, BigDecimal("-1.00"))

    @Test
    fun `pages through the whole window in upstream order`() {
        val fake = Fake((0 until 2500).map { row(it) })
        val got = PostingRestAdapter(fake).postings(acct, "CZK", from, to)
            .subscribe().withSubscriber(UniAssertSubscriber.create()).awaitItem().item
        assertThat(got).hasSize(2500)
        assertThat(got.map { it.journalEntryId }).containsExactlyElementsOf((0 until 2500).map { "j-$it" })
        assertThat(fake.offsets).containsExactly(0, 1000, 2000)
    }

    @Test
    fun `a posting with no entry date fails the read instead of moving to 1970`() {
        PostingRestAdapter(Fake(listOf(row(1), row(2, date = null)))).postings(acct, "CZK", from, to)
            .subscribe().withSubscriber(UniAssertSubscriber.create())
            .awaitFailure()
            .assertFailedWith(IllegalStateException::class.java, "no entryDate")
    }

    @Test
    fun `a posting with no transaction id fails the read`() {
        PostingRestAdapter(Fake(listOf(BalanceMovementDto("j", null, "2026-11-15", BigDecimal.ONE))))
            .postings(acct, "CZK", from, to)
            .subscribe().withSubscriber(UniAssertSubscriber.create())
            .awaitFailure()
            .assertFailedWith(IllegalStateException::class.java, "no transactionId")
    }
}
