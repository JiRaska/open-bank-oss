// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.usecase

import com.openbank.cardprocessing.application.port.out.PostingOutcome
import com.openbank.cardprocessing.domain.model.AuthorizationStatus
import com.openbank.cardprocessing.domain.model.CardAuthorization
import com.openbank.cardprocessing.domain.model.PresentmentChannel
import com.openbank.cardprocessing.infrastructure.client.CardClearingLedgerKey
import com.openbank.cardprocessing.infrastructure.client.TransactionLedgerPostingAdapter
import com.openbank.cardprocessing.infrastructure.client.TransactionServiceClient
import com.openbank.cardprocessing.support.capturePostingLogs
import com.openbank.clients.transaction.model.InitiateTransactionRequest
import com.openbank.clients.transaction.model.TransactionResponse
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.quarkus.oidc.client.OidcClientException
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * The boundary where minor units become money in the books.
 *
 * Three properties are pinned here because each fails silently in production: the scale conversion
 * (a hardcoded 100 posts a hundredth of a yen), the disabled path (a skip counted as a success is
 * how undelivered pushes were reported as delivered, #4348), and the failure path (an exception
 * escaping here would undo a clearing the acquirer already asserted).
 */
class TransactionLedgerPostingAdapterTest {

    private val now = Instant.parse("2026-09-05T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val client = mockk<TransactionServiceClient>()

    private fun authorization(currency: String, amount: Long = 12_345) = CardAuthorization(
        id = UUID.randomUUID(),
        cardId = UUID.randomUUID(),
        accountId = UUID.randomUUID(),
        partyId = UUID.randomUUID(),
        amountMinorUnits = amount,
        currencyCode = currency,
        channel = PresentmentChannel.ONLINE,
        mcc = "5411",
        merchantName = "Potraviny",
        merchantCountry = "CZ",
        status = AuthorizationStatus.APPROVED,
        category = "GROCERIES",
        declineReason = null,
        clearedAmountMinorUnits = 0,
        networkReference = "acq-1",
        authorizedAt = now,
        expiresAt = now.plusSeconds(3600),
        updatedAt = now,
    )

    private fun <T : Any> ok(type: Class<T>, body: T): Response = mockk<Response>(relaxed = true).also {
        every { it.status } returns 200
        every { it.hasEntity() } returns true
        every { it.readEntity(type) } returns body
    }

    @Test
    fun `non-completed transaction states are UNKNOWN and preserve the clearing idempotency key`(): Unit = runBlocking {
        listOf("FAILED", "PENDING", "PROCESSING", null, "UNRECOGNIZED").forEach { state ->
            val sent = slot<InitiateTransactionRequest>()
            every { client.initiateTransaction(capture(sent)) } returns Uni.createFrom().item(
                ok(TransactionResponse::class.java, TransactionResponse(id = UUID.randomUUID(), status = state)),
            )
            val authorization = authorization("CZK")
            val result = TransactionLedgerPostingAdapter(client, clock, postingEnabled = true)
                .postClearedSpend(authorization, 12_345, "uncertain-clearing")
            assertThat(result.outcome).describedAs("provider state=%s", state).isEqualTo(PostingOutcome.UNKNOWN)
            assertThat(result.transactionId).isNull()
            assertThat(sent.captured.idempotencyKey)
                .isEqualTo(CardClearingLedgerKey.of(authorization.id, "uncertain-clearing"))
        }
    }

    @Test
    fun `a two-decimal currency is posted with two decimals`(): Unit = runBlocking {
        val sent = slot<InitiateTransactionRequest>()
        every { client.initiateTransaction(capture(sent)) } returns
            Uni.createFrom().item(
                ok(TransactionResponse::class.java, TransactionResponse(id = UUID.randomUUID(), status = "COMPLETED")),
            )
        val adapter = TransactionLedgerPostingAdapter(client, clock, postingEnabled = true)

        val authorization = authorization("CZK")
        val result = adapter.postClearedSpend(authorization, 12_345, "clr-1")

        assertThat(result.outcome).isEqualTo(PostingOutcome.POSTED)
        assertThat(sent.captured.amount).isEqualByComparingTo(BigDecimal("123.45"))
        assertThat(sent.captured.rail).isEqualTo("CARD")
        assertThat(sent.captured.sourceAccountId).isNotNull()
        // Derived from the clearing, so a retried presentment presents the same key and
        // transaction-service dedupes it instead of debiting the customer twice.
        // Scoped by the authorisation: a clearing key is only unique per authorisation.
        assertThat(sent.captured.idempotencyKey).isEqualTo(CardClearingLedgerKey.of(authorization.id, "clr-1"))
        assertThat(sent.captured.idempotencyKey).startsWith("card-clearing:${authorization.id}:h:")
        Unit
    }

    @Test
    fun `the same clearing key on two authorisations gives two ledger keys`() {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()

        // The unscoped key made transaction-service dedupe the second authorisation's posting away.
        assertThat(CardClearingLedgerKey.of(a, "clr-1"))
            .isNotEqualTo(CardClearingLedgerKey.of(b, "clr-1"))
    }

    @Test
    fun `every ledger key is a fixed-length digest that fits the ledger column, deterministically`() {
        val id = UUID.randomUUID()
        val keys = listOf("c", "clr-1", "k".repeat(128))

        keys.forEach { clearingKey ->
            val key = CardClearingLedgerKey.of(id, clearingKey)
            assertThat(key).hasSize(CardClearingLedgerKey.LENGTH)
            assertThat(key.length).isLessThanOrEqualTo(CardClearingLedgerKey.MAX_LENGTH)
            assertThat(key).startsWith("card-clearing:$id:h:")
            assertThat(CardClearingLedgerKey.of(id, clearingKey)).isEqualTo(key)
        }
        assertThat(keys.map { CardClearingLedgerKey.of(id, it) }).doesNotHaveDuplicates()
    }

    @Test
    fun `a clearing key that spells another key's digest cannot collide with it`() {
        // The attack on a mixed "verbatim when it fits, digest otherwise" encoding: choose a short
        // key equal to the digest form of a long one. One encoding for every key leaves no overlap.
        val id = UUID.randomUUID()
        val longKey = "k".repeat(128)
        val digestHex = java.security.MessageDigest.getInstance("SHA-256")
            .digest(longKey.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val digestB64 = CardClearingLedgerKey.of(id, longKey).substringAfter(":h:")

        assertThat(
            CardClearingLedgerKey.of(id, "sha256-$digestHex"),
        ).isNotEqualTo(CardClearingLedgerKey.of(id, longKey))
        assertThat(
            CardClearingLedgerKey.of(id, "sha256-" + digestHex.take(32)),
        ).isNotEqualTo(CardClearingLedgerKey.of(id, longKey))
        assertThat(CardClearingLedgerKey.of(id, "h:$digestB64")).isNotEqualTo(CardClearingLedgerKey.of(id, longKey))
        assertThat(CardClearingLedgerKey.of(id, digestB64)).isNotEqualTo(CardClearingLedgerKey.of(id, longKey))
    }

    @Test
    fun `a zero-decimal currency is posted whole, not divided by a hundred`(): Unit = runBlocking {
        val sent = slot<InitiateTransactionRequest>()
        every { client.initiateTransaction(capture(sent)) } returns
            Uni.createFrom().item(
                ok(TransactionResponse::class.java, TransactionResponse(id = UUID.randomUUID(), status = "COMPLETED")),
            )
        val adapter = TransactionLedgerPostingAdapter(client, clock, postingEnabled = true)

        adapter.postClearedSpend(authorization("JPY"), 12_345, "clr-2")

        // Why the conversion asks the Currency for its fraction digits: JPY has none, and a
        // hardcoded 100 would post 123.45 yen for a 12,345 yen purchase — a hundredth of the money,
        // plausibly, with nothing anywhere disagreeing.
        assertThat(sent.captured.amount).isEqualByComparingTo(BigDecimal("12345"))
        Unit
    }

    @Test
    fun `a disabled adapter reports SKIPPED_DISABLED and calls nothing`(): Unit = runBlocking {
        val adapter = TransactionLedgerPostingAdapter(client, clock, postingEnabled = false)

        val result = adapter.postClearedSpend(authorization("CZK"), 1_000, "clr-3")

        assertThat(result.outcome).isEqualTo(PostingOutcome.SKIPPED_DISABLED)
        assertThat(result.transactionId).isNull()
        // The property that matters: a skip is its OWN outcome value, never a success. A boolean
        // here is how a switched-off adapter reads as a working one and no signal disagrees.
        assertThat(result.outcome).isNotEqualTo(PostingOutcome.POSTED)
        Unit
    }

    @Test
    fun `a failing transaction-service is FAILED, and the exception does not escape`(): Unit = runBlocking {
        every { client.initiateTransaction(any()) } returns
            Uni.createFrom().failure(IllegalStateException("connection refused"))
        val adapter = TransactionLedgerPostingAdapter(client, clock, postingEnabled = true)

        val result = adapter.postClearedSpend(authorization("CZK"), 1_000, "clr-4")

        // Escaping would undo a clearing the acquirer has already asserted, so the exception is
        // caught deliberately — and turned into a distinct outcome rather than swallowed.
        assertThat(result.outcome).isEqualTo(PostingOutcome.FAILED)
        assertThat(result.detail).isEqualTo("POSTING_FAILED")
        Unit
    }

    @Test
    fun `a token issuer outage fails the posting and a retry keeps the original clearing key`() {
        val sent = mutableListOf<InitiateTransactionRequest>()
        val booked = TransactionResponse(id = UUID.randomUUID(), status = "COMPLETED")
        every { client.initiateTransaction(capture(sent)) } returnsMany listOf(
            Uni.createFrom().failure<Response>(OidcClientException("token issuer unreachable")),
            Uni.createFrom().item(ok(TransactionResponse::class.java, booked)),
        )
        val adapter = TransactionLedgerPostingAdapter(client, clock, postingEnabled = true)
        val auth = authorization("CZK")
        val key = "oidc-replay"
        val ledgerKey = CardClearingLedgerKey.of(auth.id, key)

        val failed = runBlocking { adapter.postClearedSpend(auth, 1_000, key) }
        assertThat(failed.outcome).isEqualTo(PostingOutcome.FAILED)
        assertThat(failed.transactionId).isNull()
        assertThat(failed.detail).isEqualTo("POSTING_FAILED")
        assertThat(sent).hasSize(1)

        val replay = runBlocking { adapter.postClearedSpend(auth, 1_000, key) }
        assertThat(replay.outcome).isEqualTo(PostingOutcome.POSTED)
        assertThat(replay.transactionId).isEqualTo(booked.id)
        assertThat(sent.map { it.idempotencyKey }).containsExactly(ledgerKey, ledgerKey)
    }

    @Test
    fun `adapter failures do not log exception messages or causes`() {
        val marker = "synthetic-private-adapter-message"
        val causeMarker = "synthetic-private-adapter-cause"
        val logs = capturePostingLogs {
            listOf(
                IllegalStateException(marker, IllegalArgumentException(causeMarker)) to PostingOutcome.FAILED,
                ProcessingException(marker, IllegalArgumentException(causeMarker)) to PostingOutcome.UNKNOWN,
            ).forEach { (failure, expectedOutcome) ->
                every { client.initiateTransaction(any()) } returns Uni.createFrom().failure(failure)
                val result = runBlocking {
                    TransactionLedgerPostingAdapter(client, clock, postingEnabled = true)
                        .postClearedSpend(authorization("CZK"), 1_000, "synthetic-private-key")
                }
                assertThat(result.outcome).isEqualTo(expectedOutcome)
                assertThat(result.detail).doesNotContain(marker, causeMarker)
            }
        }
        assertThat(logs).hasSize(2)
        assertThat(logs.map { it.text }.joinToString()).doesNotContain(marker, causeMarker, "synthetic-private-key")
        assertThat(logs.mapNotNull { it.thrown }).isEmpty()
    }

    @Test
    fun `adapter cancellation propagates without reporting a failed booking`() {
        val cancellation = CancellationException("cancelled")
        every { client.initiateTransaction(any()) } returns Uni.createFrom().failure(cancellation)
        val propagated = assertThrows<CancellationException> {
            runBlocking {
                TransactionLedgerPostingAdapter(client, clock, postingEnabled = true)
                    .postClearedSpend(authorization("CZK"), 1_000, "clr-cancelled")
            }
        }
        // Coroutine stack recovery may copy the exception at a suspension boundary. The original
        // must remain in its causal chain; cap traversal so a malformed cyclic chain cannot hang.
        assertThat(generateSequence<Throwable>(propagated) { it.cause }.take(16).any { it === cancellation })
            .describedAs("the original cancellation propagates directly or through a recovered coroutine stack")
            .isTrue()
    }
}
