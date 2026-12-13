// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application

import com.fasterxml.jackson.databind.ObjectMapper
import io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.common.header.internals.RecordHeader
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

/**
 * bronze_events dedupes on (aggregate_type, aggregate_id, event_id). A body with no eventId used to
 * get a random UUIDv7, so every redelivery or DLQ replay wrote a second permanent row.
 *
 * The fallback is derived only from content that is itself persisted (the masked payload), never
 * from the raw record: see the masked-field tests.
 */
class EventIdDeterminismTest {

    private val mapper = ObjectMapper()
    private val consumer = AnalyticsConsumer().apply {
        objectMapper = mapper
        clock = Clock.systemUTC()
    }

    private val topic = "openbank.sca.events"

    private fun message(raw: String, key: String? = "d-1", ceId: String? = null): Message<String> {
        val rec = ConsumerRecord<Any?, String>(topic, 3, 42L, key, raw)
        rec.headers().add(RecordHeader("ce-type", "sca.device.enrolled".toByteArray()))
        if (ceId != null) rec.headers().add(RecordHeader("ce-id", ceId.toByteArray()))
        return Message.of(raw).addMetadata(IncomingKafkaRecordMetadata(rec, "analytics-events-in"))
    }

    /** Goes through the real header extraction, as the consumer does. */
    private fun idOf(raw: String, ceId: String? = null, key: String? = "d-1"): UUID {
        val address = EventAddress.of(message(raw, key, ceId))
        return consumer.toEnvelope(mapper.readTree(raw), address).eventId
    }

    @Test
    fun `a body eventId wins over the ce-id header`() {
        val bodyId = UUID.randomUUID()
        val headerId = UUID.randomUUID()
        val raw = """{ "eventId": "$bodyId", "deviceId": "d-1" }"""

        assertThat(idOf(raw, ceId = headerId.toString())).isEqualTo(bodyId)
    }

    @Test
    fun `the ce-id header is read by EventAddress and used when the body carries no eventId`() {
        val headerId = UUID.randomUUID()
        val raw = """{ "deviceId": "d-1" }"""

        assertThat(EventAddress.of(message(raw, ceId = headerId.toString())).ceId).isEqualTo(headerId.toString())
        assertThat(idOf(raw, ceId = headerId.toString())).isEqualTo(headerId)
    }

    @Test
    fun `a non-UUID ce-id falls through to the derived id instead of failing`() {
        val raw = """{ "deviceId": "d-1" }"""

        assertThat(idOf(raw, ceId = "not-a-uuid")).isEqualTo(idOf(raw))
    }

    @Test
    fun `redelivering the same payload on the same topic yields the same id`() {
        val raw = """{ "deviceId": "d-1", "credentialId": "abc" }"""

        assertThat(idOf(raw)).isEqualTo(idOf(raw))
    }

    @Test
    fun `the derived id is a fixed literal, pinned against an independently computed digest`() {
        val raw = """{"deviceId":"d-1"}"""
        // Independent derivation: sha256 of the canonical {"e","p","v"} document, then the name UUID.
        val canonical = """{"e":"sca.device.enrolled","p":{"deviceId":"d-1"},"t":null,"v":0}"""
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val expected = UUID.nameUUIDFromBytes("openbank.analytics.event-id:$topic:$digest".toByteArray())

        assertThat(idOf(raw)).isEqualTo(expected)
    }

    @Test
    fun `the id covers the body occurredAt string, pinned against an independent digest`() {
        val raw = """{"deviceId":"d-1","occurredAt":"2026-12-01T10:00:00Z"}"""
        val canonical = """{"e":"sca.device.enrolled","p":{"deviceId":"d-1","occurredAt":"2026-12-01T10:00:00Z"},""" +
            """"t":"2026-12-01T10:00:00Z","v":0}"""
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val expected = UUID.nameUUIDFromBytes("openbank.analytics.event-id:$topic:$digest".toByteArray())

        assertThat(idOf(raw)).isEqualTo(expected)
    }

    @Test
    fun `same-session id-less events differing only in occurredAt get different ids, a redelivery does not`() {
        // Producer-shaped envelope: occurredAt sits OUTSIDE the nested payload, which is all that is
        // hashed as `p`. Only the explicit occurredAt term can tell these two apart.
        val first = """{ "eventType": "onboarding.funnel.step", "occurredAt": "2026-12-01T10:00:00Z",
            "payload": { "sessionId": "s-1", "step": "SIGN", "action": "SIGN_FAIL", "reason": "409" } }"""
        val retry = first.replace("10:00:00Z", "10:00:07Z")

        assertThat(idOf(first)).isNotEqualTo(idOf(retry))
        assertThat(idOf(first)).isEqualTo(idOf(first))
    }

    @Test
    fun `field order in the body does not change the id`() {
        assertThat(idOf("""{ "a": 1, "b": 2 }""")).isEqualTo(idOf("""{ "b": 2, "a": 1 }"""))
    }

    @Test
    fun `different payloads yield different ids`() {
        assertThat(idOf("""{ "deviceId": "d-1" }""")).isNotEqualTo(idOf("""{ "deviceId": "d-2" }"""))
    }

    @Test
    fun `the same payload on a different topic yields a different id`() {
        val raw = """{ "deviceId": "d-1" }"""
        val other = consumer.toEnvelope(
            mapper.readTree(raw),
            EventAddress.of(message(raw)).copy(topic = "openbank.documents.document.event"),
        ).eventId

        assertThat(other).isNotEqualTo(idOf(raw))
    }

    @Test
    fun `an id-less body still takes its aggregate id from the record key`() {
        val raw = """{ "note": "no identifying field" }"""
        val env = consumer.toEnvelope(mapper.readTree(raw), EventAddress.of(message(raw, key = "k-77")))

        assertThat(env.aggregateId).isEqualTo("k-77")
        assertThat(env.aggregateType).isEqualTo("SCA")
        assertThat(env.eventId).isEqualTo(idOf(raw, key = "k-77"))
    }

    @Test
    fun `main path - the id does not change when only a masked field's raw value changes`() {
        // Both local parts mask to j******e@example.com, so the STORED payload is identical.
        val a = """{ "deviceId": "d-1", "email": "john.doe@example.com" }"""
        val b = """{ "deviceId": "d-1", "email": "jack.moe@example.com" }"""
        val envA = consumer.toEnvelope(mapper.readTree(a), EventAddress.of(message(a)))
        val envB = consumer.toEnvelope(mapper.readTree(b), EventAddress.of(message(b)))

        assertThat(envA.payload).isEqualTo(envB.payload)
        assertThat(envA.payload["email"]).isEqualTo("j******e@example.com")
        assertThat(envA.eventId).isEqualTo(envB.eventId)
        // An unmasked field that changes still changes the id.
        val c = """{ "deviceId": "d-2", "email": "john.doe@example.com" }"""
        assertThat(idOf(c)).isNotEqualTo(envA.eventId)
    }

    @Test
    fun `the backfill path with no broker metadata is deterministic too`() {
        val node = mapper.readTree("""{ "deviceId": "d-1" }""")

        assertThat(consumer.toEnvelope(node).eventId).isEqualTo(consumer.toEnvelope(node).eventId)
    }
}
