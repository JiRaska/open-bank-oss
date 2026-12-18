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
import io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata
import kotlinx.coroutines.runBlocking
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.common.header.internals.RecordHeader
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.security.MessageDigest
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

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun strictGovernance() = SchemaGovernance().apply {
        catalogSource = object : SchemaCatalogSource {
            override fun load() = SchemaCatalog(setOf(SchemaKey("account.opened", 1)))
        }
        strict = true
        init()
    }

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
        consumer.schemaGovernance = strictGovernance()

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

    private fun delivered(body: String, offset: Long = 42L, ceId: String? = null): Message<String> {
        val rec = ConsumerRecord<Any?, String>("openbank.sca.events", 3, offset, "key-1", body)
        if (ceId != null) rec.headers().add(RecordHeader("ce-id", ceId.toByteArray()))
        return Message.of(body).addMetadata(IncomingKafkaRecordMetadata(rec, "analytics-events-in"))
    }

    @Test
    fun `a body that cannot be parsed is quarantined by its address and size only`(): Unit = runBlocking {
        val broken = json(decided()).dropLast(1)

        val log = capturingLog { consumer.consume(delivered(broken)) }

        val record = dlq.records.single()
        assertThat(record.rawPayload)
            .isEqualTo("<withheld: topic=openbank.sca.events partition=3 offset=42 bytes=${broken.length}>")
        assertThat(record.error).isEqualTo("JsonEOFException at line 1, column ${broken.length + 1}")
        assertThat(log).contains("Quarantining un-projectable", "offset=42")
        assertNoEvidence("$record$log")
    }

    @Test
    fun `the token a body is broken at reaches neither the quarantine row nor the log`(): Unit = runBlocking {
        listOf("""{"signatureB64": $signature}""", """{"iban": $iban}""", iban).forEach { broken ->
            val log = capturingLog { consumer.consume(delivered(broken)) }

            assertThat(log).contains("JsonParseException at line 1")
            assertNoEvidence("${dlq.records.last()}$log")
        }
    }

    @Test
    fun `an escaped field name is the same field, in a broken body too`(): Unit = runBlocking {
        val escaped = """{"eventType":"X","\u0073ignatureB64":"$signature","signedPayload\u004264":"$signedPayload"}"""
        assertThat(mapper.readTree(escaped).fieldNames().asSequence().toList())
            .containsExactly("eventType", "signatureB64", "signedPayloadB64")
        consumer.schemaGovernance = strictGovernance()

        consumer.consume(delivered(escaped))
        consumer.consume(delivered(escaped.dropLast(1)))

        assertThat(dlq.records.first().rawPayload).isEqualTo("""{"eventType":"X"}""")
        assertThat(dlq.records).hasSize(2).allSatisfy { assertNoEvidence(it.toString()) }
    }

    @Test
    fun `a redelivered record keeps its quarantine hash, another record gets its own`(): Unit = runBlocking {
        val broken = json(decided()).dropLast(1)

        listOf(42L, 42L, 43L).forEach { consumer.consume(delivered(broken, offset = it)) }

        val (first, again, other) = dlq.records.map { it.contentHash }
        assertThat(again).isEqualTo(first)
        assertThat(other).isNotEqualTo(first)
        assertThat(first).isNotEqualTo(sha256(broken))
    }

    @Test
    fun `a body followed by other text is quarantined by its address`(): Unit = runBlocking {
        consumer.schemaGovernance = strictGovernance()

        listOf(42L, 43L).forEach { consumer.consume(delivered(json(decided() - "signatureB64") + json(decided()), it)) }

        assertThat(dlq.records.map { it.rawPayload }).allSatisfy { assertThat(it).startsWith("<withheld: topic=") }
        assertThat(dlq.records.map { it.contentHash }).doesNotHaveDuplicates()
        assertNoEvidence(dlq.records.toString())
    }

    @Test
    fun `the quarantine hash is taken over the stored body`(): Unit = runBlocking {
        consumer.schemaGovernance = strictGovernance()

        consumer.consume(delivered(json(decided())))

        val record = dlq.records.single()
        assertThat(record.contentHash).isEqualTo(sha256(record.rawPayload))
    }

    @Test
    fun `an id supplied in the body or the ce-id header is the same with and without evidence`() {
        val headerId = UUID.randomUUID()
        fun idOf(body: Map<String, Any?>): UUID {
            val raw = json(body)
            val address = EventAddress.of(delivered(raw, ceId = headerId.toString()))
            return consumer.toEnvelope(mapper.readTree(raw), address).eventId
        }
        val evidence = setOf("signatureB64", "signedPayloadB64")

        assertThat(idOf(decided())).isEqualTo(eventId)
        assertThat(idOf(decided() - evidence)).isEqualTo(eventId)
        assertThat(idOf(decided() - "eventId")).isEqualTo(headerId)
        assertThat(idOf(decided() - "eventId" - evidence)).isEqualTo(headerId)
    }

    @Test
    fun `JSON inside a string value follows the same rules`() {
        val inner = """{"signatureB64":"$signature","iban":"$iban","amount":1500.00,"step":1}"""
        val body = mapOf(
            "eventId" to eventId.toString(),
            "object" to inner,
            "array" to "[$inner]",
            "twice" to json(mapOf("again" to inner)),
            "quoted" to json(inner),
        )

        val payload = consumer.toEnvelope(mapper.readTree(json(body))).payload

        val expected = """{"iban":"CZ65****************5399","amount":1500.00,"step":1}"""
        assertThat(payload).isEqualTo(
            mapOf(
                "eventId" to eventId.toString(),
                "object" to expected,
                "array" to "[$expected]",
                "twice" to json(mapOf("again" to expected)),
                "quoted" to json(expected),
            ),
        )
    }

    @Test
    fun `JSON inside a string value is cleaned in a quarantined body, otherwise unmasked`(): Unit = runBlocking {
        consumer.schemaGovernance = strictGovernance()

        consumer.consume(delivered(json(decided().apply { put("evidence", json(decided())) })))

        val stored = dlq.records.single().rawPayload
        assertNoEvidence(stored)
        assertThat(mapper.readTree(mapper.readTree(stored)["evidence"].asText())["decision"].asText())
            .isEqualTo("APPROVED")
    }

    @Test
    fun `a value that only looks like JSON stays as it is`() {
        val lookalikes = mapOf(
            "a" to "{not json}",
            "a2" to "{company} see the name on the invoice",
            "b" to "[1] see the note",
            "c" to "\"Acme\" Ltd",
            "d" to "{\"open\":",
            "e" to "[",
            "f" to "42",
            "g" to "",
        )

        assertThat(consumer.toEnvelope(mapper.readTree(json(lookalikes))).payload).isEqualTo(lookalikes)
    }

    private val withheld = "<withheld: embedded value could not be projected>"

    @Test
    fun `an embedded value that does not parse is withheld when it names a field the rules apply to`() {
        val bodies = mapOf(
            "truncated" to """{"decision":"APPROVED","signatureB64":"$signature""",
            "escaped" to """{"decision":"APPROVED","\u0073ignatureB64":"$signature""",
            "escapedTwice" to """{"n":"{\\\"\\\\u0073ignatureB64\\\":\\\"$signature""",
            "prefixed" to """evidence: {"signatureB64":"$signature"}""",
            "pii" to """{"decision":"APPROVED","iban" : "$iban""",
            "escapedPii" to """{"\u0069ban":"$iban""",
        )

        val envelope = consumer.toEnvelope(mapper.readTree(json(bodies + ("step" to "kept"))))

        assertNoEvidence(envelope)
        assertThat(envelope.payload).isEqualTo(bodies.mapValues { withheld } + ("step" to "kept"))
    }

    @Test
    fun `an escape still unresolved after the last round is withheld`() {
        val wrapped = (1..6).fold("""{"\\u0073ignatureB64":"$signature""") { text, _ -> text.replace("\\", "\\u005c") }

        assertThat(consumer.toEnvelope(mapper.readTree(json(mapOf("v" to wrapped)))).payload)
            .isEqualTo(mapOf("v" to withheld))
    }

    @Test
    fun `the longest value is checked in one pass per round`() {
        val longest = PayloadMasker.MAX_EMBEDDED_CHARS
        val values = listOf(
            "\\".repeat(longest),
            "{" + "\\".repeat(longest - 1),
            "\\u".repeat(longest / 2),
            "\\" + "u".repeat(longest - 1),
        )

        // Milliseconds when linear. A scan that restarts at every position takes minutes for one value.
        values.forEach { value ->
            val node = mapper.readTree(json(mapOf("v" to value)))
            assertTimeoutPreemptively(Duration.ofSeconds(30)) { consumer.toEnvelope(node) }
        }
    }

    @Test
    fun `the length bound holds for the stored value too`() {
        // Masking turns each `a` into `a.`, so the value is within the bound only as received.
        val received = json(List(PayloadMasker.MAX_EMBEDDED_CHARS / 13) { mapOf("name" to "a") })
        assertThat(received.length).isLessThanOrEqualTo(PayloadMasker.MAX_EMBEDDED_CHARS)

        assertThat(consumer.toEnvelope(mapper.readTree(json(mapOf("v" to received)))).payload)
            .isEqualTo(mapOf("v" to withheld))
    }

    @Test
    fun `text that only mentions evidence costs that one value, not the event`(): Unit = runBlocking {
        val body = mapOf("eventId" to "$eventId", "note" to "see signatureB64 in the record", "step" to "kept")
        val expected = body + ("note" to withheld)

        consumer.consume(delivered(json(body)))
        consumer.schemaGovernance = strictGovernance()
        consumer.consume(delivered(json(body)))

        assertThat(sink.written.single().payload).isEqualTo(expected)
        assertThat(dlq.records.single().rawPayload).isEqualTo(json(expected))
    }

    @Test
    fun `a field whose name contains an evidence name is left out`() {
        val body = mapOf("deviceSignatureB64" to signature, "step" to "kept")

        assertThat(consumer.toEnvelope(mapper.readTree(json(body))).payload).isEqualTo(mapOf("step" to "kept"))
    }

    @Test
    fun `embedded JSON over the depth or size limit is withheld`() {
        fun nested(levels: Int): String =
            (1..levels).fold("""{"signatureB64":"$signature"}""") { inner, _ -> json(mapOf("n" to inner)) }
        val large = json(mapOf("signatureB64" to signature, "pad" to "x".repeat(262_144)))

        listOf(nested(8), large).forEach { value ->
            val envelope = consumer.toEnvelope(mapper.readTree(json(mapOf("value" to value))))
            assertNoEvidence(envelope)
            assertThat(json(envelope.payload)).contains("withheld: embedded value could not be projected")
        }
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
        val raw = """{"eventId":"$eventId","eventType":"AccountCreated","amount":10.50,"signature":"k","n":{"a":[1]}}"""

        assertThat(consumer.toEnvelope(mapper.readTree(raw)).payload).isEqualTo(
            mapOf(
                "eventId" to eventId.toString(),
                "eventType" to "AccountCreated",
                "amount" to 10.5,
                "signature" to "k",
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
