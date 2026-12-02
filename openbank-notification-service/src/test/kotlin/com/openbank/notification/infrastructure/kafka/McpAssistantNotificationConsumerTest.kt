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
            "granteeClientId" to "claude-desktop",
        ) + extra,
    )

    @Test
    fun `activated grant raises a never-muted connected notice with the app route`() {
        val r = run(event("McpGrantActivated", "revision" to 1)).single()
        assertThat(r.template).isEqualTo(NotificationTemplate.MCP_ASSISTANT_CONNECTED)
        assertThat(r.partyId).isEqualTo(partyId)
        assertThat(r.variables).containsExactlyEntriesOf(mapOf("client" to "claude-desktop"))
        assertThat(r.deepLink).isEqualTo("openbank://mcp/connections")
        assertThat(r.template.category.name).isEqualTo("SECURITY")
    }

    @Test
    fun `reason codes map to closed causes and the kill switch reads as the bank`() {
        fun cause(reason: String?) = run(
            event("DelegationRevoked", *listOfNotNull(reason?.let { "reasonCode" to it }).toTypedArray()),
        ).single().variables["cause"]
        assertThat(cause("customer")).isEqualTo("CUSTOMER")
        assertThat(cause("client_kill_switch")).isEqualTo("BANK")
        assertThat(cause("client_bulk_revoke")).isEqualTo("BANK")
        assertThat(cause("family_revoked_reported")).isEqualTo("SECURITY")
        assertThat(cause("something-invented")).isNull()
        assertThat(cause(null)).isNull()
        assertThat(run(event("Expired")).single().variables["cause"]).isEqualTo("EXPIRED")
        assertThat(run(event("McpGrantSuspended")).single().variables["cause"]).isEqualTo("PAUSED")
    }

    @Test
    fun `redelivery yields the identical dedup key, a later revision a different one`() {
        val a = run(event("Revoked", "revision" to 3)).single().deduplicationKey
        val redelivered = event("Revoked", "revision" to 3, "eventId" to UUID.randomUUID().toString())
        val b = run(redelivered).single().deduplicationKey
        val c = run(event("Revoked", "revision" to 4)).single().deduplicationKey
        assertThat(a).isNotNull.isEqualTo(b).isNotEqualTo(c)
    }

    @Test
    fun `party grants, per-client facts, reinstatement, synthetic and malformed records notify nobody`() {
        val none = listOf(
            event("Activated", "granteeType" to "PARTY"),
            event("McpClientSuspended"),
            event("McpClientUnsuspended"),
            event("Reinstated"),
            event("Activated", "synthetic" to true),
            event("Activated", "aggregateId" to "not-a-uuid"),
            event("Activated", "grantorPartyId" to "NOT-CANONICAL"),
            "{not json",
            "{}",
        )
        none.forEach { assertThat(run(it)).isEmpty() }
    }

    @Test
    fun `a hostile client id is omitted but the security notice still goes out`() {
        val r = run(event("Activated", "granteeClientId" to "<script>alert(1)</script>")).single()
        assertThat(r.variables).doesNotContainKey("client")
    }

    @Test
    fun `disabled consumer does nothing`() {
        val off = McpAssistantNotificationConsumer(notifications, mapper, enabled = false)
        every { notifications.consume(any()) } returns Uni.createFrom().voidItem()
        off.consume(event("Activated")).await().indefinitely()
        verify(exactly = 0) { notifications.consume(any()) }
    }

    @Test
    fun `a processing failure is rethrown so the channel failure strategy decides`() {
        every { notifications.consume(any()) } returns Uni.createFrom().failure(IllegalStateException("db"))
        org.junit.jupiter.api.assertThrows<IllegalStateException> {
            consumer.consume(event("Activated")).await().indefinitely()
        }
    }
}
