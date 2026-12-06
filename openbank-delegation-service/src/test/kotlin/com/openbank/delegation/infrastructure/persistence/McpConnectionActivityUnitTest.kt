// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.persistence

import com.openbank.delegation.infrastructure.persistence.repository.McpClientDisplayNames
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectionActivityStore.Cursor
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Optional

class McpConnectionActivityUnitTest {
    @Test
    fun `a cursor round-trips at microsecond precision`() {
        val at = Instant.parse("2026-12-02T10:11:12.123456Z")
        assertThat(Cursor.decode(Cursor(at, 42).encode())).isEqualTo(Cursor(at, 42))
    }

    @Test
    fun `anything the store did not mint is rejected`() {
        val enc = { t: String -> java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(t.toByteArray()) }
        listOf(enc("v1:-9223372036854775808:1"), enc("v1:9223372036854775807:1"), enc("v1:-1:1")).forEach {
            assertThatThrownBy { Cursor.decode(it) }.isInstanceOf(IllegalArgumentException::class.java)
        }
        listOf("", "x", "djI6MTox", "djE6YWJjOjE", "djE6MTow", "a".repeat(65)).forEach {
            assertThatThrownBy { Cursor.decode(it) }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `display names are a boot gate, not a lazy bean`() {
        // Without @Startup a malformed list would only fail the first activation, after a green deploy.
        assertThat(
            McpClientDisplayNames::class.java.isAnnotationPresent(io.quarkus.runtime.Startup::class.java),
        ).isTrue()
        assertThatThrownBy { McpClientDisplayNames(Optional.of(listOf("broken"))) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `display names parse strictly and default to none`() {
        val names = McpClientDisplayNames(Optional.of(listOf("mcp-hosted-reference=Reference Assistant")))
        assertThat(names.of("mcp-hosted-reference")).isEqualTo("Reference Assistant")
        assertThat(names.of("other")).isNull()
        assertThat(McpClientDisplayNames(Optional.empty()).of("mcp-hosted-reference")).isNull()
        listOf("no-separator", "=Name", "client=", "client=<script>").forEach {
            assertThatThrownBy { McpClientDisplayNames.parse(listOf(it)) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }
}
