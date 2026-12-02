// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.kafka

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.notification.application.NotificationConsumer
import com.openbank.notification.domain.model.NotificationRequest
import com.openbank.notification.domain.model.NotificationTemplate
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

class McpAssistantNotificationConsumerTest {
    private val mapper = jacksonObjectMapper()
    private val notifications = mockk<NotificationConsumer>()
    private val consumer = McpAssistantNotificationConsumer(notifications, mapper, enabled = true)
    private val grantId = UUID.randomUUID()
    private val partyId = UUID.randomUUID()

    private fun run(payload: String, c: McpAssistantNotificationConsumer = consumer): List<NotificationRequest> {
        val captured = mutableListOf<String>()
        every { notifications.consume(capture(captured)) } returns Uni.createFrom().voidItem()
        c.consume(payload).await().indefinitely()
        return captured.map { mapper.readValue(it, NotificationRequest::class.java) }
    }

    private fun event(type: String, vararg extra: Pair<String, Any>): String = mapper.writeValueAsString(
        mapOf(
            "eventType" to type,
            "aggregateId" to grantId.toString(),
            "grantorPartyId" to partyId.toString(),
            "granteeType" to "MCP_CLIENT",
            "clientId" to "claude-desktop",
        ) + extra,
    )

    @Test
    fun `activated grant raises a never-muted connected notice with the app route`() {
        val r = run(event("McpClientGrantActivated")).single()
        assertThat(r.template).isEqualTo(NotificationTemplate.MCP_ASSISTANT_CONNECTED)
        assertThat(r.partyId).isEqualTo(partyId)
        assertThat(r.variables).containsExactlyEntriesOf(mapOf("client" to "claude-desktop"))
        assertThat(r.deepLink).isEqualTo("openbank://mcp/connections")
        assertThat(r.template.category.name).isEqualTo("SECURITY")
    }

    @Test
    fun `reason codes map to closed causes and the kill switch reads as the bank`() {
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
    fun `redelivery of one event yields the identical dedup key, a second suspension a different one`() {
        val eventId = UUID.randomUUID().toString()
        val a = run(event("McpClientGrantRevoked", "eventId" to eventId)).single().deduplicationKey
        val b = run(event("McpClientGrantRevoked", "eventId" to eventId)).single().deduplicationKey
        val second = run(event("McpClientGrantSuspended", "eventId" to UUID.randomUUID().toString()))
        val first = run(event("McpClientGrantSuspended", "eventId" to UUID.randomUUID().toString()))
        assertThat(a).isNotNull.isEqualTo(b)
        assertThat(second.single().deduplicationKey).isNotEqualTo(first.single().deduplicationKey)
    }

    @Test
    fun `party grants, per-client facts, reinstatement, synthetic and malformed records notify nobody`() {
        val none = listOf(
            event("McpClientGrantActivated", "granteeType" to "PARTY"),
            event("McpClientSuspended"),
            event("McpClientUnsuspended"),
            event("McpClientGrantReinstated"),
            event("Activated"), // a suffix-alike that is not the contract's name
            event("DelegationRevoked"),
            event("McpClientGrantActivated", "synthetic" to true),
            event("McpClientGrantActivated", "aggregateId" to "not-a-uuid"),
            event("McpClientGrantActivated", "grantorPartyId" to "NOT-CANONICAL"),
            "{not json",
            "{}",
        )
        none.forEach { assertThat(run(it)).isEmpty() }
    }

    @Test
    fun `a hostile client id is omitted but the security notice still goes out`() {
        val r = run(event("McpClientGrantActivated", "clientId" to "<script>alert(1)</script>")).single()
        assertThat(r.variables).doesNotContainKey("client")
    }

    @Test
    fun `disabled consumer does nothing`() {
        val off = McpAssistantNotificationConsumer(notifications, mapper, enabled = false)
        every { notifications.consume(any()) } returns Uni.createFrom().voidItem()
        off.consume(event("McpClientGrantActivated")).await().indefinitely()
        verify(exactly = 0) { notifications.consume(any()) }
    }

    @Test
    fun `a processing failure is rethrown so the channel failure strategy decides`() {
        every { notifications.consume(any()) } returns Uni.createFrom().failure(IllegalStateException("db"))
        org.junit.jupiter.api.assertThrows<IllegalStateException> {
            consumer.consume(event("McpClientGrantActivated")).await().indefinitely()
        }
    }
}
