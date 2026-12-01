// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.infrastructure.client

import com.openbank.statement.domain.model.CreditDebit
import com.openbank.statement.domain.model.StatementEntry
import com.openbank.statement.domain.reconcile.ReconciliationPolicy
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.helpers.test.UniAssertSubscriber
import jakarta.ws.rs.NotFoundException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * [BookedEntryRestAdapter] builds a statement's entries from the ledger postings behind the booked
 * balance and describes them from transaction-service (#17802). These tests pin the property the
 * statement depends on - the entries net to the balance movement - against the exact shape that broke
 * 10 pockets on the 2026-12-01 close: postings (a billing fee, interest capitalization) that have no
 * COMPLETED transaction row at all.
 */
class BookedEntryRestAdapterTest {

    private val accountId: UUID = UUID.randomUUID()
    private val from: LocalDate = LocalDate.parse("2026-09-01")
    private val to: LocalDate = LocalDate.parse("2026-09-30")

    private class FakeTransactions(private val dataset: List<TransactionDto>) : TransactionRestClient {
        val calls = mutableListOf<Pair<Int, Int>>() // (limit, offset)
        override fun searchByAccount(
            accountId: UUID,
            dateFrom: String,
            dateTo: String,
            status: String,
            limit: Int,
            offset: Int,
        ): Uni<TransactionSearchResponse> {
            calls += limit to offset
            return Uni.createFrom().item(TransactionSearchResponse(dataset.drop(offset).take(limit)))
        }
    }

    private class FakeBalances(
        private val postings: List<BalanceMovementDto> = emptyList(),
        private val onPocketBalance: () -> Uni<BalanceDto> = { Uni.createFrom().item(BalanceDto()) },
    ) : BalanceRestClient {
        val calls = mutableListOf<Pair<Int, Int>>()
        override fun pocketBalance(accountId: UUID, currency: String, asOf: String): Uni<BalanceDto> = onPocketBalance()
        override fun movements(
            accountId: UUID,
            currency: String,
            from: String,
            to: String,
            limit: Int,
            offset: Int,
        ): Uni<BalanceMovementsResponse> {
            calls += limit to offset
            return Uni.createFrom().item(BalanceMovementsResponse(postings.drop(offset).take(limit)))
        }
    }

    private fun posting(delta: String, date: String = "2026-09-29", tx: UUID = UUID.randomUUID()) =
        BalanceMovementDto(UUID.randomUUID().toString(), tx.toString(), date, BigDecimal(delta))

    private fun entries(txs: List<TransactionDto>, balances: FakeBalances): List<StatementEntry> =
        BookedEntryRestAdapter(FakeTransactions(txs), balances).bookedEntries(accountId, "CZK", from, to)
            .subscribe().withSubscriber(UniAssertSubscriber.create()).awaitItem().item

    @Test
    fun `postings with no transaction row still make the statement reconcile`() {
        // The measured shape of account 032c1003 (#17802): +100000 deposit, then a 99.00 monthly fee and
        // a 1.50 exchange fee that billing posted straight to the ledger - no transaction rows.
        val deposit = UUID.randomUUID()
        val deposited = TransactionDto(
            id = deposit.toString(),
            referenceNumber = "TX-DEP",
            amount = BigDecimal("100000"),
            currencyCode = "CZK",
            type = "CREDIT",
            targetAccountId = accountId.toString(),
            bookingDate = "2026-09-02",
            description = "Deposit",
            status = "COMPLETED",
        )
        val postings = listOf(
            posting("100000.0000", "2026-09-02", deposit),
            posting("-99.0000"),
            posting("-1.5000"),
        )

        val result = entries(listOf(deposited), FakeBalances(postings))

        assertThat(result).hasSize(3)
        // The transaction-only source - the old behaviour - is exactly what failed to reconcile.
        val txOnlyNet = BigDecimal("100000")
        val bookedNet = result.fold(BigDecimal.ZERO) { acc, e ->
            if (e.creditDebit == CreditDebit.CRDT) acc + e.amount else acc - e.amount
        }
        assertThat(ReconciliationPolicy.reconcile(BigDecimal.ZERO, txOnlyNet, BigDecimal("99899.5")))
            .isInstanceOf(ReconciliationPolicy.Result.Mismatch::class.java)
        assertThat(ReconciliationPolicy.reconcile(BigDecimal.ZERO, bookedNet, BigDecimal("99899.5")))
            .isInstanceOf(ReconciliationPolicy.Result.Reconciled::class.java)
        // Described from the transaction where there is one, generically where there is not.
        assertThat(result[0].entryRef).isEqualTo("TX-DEP")
        assertThat(result[0].description).isEqualTo("Deposit")
        assertThat(result[1].creditDebit).isEqualTo(CreditDebit.DBIT)
        assertThat(result[1].amount).isEqualByComparingTo("99")
        assertThat(result[1].description).isEqualTo("Ledger posting")
    }

    @Test
    fun `a completed transaction without a ledger posting is not an entry`() {
        // The posting is the authority on amount and window: a transaction the ledger never booked
        // must not move the statement away from the balance it has to match.
        val ghost = TransactionDto(
            id = UUID.randomUUID().toString(),
            referenceNumber = "TX-GHOST",
            amount = BigDecimal("500"),
            currencyCode = "CZK",
            targetAccountId = accountId.toString(),
            bookingDate = "2026-09-10",
            status = "COMPLETED",
        )
        assertThat(entries(listOf(ghost), FakeBalances(listOf(posting("-1.50"))))).hasSize(1)
    }

    @Test
    fun `pages through the whole window of postings`() {
        val postings = (0 until 2437).map { posting("1.00") }
        val balances = FakeBalances(postings)

        val result = entries(emptyList(), balances)

        assertThat(result).hasSize(2437)
        assertThat(balances.calls).containsExactly(1000 to 0, 1000 to 1000, 1000 to 2000)
    }

    @Test
    fun `a non-terminating upstream fails loudly instead of minting a truncated statement`() {
        val full = (0 until 1000).map { posting("1.00") }
        val balances = object : BalanceRestClient {
            override fun pocketBalance(accountId: UUID, currency: String, asOf: String) =
                Uni.createFrom().item(BalanceDto())
            override fun movements(
                accountId: UUID,
                currency: String,
                from: String,
                to: String,
                limit: Int,
                offset: Int,
            ) = Uni.createFrom().item(BalanceMovementsResponse(full))
        }

        val failure = BookedEntryRestAdapter(FakeTransactions(emptyList()), balances)
            .bookedEntries(accountId, "CZK", from, to)
            .subscribe().withSubscriber(UniAssertSubscriber.create()).awaitFailure().failure

        assertThat(failure).isInstanceOf(IllegalStateException::class.java)
        assertThat(failure).hasMessageContaining("truncated")
    }

    @Test
    fun `a pocket with no balance row closes at zero instead of failing UPSTREAM`() {
        val missing = FakeBalances(onPocketBalance = { Uni.createFrom().failure(NotFoundException()) })

        val anchor = BalanceRestAdapter(missing).closingBalance(accountId, "EUR", to)
            .subscribe().withSubscriber(UniAssertSubscriber.create()).awaitItem().item

        assertThat(anchor.amount).isEqualByComparingTo("0")
        assertThat(anchor.currency).isEqualTo("EUR")
    }

    @Test
    fun `any other balance failure is still an upstream failure`() {
        val broken = FakeBalances(onPocketBalance = { Uni.createFrom().failure(IllegalStateException("boom")) })

        val failure = BalanceRestAdapter(broken).closingBalance(accountId, "EUR", to)
            .subscribe().withSubscriber(UniAssertSubscriber.create()).awaitFailure().failure

        assertThat(failure).hasMessage("boom")
    }
}
