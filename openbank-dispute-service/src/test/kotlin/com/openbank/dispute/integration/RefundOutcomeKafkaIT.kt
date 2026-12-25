// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.integration

import com.openbank.dispute.application.port.`in`.OpenDisputeUseCase
import com.openbank.dispute.application.port.`in`.RefundUseCase
import com.openbank.dispute.application.port.`in`.UpdateDisputeUseCase
import com.openbank.dispute.application.port.out.DisputeRepository
import com.openbank.dispute.domain.model.DisputeRefund
import com.openbank.dispute.domain.model.DisputeType
import com.openbank.dispute.domain.model.OpenDisputeRequest
import com.openbank.dispute.domain.model.RefundStatus
import com.openbank.dispute.domain.model.RemediationOutcome
import com.openbank.dispute.domain.model.ResolveDisputeRequest
import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.Uni
import jakarta.inject.Inject
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.errors.TopicExistsException
import org.apache.kafka.common.serialization.StringSerializer
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The outcome transaction-service publishes reaches the dispute over a real broker. */
@QuarkusTest
@QuarkusTestResource(value = PostgresRedpandaTestResource::class, restrictToAnnotatedClass = true)
@TestProfile(RefundOutcomeKafkaIT.ConsumerOn::class)
class RefundOutcomeKafkaIT {
    @Inject
    lateinit var opening: OpenDisputeUseCase

    @Inject
    lateinit var decisions: UpdateDisputeUseCase

    @Inject
    lateinit var refunds: RefundUseCase

    @Inject
    lateinit var disputes: DisputeRepository

    @ConfigProperty(name = "kafka.bootstrap.servers")
    lateinit var bootstrap: String

    /** The cluster does not create topics by itself, so the test does not rely on it either. */
    @BeforeEach
    fun createTopics() {
        AdminClient.create(mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrap)).use { admin ->
            listOf(TOPIC, DEAD_LETTERS).forEach { topic ->
                // The consumer of the application may have created its topic already.
                val created = admin.createTopics(listOf(NewTopic(topic, 1, 1.toShort()))).all()
                runCatching { created.get(WAIT.seconds, TimeUnit.SECONDS) }
                    .onFailure { if (it.cause !is TopicExistsException) throw it }
            }
        }
    }

    @Test
    fun `outcomes are recorded, and one that cannot be read does not stop the next`() {
        val paid = requested()
        val handedOver = requested()
        val transaction = UUID.randomUUID()

        // Neither names a refund transaction nor a request; both must be dead-lettered.
        send(paid, """{"outcome":"POSTED","disputeId":"$paid","refundAttempt":1}""")
        send(paid, """{"outcome":"POSTED","disputeId":"$paid","refundTransactionId":"$transaction"}""")
        send(paid, outcome(paid, "POSTED", """"refundTransactionId":"$transaction""""))
        send(handedOver, outcome(handedOver, "MANUAL_DUE", """"reason":"AUTOMATIC_REFUND_OFF""""))

        assertThat(refundOnceBooked(paid).refundTransactionId).isEqualTo(transaction)
        val manual = refundOnceBooked(handedOver)
        assertThat(manual.status).isEqualTo(RefundStatus.MANUAL_DUE)
        assertThat(manual.reason).isEqualTo("AUTOMATIC_REFUND_OFF")
    }

    private fun outcome(dispute: UUID, outcome: String, detail: String) =
        """{"outcome":"$outcome","disputeId":"$dispute","refundAttempt":1,$detail}"""

    private fun requested(): UUID {
        val dispute = await {
            opening.open(
                OpenDisputeRequest(
                    transactionId = UUID.randomUUID(),
                    accountId = UUID.randomUUID(),
                    partyId = UUID.randomUUID(),
                    disputeType = DisputeType.UNAUTHORIZED,
                    amount = BigDecimal("700.00"),
                    currency = "CZK",
                    description = "I did not make this payment",
                    transactionDate = LocalDate.of(2026, 12, 1),
                ),
            )
        }
        // Two disputes opened in one millisecond would share a reference.
        Thread.sleep(2)
        val decision = ResolveDisputeRequest(outcome = RemediationOutcome.UPHELD, resolvedBy = "maker")
        val resolved = await { decisions.resolve(dispute.id, decision, "maker") }
        await { refunds.approve(dispute.id, checkNotNull(resolved.refund).revision, "checker") }
        return dispute.id
    }

    private fun refundOnceBooked(id: UUID): DisputeRefund {
        val deadline = System.nanoTime() + WAIT.toNanos()
        while (System.nanoTime() < deadline) {
            val refund = checkNotNull(await { disputes.findById(id) }?.refund)
            if (refund.status != RefundStatus.REQUESTED) return refund
            Thread.sleep(POLL_MS)
        }
        error("The refund of $id is still waiting for its outcome")
    }

    private fun send(dispute: UUID, payload: String) {
        val config = mapOf<String, Any>(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrap)
        KafkaProducer(config, StringSerializer(), StringSerializer()).use {
            it.send(ProducerRecord(TOPIC, dispute.toString(), payload)).get(WAIT.seconds, TimeUnit.SECONDS)
        }
    }

    /** [call] runs inside: the repositories need the Vert.x context when they are called, not only later. */
    private fun <T> await(call: () -> Uni<T>): T = VertxContextSupport.subscribeAndAwait { call() }

    class ConsumerOn : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf(
            "authz.enforce" to "false",
            "mp.messaging.incoming.refund-outcome-in.enabled" to "true",
        )
    }

    private companion object {
        const val TOPIC = "openbank.transactions.dispute-refund.outcome"
        const val DEAD_LETTERS = "openbank.dlq.dispute-service.refund-outcome-in"
        const val POLL_MS = 250L
        val WAIT: Duration = Duration.ofSeconds(60)
    }
}
