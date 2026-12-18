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

    /** A field whose name contains one of these (lower-cased) is dropped whole, at any nesting depth. */
    private val EVIDENCE_KEYS: Set<String> = setOf("signatureb64", "signedpayloadb64")

    /** First characters of an object, an array, or a string that holds JSON again. */
    private val JSON_STARTS: Set<String> = setOf("{", "[", "\"")

    /** Stored in place of a string value that could not be projected; see [projectText]. */
    const val WITHHELD_EMBEDDED = "<withheld: embedded value could not be projected>"

    /** How many levels of JSON inside a string value are opened. */
    const val MAX_EMBEDDED_DEPTH = 4

    /** The longest string value that is opened, and the longest that is stored. */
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
        return convertObject(project(node, Rules(PII_KEYS), depth = 0) as ObjectNode)
    }

    /**
     * The form of a raw body that may be quarantined: the same JSON without its [EVIDENCE_KEYS] fields,
     * otherwise unmasked. It is written from the parsed tree, so whitespace is not kept, and neither is
     * anything the projection did not read. `null` when it cannot be established.
     */
    fun withoutEvidence(raw: String): String? {
        val kept = parse(raw)?.let { lossless.writeValueAsString(project(it, Rules(emptyMap()), depth = 0)) }
        return kept?.takeUnless(::namesEvidence)
    }

    /** Lower-cased field names to mask. [names] finds one used as a field in text that does not parse. */
    private class Rules(val masked: Map<String, MaskStrategy>) {
        private val field by lazy {
            masked.keys.takeIf { it.isNotEmpty() }?.joinToString("|", "(?<![a-z0-9_])(", ")[\"'\\\\\\s]*:")?.toRegex()
        }

        fun names(text: String): Boolean {
            val plain = unescaped(text) ?: return true
            return field?.containsMatchIn(plain) == true
        }
    }

    /** Whether [text] contains an [EVIDENCE_KEYS] name, in any letter case and also when escaped. */
    private fun namesEvidence(text: String): Boolean {
        val plain = unescaped(text) ?: return true
        return EVIDENCE_KEYS.any { it in plain }
    }

    private fun parse(text: String): JsonNode? = runCatching { lossless.readTree(text) }.getOrNull()

    private fun project(node: JsonNode, rules: Rules, depth: Int): JsonNode = when {
        node.isObject -> projectObject(node, rules, depth)
        node.isArray -> lossless.createArrayNode().apply { node.forEach { add(project(it, rules, depth)) } }
        node.isTextual -> projectText(node, rules, depth)
        else -> node
    }

    private fun projectObject(node: JsonNode, rules: Rules, depth: Int): ObjectNode {
        val out = lossless.createObjectNode()
        node.fieldNames().asSequence().filterNot(::namesEvidence).forEach { field ->
            val child = node.get(field)
            val strategy = rules.masked[field.lowercase()]
            val projected = if (strategy != null && !child.isNull) {
                storable(PiiMask.apply(strategy, child.asText()))
            } else {
                project(child, rules, depth)
            }
            out.set<JsonNode>(field, projected)
        }
        return out
    }

    /**
     * A string value that holds JSON is opened, projected by the same rules and written back as a
     * string. One nested too deep, or one that does not parse and names a field the rules apply to, is
     * replaced by [WITHHELD_EMBEDDED], and so is any text that is too long or still names evidence. Only
     * that value is withheld, the event is stored.
     */
    private fun projectText(node: JsonNode, rules: Rules, depth: Int): JsonNode {
        val text = node.asText()
        val projected = when {
            // The length bound comes first: nothing below reads a longer value.
            text.length > MAX_EMBEDDED_CHARS -> WITHHELD_EMBEDDED
            text.trimStart().take(1) !in JSON_STARTS -> text
            depth >= MAX_EMBEDDED_DEPTH -> WITHHELD_EMBEDDED
            else -> parse(text)?.let { lossless.writeValueAsString(project(it, rules, depth + 1)) }
                ?: text.takeUnless(rules::names)
        }
        return storable(projected)
    }

    /** [text] as it may be stored; the length bound holds for the written value too, not only for its input. */
    private fun storable(text: String?): TextNode =
        TextNode(text?.takeUnless { it.length > MAX_EMBEDDED_CHARS || namesEvidence(it) } ?: WITHHELD_EMBEDDED)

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

private const val HEX = 16
private const val ESCAPE_DIGITS = 4

/**
 * Lower-cased [text] with its unicode escapes resolved, also those escaped again by an outer string;
 * `null` when [PayloadMasker.MAX_EMBEDDED_DEPTH] rounds do not resolve them all.
 */
private fun unescaped(text: String): String? {
    var plain = text
    repeat(PayloadMasker.MAX_EMBEDDED_DEPTH) {
        val next = unescapedOnce(plain)
        if (next.length == plain.length) return plain.lowercase()
        plain = next
    }
    return null
}

/** One pass, left to right: a run of backslashes, a run of `u` and four hex digits become one character. */
private fun unescapedOnce(text: String): String {
    if ("\\u" !in text) return text
    val out = StringBuilder(text.length)
    var at = 0
    while (at < text.length) {
        val letters = text.skip(at, '\\')
        val digits = text.skip(letters, 'u')
        val code = if (letters > at && digits > letters) text.hexAt(digits) else null
        if (code == null) {
            val end = maxOf(digits, at + 1)
            out.append(text, at, end)
            at = end
        } else {
            out.append(code)
            at = digits + ESCAPE_DIGITS
        }
    }
    return out.toString()
}

/** The index after the run of [char] that starts at [from]. */
private fun String.skip(from: Int, char: Char): Int {
    var at = from
    while (at < length && this[at] == char) at++
    return at
}

private fun String.hexAt(from: Int): Char? {
    if (from + ESCAPE_DIGITS > length) return null
    val digits = substring(from, from + ESCAPE_DIGITS)
    return if (digits.all { it.digitToIntOrNull(HEX) != null }) digits.toInt(HEX).toChar() else null
}
