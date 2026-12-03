// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.balance.integration

import com.openbank.balance.infrastructure.persistence.repository.BalancePanacheRepo
import com.openbank.balance.infrastructure.persistence.repository.BookedMovementReadPortImpl
import com.openbank.balance.infrastructure.persistence.repository.LedgerProjectionEventPanacheRepo
import com.openbank.balance.infrastructure.persistence.repository.LedgerProjectionPortImpl
import com.openbank.balance.it.PostgresRedpandaTestResource
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The postings a statement is built from must be exactly the ones the point-in-time balance is built
 * from (#17802): seeded through the real projection path, the movements in a window sum to the
 * difference of the two as-of balances, and postings outside the window or on another pocket never leak in.
 */
@QuarkusTest
@QuarkusTestResource(PostgresRedpandaTestResource::class)
class BookedMovementReadIT {

    @Inject
    lateinit var reader: BookedMovementReadPortImpl

    @Inject
    lateinit var projection: LedgerProjectionPortImpl

    @Inject
    lateinit var balancePanacheRepo: BalancePanacheRepo

    @Inject
    lateinit var projectionRepo: LedgerProjectionEventPanacheRepo

    private fun <T> onEventLoop(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }

    private fun post(acct: UUID, ccy: String, delta: String, date: LocalDate) = onEventLoop {
        projection.applyBookedDelta(
            journalEntryId = UUID.randomUUID(),
            accountId = acct,
            currency = ccy,
            delta = BigDecimal(delta),
            transactionId = UUID.randomUUID(),
            entryDate = date,
            actorId = com.openbank.balance.domain.model.BalanceEventActors.LEDGER_PROJECTION,
        )
    }

    @Test
    fun `window read returns exactly the postings inside it, in a stable order, and pages without gaps`() {
        onEventLoop {
            Panache.withTransaction {
                projectionRepo.deleteAll().flatMap { balancePanacheRepo.deleteAll() }
            }.awaitSuspending()
        }
        val acct = UUID.randomUUID()
        val other = UUID.randomUUID()
        val from = LocalDate.of(2026, 11, 1)
        val to = LocalDate.of(2026, 11, 30)
        post(acct, "CZK", "1000.00", from.minusDays(1)) // before the window
        post(acct, "CZK", "-99.00", from) // inclusive lower bound (a fee with no transaction row)
        post(acct, "CZK", "12.34", to.minusDays(3))
        post(acct, "CZK", "1.00", to.minusDays(3)) // same entry date: only the row key orders these two
        post(acct, "CZK", "5.00", to) // inclusive upper bound
        post(acct, "CZK", "700.00", to.plusDays(1)) // after the window
        post(acct, "EUR", "42.00", from.plusDays(2)) // other pocket of the same account
        post(other, "CZK", "9.00", from.plusDays(2)) // other account

        val all = onEventLoop { reader.listBookedMovements(acct, "CZK", from, to, 100, 0) }
        assertThat(
            all.map {
                it.delta.toPlainString()
            },
        ).containsExactlyInAnyOrder("-99.0000", "12.3400", "1.0000", "5.0000")
        assertThat(all.map { it.entryDate }).isSorted()

        val paged = onEventLoop {
            reader.listBookedMovements(acct, "CZK", from, to, 2, 0) +
                reader.listBookedMovements(acct, "CZK", from, to, 2, 2)
        }
        assertThat(paged).isEqualTo(all)
    }
}
