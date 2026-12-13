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
import java.io.IOException
import java.time.Clock
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

class McpChannelConsumerTest {
    private val mapper: ObjectMapper = jacksonObjectMapper().findAndRegisterModules()
    private val party = "7f9c2ba4-e88f-4c1a-9c55-3b0f1d2e4a61"

    private class Refs(
        override val available: Boolean = true,
        val erased: Set<String> = emptySet(),
        private val failures: Int = 0,
    ) : PartyRefDeriver {
        val created = mutableListOf<String>()
        var attempts = 0
        override suspend fun deriveOrCreate(partyId: String): String? {
            attempts++
            if (attempts <= failures) throw IOException("vault unavailable")
            if (partyId in erased) return null
            created += partyId
            return "0123456789abcdef".repeat(4)
        }
        override suspend fun deriveExisting(partyId: String): String? = null
        override fun evict(partyId: String) = Unit
    }

    private class Calls(private val failures: Int = 0) : McpToolCallSink {
        val rows = mutableListOf<McpToolCallRow>()
        var attempts = 0
        override val durable = true
        override suspend fun write(rows: List<McpToolCallRow>) {
            attempts++
            if (attempts <= failures) throw IOException("clickhouse unavailable")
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

    private fun consumer(r: PartyRefDeriver = refs, sink: McpToolCallSink = calls) = McpChannelConsumer().apply {
        partyRefs = r
        toolCalls = sink
        this.sink = bronze
        deadLetters = dlq
        objectMapper = mapper
        clock = Clock.systemUTC()
        envelopes = AnalyticsConsumer().apply {
            objectMapper = mapper
            clock = Clock.systemUTC()
        }
    }

    private val toolCall = """{"schemaVersion":1,"eventId":"0193a6f0-0000-7000-8000-000000000001",
        "occurredAt":"2026-12-01T10:00:00Z","channel":"customer","clientId":"acme","partyId":"$party",
        "tool":"accounts.list","capability":"accounts:read","outcome":"SUCCESS","reason":null,
        "latencyMs":120,"responseBytes":2048,"synthetic":false}"""

    private val proposal = """{"eventId":"0193a6f0-0000-7000-8000-0000000000cc",
        "aggregateId":"0193a6f0-0000-7000-8000-0000000000aa","partyId":"$party",
        "grantId":"0193a6f0-0000-7000-8000-0000000000bb","mcpClientId":"acme","status":"PENDING","revision":1,
        "operationType":"OWN_ACCOUNT_TRANSFER","amount":"1500.00","currency":"CZK","payloadSha256":"abc",
        "executedPaymentId":null,"resourceId":"account","eventType":"PaymentProposalCreated",
        "occurredAt":"2026-12-01T10:00:00Z","aggregateType":"PaymentProposal","version":1}"""

    @Test
    fun `an exact v1 tool call lands under a ref, never in bronze`(): Unit = runBlocking {
        val outcome = Outcome(McpChannel.TOOL_CALLS, toolCall)
        consumer().consume(outcome.message)
        assertThat(outcome.acked).isTrue()
        assertThat(bronze.rows).isEmpty()
        val row = calls.rows.single()
        assertThat(row.partyRef).isEqualTo("0123456789abcdef".repeat(4))
        assertThat(mapper.writeValueAsString(row)).doesNotContain(party)
        assertThat(row.tool).isEqualTo("accounts.list")
        assertThat(row.synthetic).isFalse()
    }

    @Test
    fun `synthetic transport OR body taint is fail to real`(): Unit = runBlocking {
        consumer().consume(Outcome(McpChannel.TOOL_CALLS, toolCall, synthetic = true).message)
        assertThat(calls.rows.single().synthetic).isTrue()
        val bodyTainted = toolCall.replace("\"synthetic\":false", "\"synthetic\":true")
        consumer().consume(Outcome(McpChannel.TOOL_CALLS, bodyTainted).message)
        assertThat(calls.rows.last().synthetic).isTrue()
    }

    @Test
    fun `proposal bronze is minimised and raw party amount hashes and join ids do not survive`(): Unit = runBlocking {
        val outcome = Outcome(McpChannel.PROPOSAL_EVENTS, proposal)
        consumer().consume(outcome.message)
        assertThat(outcome.acked).isTrue()
        val envelope = bronze.rows.single()
        assertThat(envelope.aggregateType).isEqualTo(McpChannel.PROPOSAL_AGGREGATE)
        assertThat(envelope.payload).containsKey("partyRef")
            .doesNotContainKeys("partyId", "amount", "payloadSha256", "executedPaymentId", "resourceId")
        assertThat(mapper.writeValueAsString(envelope)).doesNotContain(party)
    }

    @Test
    fun `an erased party is still ingested but linked to nobody`(): Unit = runBlocking {
        consumer(Refs(erased = setOf(party))).consume(Outcome(McpChannel.TOOL_CALLS, toolCall).message)
        assertThat(calls.rows.single().partyRef).isNull()
    }

    @Test
    fun `malformed and superseded facts are quarantined redacted and acked without sink calls`(): Unit = runBlocking {
        val malformed = listOf(
            toolCall.replace("\"eventId\":\"0193a6f0-0000-7000-8000-000000000001\",", ""),
            toolCall.replace("\"synthetic\":false", "\"synthetic\":false,\"pageCount\":2"),
            toolCall.replace("\"outcome\":\"SUCCESS\"", "\"outcome\":\"ERROR\""),
            toolCall.replace("\"occurredAt\":\"2026-12-01T10:00:00Z\"", "\"occurredAt\":\"yesterday\""),
            toolCall.replace("\"synthetic\":false", "\"synthetic\":false,\"arguments\":{\"iban\":\"CZ65-secret\"}"),
        )
        malformed.forEach { payload ->
            val outcome = Outcome(McpChannel.TOOL_CALLS, payload)
            consumer().consume(outcome.message)
            assertThat(outcome.acked).isTrue()
            assertThat(outcome.nacked).isNull()
        }
        assertThat(calls.rows).isEmpty()
        assertThat(dlq.rows).hasSize(malformed.size)
        dlq.rows.forEach {
            assertThat(it.rawPayload).startsWith("<redacted").doesNotContain(party, "CZ65-secret")
        }
    }

    @Test
    fun `transient vault and clickhouse failures retry then succeed`(): Unit = runBlocking {
        val retryRefs = Refs(failures = 1)
        val retryCalls = Calls(failures = 1)
        val outcome = Outcome(McpChannel.TOOL_CALLS, toolCall)
        consumer(retryRefs, retryCalls).consume(outcome.message)
        assertThat(outcome.acked).isTrue()
        assertThat(retryRefs.attempts).isEqualTo(2)
        assertThat(retryCalls.attempts).isEqualTo(2)
        assertThat(retryCalls.rows).hasSize(1)
    }

    @Test
    fun `persistent dependency failure nacks after bounded retries and writes no partial row`(): Unit = runBlocking {
        val retryCalls = Calls(failures = 3)
        val outcome = Outcome(McpChannel.TOOL_CALLS, toolCall)
        consumer(refs, retryCalls).consume(outcome.message)
        assertThat(outcome.nacked).isInstanceOf(IOException::class.java)
        assertThat(outcome.acked).isFalse()
        assertThat(retryCalls.attempts).isEqualTo(3)
        assertThat(retryCalls.rows).isEmpty()
        assertThat(dlq.rows).isEmpty()
    }

    @Test
    fun `with no key holder the channel nacks and writes nothing`(): Unit = runBlocking {
        val outcome = Outcome(McpChannel.TOOL_CALLS, toolCall)
        consumer(Refs(available = false)).consume(outcome.message)
        assertThat(outcome.nacked).isNotNull()
        assertThat(calls.rows).isEmpty()
        assertThat(bronze.rows).isEmpty()
    }

    @Test
    fun `a leaky lifecycle record is quarantined and redacted`(): Unit = runBlocking {
        val leaky = """{"partyId":"$party","clientId":"acme","eventType":"McpClientGrantActivated"}"""
        val record = ConsumerRecord<Any?, String>(McpChannel.CONNECTION_EVENTS, 0, 0L, party, leaky)
        val keyed = Message.of(leaky).addMetadata(IncomingKafkaRecordMetadata(record, "mcp-channel-in"))
        consumer().consume(keyed)
        assertThat(bronze.rows).isEmpty()
        assertThat(dlq.rows.single().rawPayload).doesNotContain(party).startsWith("<redacted")
    }

    @Test
    fun `party UUID spelling is canonical and foreign topics are quarantined`(): Unit = runBlocking {
        consumer().consume(Outcome(McpChannel.TOOL_CALLS, toolCall.replace(party, party.uppercase())).message)
        assertThat(refs.created).containsExactly(party)
        consumer().consume(Outcome(McpChannel.TOOL_CALLS, toolCall.replace(party, "not-a-uuid")).message)
        consumer().consume(Outcome("openbank.party.events", toolCall).message)
        assertThat(calls.rows).hasSize(1)
        assertThat(dlq.rows).hasSize(2)
    }

    @Test
    fun `an id-less proposal event keeps the same event id when only the raw party id changes`(): Unit = runBlocking {
        val idless = proposal.replace(Regex("\"eventId\":\"[^\"]+\","), "")
        val otherParty = "11111111-2222-4333-8444-555555555555"
        val a = Outcome(McpChannel.PROPOSAL_EVENTS, idless)
        val b = Outcome(McpChannel.PROPOSAL_EVENTS, idless.replace(party, otherParty))
        consumer().consume(a.message)
        consumer().consume(b.message)

        val (rowA, rowB) = bronze.rows
        assertThat(a.acked && b.acked).isTrue()
        // Minimisation keeps the rest of the stored payload equal; only the raw party id differed.
        assertThat(rowA.payload).isEqualTo(rowB.payload)
        assertThat(rowA.eventId).isEqualTo(rowB.eventId)
        assertThat(mapper.writeValueAsString(bronze.rows)).doesNotContain(party).doesNotContain(otherParty)
    }
}
