// SPDX-License-Identifier: Apache-2.0

package com.openbank.notification.infrastructure.kafka

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.synthetic.SyntheticTaint
import com.openbank.notification.application.NotificationConsumer
import com.openbank.notification.domain.model.NotificationChannel
import com.openbank.notification.domain.model.NotificationLanguage
import com.openbank.notification.domain.model.NotificationRequest
import com.openbank.notification.domain.model.NotificationTemplate
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class McpPaymentDraftNotificationConsumerTest {
    private val now = Instant.parse("2026-01-01T10:00:00Z")
    private val proposalId = UUID.randomUUID()
    private val partyId = UUID.randomUUID()
    private val mapper = jacksonObjectMapper()
    private val notifications = mockk<NotificationConsumer>()
    private val consumer = McpPaymentDraftNotificationConsumer(
        notifications,
        mapper,
        Clock.fixed(now, ZoneOffset.UTC),
        enabled = true,
    )

    private fun run(payload: String, synthetic: String? = null): List<NotificationRequest> {
        val captured = mutableListOf<String>()
        every { notifications.consume(capture(captured)) } returns Uni.createFrom().voidItem()
        consumer.consume(record(payload, synthetic)).await().indefinitely()
        return captured.map { mapper.readValue(it, NotificationRequest::class.java) }
    }

    @Test
    fun `committed pending draft yields the exact app route and stable dedup key`() {
        val requests = listOf(run(event()).single(), run(event()).single())

        assertThat(requests.map { it.deduplicationKey }.distinct()).hasSize(1).doesNotContainNull()
        requests.forEach {
            assertThat(it.partyId).isEqualTo(partyId)
            assertThat(it.correlationId).isEqualTo(proposalId)
            assertThat(it.channel).isEqualTo(NotificationChannel.PUSH)
            assertThat(it.template).isEqualTo(NotificationTemplate.MCP_PAYMENT_DRAFT)
            assertThat(it.deepLink).isEqualTo("openbank://mcp/proposals/$proposalId")
        }
    }

    @Test
    fun `nonpending, expired-at-creation, unknown and malformed records cause no push`() {
        listOf(
            event(status = "APPROVED"),
            event(expiresAt = now),
            event(eventType = "PaymentProposalRejected"),
            "{}",
            "{not json",
        ).forEach { assertThat(run(it)).isEmpty() }

        verify(exactly = 0) { notifications.consume(any()) }
    }

    @Test
    fun `created proposal carries validated amount, currency and client only for the inbox body`() {
        val request = run(
            event(extra = mapOf("currency" to "CZK", "mcpClientId" to "claude-desktop", "locale" to "en")),
        ).single()

        assertThat(request.variables).containsEntry("amount", "50.00").containsEntry("currency", "CZK")
            .containsEntry("client", "claude-desktop")
        assertThat(request.language).isEqualTo(NotificationLanguage.EN)
    }

    @Test
    fun `hostile or malformed amount, currency and client are omitted, never rendered`() {
        val request = run(
            event(extra = mapOf("amount" to "-5", "currency" to "czk<script>", "mcpClientId" to "<img src=x>")),
        ).single()

        assertThat(request.variables).isEmpty()
    }

    @Test
    fun `expired proposal has its own template and dedup key`() {
        val expiredEvent = event(
            eventType = "PaymentProposalExpired",
            status = "EXPIRED",
            expiresAt = now.minusSeconds(1),
            extra = mapOf("currency" to "CZK", "mcpClientId" to "claude-desktop"),
        )

        val expired = listOf(run(expiredEvent).single(), run(expiredEvent).single())
        val created = run(event()).single()

        assertThat(expired.map { it.template }).containsOnly(NotificationTemplate.MCP_PROPOSAL_EXPIRED)
        assertThat(expired.map { it.deduplicationKey }.distinct()).hasSize(1)
        assertThat(created.deduplicationKey).isNotEqualTo(expired.first().deduplicationKey)
        assertThat(expired.first().deepLink).isEqualTo("openbank://mcp/proposals/$proposalId")
        assertThat(expired.first().variables).containsKeys("amount", "currency", "client")
    }

    @Test
    fun `synthetic suppression comes from the Kafka header, never a body field`() {
        val bodyClaim = event(extra = mapOf("synthetic" to "true"))

        assertThat(run(bodyClaim)).hasSize(1)
        assertThat(run(event(), synthetic = "true")).isEmpty()
        assertThat(run(event(), synthetic = "TRUE")).isEmpty()
        assertThat(run(event(), synthetic = "1")).hasSize(1)
    }

    @Test
    fun `a processing failure is rethrown so the configured DLQ receives the record`() {
        every { notifications.consume(any()) } returns Uni.createFrom().failure(IllegalStateException("db"))

        org.junit.jupiter.api.assertThrows<IllegalStateException> {
            consumer.consume(record(event())).await().indefinitely()
        }
    }

    private fun record(payload: String, synthetic: String? = null): ConsumerRecord<String, String> =
        ConsumerRecord<String, String>("openbank.delegation.payment-proposal-events", 0, 0L, null, payload).also {
            synthetic?.let { value -> it.headers().add(SyntheticTaint.KAFKA_HEADER, value.toByteArray(UTF_8)) }
        }

    private fun event(
        eventType: String = "PaymentProposalCreated",
        status: String = "PENDING",
        expiresAt: Instant = now.plusSeconds(60),
        extra: Map<String, String> = emptyMap(),
    ): String = mapper.writeValueAsString(
        mapOf(
            "eventType" to eventType,
            "aggregateType" to "PaymentProposal",
            "status" to status,
            "aggregateId" to proposalId.toString(),
            "partyId" to partyId.toString(),
            "expiresAt" to expiresAt.toString(),
            "amount" to "50.00",
        ) + extra,
    )
}
