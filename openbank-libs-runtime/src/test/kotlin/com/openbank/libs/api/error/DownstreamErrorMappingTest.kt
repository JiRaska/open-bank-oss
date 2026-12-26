// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.api.error

import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.jboss.resteasy.reactive.ClientWebApplicationException
import org.junit.jupiter.api.Test
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

class DownstreamErrorMappingTest {

    private fun downstream(status: Int) =
        ClientWebApplicationException("Received status $status from client method", Response.status(status).build())

    private fun logged(block: () -> Unit): List<LogRecord> {
        val records = mutableListOf<LogRecord>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                records += record
            }

            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger(WebApplicationExceptionMapper::class.java.name)
        logger.addHandler(handler)
        try {
            block()
        } finally {
            logger.removeHandler(handler)
        }
        return records
    }

    @Test
    fun `a downstream status is relayed with a constant message by default`() {
        for (status in listOf(404, 409, 422, 503)) {
            val response = WebApplicationExceptionMapper().toResponse(downstream(status))

            assertThat(response.status).isEqualTo(status)
            assertThat((response.entity as ApiError).message).isEqualTo("Downstream request failed")
        }
    }

    @Test
    fun `a downstream status becomes 502 when the flag is on`() {
        val mapper = WebApplicationExceptionMapper().apply { downstreamAsBadGateway = true }

        val response = mapper.toResponse(downstream(404))

        assertThat(response.status).isEqualTo(502)
        assertThat((response.entity as ApiError).code).isEqualTo("HTTP_502")
    }

    @Test
    fun `the flag leaves the service's own web exceptions alone`() {
        val mapper = WebApplicationExceptionMapper().apply { downstreamAsBadGateway = true }

        val response = mapper.toResponse(WebApplicationException("account not found", 404))

        assertThat(response.status).isEqualTo(404)
        assertThat((response.entity as ApiError).message).isEqualTo("account not found")
    }

    @Test
    fun `downstream failures are logged, 4xx as warning and 5xx as error, with the cause`() {
        val clientError = downstream(409)
        val serverError = downstream(500)

        val records = logged {
            WebApplicationExceptionMapper().toResponse(clientError)
            WebApplicationExceptionMapper().toResponse(serverError)
        }

        assertThat(records.map { it.level.intValue() })
            .containsExactly(Level.WARNING.intValue(), Level.SEVERE.intValue())
        assertThat(records.map { it.thrown }).containsExactly(clientError, serverError)
    }

    @Test
    fun `own server errors are logged and own client errors are not`() {
        val serverError = WebApplicationException("boom", 503)

        val records = logged {
            WebApplicationExceptionMapper().toResponse(WebApplicationException("missing", 404))
            WebApplicationExceptionMapper().toResponse(serverError)
        }

        assertThat(records.map { it.thrown }).containsExactly(serverError)
    }
}
