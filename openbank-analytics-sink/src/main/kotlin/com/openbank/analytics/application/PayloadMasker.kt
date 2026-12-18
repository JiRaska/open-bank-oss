// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import com.openbank.libs.security.MaskStrategy
import com.openbank.libs.security.PiiMask

/**
 * Masks PII in an inbound event body *before* it is written to the analytics bronze layer.
 *
 * The bronze layer is retained for ≥10 years (ADR-0022 / [com.openbank.libs.analytics.AnalyticsRetention]),
 * so it must NEVER hold raw PII — a long-lived analytics store is the worst place for an
 * un-erasable identifier (GDPR Art. 25 data-protection-by-design, Art. 17 erasability). We mask
 * at the sink boundary, by field name, using the same [PiiMask] strategies the rest of the platform
 * uses, so the masking is consistent and irreversible.
 *
 * This is intentionally a *conservative allow-by-default-mask* of known PII key names: an
 * unrecognised field passes through structurally (it still carries analytic value), while anything
 * that looks like a direct identifier is masked. Producing services that emit additional PII should
 * either pre-mask or have their key added here (see [PII_KEYS]).
 *
 * Signed evidence ([EVIDENCE_KEYS]) is not masked but left out altogether: it has no analytic use, and
 * audit-service is its system of record.
 */
object PayloadMasker {

    /** Field-name (lower-cased) → masking strategy. Order doesn't matter; lookup is exact-ish. */
    private val PII_KEYS: Map<String, MaskStrategy> = mapOf(
        "email" to MaskStrategy.EMAIL,
        "emailaddress" to MaskStrategy.EMAIL,
        "iban" to MaskStrategy.IBAN,
        "accountnumber" to MaskStrategy.IBAN,
        "pan" to MaskStrategy.PAN,
        "cardnumber" to MaskStrategy.PAN,
        "phone" to MaskStrategy.PHONE,
        "phonenumber" to MaskStrategy.PHONE,
        "msisdn" to MaskStrategy.PHONE,
        "name" to MaskStrategy.NAME,
        "fullname" to MaskStrategy.NAME,
        "firstname" to MaskStrategy.NAME,
        "lastname" to MaskStrategy.NAME,
        // ADR-0284 business onboarding. `signerName` is a named human. `legalName` is a company
        // name for every legal form EXCEPT a sole trader, where it is that person's own name —
        // and the field name cannot tell the two apart, so it is masked in both cases. The
        // identifier (IČO/CRN/LEI) is not masked, so a company stays joinable in the warehouse.
        "signername" to MaskStrategy.NAME,
        "legalname" to MaskStrategy.NAME,
        "nationalid" to MaskStrategy.NATIONAL_ID,
        "birthnumber" to MaskStrategy.NATIONAL_ID,
        "rodnecislo" to MaskStrategy.NATIONAL_ID,
        "ssn" to MaskStrategy.NATIONAL_ID,
    )

    /** Field names (lower-cased) that are dropped with their whole value, at any nesting depth. */
    private val EVIDENCE_KEYS: Set<String> = setOf("signatureb64", "signedpayloadb64")

    /** First characters of an object, an array, or a string that holds JSON again. */
    private val JSON_STARTS: Set<String> = setOf("{", "[", "\"")

    /** Stored in place of a raw body that cannot be parsed. */
    const val WITHHELD_BODY = "<withheld: body could not be parsed>"

    /** Stored in place of JSON inside a string value that is over [MAX_EMBEDDED_CHARS] or [MAX_EMBEDDED_DEPTH]. */
    const val WITHHELD_EMBEDDED = "<withheld: embedded JSON over the size or depth limit>"

    /** How many levels of JSON inside a string value are opened. */
    const val MAX_EMBEDDED_DEPTH = 4

    /** The longest string value that is opened as JSON. */
    const val MAX_EMBEDDED_CHARS = 262_144

    /** Reads and writes a body without changing its numbers; a value followed by other text is not JSON. */
    private val lossless: ObjectMapper = ObjectMapper()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false)

    /**
     * Recursively converts a JSON event body into a masked `Map`, masking any [PII_KEYS] leaf and
     * leaving out every [EVIDENCE_KEYS] field. JSON inside a string value follows the same rules, see
     * [projectText].
     */
    fun maskToMap(node: JsonNode?): Map<String, Any?> {
        if (node == null || !node.isObject) return emptyMap()
        return convertObject(project(node, mask = true, depth = 0) as ObjectNode)
    }

    /**
     * The form of a raw body that may be quarantined: the same JSON without its [EVIDENCE_KEYS] fields,
     * otherwise unmasked. It is written from the parsed tree, so whitespace is not kept, and neither is
     * anything the projection did not read. A body that does not parse is replaced by [WITHHELD_BODY].
     */
    fun withoutEvidence(raw: String): String =
        parse(raw)?.let { write(project(it, mask = false, depth = 0)) } ?: WITHHELD_BODY

    private fun parse(text: String): JsonNode? = runCatching { lossless.readTree(text) }.getOrNull()

    private fun write(node: JsonNode): String = lossless.writeValueAsString(node)

    private fun project(node: JsonNode, mask: Boolean, depth: Int): JsonNode = when {
        node.isObject -> projectObject(node, mask, depth)
        node.isArray -> lossless.createArrayNode().apply { node.forEach { add(project(it, mask, depth)) } }
        node.isTextual -> projectText(node, mask, depth)
        else -> node
    }

    private fun projectObject(node: JsonNode, mask: Boolean, depth: Int): ObjectNode {
        val out = lossless.createObjectNode()
        node.fieldNames().asSequence().filterNot { it.lowercase() in EVIDENCE_KEYS }.forEach { field ->
            val child = node.get(field)
            val strategy = if (mask) PII_KEYS[field.lowercase()] else null
            val projected = if (strategy != null && !child.isNull) {
                TextNode(PiiMask.apply(strategy, child.asText()))
            } else {
                project(child, mask, depth)
            }
            out.set<JsonNode>(field, projected)
        }
        return out
    }

    /**
     * A string value that holds JSON is opened, projected by the same rules and written back as a
     * string. A value that only looks like JSON stays as it is.
     */
    private fun projectText(node: JsonNode, mask: Boolean, depth: Int): JsonNode {
        val text = node.asText()
        return when {
            text.trimStart().take(1) !in JSON_STARTS -> node
            text.length > MAX_EMBEDDED_CHARS || depth >= MAX_EMBEDDED_DEPTH -> TextNode(WITHHELD_EMBEDDED)
            else -> parse(text)?.let { TextNode(write(project(it, mask, depth + 1))) } ?: node
        }
    }

    private fun convertObject(obj: ObjectNode): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(obj.size())
        obj.fieldNames().forEach { out[it] = convertValue(obj.get(it)) }
        return out
    }

    private fun convertValue(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isObject -> convertObject(node as ObjectNode)
        node.isArray -> (node as ArrayNode).map { convertValue(it) }
        node.isBoolean -> node.asBoolean()
        node.isInt || node.isLong -> node.asLong()
        node.isFloatingPointNumber -> node.asDouble()
        else -> node.asText()
    }
}
