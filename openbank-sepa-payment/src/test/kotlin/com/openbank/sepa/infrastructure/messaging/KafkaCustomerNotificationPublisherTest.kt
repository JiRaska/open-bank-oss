// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.messaging

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.smallrye.reactive.messaging.kafka.Record
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.reactive.messaging.Emitter
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CompletableFuture

class KafkaCustomerNotificationPublisherTest {
    private val emitter = mockk<Emitter<Record<String, String>>>()
    private val publisher = KafkaCustomerNotificationPublisher(jacksonObjectMapper(), emitter)
    private val payment = UUID.randomUUID()
    private val party = UUID.randomUUID()

    private fun publish(): Unit = runBlocking {
        publisher.notifyPaymentFailed(payment, party, BigDecimal("42.50"), "EUR", "of a technical problem")
    }

    @Test
    fun `the request has notification-service's shape and is deduplicated by the payment`() {
        val sent = slot<Record<String, String>>()
        every { emitter.send(capture(sent)) } returns CompletableFuture.completedFuture(null)

        publish()

        assertThat(sent.captured.key()).isEqualTo(party.toString())
        val json = jacksonObjectMapper().readTree(sent.captured.value())
        assertThat(json["template"].asText()).isEqualTo("TRANSACTION_FAILED")
        assertThat(json["channel"].asText()).isEqualTo("PUSH")
        assertThat(json["deduplicationKey"].asText()).isEqualTo(payment.toString())
        assertThat(json["variables"].fieldNames().asSequence().toSet()).isEqualTo(setOf("amount", "currency", "reason"))
    }

    @Test
    fun `a failed publish is not reported as delivered`() {
        every { emitter.send(any<Record<String, String>>()) } returns
            CompletableFuture.failedFuture(IllegalStateException("no broker"))

        assertThatThrownBy { publish() }.hasMessageContaining("no broker")
    }
}
