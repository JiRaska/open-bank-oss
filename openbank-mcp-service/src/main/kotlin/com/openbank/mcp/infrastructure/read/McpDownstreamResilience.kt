// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.read

import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MultivaluedMap
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.rest.client.ext.ResponseExceptionMapper

/**
 * Circuit breaking for the downstream read clients (stream-I chaos finding): without it, a downstream
 * outage makes every MCP tool call wait out the full read timeout. Each client METHOD carries
 * `@CircuitBreaker` + `@Bulkhead` with the fleet `read` profile's values (ADR-0321,
 * `ResilienceProfiles.Read`). The breaker counts only OUTAGES — a 5xx ([McpDownstreamFault]) or a
 * transport failure (`ProcessingException`: refused connection, reset, read timeout). A 4xx is the
 * downstream's deliberate answer (403 denial, 404 absent) and must never open the breaker for every
 * other customer, so it is not in `failOn`.
 *
 * An open breaker throws `CircuitBreakerOpenException` at once. Every caller already maps an
 * unexpected exception to an UNAVAILABLE refusal (`unavailable = true`, `ToolFailureKind.ERROR`),
 * never to a policy denial, so fast-failing changes latency and nothing else.
 *
 * SmallRye Fault Tolerance meters each breaker through Micrometer
 * (`ft_circuitbreaker_state_current{method,state}`, `ft_circuitbreaker_opened_total{method}`); the
 * `method` tag is the client interface method, a bounded set.
 */
object McpDownstreamResilience {
    /**
     * Why each site declares `ResilienceProfiles.CUSTOM` (ADR-0321 D2): it takes the `read` profile's
     * breaker and bulkhead but no `@Retry`/`@Timeout`. An interactive MCP tool call keeps the rest
     * client's configured read timeout, and a retry would multiply the wait during the very outage
     * the breaker exists to cut short.
     */
    const val PROFILE_DEVIATION = "read breaker+bulkhead, no retry: McpDownstreamResilience"
}

/** A downstream 5xx: an outage, counted by the circuit breaker. Still a [WebApplicationException]. */
class McpDownstreamFault(status: Int) : WebApplicationException("downstream answered HTTP $status", status)

/**
 * Whether the called service answered 404. Test the status, not the type: the REST client throws
 * `ClientWebApplicationException` for every 4xx and never `NotFoundException` (#19337).
 */
internal fun WebApplicationException.isDownstreamNotFound(): Boolean =
    response.status == Response.Status.NOT_FOUND.statusCode

/** Maps a 5xx to [McpDownstreamFault]; 4xx falls through to the default mapper unchanged. */
class McpDownstreamFaultMapper : ResponseExceptionMapper<McpDownstreamFault> {
    override fun handles(status: Int, headers: MultivaluedMap<String, Any>?): Boolean = status >= SERVER_ERROR

    override fun toThrowable(response: Response): McpDownstreamFault = McpDownstreamFault(response.status)

    private companion object {
        const val SERVER_ERROR = 500
    }
}
