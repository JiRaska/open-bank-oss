// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.idempotency

import tools.jackson.core.StreamWriteFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * The ONE canonical form request bodies are fingerprinted in, so every service hashes the same
 * request to the same [RequestFingerprint] regardless of how the client serialised it.
 *
 * Canonical form:
 *  - object properties sorted by name, recursively (map keys and DTO properties alike);
 *  - no insignificant whitespace;
 *  - every non-integral number is a `BigDecimal` with trailing zeros stripped and written plain,
 *    so **`1.0`, `1.00` and `1` are the same amount** (`10.50` == `10.5`). Integral JSON numbers
 *    are left as integers, so `1` and `1.0` also collide — deliberate: for money a scale
 *    difference is not a different request;
 *  - **a property whose value is `null` is dropped, so `{"a":null}` equals `{}`** (null and
 *    absent mean the same thing to every DTO here). Array elements keep their order and nulls.
 *
 * The DTO is first converted with the caller's own mapper, so its naming strategy, modules and
 * `@JsonProperty`/`@JsonIgnore` annotations still apply. Raw JSON text is parsed by a separate
 * canonical mapper (BigDecimal for floats), which also writes the normalised tree.
 */
object RequestFingerprints {
    private val canonicalMapper = JsonMapper.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
        .build()

    /** Canonical JSON of [dto], or of the raw JSON text when [dto] is a [String]. `null` → `""`. */
    fun canonical(objectMapper: ObjectMapper, dto: Any?): String {
        if (dto == null) return ""
        // A DTO is converted in memory with the caller's mapper (its naming, modules and
        // annotations apply) and never round-tripped through text: a Float must stay a float
        // node whose decimal value widens through double, exactly as under Jackson 2, or every
        // fingerprint carrying one changes across the upgrade (pinned by RequestFingerprintsGoldenTest).
        val tree: JsonNode = if (dto is String) canonicalMapper.readTree(dto) else objectMapper.valueToTree(dto)
        return canonicalMapper.writeValueAsString(normalise(tree))
    }

    /** [RequestFingerprint] of `method`, `path` and the [canonical] body. */
    fun of(objectMapper: ObjectMapper, method: String, path: String, dto: Any?): String =
        RequestFingerprint.of(method, path, canonical(objectMapper, dto))

    private fun normalise(node: JsonNode): JsonNode = when {
        node.isObject -> {
            val sorted = ObjectNode(JsonNodeFactory.instance)
            node.properties()
                .filterNot { it.value.isNull }
                .sortedBy { it.key }
                .forEach { sorted.set(it.key, normalise(it.value)) }
            sorted
        }
        node.isArray -> ArrayNode(JsonNodeFactory.instance).also { out -> node.forEach { out.add(normalise(it)) } }
        node.isFloatingPointNumber -> JsonNodeFactory.instance.numberNode(node.decimalValue().stripTrailingZeros())
        else -> node
    }
}
