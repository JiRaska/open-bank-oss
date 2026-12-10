// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.analytics.application.port.out.AnalyticsSink
import com.openbank.analytics.application.port.out.CryptoErasure
import com.openbank.analytics.application.port.out.DeadLetterRecord
import com.openbank.analytics.application.port.out.DeadLetterSink
import com.openbank.analytics.infrastructure.mcp.InMemoryErasedSubjects
import com.openbank.analytics.infrastructure.mcp.UnavailablePartyRefDeriver
import com.openbank.libs.analytics.AggregateKey
import com.openbank.libs.analytics.AnalyticsEnvelope
import io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata
import kotlinx.coroutines.runBlocking
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.Test
import java.time.Clock

/**
 * Security-review finding 1 on #18007: a crypto-shred is irreversible, and `eventType` is a body field
 * any producer can write. Only party-service's own topic may trigger one.
 */
class AnalyticsConsumerPartyErasureTest {

    private val party = "7f9c2ba4-e88f-4c1a-9c55-3b0f1d2e4a61"
    private val body = """{"eventType":"PARTY_ERASED","partyId":"$party",""" +
        """"aggregateId":"$party","occurredAt":"2026-12-01T10:00:00Z"}"""
    private val shredded = mutableListOf<AggregateKey>()

    private fun consumer() = AnalyticsConsumer().apply {
        objectMapper = jacksonObjectMapper()
        clock = Clock.systemUTC()
        sink = object : AnalyticsSink {
            override suspend fun write(envelope: AnalyticsEnvelope) = Unit
        }
        deadLetters = object : DeadLetterSink {
            override suspend fun quarantine(record: DeadLetterRecord) = Unit
        }
        partyErasure = McpPartyErasure().apply {
            erasureService = ErasureService().apply {
                clock = Clock.systemUTC()
                erasedSubjects = InMemoryErasedSubjects()
                partyRefs = UnavailablePartyRefDeriver()
                cryptoErasure = object : CryptoErasure {
                    override suspend fun erase(key: AggregateKey): Long {
                        shredded += key
                        return 1
                    }
                }
            }
        }
    }

    private fun on(topic: String): Message<String> = Message.of(body)
        .addMetadata(
            IncomingKafkaRecordMetadata(ConsumerRecord<Any?, String>(topic, 0, 0L, party, body), "analytics-events-in"),
        )

    @Test
    fun `PARTY_ERASED on the party topic shreds the MCP pseudonym key`() = runBlocking<Unit> {
        consumer().consume(on("openbank.party.events"))
        assertThat(shredded).containsExactly(AggregateKey("MCP_PARTY", party))
    }

    @Test
    fun `a PARTY_ERASED body on any other topic shreds nothing`() = runBlocking<Unit> {
        listOf("openbank.kyc.events", "openbank.feedback.events", "openbank.onboarding.funnel.events").forEach {
            consumer().consume(on(it))
        }
        consumer().consume(Message.of(body)) // no broker metadata at all
        assertThat(shredded).isEmpty()
    }
}
