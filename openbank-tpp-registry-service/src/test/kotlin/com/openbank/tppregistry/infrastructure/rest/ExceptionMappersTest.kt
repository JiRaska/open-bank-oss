// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tppregistry.infrastructure.rest

import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.api.error.ProblemDetail
import com.openbank.tppregistry.application.usecase.EbaSyncUnavailableException
import com.openbank.tppregistry.application.usecase.TppAlreadyExistsException
import com.openbank.tppregistry.application.usecase.TppNotFoundException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

class ExceptionMappersTest {

    @Suppress("UNCHECKED_CAST")
    private fun body(entity: Any?) = entity as Map<String, Any?>

    @Test
    fun `not found preserves legacy error and adds the typed representation`() {
        val before = Instant.now()
        val response = DomainExceptionMapper().toResponse(TppNotFoundException("TPP CZ-1 not found"))
        val after = Instant.now()

        assertThat(response.status).isEqualTo(404)
        val problem = response.entity as ProblemDetail
        assertThat(problem.error).isEqualTo("NOT_FOUND")
        assertThat(problem.message).isEqualTo("TPP CZ-1 not found")
        assertThat(problem.code).isEqualTo("TPP_NOT_FOUND")
        assertThat(problem.type).isEqualTo("urn:openbank:error:tpp-not-found")
        assertThat(problem.title).isEqualTo("The third party provider does not exist")
        assertThat(problem.status).isEqualTo(404)
        assertThat(problem.detail).isEqualTo("TPP CZ-1 not found")
        assertThat(problem.instance).isEqualTo("urn:openbank:error-occurrence:${problem.correlationId}")
        assertThat(problem.traceId).isEqualTo(problem.correlationId)
        assertThat(problem.retryable).isFalse()
        assertThat(problem.timestamp).isBetween(before, after)
    }

    @Test
    fun `already exists preserves legacy error and adds the typed representation`() {
        val before = Instant.now()
        val response = DomainExceptionMapper().toResponse(TppAlreadyExistsException("TPP CZ-1 already registered"))
        val after = Instant.now()

        assertThat(response.status).isEqualTo(409)
        val problem = response.entity as ProblemDetail
        assertThat(problem.error).isEqualTo("CONFLICT")
        assertThat(problem.message).isEqualTo("TPP CZ-1 already registered")
        assertThat(problem.code).isEqualTo("TPP_ALREADY_EXISTS")
        assertThat(problem.type).isEqualTo("urn:openbank:error:tpp-already-exists")
        assertThat(problem.title).isEqualTo("The third party provider is already registered")
        assertThat(problem.status).isEqualTo(409)
        assertThat(problem.detail).isEqualTo("TPP CZ-1 already registered")
        assertThat(problem.instance).isEqualTo("urn:openbank:error-occurrence:${problem.correlationId}")
        assertThat(problem.traceId).isEqualTo(problem.correlationId)
        assertThat(problem.retryable).isFalse()
        assertThat(problem.timestamp).isBetween(before, after)
    }

    @Test
    fun `eba-sync-unavailable maps to 503 with a fixed message, not the exception's own`() {
        val response = EbaSyncUnavailableMapper().toResponse(EbaSyncUnavailableException())

        assertThat(response.status).isEqualTo(503)
        assertThat(body(response.entity))
            .containsEntry("error", "SERVICE_UNAVAILABLE")
            .containsEntry("message", "EBA sync is temporarily unavailable")
    }
}
