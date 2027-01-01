// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.integration

import com.openbank.libs.domain.money.Money
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.sepa.application.port.out.SchemeGatewayPort
import com.openbank.sepa.application.port.out.SchemeSubmissionOutcome
import com.openbank.sepa.application.port.out.SepaBookingQuery
import com.openbank.sepa.application.port.out.SepaBookingWrites
import com.openbank.sepa.application.port.out.SepaPaymentOutboxMessage
import com.openbank.sepa.application.port.out.SepaPaymentRepository
import com.openbank.sepa.application.port.out.SepaSchemeDispatchPort
import com.openbank.sepa.application.port.out.SettlementOutcome
import com.openbank.sepa.application.port.out.SettlementPort
import com.openbank.sepa.application.workflow.SepaPaymentActivitiesImpl
import com.openbank.sepa.application.workflow.fixedStanding
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.it.PostgresRedisTestResource
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.asUni
import io.vertx.core.Vertx
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.future.await
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * #18759: when the scheme or transaction-service answers on a foreign thread, `submitToScheme` must
 * still commit the write that follows. Each case runs once, from a plain thread as Temporal does it,
 * against real Postgres: through the production bridge, and (the negative control) through the
 * `Dispatchers.Unconfined` bridge it replaced, which must fail at that write.
 *
 * The activity is called directly, never through the workflow, so no retry can hide a failed attempt.
 */
@QuarkusTest
@QuarkusTestResource(SepaPaymentBootSmokeIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresRedisTestResource::class)
class SepaActivityContextIT {

    @Inject
    lateinit var payments: SepaPaymentRepository

    @Inject
    lateinit var bookingWrites: SepaBookingWrites

    @Inject
    lateinit var bookingQuery: SepaBookingQuery

    @Inject
    lateinit var metrics: DomainMetrics

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var schemeDispatch: SepaSchemeDispatchPort

    private val submissions = AtomicInteger()
    private val bookings = AtomicInteger()

    @Test
    fun `a scheme acceptance and a booking that answer on a foreign thread are recorded in one attempt`() {
        val payment = validatedPayment()

        val result = onWorkerThread { activities(ACCEPTED).submitToScheme(payment) }

        assertThat(result).isEqualTo(SepaPaymentStatus.COMPLETED)
        assertThat(submissions).hasValue(1)
        assertThat(bookings).hasValue(1)
        assertThat(status(payment)).isEqualTo("COMPLETED")
        assertThat(announced(payment)).containsExactly("PROCESSING", "COMPLETED")
    }

    @Test
    fun `a scheme rejection that answers on a foreign thread is recorded in one attempt`() {
        val payment = validatedPayment()

        val result = onWorkerThread { activities(REFUSED).submitToScheme(payment) }

        assertThat(result).isEqualTo(SepaPaymentStatus.REJECTED)
        assertThat(submissions).hasValue(1)
        assertThat(status(payment)).isEqualTo("REJECTED")
        assertThat(announced(payment)).containsExactly("REJECTED")
    }

    /** The negative control of the two tests above: the scheme has answered and the row does not say so. */
    @Test
    fun `the Unconfined bridge loses the same scheme answers`() {
        for (answer in listOf(ACCEPTED, REFUSED)) {
            submissions.set(0)
            val payment = validatedPayment()

            failsOffContext { activities(answer, unconfined = true).submitToScheme(payment) }

            assertThat(submissions).describedAs("it failed at the write, after the scheme answered").hasValue(1)
            assertThat(status(payment)).isEqualTo("VALIDATED")
            assertThat(announced(payment)).isEmpty()
        }
    }

    /** The second write alone: the scheme answers in place, so only the booking leaves the context. */
    @Test
    fun `the Unconfined bridge loses the proof of a booking that answers on a foreign thread`() {
        val payment = validatedPayment()

        failsOffContext {
            activities(ACCEPTED, unconfined = true, schemeAnswersInPlace = true).submitToScheme(payment)
        }

        assertThat(bookings).describedAs("it failed at the write, after the booking").hasValue(1)
        assertThat(status(payment)).isEqualTo("PROCESSING")
        assertThat(announced(payment)).containsExactly("PROCESSING")
    }

    private fun failsOffContext(activity: () -> Any) {
        assertThatThrownBy { onWorkerThread(activity) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("No current Vertx context")
    }

    /** The real activities over the real repositories; a collaborator this step must not touch is a strict mock. */
    private fun activities(
        answer: SchemeSubmissionOutcome,
        unconfined: Boolean = false,
        schemeAnswersInPlace: Boolean = false,
    ): SepaPaymentActivitiesImpl = object : SepaPaymentActivitiesImpl(
        paymentRepository = payments,
        bookingWrites = bookingWrites,
        bookingQuery = bookingQuery,
        screeningPort = mockk(),
        amlCasePort = mockk(),
        fraudScoringPort = mockk(),
        schemeGatewayPort = object : SchemeGatewayPort {
            override suspend fun submit(payment: SepaPayment): SchemeSubmissionOutcome {
                submissions.incrementAndGet()
                return if (schemeAnswersInPlace) answer else answeredOnForeignThread(answer)
            }
        },
        schemeDispatch = schemeDispatch,
        debtorStanding = fixedStanding(mayDebit = true),
        rejectedNotice = {},
        settlementPort = object : SettlementPort {
            override suspend fun settle(payment: SepaPayment, acceptedAt: Instant): SettlementOutcome {
                bookings.incrementAndGet()
                return answeredOnForeignThread(SettlementOutcome(settled = true, transactionId = UUID.randomUUID()))
            }
        },
        clock = Clock.systemUTC(),
        metrics = metrics,
        schemeSubmissionEnabled = true,
    ) {
        override fun <T> runOnVertxContext(block: suspend () -> T): T = if (unconfined) {
            // The bridge this class used before #18759, verbatim.
            VertxContextSupport.subscribeAndAwait { CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni() }
        } else {
            super.runOnVertxContext(block)
        }
    }

    private suspend fun <T> answeredOnForeignThread(value: T): T {
        val answer = CompletableFuture<T>()
        Thread({
            Thread.sleep(ANSWER_DELAY_MS)
            answer.complete(value)
        }, "foreign-answer").start()
        return answer.await()
    }

    /** Runs [block] as a Temporal activity thread does: a plain thread with no Vert.x context. */
    private fun <T> onWorkerThread(block: () -> T): T {
        val result = CompletableFuture<T>()
        Thread({
            runCatching {
                check(Vertx.currentContext() == null) { "the worker thread must not carry a Vert.x context" }
                block()
            }.fold(result::complete, result::completeExceptionally)
        }, "temporal-activity-like-worker").start()
        return try {
            result.get(WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    private fun validatedPayment(): UUID = runOnSafeVertxContext {
        val id = UUID.randomUUID()
        val now = Instant.now()
        payments.save(
            SepaPayment(
                id = id, idempotencyKey = "context-$id", type = SepaPaymentType.SCT,
                status = SepaPaymentStatus.VALIDATED, debtorAccountId = UUID.randomUUID(),
                debtorIban = "DE89370400440532013000", debtorName = "Synthetic payer",
                creditorIban = "FR1420041010050500013M02606", creditorName = "Synthetic payee",
                creditorBic = "BNPAFRPPXXX", amount = Money.of("42.50", "EUR"),
                remittanceInfo = null, endToEndId = "context-$id", rejectReason = null, rejectDetail = null,
                submittedAt = now, completedAt = null, createdAt = now, updatedAt = now,
            ),
            SepaPaymentOutboxMessage(aggregateId = id, eventType = "test.seeded", payload = "{}", createdAt = now),
        )
        id
    }

    // ---- committed rows, read over plain JDBC ----

    private fun status(id: UUID): String = query("SELECT status FROM sepa_payments WHERE payment_id = ?", id).single()

    private fun announced(id: UUID): List<String> = query(
        "SELECT payload::jsonb ->> 'status' FROM sepa_payment_outbox " +
            "WHERE aggregate_id = ? AND event_type = 'sepa.payment.status-changed' ORDER BY id",
        id,
    )

    private fun query(sql: String, id: UUID): List<String> = dataSource.connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            statement.setObject(1, id)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.getString(1)) }
            }
        }
    }

    private companion object {
        val ACCEPTED = SchemeSubmissionOutcome(accepted = true, reasonCode = null)
        val REFUSED = SchemeSubmissionOutcome(accepted = false, reasonCode = "AC04")
        const val ANSWER_DELAY_MS = 100L
        const val WAIT_SECONDS = 30L
    }
}
