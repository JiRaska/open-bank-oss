// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.telemetry

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.mcp.application.McpToolCallFact
import com.openbank.mcp.application.protocol.ToolCallResult
import com.openbank.mcp.application.protocol.ToolContent
import com.openbank.mcp.infrastructure.customer.CustomerReadTools
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

class McpToolCallFactsTest {
    private val mapper = ObjectMapper()
    private val party = UUID.fromString("6f1c1c4e-0000-4000-8000-000000000001")

    /** Values a real response can carry. None of them may reach the fact, in any form. */
    private val sentinels = listOf("CZ6508000000192000145399", "LEAK-SENTINEL-7f3a", "1234.56", "Jana Novakova")

    private val allowed = CustomerReadTools.Outcome.Allowed(
        ToolCallResult(listOf(ToolContent(text = sentinels.joinToString(" | ")))),
        capability = "read_balances",
        grantId = UUID.randomUUID(),
    )

    private fun payloadOf(outcome: CustomerReadTools.Outcome): Map<String, Any?> {
        val fact = McpToolCallFacts.build("client-a", "get_balance", party, outcome, 12, false, Clock.systemUTC())
        @Suppress("UNCHECKED_CAST")
        return mapper.readValue(McpToolCallFacts.serialize(fact, mapper), Map::class.java) as Map<String, Any?>
    }

    @Test
    fun `the wire form carries exactly the closed field set and no response content`() {
        val json = McpToolCallFacts.serialize(
            McpToolCallFacts.build("client-a", "get_balance", party, allowed, 12, false, Clock.systemUTC()),
            mapper,
        )
        val payload = payloadOf(allowed)

        assertThat(payload.keys).isEqualTo(McpToolCallFact.FIELDS)
        sentinels.forEach { assertThat(json).doesNotContain(it) }
        // The response is reduced to its size, which is all the warehouse may know about it.
        assertThat(payload["responseBytes"]).isEqualTo(allowed.result.content.single().text.toByteArray().size)
        assertThat(payload["outcome"]).isEqualTo("SUCCESS")
        assertThat(payload["reason"]).isNull()
        assertThat(payload["capability"]).isEqualTo("read_balances")
        assertThat(payload["partyId"]).isEqualTo(party.toString())
        assertThat(payload["channel"]).isEqualTo("customer")
        assertThat(payload["schemaVersion"]).isEqualTo(1)
    }

    @Test
    fun `a refusal's free-text reason is replaced by a closed enum`() {
        val refused = CustomerReadTools.Outcome.Refused(reason = "LEAK-SENTINEL-7f3a grant missing", capability = null)
        val unavailable = refused.copy(unavailable = true)
        val downstream = CustomerReadTools.Outcome.DownstreamRejected("LEAK-SENTINEL-7f3a 403", "read_balances")

        assertThat(payloadOf(refused)).containsEntry("outcome", "DENIED").containsEntry("reason", "REFUSED")
        assertThat(payloadOf(unavailable)).containsEntry("outcome", "UNAVAILABLE")
            .containsEntry("reason", "REFUSED_UNAVAILABLE")
        assertThat(payloadOf(downstream)).containsEntry("outcome", "DOWNSTREAM_REJECTED")
        listOf(refused, unavailable, downstream).forEach {
            assertThat(mapper.writeValueAsString(payloadOf(it))).doesNotContain("LEAK-SENTINEL")
        }
    }

    @Test
    fun `recording does no database work and the worker writes the party key`() {
        val writer = mockk<McpToolCallFactWriter>()
        val batch = slot<List<McpToolCallOutboxRow>>()
        val registry = SimpleMeterRegistry()
        every { writer.insert(capture(batch)) } returns Unit
        val facts = McpToolCallFacts(writer, mapper, registry, mockk(), enabled = true)

        facts.recordOutcome("client-a", "get_balance", party, allowed, System.nanoTime(), synthetic = true)
        verify(exactly = 0) { writer.insert(any()) }
        facts.flush()

        val row = batch.captured.single()
        assertThat(row.aggregateId).isEqualTo(party)
        assertThat(row.synthetic).isTrue()
        assertThat(row.payload).contains("\"synthetic\":true")
        assertThat(registry.counter(McpToolCallFacts.METRIC_WRITTEN).count()).isEqualTo(1.0)
    }

    @Test
    fun `a full queue drops the next offer and a failed bounded batch is counted once`() {
        val writer = mockk<McpToolCallFactWriter>()
        val batch = slot<List<McpToolCallOutboxRow>>()
        val registry = SimpleMeterRegistry()
        every { writer.insert(capture(batch)) } throws IllegalStateException("db down")
        val facts = McpToolCallFacts(writer, mapper, registry, mockk(), enabled = true)

        repeat(2001) { facts.recordUnresolved("client-a", "unmapped", false, null, System.nanoTime(), false) }
        assertThat(registry.counter(McpToolCallFacts.METRIC_DROPPED, "reason", "queue_full").count()).isEqualTo(1.0)
        verify(exactly = 0) { writer.insert(any()) }
        facts.flush()
        verify(exactly = 1) { writer.insert(any()) }
        assertThat(batch.captured).hasSize(100)
        assertThat(registry.counter(McpToolCallFacts.METRIC_DROPPED, "reason", "write_failed").count()).isEqualTo(100.0)
        assertThat(registry.counter(McpToolCallFacts.METRIC_WRITTEN).count()).isZero()
    }

    @Test
    fun `a call with no party in the token is keyed by its own event id and says why`() {
        val writer = mockk<McpToolCallFactWriter>()
        val batch = slot<List<McpToolCallOutboxRow>>()
        every { writer.insert(capture(batch)) } returns Unit
        val facts = McpToolCallFacts(writer, mapper, SimpleMeterRegistry(), mockk(), enabled = true)
        facts.recordUnresolved("client-a", "get_balance", false, null, System.nanoTime(), false)
        facts.flush()

        val row = batch.captured.single()
        assertThat(row.aggregateId).isEqualTo(row.eventId)
        @Suppress("UNCHECKED_CAST")
        val fields = mapper.readValue(row.payload, Map::class.java) as Map<String, Any?>
        assertThat(fields).containsEntry("reason", "NO_PARTY").containsEntry("outcome", "DENIED")
        assertThat(fields["partyId"]).isNull()
    }
}
