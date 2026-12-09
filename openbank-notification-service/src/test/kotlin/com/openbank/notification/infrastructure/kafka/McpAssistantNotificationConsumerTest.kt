// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.kafka

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.synthetic.SyntheticTaint
import com.openbank.notification.application.NotificationConsumer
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
import java.util.UUID

class McpAssistantNotificationConsumerTest {
    private val mapper = jacksonObjectMapper()
    private val notifications = mockk<NotificationConsumer>()
    private val consumer = McpAssistantNotificationConsumer(notifications, mapper, enabled = true)
    private val grantId = UUID.randomUUID()
    private val connectionId = UUID.randomUUID()
    private val partyId = UUID.randomUUID()

    private fun run(
        payload: String,
        c: McpAssistantNotificationConsumer = consumer,
        headerName: String = SyntheticTaint.KAFKA_HEADER,
        synthetic: String? = null,
    ): List<NotificationRequest> {
        val captured = mutableListOf<String>()
        every { notifications.consume(capture(captured)) } returns Uni.createFrom().voidItem()
        c.consume(record(payload, headerName, synthetic)).await().indefinitely()
        return captured.map { mapper.readValue(it, NotificationRequest::class.java) }
    }

    private fun event(type: String, vararg extra: Pair<String, Any?>): String = mapper.writeValueAsString(
        mapOf(
            "eventType" to type,
            "aggregateType" to "McpClientGrant",
            "aggregateId" to grantId.toString(),
            "connectionId" to connectionId.toString(),
            "grantorPartyId" to partyId.toString(),
            "granteeType" to "MCP_CLIENT",
            "clientId" to "claude-desktop",
        ) + extra,
    )

    @Test
    fun `activated grant raises a never-muted connected notice with connection-scoped correlation`() {
        val request = run(event("McpClientGrantActivated")).single()

        assertThat(request.template).isEqualTo(NotificationTemplate.MCP_ASSISTANT_CONNECTED)
        assertThat(request.partyId).isEqualTo(partyId)
        assertThat(request.variables).containsExactlyEntriesOf(mapOf("client" to "claude-desktop"))
        assertThat(request.correlationId).isEqualTo(connectionId)
        assertThat(request.deepLink).isEqualTo("openbank://mcp/connections")
        assertThat(request.template.category.name).isEqualTo("SECURITY")
    }

    @Test
    fun `reason codes map to closed causes only on party-addressable grant events`() {
        fun cause(reason: String?) = run(
            event("McpClientGrantRevoked", *listOfNotNull(reason?.let { "reasonCode" to it }).toTypedArray()),
        ).single().variables["cause"]

        assertThat(cause("customer")).isEqualTo("CUSTOMER")
        assertThat(cause("client_kill_switch")).isEqualTo("BANK")
        assertThat(cause("client_bulk_revoke")).isEqualTo("BANK")
        assertThat(cause("family_revoked_reported")).isEqualTo("SECURITY")
        assertThat(cause("something-invented")).isNull()
        assertThat(cause(null)).isNull()
        assertThat(run(event("McpClientGrantExpired")).single().variables["cause"]).isEqualTo("EXPIRED")
        assertThat(run(event("McpClientGrantSuspended")).single().variables["cause"]).isEqualTo("PAUSED")
    }

    @Test
    fun `redelivery has a stable dedup key and a second lifecycle occurrence has a new one`() {
        val eventId = UUID.randomUUID().toString()
        val first = run(event("McpClientGrantRevoked", "eventId" to eventId)).single().deduplicationKey
        val replay = run(event("McpClientGrantRevoked", "eventId" to eventId)).single().deduplicationKey
        val second = run(event("McpClientGrantSuspended", "eventId" to UUID.randomUUID().toString()))
            .single().deduplicationKey

        assertThat(first).isNotNull.isEqualTo(replay)
        assertThat(second).isNotEqualTo(first)
    }

    @Test
    fun `missing connection id falls back to party-client scope, never account-grant scope`() {
        fun request(client: String, grant: UUID) = run(
            event(
                "McpClientGrantActivated",
                "connectionId" to null,
                "clientId" to client,
                "aggregateId" to grant.toString(),
            ),
        ).single()

        val first = request("assistant-a", UUID.randomUUID())
        val anotherAccount = request("assistant-a", UUID.randomUUID())
        val anotherClient = request("assistant-b", UUID.randomUUID())

        assertThat(first.correlationId).isEqualTo(anotherAccount.correlationId)
        assertThat(first.correlationId).isNotEqualTo(anotherClient.correlationId)
    }

    @Test
    fun `party-less client suspension and unrelated or malformed records notify nobody`() {
        val clientOnly = mapper.writeValueAsString(
            mapOf(
                "eventType" to "McpClientSuspended",
                "aggregateType" to "McpClient",
                "aggregateId" to UUID.randomUUID().toString(),
                "clientId" to "claude-desktop",
                "reasonCode" to "CLIENT_COMPROMISED",
            ),
        )
        val none = listOf(
            clientOnly,
            event("McpClientUnsuspended"),
            event("McpClientGrantReinstated"),
            event("McpClientGrantActivated", "granteeType" to "PARTY"),
            event("McpClientGrantActivated", "aggregateId" to "not-a-uuid"),
            event("McpClientGrantActivated", "grantorPartyId" to "NOT-CANONICAL"),
            "{not json",
            "{}",
        )

        none.forEach { assertThat(run(it)).isEmpty() }
    }

    @Test
    fun `only an exact synthetic Kafka header suppresses, a body claim cannot suppress`() {
        val bodyClaim = event("McpClientGrantActivated", "synthetic" to true)

        assertThat(run(bodyClaim)).hasSize(1)
        assertThat(run(event("McpClientGrantActivated"), synthetic = "true")).isEmpty()
        assertThat(
            run(event("McpClientGrantActivated"), headerName = "X-OpenBank-Synthetic", synthetic = "TRUE"),
        ).isEmpty()
        assertThat(run(event("McpClientGrantActivated"), synthetic = "1")).hasSize(1)
    }

    @Test
    fun `a hostile client id is omitted but the security notice still goes out`() {
        val request = run(event("McpClientGrantActivated", "clientId" to "<script>alert(1)</script>")).single()

        assertThat(request.variables).doesNotContainKey("client")
    }

    @Test
    fun `disabled consumer does nothing`() {
        val off = McpAssistantNotificationConsumer(notifications, mapper, enabled = false)
        every { notifications.consume(any()) } returns Uni.createFrom().voidItem()

        off.consume(record(event("McpClientGrantActivated"), SyntheticTaint.KAFKA_HEADER, null)).await().indefinitely()

        verify(exactly = 0) { notifications.consume(any()) }
    }

    @Test
    fun `a processing failure is rethrown so the channel failure strategy decides`() {
        every { notifications.consume(any()) } returns Uni.createFrom().failure(IllegalStateException("db"))

        org.junit.jupiter.api.assertThrows<IllegalStateException> {
            consumer.consume(
                record(event("McpClientGrantActivated"), SyntheticTaint.KAFKA_HEADER, null),
            ).await().indefinitely()
        }
    }

    private fun record(payload: String, headerName: String, synthetic: String?): ConsumerRecord<String, String> =
        ConsumerRecord<String, String>("openbank.delegation.mcp-client-events", 0, 0L, null, payload).also {
            synthetic?.let { value -> it.headers().add(headerName, value.toByteArray(UTF_8)) }
        }
}
