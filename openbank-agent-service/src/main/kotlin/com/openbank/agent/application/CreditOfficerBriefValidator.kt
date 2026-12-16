// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.agent.application

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import jakarta.enterprise.context.ApplicationScoped

/** Fail-closed validation of model prose. Decisions and evidence always come from the dossier. */
@ApplicationScoped
class CreditOfficerBriefValidator(private val objectMapper: ObjectMapper) {
    @Suppress("ThrowsCount") // Each distinct malformed model response must fail closed with a specific reason.
    fun validate(raw: String, dossier: JsonNode): JsonNode {
        require(raw.length <= MAX_OUTPUT_CHARS) { "model brief exceeds output limit" }
        val root = runCatching { objectMapper.readTree(raw) }.getOrNull()
            ?: throw IllegalArgumentException("model did not return valid brief JSON")
        require(root.isObject) { "brief must be an object" }
        requireOnly(root, BRIEF_FIELDS, "brief")
        requiredText(root, "summary", MAX_SUMMARY_CHARS)
        requiredText(root, "memo", MAX_MEMO_CHARS)
        requiredText(root, "customerExplanation", MAX_CUSTOMER_CHARS)

        val sources = dossier["facts"]?.takeIf { it.isArray }
            ?: throw IllegalArgumentException("dossier.facts must be an array")
        val citations = root["facts"]?.takeIf { it.isArray }
            ?: throw IllegalArgumentException("brief.facts must be an array")
        require(citations.size() <= MAX_FACTS) { "brief has too many facts" }
        citations.forEachIndexed { index, citation ->
            require(citation.isObject) { "facts[$index] must be an object" }
            requireOnly(citation, CITATION_FIELDS, "facts[$index]")
            requiredText(citation, "text", MAX_CITATION_CHARS)
            val pointer = requiredText(citation, "pointer", MAX_POINTER_CHARS)
            val value = requiredText(citation, "value", MAX_VALUE_CHARS)
            val source = sources.firstOrNull { it["pointer"]?.asText() == pointer }
                ?: throw IllegalArgumentException("unknown citation pointer: $pointer")
            require(source["value"]?.isTextual == true && source["value"].asText() == value) {
                "citation value does not match source: $pointer"
            }
        }

        val items = root["openItems"]?.takeIf { it.isArray }
            ?: throw IllegalArgumentException("brief.openItems must be an array")
        require(items.size() <= MAX_OPEN_ITEMS) { "brief has too many open items" }
        items.forEachIndexed { index, item ->
            require(item.isObject) { "openItems[$index] must be an object" }
            requireOnly(item, ITEM_FIELDS, "openItems[$index]")
            requiredText(item, "code", MAX_CODE_CHARS)
            requiredText(item, "message", MAX_ITEM_CHARS)
            require(requiredText(item, "disposition", MAX_DISPOSITION_CHARS) in DISPOSITIONS) {
                "openItems[$index].disposition must be UNKNOWN or REFER"
            }
        }

        return (root.deepCopy() as ObjectNode).apply {
            set<JsonNode>("sources", sources.deepCopy())
            set<JsonNode>("dossierOpenItems", dossier["openItems"]?.deepCopy())
            set<JsonNode>("policy", dossier["policy"]?.deepCopy())
        }
    }

    private fun requireOnly(node: JsonNode, allowed: Set<String>, name: String) {
        val unknown = node.fieldNames().asSequence().filterNot { it in allowed }.toList()
        require(unknown.isEmpty()) { "$name contains unknown fields: ${unknown.joinToString()}" }
    }

    private fun requiredText(node: JsonNode, name: String, max: Int): String = node[name]
        ?.takeIf { it.isTextual }?.asText()?.trim()?.takeIf { it.isNotEmpty() && it.length <= max }
        ?: throw IllegalArgumentException("$name must be a non-empty string up to $max characters")

    private companion object {
        val BRIEF_FIELDS = setOf("summary", "facts", "openItems", "memo", "customerExplanation")
        val CITATION_FIELDS = setOf("text", "pointer", "value")
        val ITEM_FIELDS = setOf("code", "message", "disposition")
        val DISPOSITIONS = setOf("UNKNOWN", "REFER")
        const val MAX_OUTPUT_CHARS = 32_000
        const val MAX_SUMMARY_CHARS = 4_000
        const val MAX_MEMO_CHARS = 12_000
        const val MAX_CUSTOMER_CHARS = 4_000
        const val MAX_FACTS = 40
        const val MAX_CITATION_CHARS = 2_000
        const val MAX_POINTER_CHARS = 256
        const val MAX_VALUE_CHARS = 1_000
        const val MAX_OPEN_ITEMS = 30
        const val MAX_CODE_CHARS = 100
        const val MAX_ITEM_CHARS = 2_000
        const val MAX_DISPOSITION_CHARS = 7
    }
}
