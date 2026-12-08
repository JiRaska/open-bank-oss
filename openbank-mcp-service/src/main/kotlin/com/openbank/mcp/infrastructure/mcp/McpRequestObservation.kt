// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.mcp

import com.openbank.mcp.application.port.out.CallerIdentitySource
import com.openbank.mcp.application.port.out.ConsentContext
import com.openbank.mcp.application.port.out.McpMetricsPort
import com.openbank.mcp.application.port.out.McpMetricsPort.ChannelTags
import com.openbank.mcp.application.port.out.McpMetricsPort.ToolsListOutcome
import jakarta.ws.rs.core.Response

/** One JSON-RPC dispatch. Admission supplies its resolved channel, so counting needs no extra lookup. */
internal class McpRequestObservation(
    private val metrics: McpMetricsPort,
    val method: String,
    var channel: ChannelTags,
) : AutoCloseable {
    fun identity(source: CallerIdentitySource) = metrics.callerIdentityResolved(source, channel)

    fun staffIdentity(context: ConsentContext?) {
        if (context == null) {
            identity(CallerIdentitySource.RESOLUTION_FAILED)
        } else {
            channel = ChannelTags(context.channel)
            identity(CallerIdentitySource.TOKEN)
        }
    }

    fun listed(outcome: ToolsListOutcome) = metrics.toolsListCompleted(outcome, channel)

    /** At this point the credential has not been admitted. Keep its claimed client out of the series. */
    fun afterPreDispatch(response: Response) {
        val status = response.status
        if (status < Response.Status.BAD_REQUEST.statusCode || status == Response.Status.NOT_FOUND.statusCode) return
        identity(CallerIdentitySource.RESOLUTION_FAILED)
        if (method == "tools/list") {
            val outcome = when {
                status == Response.Status.TOO_MANY_REQUESTS.statusCode -> ToolsListOutcome.THROTTLED
                response.statusInfo.family == Response.Status.Family.SERVER_ERROR ->
                    ToolsListOutcome.ADMISSION_UNAVAILABLE
                else -> ToolsListOutcome.ANONYMOUS_DENIED
            }
            listed(outcome)
        }
    }

    override fun close() = metrics.requestHandled(
        method.takeIf { it in KNOWN_METHODS } ?: McpMetricsPort.UNKNOWN_METHOD,
        channel,
    )

    private companion object {
        val KNOWN_METHODS =
            setOf("initialize", "notifications/initialized", "ping", "resources/list", "tools/list", "tools/call")
    }
}
