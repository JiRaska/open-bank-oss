// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.mcp

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.node.NullNode
import com.openbank.mcp.application.protocol.McpError
import com.openbank.mcp.application.protocol.McpErrorCode
import com.openbank.mcp.application.protocol.McpResponse
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.UriInfo
import org.jboss.resteasy.reactive.server.ServerExceptionMapper

/**
 * A body that is not JSON, posted to an MCP root, is a JSON-RPC -32700 Parse error (#16629,
 * deviation H4) in a 400, under both revisions: a JSON-RPC client can only correlate an error it can
 * parse. No parser text is echoed (it can quote the body). Any other path returns null, which hands
 * the exception to the next mapper, so no non-MCP endpoint changes.
 */
class McpParseErrorMapper {

    // The parameter type is what binds this mapper to JsonProcessingException; its text is
    // deliberately never read (it can quote the request body).
    @Suppress("UnusedParameter")
    @ServerExceptionMapper
    fun parseError(exception: JsonProcessingException, uriInfo: UriInfo): Response? = parseErrorAt(uriInfo)

    /**
     * Quarkus REST's Jackson reader wraps a body that is not JSON (a `StreamReadException`) in a
     * `WebApplicationException(400)` before any mapper sees it, so the JSON-RPC answer has to be
     * keyed on that wrapper's cause. Any other WebApplicationException keeps exactly its own
     * response (405, 415, 401 …) — returning null here does NOT defer for this base type, it was
     * measured to break them.
     */
    @ServerExceptionMapper
    fun wrappedParseError(exception: WebApplicationException, uriInfo: UriInfo): Response =
        (if (exception.cause is JsonProcessingException) parseErrorAt(uriInfo) else null) ?: exception.response

    private fun parseErrorAt(uriInfo: UriInfo): Response? =
        if (McpOriginFilter.isMcpRoot("/" + uriInfo.path.trimStart('/'))) {
            Response.status(Response.Status.BAD_REQUEST)
                .entity(McpResponse(id = NullNode.instance, error = McpError(McpErrorCode.PARSE_ERROR, "Parse error")))
                .build()
        } else {
            null
        }
}
