// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.analytics.application.AnalyticsConsumer
import com.openbank.analytics.application.port.out.AnalyticsSink
import com.openbank.analytics.application.port.out.DeadLetterRecord
import com.openbank.analytics.application.port.out.DeadLetterSink
import com.openbank.analytics.application.port.out.McpToolCallSink
import com.openbank.analytics.application.port.out.PartyRefDeriver
import com.openbank.libs.analytics.AnalyticsEnvelope
import com.openbank.libs.synthetic.SyntheticTaint
import io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata
import kotlinx.coroutines.runBlocking
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.common.header.internals.RecordHeader
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/**
 * The customer MCP channel consumer (ADR-0384 D3): no raw party id ever reaches a sink, tool calls
 * never reach bronze, an erased party is counted but unlinked, and a build with no key holder
 * refuses to ingest. Each assertion names the control it would catch the removal of.
 */
class McpChannelConsumerTest {

    private val mapper: ObjectMapper = jacksonObjectMapper().findAndRegisterModules()
    private val party = "7f9c2ba4-e88f-4c1a-9c55-3b0f1d2e4a61"

    private class Refs(override val available: Boolean = true, val erased: Set<String> = emptySet()) : PartyRefDeriver {
        val created = mutableListOf<String>()
        override suspend fun deriveOrCreate(partyId: String): String? {
            if (partyId in erased) return null
            created += partyId
            return "ref-" + partyId.hashCode().toUInt().toString(16)
        }
        override suspend fun deriveExisting(partyId: String): String? = null
        override fun evict(partyId: String) = Unit
    }

    private class Calls : McpToolCallSink {
        val rows = mutableListOf<McpToolCallRow>()
        override val durable = true
        override suspend fun write(rows: List<McpToolCallRow>) {
            this.rows += rows
        }
    }

    private class Bronze : AnalyticsSink {
        val rows = mutableListOf<AnalyticsEnvelope>()
        override suspend fun write(envelope: AnalyticsEnvelope) {
            rows += envelope
        }
    }

    private class Dlq : DeadLetterSink {
        val rows = mutableListOf<DeadLetterRecord>()
        override suspend fun quarantine(record: DeadLetterRecord) {
            rows += record
        }
    }

    private class Outcome(topic: String, payload: String, synthetic: Boolean = false) {
        var acked = false
        var nacked: Throwable? = null
        val message: Message<String>

        init {
            val rec = ConsumerRecord<Any?, String>(topic, 0, 0L, "key-1", payload)
            if (synthetic) rec.headers().add(RecordHeader(SyntheticTaint.KAFKA_HEADER, "true".toByteArray()))
            @Suppress("UNCHECKED_CAST")
            message = Message.of(
                payload,
                {
                    acked = true
                    CompletableFuture.completedFuture(null) as CompletionStage<Void>
                },
                { t: Throwable ->
                    nacked = t
                    CompletableFuture.completedFuture(null) as CompletionStage<Void>
                },
            ).addMetadata(IncomingKafkaRecordMetadata(rec, "mcp-channel-in"))
        }
    }

    private val refs = Refs()
    private val calls = Calls()
    private val bronze = Bronze()
    private val dlq = Dlq()

    private fun consumer(r: PartyRefDeriver = refs) = McpChannelConsumer().apply {
        partyRefs = r
        toolCalls = calls
        sink = bronze
        deadLetters = dlq
        objectMapper = mapper
        clock = Clock.systemUTC()
        envelopes = AnalyticsConsumer().apply {
            objectMapper = mapper
            clock = Clock.systemUTC()
        }
    }

    private val toolCall = """{"eventId":"0193a6f0-0000-7000-8000-000000000001","occurredAt":"2026-12-01T10:00:00Z",
        "clientId":"acme","partyId":"$party","tool":"accounts.list","capability":"accounts:read","decision":"allow",
        "outcome":"success","latencyMs":120,"responseBytes":2048,"pageCount":2,"windowDays":30,
        "arguments":{"iban":"CZ6508000000192000145399"},"body":"secret"}"""

    private val proposal = """{"aggregateId":"0193a6f0-0000-7000-8000-0000000000aa","partyId":"$party",
        "grantId":"0193a6f0-0000-7000-8000-0000000000bb","mcpClientId":"acme","status":"PENDING","revision":1,
        "operationType":"OWN_ACCOUNT_TRANSFER","amount":"1500.00","currency":"CZK","payloadSha256":"abc",
        "executedPaymentId":null,"eventType":"PaymentProposalCreated","occurredAt":"2026-12-01T10:00:00Z",
        "aggregateType":"PaymentProposal","version":1}"""

    @Test
    fun `a tool call lands in the tool-call table under a ref, never in bronze, never with its arguments`() =
        runBlocking<Unit> {
            val o = Outcome(McpChannel.TOOL_CALLS, toolCall)
            consumer().consume(o.message)

            assertThat(o.acked).isTrue()
            assertThat(bronze.rows).isEmpty()
            val row = calls.rows.single()
            assertThat(row.partyRef).startsWith("ref-")
            assertThat(
                mapper.writeValueAsString(row),
            ).doesNotContain(party).doesNotContain("CZ65").doesNotContain("secret")
            assertThat(row.tool).isEqualTo("accounts.list")
            assertThat(row.synthetic).isFalse()
        }

    @Test
    fun `the synthetic taint is carried from the transport header`() = runBlocking<Unit> {
        consumer().consume(Outcome(McpChannel.TOOL_CALLS, toolCall, synthetic = true).message)
        assertThat(calls.rows.single().synthetic).isTrue()
    }

    @Test
    fun `a proposal enters bronze allowlisted, with the party replaced and the amount and instruction hash dropped`() =
        runBlocking<Unit> {
            val o = Outcome(McpChannel.PROPOSAL_EVENTS, proposal)
            consumer().consume(o.message)

            assertThat(o.acked).isTrue()
            val env = bronze.rows.single()
            assertThat(env.aggregateType).isEqualTo(McpChannel.PROPOSAL_AGGREGATE)
            assertThat(
                env.payload,
            ).containsKey("partyRef").doesNotContainKeys("partyId", "amount", "payloadSha256", "executedPaymentId")
            assertThat(mapper.writeValueAsString(env)).doesNotContain(party)
        }

    @Test
    fun `an erased party is still ingested but linked to nobody`() = runBlocking<Unit> {
        consumer(Refs(erased = setOf(party))).consume(Outcome(McpChannel.TOOL_CALLS, toolCall).message)
        assertThat(calls.rows.single().partyRef).isNull()
    }

    @Test
    fun `with no key holder the channel nacks and writes nothing`() = runBlocking<Unit> {
        val o = Outcome(McpChannel.TOOL_CALLS, toolCall)
        consumer(Refs(available = false)).consume(o.message)
        assertThat(o.nacked).isNotNull()
        assertThat(calls.rows).isEmpty()
        assertThat(bronze.rows).isEmpty()
    }

    @Test
    fun `a record whose only aggregate id IS the party is quarantined, redacted, never written`() = runBlocking<Unit> {
        // No aggregateId and no grantId: the envelope falls back to the record key. Point it at the party.
        val leaky = """{"partyId":"$party","clientId":"acme","eventType":"McpClientGrantActivated"}"""
        val keyed = Message.of(leaky).addMetadata(
            IncomingKafkaRecordMetadata(
                ConsumerRecord<Any?, String>(McpChannel.CONNECTION_EVENTS, 0, 0L, party, leaky),
                "mcp-channel-in",
            ),
        )
        consumer().consume(keyed)
        assertThat(bronze.rows).isEmpty()
        assertThat(dlq.rows.single().rawPayload).doesNotContain(party).startsWith("<redacted")
    }

    @Test
    fun `a record from a topic outside the channel is quarantined`() = runBlocking<Unit> {
        consumer().consume(Outcome("openbank.party.events", toolCall).message)
        assertThat(calls.rows).isEmpty()
        assertThat(dlq.rows).hasSize(1)
    }

    @Test
    fun `a party id is keyed only in canonical form, a non-UUID is quarantined`(): Unit = runBlocking {
        // Upper case is the same UUID: it is folded to the one canonical spelling, never a second key.
        consumer().consume(Outcome(McpChannel.TOOL_CALLS, toolCall.replace(party, party.uppercase())).message)
        assertThat(refs.created).containsExactly(party)
        listOf("not-a-uuid", "{$party}").forEach { id ->
            consumer().consume(Outcome(McpChannel.TOOL_CALLS, toolCall.replace(party, id)).message)
        }
        assertThat(refs.created).containsExactly(party)
        assertThat(calls.rows).hasSize(1)
        assertThat(dlq.rows).hasSize(2)
    }
}
