// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.client

import jakarta.ws.rs.core.MultivaluedHashMap
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class CallerBearerClientHeadersFactoryTest {
    private val factory = CallerBearerClientHeadersFactory()

    @Test
    fun `forwards only the inbound bearer and never a configured credential`() {
        val incoming = MultivaluedHashMap<String, String>().apply {
            add("authorization", "Bearer officer-token")
            add("Cookie", "must-not-escape")
        }
        val outgoing = MultivaluedHashMap<String, String>().apply {
            add("Authorization", "Bearer service-token")
            add("X-Trace", "trace-id")
        }

        val result = factory.update(incoming, outgoing)

        assertThat(result.getFirst("Authorization")).isEqualTo("Bearer officer-token")
        assertThat(result.getFirst("X-Trace")).isEqualTo("trace-id")
        assertThat(result).doesNotContainKey("Cookie")
    }

    @Test
    fun `does not invent authorization when the caller has none`() {
        val result = factory.update(
            MultivaluedHashMap(),
            MultivaluedHashMap<String, String>().apply {
                add("Authorization", "Bearer service-token")
            },
        )
        assertThat(result.keys).noneMatch { it.equals("Authorization", ignoreCase = true) }
    }
}
