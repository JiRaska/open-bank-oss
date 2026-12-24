// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.core.StreamWriteFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.node.ObjectNode
import jakarta.ws.rs.core.Response

/**
 * What a customer is shown of a restriction on an account, a card or a shared access.
 *
 * The status says that something is restricted. A reason passes only when it is listed here: the
 * customer's own action or a plain lifecycle state. Any other value, including one added upstream
 * later, reads the same for every restriction by the bank. Staff and audit read the owning service
 * and keep the original values.
 */
internal object CustomerRestrictionView {
    /** The one standing reason for every restriction by the bank. */
    const val RESTRICTED = "ACCOUNT_FROZEN"

    /** Recorded when a customer revokes a shared access and gives no reason. */
    const val REVOKED_BY_GRANTOR = "Revoked by grantor"

    /**
     * The text the customer app sends when a customer revokes a shared access. A grant answer does not say
     * who closed it, so the same text typed by staff cannot be told apart and is shown too. The text is
     * harmless: it names no reason of the bank.
     */
    const val WITHDRAWN_IN_APP = "Withdrawn by the customer in the app"

    val SHOWN_STANDING_REASONS = setOf("ACCOUNT_PENDING_ACTIVATION", "ACCOUNT_DORMANT", "ACCOUNT_CLOSED", RESTRICTED)

    /** The reasons this edge records when the customer blocks or cancels a card. */
    val SHOWN_BLOCKED_REASONS = setOf("LOST_OR_STOLEN", "CUSTOMER_REQUEST")

    /** Card end of life, the customer's own card closure and the customer's own revocation. */
    val SHOWN_CLOSED_REASONS = setOf(
        "SINGLE_USE_CONSUMED",
        "VALIDITY_EXPIRED",
        "LOST_OR_STOLEN",
        "CUSTOMER_CANCEL",
        REVOKED_BY_GRANTOR,
        WITHDRAWN_IN_APP,
    )

    /** [response] with the same status and headers. A body that cannot be read is not passed on. */
    fun of(mapper: ObjectMapper, response: Response): Response {
        val body = (response.entity as? String)?.takeIf { it.isNotBlank() } ?: return response
        val node = runCatching {
            EdgeJson.decimalReader(mapper).without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).readTree(body)
        }.getOrNull()
        val writer = mapper.writer().with(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
        val shown = node?.let { writer.writeValueAsString(project(it)) }
        return Response.fromResponse(response).entity(shown ?: "{}").build()
    }

    /** Projects [node] in place, at every depth, and returns it. */
    fun <T : JsonNode> project(node: T): T {
        if (node is ObjectNode) {
            node.remove("restrictionReason")
            (node.path("standing") as? ObjectNode)?.let { standing ->
                if (standing.hasNonNull("reason") && !standing.shows("reason", SHOWN_STANDING_REASONS)) {
                    standing.put("reason", RESTRICTED)
                }
            }
            if (node.has("blockedReason") && !node.shows("blockedReason", SHOWN_BLOCKED_REASONS)) {
                node.putNull("blockedReason")
            }
            if (node.has("closedReason") && !node.shows("closedReason", SHOWN_CLOSED_REASONS)) {
                node.putNull("closedReason")
            }
        }
        node.forEach { project(it) }
        return node
    }

    private fun ObjectNode.shows(field: String, listed: Set<String>): Boolean =
        path(field).let { it.isTextual && it.textValue() in listed }
}
