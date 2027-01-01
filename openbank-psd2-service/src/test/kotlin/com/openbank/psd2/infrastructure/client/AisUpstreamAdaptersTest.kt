// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.clients.account.AccountLookup
import com.openbank.clients.account.model.AccountBalanceResponse
import com.openbank.clients.account.model.AccountResponse
import com.openbank.clients.account.model.AccountStanding
import com.openbank.clients.transaction.model.TransactionResponse
import com.openbank.clients.transaction.model.TransactionSearchResult
import com.openbank.psd2.application.port.out.TransactionWindow
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.domain.model.BookingStatus
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** Provider bodies are written as JSON, as they arrive, so the generated binding is part of the test. */
class AisUpstreamAdaptersTest {

    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule())
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    private val accountGateway = mockk<AccountServiceGateway>()
    private val transactionGateway = mockk<TransactionServiceGateway>()
    private val accounts = RestAccountServiceClient(accountGateway)
    private val history = RestTransactionHistoryClient(transactionGateway)
    private val window = TransactionWindow(null, null, BookingStatus.BOTH, limit = 10)

    @Test
    fun `an account is open unless closed or never activated, and pays only when active`(): Unit = runBlocking {
        val open = mapOf(
            "ACTIVE" to true,
            "DORMANT" to true,
            "FROZEN" to true,
            "CLOSED" to false,
            "PENDING_ACTIVATION" to false,
        )
        open.forEach { (status, expected) ->
            coEvery { accountGateway.byId(ACCOUNT) } returns AccountLookup.Found(account(status))
            val linked = checkNotNull(accounts.findById(ACCOUNT))
            assertThat(linked.open).describedAs(status).isEqualTo(expected)
            assertThat(linked.debitable).describedAs(status).isEqualTo(if (status == "ACTIVE") null else false)
            assertThat(linked.iban).isEqualTo("CZ6508000000192000145399")
            assertThat(linked.partyId).isEqualTo("$OTHER")
        }
    }

    @Test
    fun `an active account pays only as its standing says, and an unknown standing is no answer`(): Unit = runBlocking {
        val standings = mapOf(
            """{"mayDebit":true,"mayCredit":true}""" to true,
            """{"mayDebit":false,"mayCredit":true,"restrictionReason":"ACCOUNT_RESTRICTED"}""" to false,
            """{"mayDebit":false,"mayCredit":false,"restrictionReason":"ACCOUNT_RESTRICTION_UNKNOWN"}""" to null,
        )
        standings.forEach { (standing, expected) ->
            val active = account("ACTIVE").copy(standing = mapper.readValue(standing, AccountStanding::class.java))
            coEvery { accountGateway.byId(ACCOUNT) } returns AccountLookup.Found(active)
            val linked = checkNotNull(accounts.findById(ACCOUNT))
            assertThat(linked.debitable).describedAs(standing).isEqualTo(expected)
            assertThat(linked.open).describedAs("still readable").isTrue()
        }
    }

    @Test
    fun `no such account is null, an unreadable or unanswered one is an outage`() {
        coEvery { accountGateway.byIban("X") } returns AccountLookup.NotFound
        assertThat(runBlocking { accounts.findByIban("X") }).isNull()

        coEvery { accountGateway.byIban("X") } returns AccountLookup.Found(mapper.readValue("""{"id":"$ACCOUNT"}"""))
        assertThatThrownBy { runBlocking { accounts.findByIban("X") } }
            .isInstanceOf(UpstreamUnavailableException::class.java)

        coEvery { accountGateway.byIban("X") } throws IllegalStateException("timeout")
        assertThatThrownBy { runBlocking { accounts.findByIban("X") } }
            .isInstanceOf(UpstreamUnavailableException::class.java)
    }

    @Test
    fun `a cancelled request stays cancelled`() {
        coEvery { accountGateway.byIban("X") } throws CancellationException("client gone")

        assertThatThrownBy { runBlocking { accounts.findByIban("X") } }
            .isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `booked and available amounts keep their own Berlin type`(): Unit = runBlocking {
        coEvery { accountGateway.balance(ACCOUNT) } returns mapper.readValue<AccountBalanceResponse>(
            """{"accountId":"$ACCOUNT","currentBalance":100.50,"availableBalance":80.25,"currencyCode":"CZK"}""",
        )

        val balances = accounts.getBalances(ACCOUNT)

        assertThat(balances.map { Triple(it.balanceType, it.balanceAmount.currency, it.balanceAmount.amount) })
            .containsExactly(
                Triple("interimBooked", "CZK", BigDecimal("100.50")),
                Triple("interimAvailable", "CZK", BigDecimal("80.25")),
            )
    }

    @Test
    fun `a balance without an amount is an outage, never a zero`() {
        coEvery { accountGateway.balance(ACCOUNT) } returns
            mapper.readValue<AccountBalanceResponse>("""{"accountId":"$ACCOUNT","currencyCode":"CZK"}""")

        assertThatThrownBy { runBlocking { accounts.getBalances(ACCOUNT) } }
            .isInstanceOf(UpstreamUnavailableException::class.java)
    }

    @Test
    fun `debits are negative, credits positive, and status decides booked or pending`(): Unit = runBlocking {
        given(
            row("COMPLETED", source = ACCOUNT, target = OTHER),
            row("REVERSED", source = OTHER, target = ACCOUNT),
            row("PENDING", source = ACCOUNT, target = OTHER),
            row("PROCESSING", source = ACCOUNT, target = OTHER),
            row("FAILED", source = ACCOUNT, target = OTHER),
        )

        val entries = history.getTransactions(ACCOUNT, window).transactions

        assertThat(entries.map { it.bookingStatus to it.transactionAmount.amount }).containsExactly(
            "BOOKED" to BigDecimal("-10.00"),
            "BOOKED" to BigDecimal("10.00"),
            "PENDING" to BigDecimal("-10.00"),
            "PENDING" to BigDecimal("-10.00"),
        )
        // Nothing may look booked before it is.
        assertThat(entries.map { it.bookingDate != null }).containsExactly(true, true, false, false)
    }

    @Test
    fun `the requested booking status is honoured and does not end the list early`(): Unit = runBlocking {
        given(
            row("PENDING", source = ACCOUNT, target = OTHER),
            row("COMPLETED", source = ACCOUNT, target = OTHER),
        )

        val slice = history.getTransactions(ACCOUNT, window.copy(bookingStatus = BookingStatus.BOOKED, limit = 2))

        assertThat(slice.transactions.map { it.bookingStatus }).containsExactly("BOOKED")
        assertThat(slice.hasMore).isTrue()
        assertThat(history.getTransactions(ACCOUNT, window).hasMore).isFalse()
    }

    @Test
    fun `a continuation leaves out what arrived after the list was opened`(): Unit = runBlocking {
        given(
            row("COMPLETED", source = ACCOUNT, target = OTHER, initiatedAt = "2026-01-16T09:00:00Z"),
            row("COMPLETED", source = ACCOUNT, target = OTHER, initiatedAt = "2026-01-14T09:00:00Z"),
        )
        val mark = Instant.parse("2026-01-15T09:00:00Z")

        val slice = history.getTransactions(ACCOUNT, window.copy(limit = 2, notAfter = mark))

        assertThat(slice.transactions).hasSize(1)
        assertThat(slice.hasMore).isTrue()
        assertThat(slice.oldest).isEqualTo(Instant.parse("2026-01-14T09:00:00Z"))
    }

    @Test
    fun `an exchange inside the account gives one entry per leg`(): Unit = runBlocking {
        given(
            """{"id":"$OTHER","status":"COMPLETED","sourceAccountId":"$ACCOUNT","targetAccountId":"$ACCOUNT",
                "amount":25.00,"currencyCode":"CZK","exchangeLegs":[
                 {"currencyCode":"CZK","amount":25.00,"direction":"DBIT"},
                 {"currencyCode":"EUR","amount":1.00,"direction":"CRDT"}]}""",
        )

        val amounts = history.getTransactions(ACCOUNT, window).transactions.map { it.transactionAmount }

        assertThat(amounts.map { it.currency to it.amount })
            .containsExactly("CZK" to BigDecimal("-25.00"), "EUR" to BigDecimal("1.00"))
    }

    @Test
    fun `a row that is not this account's, or has an unknown status, is an outage and not a guess`() {
        listOf(
            row("COMPLETED", source = OTHER, target = OTHER),
            row("SOMETHING_NEW", source = ACCOUNT, target = OTHER),
        ).forEach { row ->
            given(row)
            assertThatThrownBy { runBlocking { history.getTransactions(ACCOUNT, window) } }
                .isInstanceOf(UpstreamUnavailableException::class.java)
        }
        coEvery { transactionGateway.search(any(), any()) } returns mapper.readValue<TransactionSearchResult>("{}")
        assertThatThrownBy { runBlocking { history.getTransactions(ACCOUNT, window) } }
            .isInstanceOf(UpstreamUnavailableException::class.java)
    }

    private fun given(vararg rows: String) {
        coEvery { transactionGateway.search(ACCOUNT, any()) } returns
            TransactionSearchResult(data = rows.map { mapper.readValue<TransactionResponse>(it) })
    }

    private fun row(status: String, source: UUID, target: UUID, initiatedAt: String = "2026-01-15T09:00:00Z") =
        """{"id":"${UUID.randomUUID()}","status":"$status","sourceAccountId":"$source","targetAccountId":"$target",
            "amount":10.00,"currencyCode":"CZK","bookingDate":"2026-01-15",
            "initiatedAt":"$initiatedAt"}"""

    private fun account(status: String): AccountResponse = mapper.readValue(
        """{"id":"$ACCOUNT","accountNumber":"CZ6508000000192000145399","partyId":"$OTHER",
            "currencyCode":"CZK","accountType":"CURRENT","status":"$status"}""",
    )

    private companion object {
        val ACCOUNT: UUID = UUID.fromString("33333333-3333-4333-8333-333333333333")
        val OTHER: UUID = UUID.fromString("44444444-4444-4444-8444-444444444444")
    }
}
