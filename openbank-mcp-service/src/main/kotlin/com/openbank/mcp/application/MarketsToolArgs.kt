// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.application

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * Argument validation for the read-only `markets.*` tools, applied BEFORE the port sees anything.
 * The advertised inputSchema is advertisement, not enforcement (same rule as [ProposePaymentArgs]):
 * only known, string-typed, bounded fields pass through, so a model cannot smuggle an extra field
 * into the downstream request.
 */
object MarketsToolArgs {
    const val MAX_FIELD = 128
    val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    val LIST_FIELDS = listOf("hostCountry", "mode", "offeringId", "state", "after", "limit")
    val SIMULATE_FIELDS = listOf(
        "bankId", "establishmentId", "hostCountry", "mode", "offeringId", "revisionId",
        "channel", "customerSegment", "packSetDigest", "operation", "evaluationTime",
    )
    val SIMULATE_REQUIRED = listOf(
        "bankId",
        "establishmentId",
        "hostCountry",
        "mode",
        "revisionId",
        "channel",
        "customerSegment",
    )

    fun listFilter(arguments: JsonNode): Map<String, String> = bounded(arguments, LIST_FIELDS)

    fun grantId(arguments: JsonNode): String {
        val id = arguments.path("grantId").takeIf { it.isTextual }?.asText()
            ?: throw IllegalArgumentException("missing or non-string argument: grantId")
        require(UUID_PATTERN.matches(id)) { "grantId must be a UUID" }
        return id
    }

    fun simulateRequest(arguments: JsonNode, mapper: ObjectMapper): ObjectNode {
        val fields = bounded(arguments, SIMULATE_FIELDS)
        SIMULATE_REQUIRED.forEach { require(fields.containsKey(it)) { "missing or non-string argument: $it" } }
        return mapper.createObjectNode().apply { fields.forEach { (k, v) -> put(k, v) } }
    }

    private fun bounded(arguments: JsonNode, allowed: List<String>): Map<String, String> {
        if (arguments.isObject) {
            val unknown = arguments.fieldNames().asSequence().filterNot { it in allowed }.toList()
            require(unknown.isEmpty()) { "unknown argument(s): ${unknown.joinToString { McpInputBounds.echo(it) }}" }
        }
        return allowed.mapNotNull { name ->
            val node = arguments.path(name)
            if (node.isMissingNode || node.isNull) return@mapNotNull null
            require(node.isTextual) { "argument $name must be a string" }
            val value = node.asText()
            require(value.isNotBlank() && value.length <= MAX_FIELD) { "argument $name must be non-blank and bounded" }
            name to value
        }.toMap()
    }
}
