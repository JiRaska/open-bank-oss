// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.mcp

import com.openbank.mcp.application.protocol.McpErrorCode
import tools.jackson.databind.JsonNode
import java.time.LocalDate

// File-level, not in the companion: enum entry bodies initialise before the companion object.
private const val HTTP_OK = 200
private const val HTTP_ACCEPTED = 202
private const val HTTP_NO_CONTENT = 204
private const val HTTP_NOT_FOUND = 404

/** JSON-RPC 2.0 §4: an id is a string, a number or null. File-level: enum entries read it. */
internal fun isValidJsonRpcIdType(id: JsonNode): Boolean = id.isTextual || id.isNumber || id.isNull

/**
 * The MCP protocol revisions this server speaks, and every behaviour that differs between them
 * (#16629). [McpEndpoint] asks the profile instead of branching on a version string, so a revision
 * is one enum constant and the endpoint stays a dispatcher.
 *
 * Both revisions are served during a transition. A request's profile is the version the client
 * NEGOTIATED: `initialize` answers per [negotiate], and from then on the client names it in the
 * `MCP-Protocol-Version` header (both revisions require that header after the handshake; 2026-07-28
 * is stateless and may skip `initialize` entirely, naming the version in the header or in
 * `params._meta.protocolVersion`). No version named anywhere = [LEGACY], which is what every client
 * that predates the header behaved like. An UNSUPPORTED named version is refused with HTTP 400, never
 * silently downgraded ([resolve]).
 *
 * [LEGACY] keeps the 2025-06-18 envelope, notification and error-status behaviour, but it is NOT
 * byte-for-byte unchanged: four additive changes reach LEGACY clients too, all backward compatible —
 * `resources/list` is answered (an empty list, backing the advertised capability), tools carry MCP
 * `annotations` hints, a parameterless tool's schema says `additionalProperties: false`, and a body
 * that is not JSON is a JSON-RPC -32700 in a 400 (previously a bare 400). The Origin check applies to
 * both revisions as a security control. It is deprecated: [LEGACY_DEPRECATED_AFTER] is the date after which it may be removed, announced in
 * `05-operations.en.md`; `openbank_mcp_protocol_requests_total{protocol_version}` says who still uses it.
 */
enum class McpProtocolProfile(val version: String) {

    /** The initialize-handshake revision this server shipped with; see the class KDoc for what changed under it. */
    LEGACY("2025-06-18") {
        // Only the id TYPE is checked under LEGACY (JSON-RPC 2.0 allows string, number or null): an
        // object/array/boolean id is Invalid Request and is never echoed (#16629 review). The rest of
        // the envelope stays as lenient as it shipped.
        override fun envelopeRejection(body: JsonNode): Int? =
            if (body.isObject && body.has("id") && !isValidJsonRpcIdType(body.get("id"))) {
                McpErrorCode.INVALID_REQUEST
            } else {
                null
            }
        override fun isIgnoredNotification(body: JsonNode): Boolean = false
        override val notificationStatus = HTTP_NO_CONTENT
        override fun pingResult(): Any = mapOf("pong" to true)
        override val methodNotFoundStatus = HTTP_OK
        override val strictToolCalls = false
    },

    /** The stateless revision (https://modelcontextprotocol.io/specification/2026-07-28). */
    STATELESS("2026-07-28") {
        // D3/D4/D5: a request that is not a JSON-RPC 2.0 object with a string method and a non-null
        // id (when it has one) is Invalid Request, decided before any method runs.
        override fun envelopeRejection(body: JsonNode): Int? = when {
            !body.isObject -> McpErrorCode.INVALID_REQUEST
            body.path("jsonrpc").let { !it.isTextual || it.asText() != "2.0" } -> McpErrorCode.INVALID_REQUEST
            !body.path("method").isTextual -> McpErrorCode.INVALID_REQUEST
            body.has("id") && body.get("id").let { !(it.isTextual || it.isIntegralNumber) } ->
                McpErrorCode.INVALID_REQUEST
            else -> null
        }

        // D1/D2: anything without an id is a notification and is never answered — known or not.
        override fun isIgnoredNotification(body: JsonNode): Boolean = !body.has("id")
        override val notificationStatus = HTTP_ACCEPTED
        override fun pingResult(): Any = emptyMap<String, Any>()
        override val methodNotFoundStatus = HTTP_NOT_FOUND
        override val strictToolCalls = true
    },
    ;

    /** A JSON-RPC error code when the envelope itself is invalid under this revision, else null. */
    abstract fun envelopeRejection(body: JsonNode): Int?

    /** True when this body is a notification this revision answers with an empty [notificationStatus]. */
    abstract fun isIgnoredNotification(body: JsonNode): Boolean

    /** HTTP status of an accepted notification (204 under [LEGACY], 202 under [STATELESS]). */
    abstract val notificationStatus: Int

    /** The `ping` result. */
    abstract fun pingResult(): Any

    /** HTTP status carrying a -32601 Method-not-found error. */
    abstract val methodNotFoundStatus: Int

    /**
     * True: an unknown tool or a `tools/call` without a string name is a -32602 PROTOCOL error, and
     * invalid arguments are a tool-execution error (`isError`) the model can correct (D8-D10).
     * False: the [LEGACY] mapping (unknown tool = `isError`, invalid arguments = -32602).
     */
    abstract val strictToolCalls: Boolean

    /** Outcome of picking a profile for one request. */
    sealed interface Resolution {
        data class Supported(val profile: McpProtocolProfile) : Resolution

        /** A version was named and this server does not speak it: HTTP 400, never a silent downgrade. */
        data object Unsupported : Resolution
    }

    companion object {
        const val HEADER = "MCP-Protocol-Version"

        /** [LEGACY] may be removed after this date (#16629); announced in 05-operations.en.md. */
        val LEGACY_DEPRECATED_AFTER: LocalDate = LocalDate.of(2027, 6, 30)

        /** Newest first. */
        val SUPPORTED: List<McpProtocolProfile> = entries.sortedByDescending { it.version }

        fun of(version: String): McpProtocolProfile? = entries.firstOrNull { it.version == version }

        /**
         * The profile for one request: the `MCP-Protocol-Version` header, else
         * `params._meta.protocolVersion`, else — for `initialize` only — [negotiate] on the proposed
         * version, else [LEGACY]. A header or `_meta` naming an unsupported version is refused.
         */
        fun resolve(header: String?, body: JsonNode): Resolution {
            val named = header?.trim()?.takeIf { it.isNotEmpty() }
                ?: body.path("params").path("_meta").path("protocolVersion").takeIf { it.isTextual }?.asText()
            if (named != null) return of(named)?.let { Resolution.Supported(it) } ?: Resolution.Unsupported
            val proposed = body.path("params").path("protocolVersion")
            return if (body.path("method").takeIf { it.isTextual }?.asText() == "initialize" && proposed.isTextual) {
                Resolution.Supported(negotiate(proposed.asText()))
            } else {
                Resolution.Supported(LEGACY)
            }
        }

        /**
         * `initialize` negotiation: a supported proposal is echoed; otherwise the NEWEST supported
         * revision not newer than the proposal (a dated client gets the closest one it can speak),
         * and for a proposal older than everything — or not a date at all — the newest supported.
         * Revisions are ISO dates, so string order is date order.
         */
        fun negotiate(proposed: String): McpProtocolProfile = of(proposed)
            ?: SUPPORTED.firstOrNull { ISO_DATE.matches(proposed) && it.version < proposed }
            ?: SUPPORTED.first()

        private val ISO_DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    }
}
