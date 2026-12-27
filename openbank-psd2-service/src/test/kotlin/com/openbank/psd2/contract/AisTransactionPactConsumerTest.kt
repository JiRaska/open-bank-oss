// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.openbank.clients.transaction.TransactionHttpException
import com.openbank.psd2.application.port.out.TransactionSlice
import com.openbank.psd2.application.port.out.TransactionWindow
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.domain.model.BookingStatus
import com.openbank.psd2.infrastructure.client.RestTransactionHistoryClient
import com.openbank.psd2.infrastructure.client.TransactionServiceGateway
import com.openbank.psd2.infrastructure.client.TransactionServiceRestClient
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.util.Date
import java.util.TimeZone
import java.util.UUID

/**
 * Consumer-driven contract for the transaction history behind AIS (#15016). The direction of an entry
 * is derived from `sourceAccountId`/`targetAccountId`, so losing either would turn credits into
 * refusals; the date window is pinned because a renamed query parameter is silently ignored by the
 * provider and would disclose more than the TPP asked for.
 */
@QuarkusTest
@TestProfile(NoPersistencePactProfile::class)
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-transaction-service", pactVersion = PactSpecVersion.V3)
class AisTransactionPactConsumerTest {

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun historyPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a posted transaction exists for the pact account")
        .uponReceiving("GET a consented account's transactions within a booking-date window")
        .path("/api/v1/transactions/search")
        .method("GET")
        .query("accountId=$ACCOUNT_ID&dateFrom=2026-01-01&dateTo=2026-01-31&limit=50&offset=0")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.minArrayLike("data", 1) { t ->
                    t.uuid("id", UUID.fromString(TRANSACTION_ID))
                    t.stringValue("status", "COMPLETED")
                    t.uuid("targetAccountId", UUID.fromString(ACCOUNT_ID))
                    t.decimalType("amount", 100.0)
                    t.stringValue("currencyCode", "CZK")
                    t.stringValue("bookingDate", "2026-01-15")
                    // Where the next page starts; without it a list could not be continued.
                    // Explicit example and zone: the default example follows the machine's timezone.
                    t.datetime("initiatedAt", "yyyy-MM-dd'T'HH:mm:ss'Z'", INITIATED_AT, UTC)
                    t.stringType("description", "pact portability fixture")
                }
            }.build(),
        )
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun unauthenticatedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no valid M2M identity is presented")
        .uponReceiving("GET a consented account's transactions with a missing or expired token")
        .path("/api/v1/transactions/search")
        .method("GET")
        .query("accountId=$ACCOUNT_ID&dateFrom=2026-01-01&dateTo=2026-01-31&limit=50&offset=0")
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "unauthenticatedPact")
    fun `a refused history read is a failure and never an empty history`(mockServer: MockServer) {
        assertThatThrownBy { history(mockServer) }
            .isInstanceOf(UpstreamUnavailableException::class.java)
            // The provider's refusal, not a connection or token failure on the way to it.
            .satisfies({ failure ->
                val causes = generateSequence(failure) { it.cause }
                assertThat(causes.filterIsInstance<TransactionHttpException>().first().status).isEqualTo(401)
            })
    }

    @Test
    @PactTestFor(pactMethod = "historyPact")
    fun `an incoming transaction becomes a booked credit`(mockServer: MockServer) {
        val slice = history(mockServer)

        val entry = slice.transactions.single()
        assertThat(entry.bookingStatus).isEqualTo("BOOKED")
        assertThat(entry.bookingDate).isEqualTo(LocalDate.of(2026, 1, 15))
        assertThat(entry.transactionAmount.amount.signum()).isPositive()
        assertThat(slice.hasMore).isFalse()
    }

    private fun history(mockServer: MockServer): TransactionSlice {
        val window = TransactionWindow(
            LocalDate.of(2026, 1, 1),
            LocalDate.of(2026, 1, 31),
            BookingStatus.BOOKED,
            limit = 50,
        )
        val api = QuarkusRestClientBuilder.newBuilder()
            .baseUri(URI.create(mockServer.getUrl()))
            .build(TransactionServiceRestClient::class.java)
        return try {
            runBlocking {
                RestTransactionHistoryClient(TransactionServiceGateway(api))
                    .getTransactions(UUID.fromString(ACCOUNT_ID), window)
            }
        } finally {
            (api as AutoCloseable).close()
        }
    }

    private companion object {
        const val CONSUMER = "openbank-psd2-service"
        const val PROVIDER = "openbank-transaction-service"

        /** TransactionPactFolderProviderVerificationTest's seeded account and transaction. */
        const val ACCOUNT_ID = "77777777-8888-4999-aaaa-bbbbbbbbbbbb"
        const val TRANSACTION_ID = "88888888-9999-4aaa-bbbb-cccccccccccc"
        val INITIATED_AT: Date = Date.from(Instant.parse("2026-01-15T10:00:00Z"))
        val UTC: TimeZone = TimeZone.getTimeZone("UTC")
    }
}
