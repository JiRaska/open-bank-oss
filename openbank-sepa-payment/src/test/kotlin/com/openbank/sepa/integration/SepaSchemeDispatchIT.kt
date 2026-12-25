// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.integration

import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.money.Money
import com.openbank.libs.fincrime.admission.UnavailableCause
import com.openbank.libs.iso20022.Pacs002Builder
import com.openbank.libs.iso20022.PaymentStatus
import com.openbank.libs.iso20022.PaymentStatusReport
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.sepa.application.port.out.AccountStandingLookup
import com.openbank.sepa.application.port.out.SchemeGatewayPort
import com.openbank.sepa.application.port.out.SchemeGatewayUnavailableException
import com.openbank.sepa.application.port.out.SchemeSubmissionOutcome
import com.openbank.sepa.application.port.out.SepaBookingQuery
import com.openbank.sepa.application.port.out.SepaBookingWrites
import com.openbank.sepa.application.port.out.SepaPaymentOutboxMessage
import com.openbank.sepa.application.port.out.SepaPaymentRepository
import com.openbank.sepa.application.port.out.SepaSchemeDispatchPort
import com.openbank.sepa.application.port.out.SepaSchemeDispatchQuery
import com.openbank.sepa.application.port.out.SettlementOutcome
import com.openbank.sepa.application.port.out.SettlementPort
import com.openbank.sepa.application.workflow.SepaPaymentActivitiesImpl
import com.openbank.sepa.application.workflow.StandingAnswers
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.domain.model.SepaRejectReason
import com.openbank.sepa.infrastructure.client.ClearingSimulatorClient
import com.openbank.sepa.infrastructure.client.SchemeGatewayAdapter
import com.openbank.sepa.it.PostgresRedisTestResource
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.oidc.client.OidcClient
import io.quarkus.oidc.client.Tokens
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.smallrye.mutiny.Uni
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.IOException
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * #19423: one payment is handed to the scheme at most once, whatever fails around the call. The shipped
 * activity runs over the real repositories and real Postgres, from a plain thread as Temporal runs it.
 * Every test that repeats the activity stands for a Temporal retry or a second worker.
 */
@QuarkusTest
@QuarkusTestResource(SepaPaymentBootSmokeIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresRedisTestResource::class)
class SepaSchemeDispatchIT {

    @Inject
    lateinit var payments: SepaPaymentRepository

    @Inject
    lateinit var bookingWrites: SepaBookingWrites

    @Inject
    lateinit var bookingQuery: SepaBookingQuery

    @Inject
    lateinit var schemeDispatch: SepaSchemeDispatchPort

    @Inject
    lateinit var dispatchQuery: SepaSchemeDispatchQuery

    @Inject
    lateinit var metrics: DomainMetrics

    @Inject
    lateinit var dataSource: DataSource

    private val submissions = AtomicInteger()
    private val bookings = AtomicInteger()
    private val bookingAcceptedAt = AtomicReference<Instant>()

    // ---- a write that fails after the scheme answered ----

    @Test
    fun `a normal acceptance pins the booking date to the claim even across midnight`() {
        val id = validatedPayment()
        val claim = NOW.minusSeconds(1)
        val clock = mockk<Clock> {
            every { instant() } returnsMany listOf(claim, NOW)
        }

        assertThat(attempt(id, clock) { ACCEPTED }).isEqualTo(SepaPaymentStatus.COMPLETED)
        assertThat(column(id, "booking_first_due_at")).isEqualTo(column(id, "scheme_dispatched_at"))
        assertThat(bookings).hasValue(1)
        assertThat(bookingAcceptedAt.get()).isEqualTo(claim)
    }

    @Test
    fun `a final scheme answer with no original end to end id leaves the claim held`() {
        assertUncorrelatedAnswerHeld { Pacs002Builder().build(it.copy(originalEndToEndId = null)) }
    }

    @Test
    fun `a final scheme answer for another transfer leaves the claim held`() {
        assertUncorrelatedAnswerHeld { Pacs002Builder().build(it.copy(originalEndToEndId = "another-transfer")) }
    }

    @Test
    fun `a final scheme answer without original message id leaves the claim held`() {
        assertUncorrelatedAnswerHeld { Pacs002Builder().build(it.copy(originalMessageId = null)) }
    }

    @Test
    fun `a final scheme answer for another message with the same customer reference leaves the claim held`() {
        assertUncorrelatedAnswerHeld { Pacs002Builder().build(it.copy(originalMessageId = "another-message")) }
    }

    @Test
    fun `a batch answer with a matching first transfer leaves the claim held`() {
        assertUncorrelatedAnswerHeld {
            val single = Pacs002Builder().build(it)
            val transaction = single.substringAfter("<TxInfAndSts>").substringBefore("</TxInfAndSts>")
            single.replace("</TxInfAndSts>", "</TxInfAndSts><TxInfAndSts>$transaction</TxInfAndSts>")
        }
    }

    private fun assertUncorrelatedAnswerHeld(response: (PaymentStatusReport) -> String) {
        val id = validatedPayment()
        val messageId = id.toString().replace("-", "")
        val xml = response(
            PaymentStatusReport(
                messageId = "uncorrelated-status",
                creationDateTime = OffsetDateTime.now(ZoneOffset.UTC),
                originalEndToEndId = messageId,
                originalTransactionId = null,
                status = PaymentStatus.ACSC,
                originalMessageId = messageId,
                originalMessageNameId = "pacs.008.001.08",
            ),
        )
        val client = mockk<ClearingSimulatorClient> {
            every { submitCreditTransfer(any(), any()) } returns Uni.createFrom().item(xml)
        }
        val oidcClient = mockk<OidcClient> {
            every { tokens } returns Uni.createFrom().item(mockk<Tokens> { every { accessToken } returns "test-token" })
        }
        val clients = mockk<Instance<OidcClient>> { every { get() } returns oidcClient }
        val adapter = SchemeGatewayAdapter(client, ownBankBic = "OPBKCZ22", oidcClient = clients).also { it.self = it }

        val first = attempt(id) { payment -> adapter.submit(payment) }
        val retry = attempt(id) { ACCEPTED }

        assertThat(listOf(first, retry)).containsOnly(SepaPaymentStatus.VALIDATED)
        assertHeld(id)
        assertThat(submissions).hasValue(1)
        assertThat(bookings).hasValue(0)
        assertThat(announced(id)).isEmpty()
        verify(exactly = 1) { client.submitCreditTransfer(any(), any()) }
    }

    @Test
    fun `a failed write after acceptance is finished by the next attempt without a second submission`() {
        val id = validatedPayment()

        withConstraint("sepa_payment_outbox", "aggregate_id <> '$id' OR payload::jsonb ->> 'status' <> 'PROCESSING'") {
            assertThatThrownBy { attempt(id) { ACCEPTED } }.isNotNull()
            assertThat(column(id, "status")).isEqualTo("VALIDATED")
            assertThat(column(id, "scheme_verdict")).isEqualTo("ACCEPTED")
        }
        val recovered = attempt(id) { ACCEPTED }

        assertThat(submissions).hasValue(1)
        assertThat(recovered).isEqualTo(SepaPaymentStatus.COMPLETED)
        assertThat(bookings).hasValue(1)
        assertThat(announced(id)).containsExactly("PROCESSING", "COMPLETED")
        // The debit has been due since the submission, not since the recovery.
        assertThat(column(id, "booking_first_due_at")).isEqualTo(column(id, "scheme_dispatched_at"))
    }

    @Test
    fun `a failed write after a rejection is finished by the next attempt with the scheme's reason`() {
        val id = validatedPayment()

        withConstraint("sepa_payment_outbox", "aggregate_id <> '$id' OR payload::jsonb ->> 'status' <> 'REJECTED'") {
            assertThatThrownBy { attempt(id) { REFUSED } }.isNotNull()
        }
        val recovered = attempt(id) { ACCEPTED }

        assertThat(submissions).hasValue(1)
        assertThat(recovered).isEqualTo(SepaPaymentStatus.REJECTED)
        assertThat(column(id, "reject_reason")).isEqualTo("BENEFICIARY_ACCOUNT_CLOSED")
        assertThat(announced(id)).containsExactly("REJECTED")
    }

    @Test
    fun `when no write succeeds after acceptance the payment is held and not submitted again`() {
        val id = validatedPayment()

        withConstraint("sepa_payments", "payment_id <> '$id' OR (scheme_verdict IS NULL AND status = 'VALIDATED')") {
            assertThatThrownBy { attempt(id) { ACCEPTED } }.isNotNull()
        }
        val retried = attempt(id) { ACCEPTED }

        assertThat(submissions).hasValue(1)
        assertThat(retried).isEqualTo(SepaPaymentStatus.VALIDATED)
        assertHeld(id)
    }

    // ---- a call that gives no answer ----

    @Test
    fun `an ambiguous failure holds the payment and is never submitted again`() {
        val id = validatedPayment()

        val first = attempt(id) { throw SchemeGatewayUnavailableException(IOException("reset")) }
        val second = attempt(id) { ACCEPTED }

        assertThat(submissions).hasValue(1)
        assertThat(listOf(first, second)).containsOnly(SepaPaymentStatus.VALIDATED)
        assertHeld(id)
        assertThat(announced(id)).isEmpty()
    }

    @Test
    fun `a failure that proves nothing was sent releases the payment for another submission`() {
        val id = validatedPayment()

        val first = attempt(id) { throw NOT_REACHED }
        assertThat(column(id, "scheme_dispatched_at")).isNull()
        val second = attempt(id) { ACCEPTED }

        assertThat(first).isEqualTo(SepaPaymentStatus.VALIDATED)
        assertThat(second).isEqualTo(SepaPaymentStatus.COMPLETED)
        assertThat(submissions).hasValue(2)
        assertThat(bookings).hasValue(1)
    }

    @Test
    fun `a cancelled attempt keeps the claim and is never submitted again`() {
        val id = validatedPayment()

        assertThatThrownBy { attempt(id) { throw CancellationException("worker stopping") } }.isNotNull()
        val second = attempt(id) { ACCEPTED }

        assertThat(submissions).hasValue(1)
        assertThat(second).isEqualTo(SepaPaymentStatus.VALIDATED)
        assertHeld(id)
    }

    @Test
    fun `a payment the rail rejects itself ends rejected and is not recorded as sent`() {
        val id = validatedPayment()

        val result = attempt(id) { SchemeSubmissionOutcome(accepted = false, reasonCode = "RC01", transmitted = false) }

        assertThat(result).isEqualTo(SepaPaymentStatus.REJECTED)
        assertThat(column(id, "scheme_dispatched_at")).isNull()
        assertThat(column(id, "reject_detail")).isEqualTo("rejected before submission: RC01")
    }

    // ---- concurrency ----

    @Test
    fun `two overlapping attempts submit once`() {
        val id = validatedPayment()
        val sending = CountDownLatch(1)
        val answer = CompletableFuture<SchemeSubmissionOutcome>()

        val first = CompletableFuture.supplyAsync {
            attempt(id) {
                sending.countDown()
                answer.await()
            }
        }
        assertThat(sending.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        val second = attempt(id) { ACCEPTED }
        answer.complete(ACCEPTED)

        assertThat(submissions).hasValue(1)
        assertThat(second).isEqualTo(SepaPaymentStatus.VALIDATED)
        assertThat(first.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(SepaPaymentStatus.COMPLETED)
        assertThat(bookings).hasValue(1)
    }

    @Test
    fun `a claimed payment can be neither cancelled nor rejected while the scheme may have it`() {
        val id = validatedPayment()
        attempt(id) { throw SchemeGatewayUnavailableException(IOException("timeout")) }

        for (target in listOf(SepaPaymentStatus.CANCELLED, SepaPaymentStatus.REJECTED, SepaPaymentStatus.PROCESSING)) {
            assertThatThrownBy { transition(id, target) }
                .describedAs("$target")
                .isInstanceOf(ResourceConflictException::class.java)
        }

        assertHeld(id)
        assertThat(announced(id)).isEmpty()
    }

    /** An operator read the payment while it was unclaimed. The write is judged on the row as it is then. */
    @Test
    fun `a status write prepared before the claim cannot end the payment after it`() {
        for (target in listOf(SepaPaymentStatus.REJECTED, SepaPaymentStatus.CANCELLED)) {
            val id = validatedPayment()
            val reason = if (target == SepaPaymentStatus.REJECTED) SepaRejectReason.TECHNICAL_ERROR else null
            val prepared = runOnSafeVertxContext {
                checkNotNull(payments.findById(id)).transitionTo(target, reason, clock = Clock.systemUTC())
            }
            attempt(id) { throw SchemeGatewayUnavailableException(IOException("timeout")) }

            assertThatThrownBy {
                onWorkerThread {
                    runOnSafeVertxContext {
                        payments.update(prepared, message(id, "sepa.payment.status-changed", "{}"))
                    }
                }
            }.describedAs("$target").isInstanceOf(ResourceConflictException::class.java)

            assertHeld(id)
            assertThat(announced(id)).isEmpty()
        }
    }

    @Test
    fun `an unclaimed payment can be cancelled and is then not submitted`() {
        val id = validatedPayment()
        transition(id, SepaPaymentStatus.CANCELLED)

        assertThat(attempt(id) { ACCEPTED }).isEqualTo(SepaPaymentStatus.CANCELLED)
        assertThat(submissions).hasValue(0)
    }

    /** The cancel is uncommitted when the claim starts, so a claim judged on a stale read would win. */
    @Test
    fun `a claim waits for a cancel in progress and then loses`() {
        val id = validatedPayment()
        dataSource.connection.use { cancelling ->
            cancelling.autoCommit = false
            cancelling.createStatement().use {
                it.executeUpdate("UPDATE sepa_payments SET status = 'CANCELLED' WHERE payment_id = '$id'")
            }
            val claim = CompletableFuture.supplyAsync { runOnSafeVertxContext { schemeDispatch.claim(id, NOW) } }
            assertThatThrownBy { claim.get(BLOCKED_MS, TimeUnit.MILLISECONDS) }
                .isInstanceOf(java.util.concurrent.TimeoutException::class.java)
            cancelling.commit()
            cancelling.autoCommit = true
            assertThat(claim.get(WAIT_SECONDS, TimeUnit.SECONDS)).isFalse()
        }
        assertThat(column(id, "scheme_dispatched_at")).isNull()
    }

    // ---- debtor standing before submission ----

    @Test
    fun `a debtor account that may not be debited ends the payment rejected and unsent`() {
        val id = validatedPayment()

        assertThat(attempt(id, standing = MAY_NOT_DEBIT) { ACCEPTED }).isEqualTo(SepaPaymentStatus.REJECTED)

        assertThat(submissions).hasValue(0)
        assertThat(bookings).hasValue(0)
        assertThat(column(id, "status")).isEqualTo("REJECTED")
        assertThat(column(id, "reject_reason")).isEqualTo("DEBTOR_ACCOUNT_BLOCKED")
        assertThat(column(id, "scheme_dispatched_at")).isNull()
        assertThat(announced(id)).containsExactly("REJECTED")
        val payload = query(
            "SELECT payload FROM sepa_payment_outbox WHERE aggregate_id = '$id' " +
                "AND event_type = 'sepa.payment.status-changed'",
        ).single()
        assertThat(payload).doesNotContain("DEBTOR_ACCOUNT_BLOCKED").doesNotContain("reason")
    }

    @Test
    fun `without a standing answer the payment waits unclaimed and is sent once the answer comes`() {
        val id = validatedPayment()

        assertThatThrownBy { attempt(id, standing = NO_ANSWER) { ACCEPTED } }
            .hasStackTraceContaining("debtor standing could not be read")
        assertThat(column(id, "status")).isEqualTo("VALIDATED")
        // If no attempt follows, because no worker is left, SepaPaymentNotSubmitted reads its age from here.
        execute("UPDATE sepa_payments SET updated_at = '1980-01-01T00:00:00Z' WHERE payment_id = '$id'")
        val waiting = runOnSafeVertxContext { dispatchQuery.snapshot(Instant.now().minusSeconds(900)) }
        assertThat(waiting.oldestUnsentAt).isEqualTo(Instant.parse("1980-01-01T00:00:00Z"))
        assertThat(submissions).hasValue(0)
        assertThat(column(id, "scheme_dispatched_at")).isNull()
        assertThat(announced(id)).isEmpty()

        assertThat(attempt(id) { ACCEPTED }).isEqualTo(SepaPaymentStatus.COMPLETED)
        assertThat(submissions).hasValue(1)
    }

    @Test
    fun `an attempt after an unsent one asks for the standing again`() {
        val id = validatedPayment()
        assertThat(attempt(id) { throw NOT_REACHED }).isEqualTo(SepaPaymentStatus.VALIDATED)

        assertThat(attempt(id, standing = MAY_NOT_DEBIT) { ACCEPTED }).isEqualTo(SepaPaymentStatus.REJECTED)

        assertThat(submissions).hasValue(1)
        assertThat(bookings).hasValue(0)
    }

    @Test
    fun `a payment that may have been sent is not refused for its debtor's standing`() {
        val held = validatedPayment()
        attempt(held) { throw SchemeGatewayUnavailableException(IOException("timeout")) }
        val untracked = validatedPayment()
        execute("UPDATE sepa_payments SET scheme_dispatch_tracked = NULL WHERE payment_id = '$untracked'")

        for (id in listOf(held, untracked)) {
            assertThat(attempt(id, standing = NEVER_ASKED) { ACCEPTED }).isEqualTo(SepaPaymentStatus.VALIDATED)
            assertThat(announced(id)).isEmpty()
        }
        assertThat(submissions).hasValue(1)
    }

    @Test
    fun `an accepted payment is booked although its debtor may no longer be debited`() {
        val id = validatedPayment()
        withConstraint("sepa_payment_outbox", "aggregate_id <> '$id' OR payload::jsonb ->> 'status' <> 'PROCESSING'") {
            assertThatThrownBy { attempt(id) { ACCEPTED } }.isNotNull()
        }

        assertThat(attempt(id, standing = NEVER_ASKED) { ACCEPTED }).isEqualTo(SepaPaymentStatus.COMPLETED)

        assertThat(submissions).hasValue(1)
        assertThat(bookings).hasValue(1)
    }

    /** The claim lands after the refusing attempt read the row: only the row lock can stop the refusal. */
    @Test
    fun `a refusal that loses to a claim leaves the payment to the attempt that claimed it`() {
        val id = validatedPayment()
        val claimedMeanwhile = StandingAnswers {
            assertThat(schemeDispatch.claim(id, NOW)).isTrue()
            AccountStandingLookup.Known(mayDebit = false)
        }

        assertThat(attempt(id, standing = claimedMeanwhile) { ACCEPTED }).isEqualTo(SepaPaymentStatus.VALIDATED)

        assertHeld(id)
        assertThat(submissions).hasValue(0)
        assertThat(announced(id)).isEmpty()
    }

    // ---- rollout: rows and pods of a release without the marker ----

    @Test
    fun `a payment validated by an earlier release is never submitted and cannot be cancelled`() {
        val id = validatedPayment()
        execute("UPDATE sepa_payments SET scheme_dispatch_tracked = NULL WHERE payment_id = '$id'")

        assertThat(attempt(id) { ACCEPTED }).isEqualTo(SepaPaymentStatus.VALIDATED)

        assertThat(submissions).hasValue(0)
        assertThatThrownBy { transition(id, SepaPaymentStatus.CANCELLED) }
            .isInstanceOf(ResourceConflictException::class.java)
    }

    /** A pod of an earlier release writes without the application check; only the database can refuse it. */
    @Test
    fun `the database refuses a failure status on a sent payment`() {
        val id = validatedPayment()
        attempt(id) { throw SchemeGatewayUnavailableException(IOException("timeout")) }

        for (target in listOf("CANCELLED", "REJECTED")) {
            assertThatThrownBy { execute("UPDATE sepa_payments SET status = '$target' WHERE payment_id = '$id'") }
                .isInstanceOf(SQLException::class.java)
                .hasMessageContaining("sepa_sent_payment_not_failed")
        }
    }

    /** The checks must not stop the writes an earlier release makes while both run. */
    @Test
    fun `the database lets a pod of an earlier release accept and complete a payment`() {
        val claimed = validatedPayment()
        attempt(claimed) { throw SchemeGatewayUnavailableException(IOException("timeout")) }
        val untracked = validatedPayment()
        execute("UPDATE sepa_payments SET scheme_dispatch_tracked = NULL WHERE payment_id = '$untracked'")

        for (id in listOf(claimed, untracked)) {
            for (status in listOf("PROCESSING", "COMPLETED")) {
                execute("UPDATE sepa_payments SET status = '$status' WHERE payment_id = '$id'")
                assertThat(column(id, "status")).isEqualTo(status)
            }
        }
    }

    @Test
    fun `an accepted payment can no longer be rejected, whether or not it carries the marker`() {
        val accepted = validatedPayment()
        attempt(accepted) { throw SchemeGatewayUnavailableException(IOException("timeout")) }
        execute(
            "UPDATE sepa_payments SET status = 'PROCESSING', scheme_verdict = 'ACCEPTED' " +
                "WHERE payment_id = '$accepted'",
        )
        val older = validatedPayment()
        execute(
            "UPDATE sepa_payments SET status = 'PROCESSING', scheme_dispatch_tracked = NULL " +
                "WHERE payment_id = '$older'",
        )

        for (id in listOf(accepted, older)) {
            assertThatThrownBy { transition(id, SepaPaymentStatus.REJECTED) }
                .isInstanceOf(ResourceConflictException::class.java)
            assertThat(column(id, "status")).isEqualTo("PROCESSING")
        }
    }

    @Test
    fun `validation by this release makes the payment eligible and repeating it changes nothing`() {
        val id = payment(SepaPaymentStatus.RECEIVED)
        assertThat(column(id, "scheme_dispatch_tracked")).isNull()

        onWorkerThread { activities(scheme = { ACCEPTED }, clock = Clock.systemUTC()).validatePayment(id) }
        assertThat(column(id, "scheme_dispatch_tracked")).isEqualTo("t")
        onWorkerThread { activities(scheme = { ACCEPTED }, clock = Clock.systemUTC()).validatePayment(id) }

        assertThat(announced(id)).containsExactly("VALIDATED")
        assertThat(attempt(id) { ACCEPTED }).isEqualTo(SepaPaymentStatus.COMPLETED)
    }

    // ---- what the gauge reads ----

    @Test
    fun `the snapshot separates held, unknown and unsent payments`() {
        val held = validatedPayment()
        attempt(held) { throw SchemeGatewayUnavailableException(IOException("timeout")) }
        val unknown = validatedPayment()
        val unsent = validatedPayment()
        execute("UPDATE sepa_payments SET scheme_dispatched_at = '1990-01-01T00:00:00Z' WHERE payment_id = '$held'")
        execute(
            "UPDATE sepa_payments SET scheme_dispatch_tracked = NULL, updated_at = '1991-01-01T00:00:00Z' " +
                "WHERE payment_id = '$unknown'",
        )
        execute("UPDATE sepa_payments SET updated_at = '1992-01-01T00:00:00Z' WHERE payment_id = '$unsent'")

        val snapshot = runOnSafeVertxContext { dispatchQuery.snapshot(Instant.now().minusSeconds(900)) }

        assertThat(snapshot.oldestHeldAt).isEqualTo(Instant.parse("1990-01-01T00:00:00Z"))
        assertThat(snapshot.oldestUnknownAt).isEqualTo(Instant.parse("1991-01-01T00:00:00Z"))
        assertThat(snapshot.oldestUnsentAt).isEqualTo(Instant.parse("1992-01-01T00:00:00Z"))
        val validated = "SELECT count(*) FROM sepa_payments WHERE status = 'VALIDATED' AND "
        assertThat(snapshot.overdueHeldCount.toString())
            .isEqualTo(query(validated + "scheme_dispatched_at < now() - interval '15 minutes'").single())
        val unclaimed = validated + "scheme_dispatched_at IS NULL AND scheme_dispatch_tracked IS "
        assertThat(snapshot.unknownCount.toString()).isEqualTo(query(unclaimed + "NOT TRUE").single())
        assertThat(snapshot.unsentCount.toString()).isEqualTo(query(unclaimed + "TRUE").single())
        execute("DELETE FROM sepa_payments WHERE payment_id IN ('$held', '$unknown', '$unsent')")
    }

    // ---- harness ----

    private fun assertHeld(id: UUID) {
        assertThat(column(id, "status")).isEqualTo("VALIDATED")
        assertThat(column(id, "scheme_dispatched_at")).isNotNull()
        assertThat(column(id, "scheme_verdict")).isNull()
    }

    private fun attempt(
        id: UUID,
        clock: Clock = Clock.systemUTC(),
        standing: StandingAnswers = mayDebit(),
        scheme: suspend (SepaPayment) -> SchemeSubmissionOutcome,
    ): SepaPaymentStatus = onWorkerThread { activities(scheme, clock, standing).submitToScheme(id) }

    private fun mayDebit() = StandingAnswers { AccountStandingLookup.Known(mayDebit = true) }

    private fun activities(
        scheme: suspend (SepaPayment) -> SchemeSubmissionOutcome,
        clock: Clock,
        standing: StandingAnswers = mayDebit(),
    ) = SepaPaymentActivitiesImpl(
        paymentRepository = payments,
        bookingWrites = bookingWrites,
        bookingQuery = bookingQuery,
        screeningPort = mockk(),
        amlCasePort = mockk(),
        fraudScoringPort = mockk(),
        schemeGatewayPort = object : SchemeGatewayPort {
            override suspend fun submit(payment: SepaPayment): SchemeSubmissionOutcome {
                submissions.incrementAndGet()
                return scheme(payment)
            }
        },
        schemeDispatch = schemeDispatch,
        debtorStanding = standing.check(),
        rejectedNotice = {},
        settlementPort = object : SettlementPort {
            override suspend fun settle(payment: SepaPayment, acceptedAt: Instant): SettlementOutcome {
                bookings.incrementAndGet()
                bookingAcceptedAt.set(acceptedAt)
                return SettlementOutcome(settled = true, transactionId = UUID.randomUUID())
            }
        },
        clock = clock,
        metrics = metrics,
        schemeSubmissionEnabled = true,
    )

    private fun transition(id: UUID, target: SepaPaymentStatus) = onWorkerThread {
        runOnSafeVertxContext {
            val reason = if (target == SepaPaymentStatus.REJECTED) SepaRejectReason.TECHNICAL_ERROR else null
            val next = checkNotNull(payments.findById(id)).transitionTo(target, reason, clock = Clock.systemUTC())
            payments.update(next, message(id, "sepa.payment.status-changed", """{"status":"$target"}"""))
        }
    }

    private fun <T> onWorkerThread(block: () -> T): T {
        val result = CompletableFuture<T>()
        Thread({ runCatching(block).fold(result::complete, result::completeExceptionally) }, "temporal-like").start()
        return try {
            result.get(WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    private fun validatedPayment() = payment(SepaPaymentStatus.VALIDATED)

    private fun payment(status: SepaPaymentStatus): UUID = runOnSafeVertxContext {
        val id = UUID.randomUUID()
        val now = Instant.now()
        payments.save(
            SepaPayment(
                id = id, idempotencyKey = "dispatch-$id", type = SepaPaymentType.SCT,
                status = status, debtorAccountId = UUID.randomUUID(),
                debtorIban = "DE89370400440532013000", debtorName = "Synthetic payer",
                creditorIban = "FR1420041010050500013M02606", creditorName = "Synthetic payee",
                creditorBic = "BNPAFRPPXXX", amount = Money.of("42.50", "EUR"),
                remittanceInfo = null, endToEndId = id.toString().replace("-", ""),
                rejectReason = null, rejectDetail = null,
                submittedAt = now, completedAt = null, createdAt = now, updatedAt = now,
            ),
            message(id, "test.seeded", "{}"),
        )
        id
    }

    private fun message(id: UUID, type: String, payload: String) =
        SepaPaymentOutboxMessage(aggregateId = id, eventType = type, payload = payload, createdAt = Instant.now())

    /** Makes the database refuse one payment's write, as a failed commit would. */
    private fun withConstraint(table: String, condition: String, block: () -> Unit) {
        val name = "it_${UUID.randomUUID().toString().replace("-", "")}"
        execute("ALTER TABLE $table ADD CONSTRAINT $name CHECK ($condition) NOT VALID")
        try {
            block()
        } finally {
            execute("ALTER TABLE $table DROP CONSTRAINT $name")
        }
    }

    private fun execute(sql: String) {
        dataSource.connection.use { c -> c.createStatement().use { it.execute(sql) } }
    }

    private fun column(id: UUID, name: String): String? =
        query("SELECT $name FROM sepa_payments WHERE payment_id = '$id'").single()

    private fun announced(id: UUID): List<String?> = query(
        "SELECT payload::jsonb ->> 'status' FROM sepa_payment_outbox " +
            "WHERE aggregate_id = '$id' AND event_type = 'sepa.payment.status-changed' ORDER BY id",
    )

    private fun query(sql: String): List<String?> = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private companion object {
        val MAY_NOT_DEBIT = StandingAnswers { AccountStandingLookup.Known(mayDebit = false) }
        val NO_ANSWER = StandingAnswers { AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN) }
        val NEVER_ASKED = StandingAnswers { error("the debtor's standing must not be read") }
        val ACCEPTED = SchemeSubmissionOutcome(accepted = true, reasonCode = null)
        val REFUSED = SchemeSubmissionOutcome(accepted = false, reasonCode = "AC04")
        val NOT_REACHED = SchemeGatewayUnavailableException(IOException("refused"), requestLeftThisProcess = false)
        val NOW: Instant = OffsetDateTime.parse("2026-01-01T00:00:00Z").toInstant()
        const val WAIT_SECONDS = 30L
        const val BLOCKED_MS = 700L
    }
}
