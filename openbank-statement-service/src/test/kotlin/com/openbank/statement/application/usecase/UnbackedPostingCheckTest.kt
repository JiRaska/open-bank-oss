// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.application.usecase

import com.openbank.statement.application.port.out.AccountInfoPort
import com.openbank.statement.application.port.out.AccountRegistry
import com.openbank.statement.application.port.out.BackingTransactionPort
import com.openbank.statement.application.port.out.PocketAccountInfo
import com.openbank.statement.application.port.out.PocketPosting
import com.openbank.statement.application.port.out.PostingReadPort
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.helpers.test.UniAssertSubscriber
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The #17802 shapes, one pocket each: a billing fee and an interest capitalization posted with no
 * transaction row, and the CZK leg of an exchange whose transaction exists only in EUR. Plus the two
 * outcomes that must never read as "clean": an unreadable pocket, and a backed posting next to them.
 */
class UnbackedPostingCheckTest {

    private val from = LocalDate.parse("2026-11-01")
    private val to = LocalDate.parse("2026-11-30")
    private val acct = UUID.randomUUID()
    private val broken = UUID.randomUUID()
    private val debris = UUID.randomUUID()

    private fun posting(tx: String, delta: String) =
        PocketPosting(UUID.randomUUID().toString(), tx, LocalDate.parse("2026-11-15"), BigDecimal(delta))

    private val backingWindowEnds = mutableListOf<LocalDate>()
    private val paid = UUID.randomUUID().toString()
    private val fx = UUID.randomUUID().toString()
    private val postingsByPocket = mapOf(
        "CZK" to listOf(
            posting(paid, "100000.00"),
            posting(UUID.randomUUID().toString(), "-99.00"), // fee, no transaction row
            posting(UUID.randomUUID().toString(), "12.34"), // interest, no transaction row
            posting(fx, "-2500.00"), // exchange CZK leg; transaction exists in EUR only
        ),
        "EUR" to listOf(posting(fx, "100.00")),
    )

    private val sut = UnbackedPostingCheck(
        registry = object : AccountRegistry {
            override fun upsertOpen(accountId: UUID, partyId: UUID, currency: String): Uni<Void> =
                Uni.createFrom().voidItem()
            override fun allAccountIds(): Uni<List<UUID>> = Uni.createFrom().item(listOf(acct, broken, debris))
        },
        accounts = object : AccountInfoPort {
            override fun pocketAccount(accountId: UUID): Uni<PocketAccountInfo> = when (accountId) {
                debris -> Uni.createFrom().failure(NotViableAccountException(accountId, "debris"))
                else -> Uni.createFrom().item(PocketAccountInfo(accountId, "CZ00", "", listOf("CZK", "EUR")))
            }
        },
        postings = object : PostingReadPort {
            override fun postings(accountId: UUID, currency: String, from: LocalDate, to: LocalDate) =
                if (accountId == broken && currency == "EUR") {
                    Uni.createFrom().failure<List<PocketPosting>>(IllegalStateException("posting has no entryDate"))
                } else if (accountId == broken) {
                    Uni.createFrom().item(emptyList())
                } else {
                    Uni.createFrom().item(postingsByPocket.getValue(currency))
                }
        },
        backing = object : BackingTransactionPort {
            override fun completedTransactionIds(accountId: UUID, currency: String, from: LocalDate, to: LocalDate) =
                Uni.createFrom().item(if (currency == "CZK") setOf(paid.uppercase()) else setOf(fx))
                    .also { backingWindowEnds += to }
        },
    )

    private fun result() = sut.run(from, to).subscribe().withSubscriber(UniAssertSubscriber.create()).awaitItem().item

    @Test
    fun `fee, interest and the other-currency exchange leg are unbacked but the paid credit is not`() {
        val r = result()
        assertThat(r.unbacked.map { it.posting.delta.toPlainString() })
            .containsExactlyInAnyOrder("-99.00", "12.34", "-2500.00")
        assertThat(r.unbacked).allMatch { it.accountId == acct && it.currency == "CZK" }
    }

    @Test
    fun `an unreadable pocket is an error and never a clean pocket, and a debris account is neither`() {
        val r = result()
        assertThat(r.pocketErrors).isEqualTo(1)
        assertThat(r.pocketsChecked).isEqualTo(3) // acct CZK + EUR, broken CZK
        assertThat(r.currencies).containsExactlyInAnyOrder("CZK", "EUR")
    }

    @Test
    fun `the transaction window never ends before the posting window plus its grace`() {
        sut.run(from, to).subscribe().withSubscriber(UniAssertSubscriber.create()).awaitItem()
        assertThat(backingWindowEnds).isNotEmpty.allMatch { !it.isBefore(to.plusDays(3)) }

        backingWindowEnds.clear()
        sut.run(from, to, transactionsTo = to.plusDays(10))
            .subscribe().withSubscriber(UniAssertSubscriber.create()).awaitItem()
        assertThat(backingWindowEnds).isNotEmpty.allMatch { it == to.plusDays(10) }
    }
}
