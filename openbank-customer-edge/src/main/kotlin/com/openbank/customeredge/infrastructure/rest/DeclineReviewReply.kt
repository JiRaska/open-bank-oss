// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.openbank.customeredge.infrastructure.rest.EdgeJson.text
import jakarta.ws.rs.core.Response

/**
 * Lending's answer to a customer's decline-review request, reduced to the outcomes the edge contract
 * documents. The upstream text is never forwarded: some of it addresses the edge as a machine caller.
 */
internal object DeclineReviewReply {
    private const val SERVICE = "lending service"

    /** Lending's own body for an application that does not exist or belongs to somebody else. */
    private const val APPLICATION_NOT_FOUND = "application not found"
    private val FIELDS = listOf("id", "applicationId", "status", "requestedAt")
    private val STATUSES = setOf("REQUESTED", "CONFIRMED", "OVERTURNED")
    private val REFUSALS = setOf(
        "NOT_ENGINE_DECLINE",
        "REVIEW_WINDOW_ELAPSED",
        "IDEMPOTENCY_KEY_REUSED",
        "IDEMPOTENCY_REQUEST_IN_PROGRESS",
    )

    fun of(response: Response): Response = when (response.status) {
        Response.Status.OK.statusCode, Response.Status.CREATED.statusCode -> review(response)
        Response.Status.NOT_FOUND.statusCode -> notFound(response)
        Response.Status.CONFLICT.statusCode -> refusal(response)
        else -> EdgeJson.upstreamFailure(response, SERVICE)
    } ?: EdgeJson.error(Response.Status.BAD_GATEWAY.statusCode, "unexpected $SERVICE response")

    private fun review(response: Response): Response? {
        val body = EdgeJson.parse(response)
        val fields = FIELDS.associateWith { body?.text(it) }
        val complete = null !in fields.values && fields["status"] in STATUSES
        return if (complete) EdgeJson.ok(fields, response.status) else null
    }

    /**
     * A Lending release without this route also answers 404, but without this body. That is an outage
     * of the feature, not a statement about the customer's application.
     */
    private fun notFound(response: Response): Response? =
        EdgeJson.parse(response)?.text("error")?.takeIf { it == APPLICATION_NOT_FOUND }
            ?.let { EdgeJson.error(response.status, APPLICATION_NOT_FOUND) }

    /** The review's own refusals carry their code in `error`, the idempotency conflicts in `code`. */
    private fun refusal(response: Response): Response? {
        val body = EdgeJson.parse(response)
        return listOfNotNull(body?.text("code"), body?.text("error")).firstOrNull { it in REFUSALS }
            ?.let { EdgeJson.error(response.status, "review could not be requested", mapOf("reason" to it)) }
    }
}
