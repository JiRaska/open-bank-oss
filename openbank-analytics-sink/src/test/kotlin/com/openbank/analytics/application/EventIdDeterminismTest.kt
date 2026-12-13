// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

/**
 * bronze_events dedupes on (aggregate_type, aggregate_id, event_id). A body with no eventId used to
 * get a random UUIDv7, so every redelivery or DLQ replay wrote a second permanent row.
 */
class EventIdDeterminismTest {

    private val mapper = ObjectMapper()
    private val consumer = AnalyticsConsumer().apply {
        objectMapper = mapper
        clock = Clock.systemUTC()
    }

    private val topic = "openbank.sca.events"

    private fun addressFor(raw: String, ceId: String? = null) = EventAddress(
        topic = topic,
        key = "d-1",
        ceType = "sca.device.enrolled",
        ceId = ceId,
        payloadHash = EventAddress.sha256Hex(raw),
    )

    private fun idOf(raw: String, ceId: String? = null): UUID =
        consumer.toEnvelope(mapper.readTree(raw), addressFor(raw, ceId)).eventId

    @Test
    fun `a body eventId wins over the ce-id header`() {
        val bodyId = UUID.randomUUID()
        val headerId = UUID.randomUUID()
        val raw = """{ "eventId": "$bodyId", "deviceId": "d-1" }"""

        assertThat(idOf(raw, ceId = headerId.toString())).isEqualTo(bodyId)
    }

    @Test
    fun `the ce-id header is used when the body carries no eventId`() {
        val headerId = UUID.randomUUID()
        val raw = """{ "deviceId": "d-1" }"""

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
    fun `different payloads yield different ids`() {
        val a = idOf("""{ "deviceId": "d-1" }""")
        val b = idOf("""{ "deviceId": "d-2" }""")

        assertThat(a).isNotEqualTo(b)
    }

    @Test
    fun `the same payload on a different topic yields a different id`() {
        val raw = """{ "deviceId": "d-1" }"""
        val other = consumer.toEnvelope(
            mapper.readTree(raw),
            addressFor(raw).copy(topic = "openbank.documents.document.event"),
        ).eventId

        assertThat(other).isNotEqualTo(idOf(raw))
    }

    @Test
    fun `the backfill path with no broker metadata is deterministic too`() {
        val node = mapper.readTree("""{ "deviceId": "d-1" }""")

        assertThat(consumer.toEnvelope(node).eventId).isEqualTo(consumer.toEnvelope(node).eventId)
    }
}
