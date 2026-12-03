// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.mcp

import io.quarkus.vertx.http.runtime.filters.Filters
import io.vertx.ext.web.RoutingContext
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.util.Optional

/**
 * MCP Streamable HTTP: a server MUST validate `Origin` to stop DNS rebinding (#16629, deviation H5).
 * On the two MCP roots a request that carries an `Origin` header not in `mcp.http.allowed-origins`
 * is refused with 403 before authentication. A request with NO `Origin` (every server-side MCP
 * client, and the hosted connectors) is unaffected: a browser always sends one, which is the case
 * this exists for. Applied under BOTH protocol revisions — it is a security control, not a
 * revision behaviour, and an attacker could otherwise just omit the version header. Fails closed:
 * an empty allow-list admits no Origin.
 */
@ApplicationScoped
class McpOriginFilter(@ConfigProperty(name = "mcp.http.allowed-origins") allowedOrigins: Optional<List<String>>) {
    // Blank entries are dropped: a stray empty list element must not admit a blank Origin.
    private val allowed: Set<String> = allowedOrigins.orElse(emptyList()).map {
        it.trim()
    }.filter { it.isNotEmpty() }.toSet()

    private val log = Logger.getLogger(McpOriginFilter::class.java)

    fun register(@Observes filters: Filters) {
        filters.register(::filter, PRIORITY)
    }

    internal fun filter(ctx: RoutingContext) {
        val path = ctx.request().path()
        val origin = ctx.request().getHeader(ORIGIN)
        if (refuses(path, origin)) {
            log.debug("refused MCP request with a non-allow-listed Origin")
            ctx.response().setStatusCode(FORBIDDEN).end()
        } else {
            ctx.next()
        }
    }

    /**
     * True when [path] is an MCP root and [origin] is present and not allow-listed. A PRESENT but
     * blank Origin is refused (only an absent header — a server-side client — passes).
     */
    fun refuses(path: String?, origin: String?): Boolean =
        path != null && isMcpRoot(path) && origin != null && (origin.isBlank() || origin.trim() !in allowed)

    companion object {
        private const val ORIGIN = "Origin"
        private const val FORBIDDEN = 403

        /** After [McpPathCanonicalFilter] (Int.MAX_VALUE), before authentication. */
        private const val PRIORITY = Int.MAX_VALUE - 1

        fun isMcpRoot(path: String): Boolean = path.trimEnd('/').let {
            it == "/mcp" || it == McpEndpoint.CUSTOMER_ROOT
        }
    }
}
