// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.analytics.application.port.out.AnalyticsSink
import com.openbank.analytics.application.port.out.BackfillSource
import com.openbank.analytics.application.port.out.DeadLetterRecord
import com.openbank.analytics.application.port.out.DeadLetterSink
import com.openbank.analytics.application.port.out.IntegrityAnchor
import com.openbank.analytics.application.port.out.SchemaCatalogSource
import com.openbank.analytics.application.port.out.WormArchive
import com.openbank.libs.analytics.AnalyticsEnvelope
import com.openbank.libs.analytics.BackfillRequest
import com.openbank.libs.analytics.BackfillWindow
import com.openbank.libs.analytics.IngestSource
import com.openbank.libs.analytics.SchemaCatalog
import com.openbank.libs.analytics.SchemaKey
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/** Signed evidence stays out of every place this service writes an event body to. */
class SignedEvidenceFieldsTest {

    private class WriteFailed : RuntimeException("write failed")

    private class CapturingSink(private val failing: Boolean = false) : AnalyticsSink {
        val written = mutableListOf<AnalyticsEnvelope>()
        override suspend fun write(envelope: AnalyticsEnvelope) {
            if (failing) throw WriteFailed()
            written += envelope
        }
    }

    private class CapturingDlq : DeadLetterSink {
        val records = mutableListOf<DeadLetterRecord>()
        override suspend fun quarantine(record: DeadLetterRecord) {
            records += record
        }
    }

    private class CapturingWorm : WormArchive {
        override suspend fun seal(anchor: IntegrityAnchor) = Unit
        override suspend fun latest(): IntegrityAnchor? = null
    }

    private val mapper = ObjectMapper()
    private val sink = CapturingSink()
    private val dlq = CapturingDlq()
    private val consumer = consumerWith(sink)

    private fun consumerWith(target: AnalyticsSink) = AnalyticsConsumer().apply {
        sink = target
        deadLetters = dlq
        objectMapper = mapper
        clock = Clock.systemUTC()
    }

    private val eventId = UUID.randomUUID()
    private val challengeId = UUID.randomUUID()
    private val iban = "CZ6508000000192000145399"
    private val signature = base64("signature-bytes-over-the-payment-challenge".toByteArray())
    private val signedPayload = base64("$challengeId|APPROVED|1500.00|CZK|$iban|VS2026".toByteArray())

    private fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun decided(signature: String = this.signature): LinkedHashMap<String, Any?> = linkedMapOf(
        "signatureB64" to signature,
        "signedPayloadB64" to signedPayload,
        "eventId" to eventId.toString(),
        "eventType" to "SCA_DEVICE_DECIDED",
        "schemaVersion" to 1,
        "sourceService" to "sca-service",
        "aggregateType" to "SCA_CHALLENGE",
        "aggregateId" to challengeId.toString(),
        "actorId" to "credential-1",
        "actorType" to "DEVICE_CREDENTIAL",
        "partyId" to "party-1",
        "credentialId" to "credential-1",
        "decision" to "APPROVED",
        "occurredAt" to "2026-01-01T00:00:00Z",
        "expiresAt" to "2026-01-01T00:05:00Z",
        "challengeVersion" to 3,
    )

    private fun json(body: Any): String = mapper.writeValueAsString(body)

    /** Neither the encoded values nor the IBAN, read directly or after decoding any Base64 run. */
    private fun assertNoEvidence(text: String) {
        val decoded = Regex("[A-Za-z0-9+/]{16,}={0,2}").findAll(text)
            .mapNotNull { runCatching { String(Base64.getDecoder().decode(it.value)) }.getOrNull() }
            .joinToString("\n")
        assertThat("$text\n$decoded").doesNotContain(signature, signedPayload, iban)
    }

    private fun assertNoEvidence(envelope: AnalyticsEnvelope) = assertNoEvidence("$envelope\n${json(envelope.payload)}")

    @Test
    fun `a signed payment decision is projected without its evidence and keeps everything else`() {
        val envelope = consumer.toEnvelope(mapper.readTree(json(decided())))

        assertNoEvidence(envelope)
        assertThat(envelope.eventId).isEqualTo(eventId)
        assertThat(envelope.aggregateType).isEqualTo("SCA_CHALLENGE")
        assertThat(envelope.aggregateId).isEqualTo(challengeId.toString())
        assertThat(envelope.actorId).isEqualTo("credential-1")
        val expected = decided().apply {
            remove("signatureB64")
            remove("signedPayloadB64")
            put("schemaVersion", 1L)
            put("challengeVersion", 3L)
        }
        assertThat(envelope.payload).isEqualTo(expected)
    }

    @Test
    fun `evidence is left out when nested, in arrays and in any letter case`() {
        val body = mapOf(
            "eventId" to eventId.toString(),
            "payload" to mapOf(
                "decision" to mapOf("SIGNATUREB64" to signature, "outcome" to "APPROVED"),
                "history" to listOf(mapOf("signedpayloadb64" to signedPayload, "step" to 1)),
                "SignedPayloadB64" to mapOf("value" to signedPayload),
            ),
        )

        val envelope = consumer.toEnvelope(mapper.readTree(json(body)))

        assertNoEvidence(envelope)
        assertThat(envelope.payload).isEqualTo(
            mapOf("decision" to mapOf("outcome" to "APPROVED"), "history" to listOf(mapOf("step" to 1L))),
        )
    }

    @Test
    fun `the derived id of an event without eventId does not depend on the evidence`() {
        fun idOf(signature: String) =
            consumer.toEnvelope(mapper.readTree(json(decided(signature).apply { remove("eventId") }))).eventId

        assertThat(idOf(base64("another-signature-over-the-same-bytes".toByteArray()))).isEqualTo(idOf(signature))
    }

    @Test
    fun `a backfilled event is written without its evidence`(): Unit = runBlocking {
        val service = BackfillService().apply {
            clock = Clock.systemUTC()
            source = object : BackfillSource {
                override suspend fun read(window: BackfillWindow, request: BackfillRequest) = listOf(json(decided()))
            }
            sink = this@SignedEvidenceFieldsTest.sink
            consumer = this@SignedEvidenceFieldsTest.consumer
            objectMapper = mapper
            worm = CapturingWorm()
            chunk = Duration.ofDays(1)
        }

        service.run(
            BackfillRequest(
                source = IngestSource.BACKFILL,
                from = Instant.parse("2026-01-01T00:00:00Z"),
                to = Instant.parse("2026-01-01T01:00:00Z"),
                reason = "replay",
                requestedBy = "ops-1",
            ),
        )

        assertNoEvidence(sink.written.single())
    }

    @Test
    fun `an event quarantined by schema governance keeps its body except the evidence`(): Unit = runBlocking {
        consumer.schemaGovernance = SchemaGovernance().apply {
            catalogSource = object : SchemaCatalogSource {
                override fun load() = SchemaCatalog(setOf(SchemaKey("account.opened", 1)))
            }
            strict = true
            init()
        }

        consumer.consume(Message.of(json(decided())))

        assertThat(sink.written).isEmpty()
        val stored = dlq.records.single().rawPayload
        assertNoEvidence(stored)
        assertThat(mapper.readTree(stored)).isEqualTo(
            mapper.readTree(json(decided().apply { keys.removeAll(setOf("signatureB64", "signedPayloadB64")) })),
        )
    }

    @Test
    fun `an event quarantined for a missing party is stored without evidence`(): Unit = runBlocking {
        val body = decided().apply {
            put("eventType", "AccountCreated")
            remove("partyId")
        }

        consumer.consume(Message.of(json(body)))

        assertNoEvidence(dlq.records.single().rawPayload)
    }

    @Test
    fun `an unparseable body naming evidence is withheld from quarantine and log`(): Unit = runBlocking {
        val log = capturingLog {
            consumer.consume(Message.of(json(decided()).dropLast(1)))
        }

        val record = dlq.records.single()
        assertNoEvidence(record.toString())
        assertThat(log).contains("Quarantining un-projectable")
        assertNoEvidence(log)
        // The hash still identifies the delivered body, so withheld bodies do not collapse into one row.
        consumer.consume(Message.of(json(decided("b3RoZXI=")).dropLast(1)))
        assertThat(dlq.records.map { it.contentHash }).doesNotHaveDuplicates()
    }

    @Test
    fun `a failed write does not log the evidence`(): Unit = runBlocking {
        val log = capturingLog {
            consumerWith(CapturingSink(failing = true)).consume(Message.of(json(decided())))
        }

        assertThat(log).contains("Bronze write failed").contains(eventId.toString())
        assertNoEvidence(log)
    }

    @Test
    fun `an unrelated event is projected and quarantined unchanged`(): Unit = runBlocking {
        val raw = """{"eventId":"$eventId", "eventType":"AccountCreated","amount":10.50,"signature":"kept","n":{"a":[1]}}"""

        assertThat(consumer.toEnvelope(mapper.readTree(raw)).payload).isEqualTo(
            mapOf(
                "eventId" to eventId.toString(),
                "eventType" to "AccountCreated",
                "amount" to 10.5,
                "signature" to "kept",
                "n" to mapOf("a" to listOf(1L)),
            ),
        )
        consumer.consume(Message.of(raw))
        assertThat(dlq.records.single().rawPayload).isEqualTo(raw)
    }

    private suspend fun capturingLog(block: suspend () -> Unit): String {
        val lines = StringBuilder()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                lines.appendLine("${record.message} ${record.parameters?.toList()} ${record.thrown}")
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger(AnalyticsConsumer::class.java.name)
        logger.addHandler(handler)
        try {
            block()
        } finally {
            logger.removeHandler(handler)
        }
        return lines.toString()
    }
}
