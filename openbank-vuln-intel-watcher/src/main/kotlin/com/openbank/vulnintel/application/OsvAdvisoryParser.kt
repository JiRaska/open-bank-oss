// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.application

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.vulnintel.domain.Advisory
import java.time.Instant

/**
 * Reads the few OSV fields the relevance rule needs (`id`, `aliases`, `published`,
 * `affected[].package`) out of the broker's untrusted-content envelope. Everything else in the
 * record — summary, details, references — is untrusted prose and is ignored here. A record that
 * is not inside the envelope, or not one JSON object, answers null (counted as UNVERIFIED).
 */
object OsvAdvisoryParser {
    private val mapper = ObjectMapper()
    private val BEGIN = Regex("^<<<BEGIN_UNTRUSTED_WEB_CONTENT [0-9a-f]+>>>$", RegexOption.MULTILINE)
    private val END = Regex("^<<<END_UNTRUSTED_WEB_CONTENT [0-9a-f]+>>>$", RegexOption.MULTILINE)
    private const val MAX_PACKAGES = 50
    private const val MAX_ALIASES = 20

    fun parse(content: String?): Advisory? {
        val inner = innerText(content) ?: return null
        val node = runCatching { mapper.readTree(inner) }.getOrNull()?.takeIf { it.isObject } ?: return null
        val id = node.path("id").asText("").ifBlank { null } ?: return null
        return Advisory(
            id = id,
            aliases = node.path("aliases").filter { it.isTextual }.map { it.asText() }.take(MAX_ALIASES),
            published = runCatching { Instant.parse(node.path("published").asText()) }.getOrNull(),
            packages = node.path("affected").mapNotNull { a ->
                val p = a.path("package")
                val name = p.path("name").asText("")
                if (name.isBlank()) null else p.path("ecosystem").asText("unknown") to name
            }.distinct().take(MAX_PACKAGES),
        )
    }

    /** The text between the broker's delimiters, or null when the envelope is not there. */
    fun innerText(content: String?): String? {
        if (content == null) return null
        val b = BEGIN.find(content) ?: return null
        val e = END.findAll(content).lastOrNull() ?: return null
        if (e.range.first <= b.range.last) return null
        return content.substring(b.range.last + 1, e.range.first).trim()
    }
}
