// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.client

import com.openbank.lending.application.port.out.BorrowerDebitOutcome
import com.openbank.libs.domain.money.Money
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.WebApplicationException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.ConnectException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class BorrowerCreditClientTest {

    @Test
    fun `same key succeeds once the existing credit is completed`() {
        val transactionId = UUID.randomUUID()
        val requests = mutableListOf<InitiateTransactionBody>()
        val statuses = ArrayDeque(listOf("PENDING", "COMPLETED"))
        val client = object : TransactionServiceRestClient {
            override fun initiate(request: InitiateTransactionBody): Uni<TransactionAck> {
                requests += request
                return Uni.createFrom().item(request.ack(statuses.removeFirst(), transactionId))
            }
        }
        val adapter = BorrowerCreditClient(client, Clock.fixed(Instant.parse("2026-10-01T00:00:00Z"), ZoneOffset.UTC))
        val reference = "loan:synthetic-fixture:disbursement-credit"
        val accountId = UUID.randomUUID()
        val amount = Money.of(BigDecimal("12000.00"), "EUR")

        assertThatThrownBy { adapter.credit(reference, accountId, amount).await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("Borrower credit is not confirmed")
        assertThat(adapter.credit(reference, accountId, amount).await().indefinitely()).isEqualTo(Unit)

        val originalRequest = requests.first()
        assertThat(originalRequest.idempotencyKey).isEqualTo(reference)
        assertThat(originalRequest.targetAccountId).isEqualTo(accountId)
        assertThat(requests).containsExactly(originalRequest, originalRequest)
    }

    @Test
    fun `a debit is judged by the transaction's status and carries the caller's date`() {
        val requests = mutableListOf<InitiateTransactionBody>()
        var status = "COMPLETED"
        val client = object : TransactionServiceRestClient {
            override fun initiate(request: InitiateTransactionBody): Uni<TransactionAck> {
                requests += request
                return Uni.createFrom().item(request.ack(status))
            }
        }
        val adapter = BorrowerCreditClient(client, Clock.fixed(Instant.parse("2026-10-05T00:00:00Z"), ZoneOffset.UTC))
        val day = LocalDate.parse("2026-10-01")
        val account = UUID.randomUUID()
        fun debit() = adapter.debitOn("ref", account, Money.of(BigDecimal("5.00"), "EUR"), "Loan repayment", day)
            .await().indefinitely()

        assertThat(debit()).isEqualTo(BorrowerDebitOutcome.CONFIRMED)
        // transaction-service answers 201 for this one too: only the status says no money moved.
        status = "FAILED"
        assertThat(debit()).isEqualTo(BorrowerDebitOutcome.REFUSED)
        listOf("PENDING", "PROCESSING", "REVERSED").forEach {
            status = it
            assertThatThrownBy { debit() }.isInstanceOf(IllegalStateException::class.java)
        }
        assertThat(requests.map { it.valueDate }.toSet()).containsExactly(day.toString())
        assertThat(requests.map { it.sourceAccountId }.toSet()).containsExactly(account)
    }

    @Test
    fun `a completed transaction that is not this request confirms nothing`() {
        var answer: (InitiateTransactionBody) -> TransactionAck = { it.ack("COMPLETED") }
        val client = object : TransactionServiceRestClient {
            override fun initiate(request: InitiateTransactionBody): Uni<TransactionAck> =
                Uni.createFrom().item(answer(request))
        }
        val adapter = BorrowerCreditClient(client, Clock.systemUTC())
        val account = UUID.randomUUID()
        val amount = Money.of(BigDecimal("5.00"), "EUR")
        fun debit() = adapter.debitOn("ref", account, amount, "Loan repayment", LocalDate.parse("2026-10-01"))
            .await().indefinitely()

        listOf<(TransactionAck) -> TransactionAck>(
            { it.copy(type = "TRANSFER") },
            { it.copy(sourceAccountId = UUID.randomUUID()) },
            { it.copy(targetAccountId = UUID.randomUUID()) },
            { it.copy(amount = BigDecimal("0.01")) },
            { it.copy(currencyCode = "CZK") },
            { TransactionAck(it.id, it.status) },
        ).forEach { other ->
            answer = { other(it.ack("COMPLETED")) }
            assertThatThrownBy { debit() }.isInstanceOf(IllegalStateException::class.java)
            assertThatThrownBy { adapter.credit("ref", account, amount).await().indefinitely() }
                .isInstanceOf(IllegalStateException::class.java)
        }
        answer = { it.ack("COMPLETED").copy(amount = BigDecimal("5.000000")) }
        assertThat(debit()).isEqualTo(BorrowerDebitOutcome.CONFIRMED)
    }

    private fun InitiateTransactionBody.ack(status: String, id: UUID = UUID.randomUUID()) =
        TransactionAck(id, status, type, sourceAccountId, targetAccountId, amount, currencyCode)

    @Test
    fun `only an answer that means nothing was stored is a rejection`() {
        var calls = 0
        var failure: Throwable = WebApplicationException(400)
        val client = object : TransactionServiceRestClient {
            override fun initiate(request: InitiateTransactionBody): Uni<TransactionAck> {
                calls++
                return Uni.createFrom().failure(failure)
            }
        }
        val adapter = BorrowerCreditClient(client, Clock.systemUTC())
        fun debit() = adapter.debitOn(
            "ref",
            UUID.randomUUID(),
            Money.of(BigDecimal("5.00"), "EUR"),
            "Loan repayment",
            LocalDate.parse("2026-10-01"),
        ).await().indefinitely()

        listOf(400, 404).forEach {
            failure = WebApplicationException(it)
            assertThat(debit()).describedAs("$it").isEqualTo(BorrowerDebitOutcome.REJECTED)
        }
        // 409: the key is stored. 422: can be raised after the save. The rest: not known, or not about the key.
        val unclear = listOf(401, 403, 408, 409, 422, 429, 500, 502, 503, 504).map { WebApplicationException(it) } +
            listOf(TimeoutException("no answer"), ConnectException("connection lost"))
        unclear.forEach {
            failure = it
            assertThatThrownBy { debit() }.describedAs("$it").isInstanceOf(Exception::class.java)
        }
        assertThat(calls).isEqualTo(unclear.size + 2)
    }

    @Test
    fun `one debit call sends one request, so its rejection speaks for all that were sent`() {
        val method = BorrowerCreditClient::class.java.declaredMethods.single { it.name == "debitOn" }

        assertThat(method.getAnnotation(Retry::class.java)).isNull()
    }
}
