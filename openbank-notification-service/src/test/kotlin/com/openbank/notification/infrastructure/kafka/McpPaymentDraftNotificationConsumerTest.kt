// SPDX-License-Identifier: Apache-2.0

package com.openbank.notification.infrastructure.kafka

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.notification.application.NotificationConsumer
import com.openbank.notification.domain.model.NotificationChannel
import com.openbank.notification.domain.model.NotificationRequest
import com.openbank.notification.domain.model.NotificationTemplate
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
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

    @Test
    fun `committed pending draft yields the exact app route and stable dedup key`() {
        val captured = mutableListOf<String>()
        every { notifications.consume(capture(captured)) } returns Uni.createFrom().voidItem()

        repeat(2) { consumer.consume(event()).await().indefinitely() }

        val requests = captured.map { mapper.readValue(it, NotificationRequest::class.java) }
        assertThat(requests).hasSize(2)
        assertThat(requests.map { it.deduplicationKey }.distinct()).hasSize(1).doesNotContainNull()
        requests.forEach {
            assertThat(it.partyId).isEqualTo(partyId)
            assertThat(it.correlationId).isEqualTo(proposalId)
            assertThat(it.channel).isEqualTo(NotificationChannel.PUSH)
            assertThat(it.template).isEqualTo(NotificationTemplate.MCP_PAYMENT_DRAFT)
            assertThat(it.deepLink).isEqualTo("openbank://mcp/proposals/$proposalId")
            assertThat(it.variables).isEmpty()
        }
    }

    @Test
    fun `nonpending, expired and malformed records cause no push`() {
        listOf(event(status = "APPROVED"), event(expiresAt = now), event(eventType = "PaymentProposalRejected"), "{}")
            .forEach { consumer.consume(it).await().indefinitely() }

        verify(exactly = 0) { notifications.consume(any()) }
    }

    @Test
    fun `created proposal carries validated amount, currency and client only for the inbox body`() {
        val captured = mutableListOf<String>()
        every { notifications.consume(capture(captured)) } returns Uni.createFrom().voidItem()

        consumer.consume(event(extra = mapOf("currency" to "CZK", "mcpClientId" to "claude-desktop", "locale" to "en")))
            .await().indefinitely()

        val request = mapper.readValue(captured.single(), NotificationRequest::class.java)
        assertThat(request.variables).containsEntry("amount", "50.00").containsEntry("currency", "CZK")
            .containsEntry("client", "claude-desktop")
        assertThat(request.language).isEqualTo(com.openbank.notification.domain.model.NotificationLanguage.EN)
    }

    @Test
    fun `hostile or malformed amount, currency and client are omitted, never rendered`() {
        val captured = mutableListOf<String>()
        every { notifications.consume(capture(captured)) } returns Uni.createFrom().voidItem()

        consumer.consume(
            event(extra = mapOf("amount" to "-5", "currency" to "czk<script>", "mcpClientId" to "<img src=x>")),
        ).await().indefinitely()

        val request = mapper.readValue(captured.single(), NotificationRequest::class.java)
        assertThat(request.variables).isEmpty()
    }

    @Test
    fun `expired proposal notifies once with a key distinct from the created one, and redelivery is absorbed`() {
        val captured = mutableListOf<String>()
        every { notifications.consume(capture(captured)) } returns Uni.createFrom().voidItem()

        repeat(2) {
            val expiredEvent = event(
                eventType = "PaymentProposalExpired",
                status = "EXPIRED",
                expiresAt = now.minusSeconds(1),
            )
            consumer.consume(expiredEvent).await().indefinitely()
        }
        consumer.consume(event()).await().indefinitely()

        val requests = captured.map { mapper.readValue(it, NotificationRequest::class.java) }
        val expired = requests.filter { it.template == NotificationTemplate.MCP_PROPOSAL_EXPIRED }
        assertThat(expired).hasSize(2)
        assertThat(expired.map { it.deduplicationKey }.distinct()).hasSize(1)
        val created = requests.single { it.template == NotificationTemplate.MCP_PAYMENT_DRAFT }
        assertThat(created.deduplicationKey).isNotEqualTo(expired.first().deduplicationKey)
        assertThat(expired.first().deepLink).isEqualTo("openbank://mcp/proposals/$proposalId")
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
