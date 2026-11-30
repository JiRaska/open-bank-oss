// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.api.error

import io.micrometer.core.instrument.Metrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import jakarta.ws.rs.core.MediaType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CancellationException

/** ADR-0326 phase C: unsafe generic responses become safe 500s only after a service opts in. */
class GenericJdkMapperDemotionTest {

    private val registry = SimpleMeterRegistry()

    @BeforeEach
    fun addRegistry() {
        Metrics.addRegistry(registry)
    }

    @AfterEach
    fun removeRegistry() {
        Metrics.removeRegistry(registry)
    }

    private fun fired(mapped: String, thrown: String, status: String): Double =
        registry.find(ApiErrorMetrics.GENERIC_MAPPER_FIRED)
            .tag("mapped", mapped).tag("thrown", thrown).tag("status", status).counter()?.count() ?: 0.0

    @Test
    fun `flag defaults off and preserves the legacy response`() {
        val response = IllegalArgumentExceptionMapper().toResponse(IllegalArgumentException("bad input"))

        assertThat(response.status).isEqualTo(400)
        assertThat(response.mediaType).isNull()
        assertThat((response.entity as ApiError).message).isEqualTo("bad input")
    }

    @Test
    fun `opt-in demotes all three mappers and counts the actual 500`() {
        val responses = listOf(
            IllegalArgumentExceptionMapper().apply { demoteGenericJdkMappers = true }
                .toResponse(IllegalArgumentException("secret argument")),
            IllegalStateExceptionMapper().apply { demoteGenericJdkMappers = true }
                .toResponse(IllegalStateException("secret state")),
            NoSuchElementExceptionMapper().apply { demoteGenericJdkMappers = true }
                .toResponse(NoSuchElementException("secret lookup")),
        )

        responses.forEach { response ->
            val body = response.entity as ApiError
            assertThat(response.status).isEqualTo(500)
            assertThat(response.mediaType).isEqualTo(MediaType.APPLICATION_JSON_TYPE)
            assertThat(body.status).isEqualTo(500)
            assertThat(body.code).isEqualTo("INTERNAL_ERROR")
            assertThat(body.message).isEqualTo("Internal server error").doesNotContain("secret")
        }
        assertThat(fired("IllegalArgumentException", "IllegalArgumentException", "500")).isEqualTo(1.0)
        assertThat(fired("IllegalStateException", "IllegalStateException", "500")).isEqualTo(1.0)
        assertThat(fired("NoSuchElementException", "NoSuchElementException", "500")).isEqualTo(1.0)
    }

    @Test
    fun `demotion retains the concrete cancellation class`() {
        IllegalStateExceptionMapper().apply { demoteGenericJdkMappers = true }
            .toResponse(CancellationException("cancelled"))

        assertThat(fired("IllegalStateException", "CancellationException", "500")).isEqualTo(1.0)
    }
}
