// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.application

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.vulnintel.domain.Advisory

/**
 * Reads the one thing the relevance rule needs, which vulnerability a public record is about, out
 * of the broker's untrusted-content envelope. Everything else in the record is untrusted prose and
 * is ignored here. A record that is not inside the envelope, is not one JSON object, or was withdrawn
 * (OSV) or rejected (CVE Program) by its source answers null (counted as UNVERIFIED).
 */
object AdvisoryParser {
    private val mapper = ObjectMapper()
    private val BEGIN = Regex("^<<<BEGIN_UNTRUSTED_WEB_CONTENT [0-9a-f]+>>>$", RegexOption.MULTILINE)
    private val END = Regex("^<<<END_UNTRUSTED_WEB_CONTENT [0-9a-f]+>>>$", RegexOption.MULTILINE)
    private const val MAX_ALIASES = 20
    private const val PUBLISHED = "PUBLISHED"

    /** An OSV record: `id` and `aliases`, unless OSV has withdrawn it. */
    fun parseOsv(content: String?): Advisory? {
        val node = record(content)?.takeUnless { it.hasNonNull("withdrawn") } ?: return null
        val id = node.path("id").asText("").ifBlank { null } ?: return null
        return Advisory(id, node.path("aliases").filter { it.isTextual }.map { it.asText() }.take(MAX_ALIASES))
    }

    /** A CVE Program record (CVE JSON 5): `cveMetadata.cveId`, only while its state is PUBLISHED. */
    fun parseCveProgram(content: String?): Advisory? {
        val meta = record(content)?.path("cveMetadata") ?: return null
        val id = meta.path("cveId").asText("")
        return if (id.isBlank() || meta.path("state").asText() != PUBLISHED) null else Advisory(id, emptyList())
    }

    private fun record(content: String?): JsonNode? =
        innerText(content)?.let { runCatching { mapper.readTree(it) }.getOrNull() }?.takeIf { it.isObject }

    /** The text between the broker's delimiters, or null when the envelope is not there. */
    fun innerText(content: String?): String? {
        if (content == null) return null
        val b = BEGIN.find(content) ?: return null
        val e = END.findAll(content).lastOrNull() ?: return null
        if (e.range.first <= b.range.last) return null
        return content.substring(b.range.last + 1, e.range.first).trim()
    }
}
