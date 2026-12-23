// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.application

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * Fits a tool result into the model's context without handing it half a record.
 *
 * Two steps, both applied only to what the chat loop feeds the model. MCP clients calling the same
 * tool still receive the full document from [McpToolRegistry].
 *
 *  1. **Projection.** A list tool named in [PROJECTIONS] keeps only the fields needed to scan the
 *     list. Only tools with a matching detail tool are projected, so every omitted field stays
 *     reachable, and the result says which tool returns the full record.
 *  2. **Whole-row truncation.** Over the limit, trailing rows are dropped and the result states how
 *     many of how many are shown. A cut through the serialized text would leave the model unable to
 *     tell that a total over the rows it sees is not a total over the result.
 *
 * A result that needs neither step is returned unchanged. A result without a row list, or whose
 * first row alone exceeds the limit, falls back to a plain character cut.
 */
internal object ToolResultShaper {

    /** The list fields the model sees, and the tool that returns the whole record. */
    private class Projection(val detailTool: String, val fields: List<String>)

    private val SANCTIONS_CHECK = Projection(
        "sanctions_get_check",
        listOf(
            "id", "subjectId", "entityType", "name", "dateOfBirth", "nationality", "status",
            "overallScore", "matches", "checkedAt", "reviewedAt", "clearanceExpiresAt",
        ),
    )

    private val PROJECTIONS: Map<String, Projection> = mapOf(
        "list_transactions" to Projection(
            "get_transaction",
            listOf(
                "id", "bookingDate", "type", "amount", "currencyCode", "status", "description",
                "sourceAccountId", "targetAccountId", "category",
            ),
        ),
        "list_products" to Projection(
            "get_product",
            listOf(
                "id", "code", "name", "type", "currency", "status", "isPublic", "validTo",
                "baseRate", "fee", "shortDescription",
            ),
        ),
        // partyResolved stays: without it a placeholder partyId reads as a real party.
        "aml_list_cases" to Projection(
            "aml_get_case",
            listOf(
                "id", "partyId", "partyResolved", "accountId", "transactionId", "screeningType", "riskLevel",
                "status", "alertCode", "alertDetail", "matchedEntity", "assignedAnalyst",
                "requiresFourEyesDisposition", "createdAt",
            ),
        ),
        "sanctions_list_checks" to SANCTIONS_CHECK,
        "sanctions_list_pending" to SANCTIONS_CHECK,
    )

    /** Amounts must survive the round trip digit for digit: no binary floats, no exponents. */
    private val mapper: ObjectMapper = ObjectMapper()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .configure(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN, true)
        .also { it.setConfig(it.deserializationConfig.without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)) }

    /** The text to feed the model for [text] returned by [toolName]; notes come on top of [maxChars]. */
    fun shape(toolName: String, text: String, maxChars: Int): String {
        val projection = PROJECTIONS[toolName]
        val rows = if (projection == null && text.length <= maxChars) null else parse(text)?.let(::rowsOf)
        if (rows == null) return cutCharacters(text, maxChars)

        val projected = projection != null && project(rows.array, projection.fields)
        val note = if (projected) "\n(key fields only; ${projection?.detailTool} returns the full record)" else ""
        val full = if (projected) mapper.writeValueAsString(rows.root) else text
        return if (full.length <= maxChars) full + note else cutRows(rows, full, maxChars) + note
    }

    /** [array] is a live child of [root] (or [root] itself), so editing it edits the document. */
    private class Rows(val root: JsonNode, val array: ArrayNode)

    private fun parse(text: String): JsonNode? = try {
        mapper.readTree(text)
    } catch (_: JsonProcessingException) {
        null
    }

    /** The document itself when it is a list, otherwise its longest top-level list. */
    private fun rowsOf(root: JsonNode): Rows? {
        val array = root as? ArrayNode ?: root.filterIsInstance<ArrayNode>().maxByOrNull { it.size() }
        return array?.takeIf { it.size() > 0 }?.let { Rows(root, it) }
    }

    /**
     * Narrows every row to [fields]. Leaves the list untouched and returns false when any row carries
     * none of them: the downstream shape is then not the one the projection was written for, and
     * showing the model empty rows would be worse than showing it too much.
     */
    private fun project(array: ArrayNode, fields: List<String>): Boolean {
        val matches = array.all { row -> row is ObjectNode && fields.any(row::has) }
        if (matches) array.forEach { row -> (row as ObjectNode).retain(fields) }
        return matches
    }

    private fun cutRows(rows: Rows, full: String, maxChars: Int): String {
        val all = rows.array.toList()
        val lengths = all.map { mapper.writeValueAsString(it).length + 1 }
        rows.array.removeAll()
        var remaining = maxChars - mapper.writeValueAsString(rows.root).length
        val shown = lengths.takeWhile { length ->
            remaining -= length
            remaining >= 0
        }.size
        if (shown == 0) return cutCharacters(full, maxChars)

        rows.array.addAll(all.take(shown))
        return mapper.writeValueAsString(rows.root) +
            "\n…(showing the first $shown of ${all.size} returned rows; the rest did not fit the model context. " +
            "Do not count or total from these rows alone; narrow the query for more)"
    }

    private fun cutCharacters(text: String, maxChars: Int): String = if (text.length <= maxChars) {
        text
    } else {
        text.take(maxChars) + "\n…(result truncated to fit the model context; narrow the query for more)"
    }
}
