// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.messaging

import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.smallrye.reactive.messaging.kafka.Record
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Emitter
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture

class KafkaNotificationRequestPublisherTest {
    private val mapper = ObjectMapper()

    @Test
    fun `a frozen account notification carries the account number and nothing else`(): Unit = runBlocking {
        val sent = slot<Record<String, String>>()
        val emitter = mockk<Emitter<Record<String, String>>> {
            every { send(capture(sent)) } returns CompletableFuture.completedFuture(null)
        }
        val party = UUID.randomUUID()

        KafkaNotificationRequestPublisher(mapper, emitter).notifyAccountFrozen(party, "CZ-1")

        val request = mapper.readTree(sent.captured.value())
        assertThat(request.path("template").asText()).isEqualTo("ACCOUNT_FROZEN")
        assertThat(request.path("partyId").asText()).isEqualTo(party.toString())
        assertThat(request.path("variables")).isEqualTo(mapper.readTree("""{"accountNumber":"CZ-1"}"""))
    }
}
