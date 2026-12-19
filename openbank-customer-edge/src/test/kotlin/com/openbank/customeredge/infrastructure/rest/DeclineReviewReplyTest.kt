// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class DeclineReviewReplyTest {
    private fun reply(status: Int, body: String?): Response =
        DeclineReviewReply.of(Response.status(status).entity(body).build())

    @ParameterizedTest
    @ValueSource(ints = [200, 201])
    fun `a review keeps its status and drops every field the contract does not name`(status: Int) {
        val review = """{"id":"r-1","applicationId":"a-1","status":"REQUESTED","requestedAt":"2026-12-01T10:00:00Z"}"""

        val response = reply(status, review.dropLast(1) + ""","reviewedBy":"staff-1"}""")

        assertThat(response.status).isEqualTo(status)
        assertThat(response.entity).isEqualTo(review)
    }

    @ParameterizedTest
    @ValueSource(strings = ["NOT_ENGINE_DECLINE", "REVIEW_WINDOW_ELAPSED"])
    fun `a review refusal answers 409 with its code and not its text`(code: String) {
        val response = reply(409, """{"error":"$code","message":"internal wording"}""")

        assertThat(response.status).isEqualTo(409)
        assertThat(response.entity).isEqualTo("""{"error":"review could not be requested","reason":"$code"}""")
    }

    @ParameterizedTest
    @ValueSource(strings = ["IDEMPOTENCY_KEY_REUSED", "IDEMPOTENCY_REQUEST_IN_PROGRESS"])
    fun `an idempotency conflict answers 409 with its code`(code: String) {
        val response = reply(409, """{"traceId":"t","status":409,"code":"$code","message":"internal wording"}""")

        assertThat(response.status).isEqualTo(409)
        assertThat(response.entity).isEqualTo("""{"error":"review could not be requested","reason":"$code"}""")
    }

    @Test
    fun `lending's own 404 reads as an unknown application`() {
        val response = reply(404, """{"error":"application not found"}""")

        assertThat(response.status).isEqualTo(404)
        assertThat(response.entity).isEqualTo("""{"error":"application not found"}""")
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "{}", """{"status":404,"code":"NOT_FOUND","message":"Request failed"}"""])
    fun `a 404 that does not come from the route is an outage`(body: String) {
        assertThat(reply(404, body).status).isEqualTo(502)
        assertThat(reply(404, null).status).isEqualTo(502)
    }

    @Test
    fun `a 404 with another error text is an outage and does not repeat that text`() {
        val response = reply(404, """{"error":"something else"}""")

        assertThat(response.status).isEqualTo(502)
        assertThat(response.entity.toString()).doesNotContain("something else")
    }

    @ParameterizedTest
    @ValueSource(ints = [400, 401, 403, 409, 422, 429, 500, 503])
    fun `an undocumented answer is a 502 without the upstream text`(status: Int) {
        val response = reply(status, """{"error":"caller is not the customer-edge intake principal"}""")

        assertThat(response.status).isEqualTo(502)
        assertThat(response.entity.toString()).doesNotContain("principal").doesNotContain("customer-edge")
    }

    @ParameterizedTest
    @ValueSource(strings = ["{}", "not json", """{"id":"r","applicationId":"a","status":"NEW","requestedAt":"t"}"""])
    fun `a malformed success is a 502`(body: String) {
        assertThat(reply(201, body).status).isEqualTo(502)
    }
}
