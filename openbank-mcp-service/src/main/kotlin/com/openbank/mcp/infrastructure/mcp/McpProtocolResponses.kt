// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.NullNode
import com.openbank.mcp.application.port.out.McpMetricsPort
import com.openbank.mcp.application.protocol.McpError
import com.openbank.mcp.application.protocol.McpErrorCode
import com.openbank.mcp.application.protocol.McpResponse
import jakarta.ws.rs.core.Response

/** Revision-dependent responses kept out of [McpEndpoint] (#16629). */
object McpProtocolResponses {

    /**
     * A request naming a revision this server does not speak: HTTP 400 (both revisions' HTTP binding).
     * The named value is never echoed or used as a metric tag — it is caller-supplied.
     */
    fun unsupportedVersion(metrics: McpMetricsPort): Response {
        metrics.protocolVersionUsed(McpMetricsPort.UNSUPPORTED_PROTOCOL_VERSION)
        val supported = McpProtocolProfile.SUPPORTED.joinToString { it.version }
        return Response.status(Response.Status.BAD_REQUEST)
            .entity(
                McpResponse(
                    id = NullNode.instance,
                    error = McpError(
                        McpErrorCode.INVALID_REQUEST,
                        "Unsupported protocol version; supported: $supported",
                    ),
                ),
            )
            .build()
    }

    /** D9: under the stateless revision a `tools/call` whose params carry no string `name` is -32602. */
    fun malformedToolCall(profile: McpProtocolProfile, id: JsonNode, params: JsonNode): Response? =
        if (profile.strictToolCalls && !(params.isObject && params.path("name").isTextual)) {
            Response.ok(
                McpResponse(
                    id = id,
                    error = McpError(McpErrorCode.INVALID_PARAMS, "tools/call requires a string name"),
                ),
            ).build()
        } else {
            null
        }
}
