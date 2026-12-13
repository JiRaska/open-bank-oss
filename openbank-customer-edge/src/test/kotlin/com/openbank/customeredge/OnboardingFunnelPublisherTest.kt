// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.onboarding.OnboardingFunnelPublisher
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.smallrye.reactive.messaging.kafka.Record
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Emitter
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * The funnel body used to carry no eventId and no ce-id, so analytics-sink minted a random id and a
 * redelivery landed a second bronze row. The publisher now stamps one per event.
 */
class OnboardingFunnelPublisherTest {

    private val emitter = mockk<Emitter<Record<String, String>>>()
    private val mapper = ObjectMapper()
    private val clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC)
    private val session = "11111111-2222-4333-8444-555555555555"

    private fun publisher() = OnboardingFunnelPublisher(mapper, emitter, clock, SimpleMeterRegistry())

    @Test
    fun `stamps a UUID eventId minted per event and fixed in the body that is sent`() {
        val records = mutableListOf<Record<String, String>>()
        every { emitter.send(capture(records)) } returns CompletableFuture.completedFuture(null)

        // Two SIGN_FAIL events in one session with identical content are still two events.
        publisher().emit(session, "SIGN", "SIGN_FAIL", mapOf("reason" to "409"))
        publisher().emit(session, "SIGN", "SIGN_FAIL", mapOf("reason" to "409"))

        val ids = records.map { mapper.readTree(it.value())["eventId"].asText() }
        ids.forEach { assertThat(UUID.fromString(it).toString()).isEqualTo(it) }
        assertThat(ids[0]).isNotEqualTo(ids[1])
        assertThat(mapper.readTree(records[0].value())["eventId"].asText()).isEqualTo(ids[0])
        assertThat(records[0].key()).isEqualTo(session)
    }
}
