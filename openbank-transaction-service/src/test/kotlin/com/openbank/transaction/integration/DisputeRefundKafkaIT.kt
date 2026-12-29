// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.money.Money
import com.openbank.transaction.domain.model.DisputeRefundRequest
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.domain.model.refundRequest
import com.openbank.transaction.it.PostgresRedpandaTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.errors.TopicExistsException
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The refund from the Kafka record to the Kafka outcome, over real PostgreSQL and a real broker and
 * driven by the real schedule. Only the ledger and account-service are stubs.
 */
@QuarkusTest
@TestProfile(DisputeRefundKafkaIT.RefundsOn::class)
class DisputeRefundKafkaIT {
    @Inject
    lateinit var fixture: DisputeRefundFixture

    @Inject
    lateinit var mapper: ObjectMapper

    @ConfigProperty(name = "kafka.bootstrap.servers")
    lateinit var bootstrap: String

    /** Production declares its topics. Here first use would create them inside the wait for an outcome. */
    @BeforeEach
    fun createTopics() {
        Admin.create(mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrap)).use { admin ->
            val existing = admin.listTopics().names().get(WAIT.seconds, TimeUnit.SECONDS)
            val missing = (TOPICS - existing).map { NewTopic(it, 1, 1.toShort()) }
            // The consumer of the application may create its own topic between these two calls.
            runCatching { admin.createTopics(missing).all().get(WAIT.seconds, TimeUnit.SECONDS) }
                .onFailure { if (it.cause !is TopicExistsException) throw it }
            await().atMost(WAIT).ignoreExceptions().until {
                admin.describeTopics(TOPICS).allTopicNames().get(WAIT.seconds, TimeUnit.SECONDS).values
                    .all { topic -> topic.partitions().all { (it.leader()?.id() ?: -1) >= 0 } }
            }
        }
    }

    @Test
    fun `an event delivered twice pays once and reports once`() {
        val payment = fixture.completedPayment()
        val request = refundRequest(payment)

        send(request.disputeId, event(request), event(request))
        val outcome = outcomeOf(request.disputeId)
        // Delivered again after everything is done, as a consumer that lost its offset would see it.
        send(request.disputeId, event(request))
        settle()

        assertThat(outcome.path("outcome").asText()).isEqualTo("POSTED")
        assertThat(outcome.path("refundAttempt").asInt()).isEqualTo(1)
        val refundId = UUID.fromString(outcome.path("refundTransactionId").asText())
        val refund = fixture.transaction(refundId)
        assertThat(refund.status).isEqualTo(TransactionStatus.COMPLETED)
        assertThat(refund.type).isEqualTo(TransactionType.REVERSAL)
        assertThat(refund.targetAccountId).isEqualTo(payment.sourceAccountId)
        assertThat(refund.sourceAccountId).isNull()
        assertThat(refund.amount).isEqualTo(payment.baseAmount)
        assertThat(refund.valueDate).isEqualTo(payment.valueDate)
        assertThat(refund.reversalOf).isEqualTo(payment.id)
        assertThat(fixture.returnsOf(payment.id)).isEqualTo(1)
        assertThat(fixture.ledgerPostings(refundId)).isEqualTo(1)
        assertThat(fixture.outcomes(request.disputeId)).isEqualTo(1)
    }

    @Test
    fun `a wrong amount is refused and nothing is posted`() {
        val payment = fixture.completedPayment()
        val request = refundRequest(payment).copy(amount = BigDecimal("700.01"))

        send(request.disputeId, event(request))

        assertRefused(request, "AMOUNT_MISMATCH")
        assertThat(fixture.returnsOf(payment.id)).isZero()
    }

    @Test
    fun `a converted payment is refunded in what left the account, valued on the day it left`() {
        val payment = fixture.completedPayment {
            it.copy(
                amount = Money.of(BigDecimal("28.00"), "EUR"),
                fxRate = BigDecimal("25.00"),
                valueDate = it.bookingDate.plusDays(2),
            )
        }
        val request = refundRequest(payment)
        send(request.disputeId, event(request))

        val refund = fixture.transaction(
            UUID.fromString(outcomeOf(request.disputeId).path("refundTransactionId").asText()),
        )
        assertThat(refund.amount).isEqualTo(payment.baseAmount)
        assertThat(refund.valueDate).isEqualTo(payment.bookingDate)
    }

    @Test
    fun `a payment that was already returned is refused`() {
        val payment = fixture.completedPayment()
        fixture.completedPayment {
            it.copy(type = TransactionType.REVERSAL, reversalOf = payment.id, isReversal = true)
        }
        val request = refundRequest(payment)

        send(request.disputeId, event(request))

        assertRefused(request, "ALREADY_REFUNDED")
        assertThat(fixture.returnsOf(payment.id)).isEqualTo(1)
    }

    @Test
    fun `a closed account hands the refund to a person and keeps the payment claimed`() {
        val payment = fixture.completedPayment()
        val request = refundRequest(payment)
        fixture.closeAccount(request.accountId)

        send(request.disputeId, event(request))
        val outcome = outcomeOf(request.disputeId)
        assertThat(outcome.path("outcome").asText()).isEqualTo("MANUAL_DUE")
        assertThat(outcome.path("reason").asText()).isEqualTo("ACCOUNT_NOT_CREDITABLE")

        val paid = """{"eventType":"dispute.refund_paid_manually","disputeId":"${request.disputeId}"}"""
        send(request.disputeId, paid, paid)
        await().atMost(WAIT).untilAsserted {
            assertThat(fixture.refund(request.disputeId)?.status).isEqualTo("PAID_MANUALLY")
        }

        // The person paid outside this service, and still nobody can have the money a second time.
        val second = refundRequest(payment)
        send(second.disputeId, event(second))
        assertRefused(second, "ALREADY_REFUNDED")
        assertThat(fixture.returnsOf(payment.id)).isZero()
    }

    @Test
    fun `a request that cannot be read is dead-lettered and the next one is still paid`() {
        val broken = UUID.randomUUID()
        val request = refundRequest(fixture.completedPayment())

        send(broken, """{"eventType":"dispute.remediation_requested","disputeType":"UNAUTHORIZED"}""")
        send(request.disputeId, event(request))

        assertThat(outcomeOf(request.disputeId).path("outcome").asText()).isEqualTo("POSTED")
        assertThat(firstRecord(DEAD_LETTERS, broken)).contains("remediation_requested")
    }

    private fun assertRefused(request: DisputeRefundRequest, reason: String) {
        val outcome = outcomeOf(request.disputeId)
        assertThat(outcome.path("outcome").asText()).isEqualTo("REFUSED")
        assertThat(outcome.path("reason").asText()).isEqualTo(reason)
        assertThat(fixture.refund(request.disputeId)).isEqualTo(StoredRefund("REFUSED", reason, null))
    }

    private fun event(request: DisputeRefundRequest): String = mapper.writeValueAsString(
        mapOf(
            "eventType" to "dispute.remediation_requested",
            "disputeId" to request.disputeId.toString(),
            "accountId" to request.accountId.toString(),
            "transactionId" to request.originalTransactionId.toString(),
            "disputeType" to "UNAUTHORIZED",
            "outcome" to if (request.fullRefund) "UPHELD" else "PARTIAL",
            "amount" to request.amount,
            "currency" to request.currencyCode,
            "refundDueDate" to request.dueDate.toString(),
            "decidedBy" to request.makerId,
            "approvedBy" to request.checkerId,
            "refundAttempt" to request.attempt,
        ),
    )

    private fun send(dispute: UUID, vararg payloads: String) {
        val config = mapOf<String, Any>(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrap)
        KafkaProducer(config, StringSerializer(), StringSerializer()).use { producer ->
            payloads.forEach {
                producer.send(ProducerRecord(REQUESTS, dispute.toString(), it)).get(WAIT.seconds, TimeUnit.SECONDS)
            }
        }
    }

    /** Long enough for the schedule to run a few times if it wrongly had something to do. */
    private fun settle() = Thread.sleep(SETTLE_MS)

    private fun outcomeOf(dispute: UUID): JsonNode = mapper.readTree(firstRecord(OUTCOMES, dispute))

    private fun firstRecord(topic: String, key: UUID): String {
        val config = mapOf<String, Any>(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrap,
            ConsumerConfig.GROUP_ID_CONFIG to "test-${UUID.randomUUID()}",
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
        )
        return KafkaConsumer(config, StringDeserializer(), StringDeserializer()).use { consumer ->
            consumer.subscribe(listOf(topic))
            val deadline = System.nanoTime() + WAIT.toNanos()
            generateSequence { if (System.nanoTime() < deadline) consumer.poll(Duration.ofMillis(POLL_MS)) else null }
                .flatMap { it.asSequence() }
                .firstOrNull { it.key() == key.toString() }
                ?.value()
                ?: error("No record for $key on $topic: ${fixture.trace(key)}")
        }
    }

    class RefundsOn : QuarkusTestProfile {
        // The resources of other test classes would otherwise apply too, and one turns the outbox off.
        override fun disableGlobalTestResources(): Boolean = true

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> = listOf(
            QuarkusTestProfile.TestResourceEntry(PostgresRedpandaTestResource::class.java),
            QuarkusTestProfile.TestResourceEntry(LedgerWireMockResource::class.java),
        )

        override fun getConfigOverrides() = mapOf(
            "openbank.outbox.dispatch-enabled" to "true",
            "openbank.outbox.poll-interval" to "1s",
            "openbank.outbox.initial-delay" to "1s",
            "mp.messaging.incoming.dispute-refund-requests-in.enabled" to "true",
            "openbank.transaction.dispute-refund.enabled" to "true",
            "openbank.transaction.dispute-refund.interval" to "PT1S",
        )
    }

    private companion object {
        const val REQUESTS = "openbank.dispute.events"
        const val OUTCOMES = "openbank.transactions.dispute-refund.outcome"
        const val DEAD_LETTERS = "openbank.dlq.transaction-service.dispute-refund-requests-in"
        val TOPICS = listOf(REQUESTS, OUTCOMES, DEAD_LETTERS, "openbank.transactions.transaction.initiated")
        const val POLL_MS = 500L
        const val SETTLE_MS = 4000L
        val WAIT: Duration = Duration.ofSeconds(60)
    }
}
