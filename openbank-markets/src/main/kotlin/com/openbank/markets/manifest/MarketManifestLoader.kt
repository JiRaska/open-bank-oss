// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.markets.manifest

import com.openbank.libs.governed.ArtifactRef
import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.governed.JcsParser
import com.openbank.libs.market.DistributionArrangement
import com.openbank.libs.market.OperatingModel
import java.time.Instant
import java.time.format.DateTimeParseException

sealed interface ManifestLoad {
    data class Loaded(val artifact: GovernedArtifact<MarketManifest>) : ManifestLoad

    data class Refused(val finding: ManifestFinding) : ManifestLoad
}

/**
 * Reads a market manifest document under the ADR-0258 trusted profile: strict JSON (duplicate
 * members refused by [JcsParser]), closed member sets at every level, closed enums, no `$ref`,
 * no scripts. The stored `contentHash` is taken as written and checked by [MarketManifestValidator];
 * the loader computes no hash.
 */
object MarketManifestLoader {
    private val ENVELOPE_KEYS =
        setOf("artifactType", "id", "version", "effectiveFrom", "hashProfile", "contentHash", "payload")
    private val PAYLOAD_KEYS = setOf("entityRef", "homeCountry", "hostCountry", "layers", "packs")
    private val LAYER_KEYS = setOf("layer", "operatingModels", "distributionArrangements")
    private val REF_KEYS = setOf("artifactType", "id", "version", "contentHash", "hashProfile")
    private val COUNTRY = Regex("^[A-Z]{2}$")

    fun load(json: String): ManifestLoad = try {
        ManifestLoad.Loaded(parse(JcsParser.parse(json)))
    } catch (e: IllegalArgumentException) {
        ManifestLoad.Refused(ManifestFinding(ManifestRefusal.MALFORMED, e.message ?: "malformed manifest"))
    } catch (e: DateTimeParseException) {
        ManifestLoad.Refused(ManifestFinding(ManifestRefusal.MALFORMED, e.message ?: "malformed instant"))
    }

    private fun parse(tree: Any?): GovernedArtifact<MarketManifest> {
        val root = obj(tree, ENVELOPE_KEYS, "manifest")
        return GovernedArtifact(
            artifactType = text(root, "artifactType"),
            id = text(root, "id"),
            version = int(root, "version"),
            effectiveFrom = Instant.parse(text(root, "effectiveFrom")),
            contentHash = text(root, "contentHash"),
            hashProfile = text(root, "hashProfile"),
            payload = payload(obj(root["payload"], PAYLOAD_KEYS, "payload")),
        )
    }

    private fun payload(p: Map<String, Any?>): MarketManifest {
        val home = text(p, "homeCountry")
        val host = text(p, "hostCountry")
        require(COUNTRY.matches(home) && COUNTRY.matches(host)) { "countries must be ISO 3166-1 alpha-2" }
        return MarketManifest(
            entityRef = text(p, "entityRef"),
            homeCountry = home,
            hostCountry = host,
            layers = list(p, "layers").map { layer(obj(it, LAYER_KEYS, "layer")) },
            packs = list(p, "packs").map { ref(obj(it, REF_KEYS, "pack")) },
        )
    }

    private fun layer(l: Map<String, Any?>) = LayerAxes(
        layer = enumOf(text(l, "layer"), MarketLayer.entries),
        operatingModels = enumSet(l, "operatingModels", OperatingModel.entries),
        distributionArrangements = enumSet(l, "distributionArrangements", DistributionArrangement.entries),
    )

    private fun ref(r: Map<String, Any?>) = ArtifactRef(
        artifactType = text(r, "artifactType"),
        id = text(r, "id"),
        version = int(r, "version"),
        contentHash = text(r, "contentHash"),
        hashProfile = text(r, "hashProfile"),
    )
}

private fun obj(value: Any?, keys: Set<String>, where: String): Map<String, Any?> {
    require(value is Map<*, *>) { "$where must be an object" }
    val unknown = value.keys.map { it.toString() }.toSet() - keys
    require(unknown.isEmpty()) { "$where has unknown members $unknown" }
    val missing = keys - value.keys.map { it.toString() }.toSet()
    require(missing.isEmpty()) { "$where is missing $missing" }
    @Suppress("UNCHECKED_CAST")
    return value as Map<String, Any?>
}

private fun text(m: Map<String, Any?>, key: String): String =
    requireNotNull(m[key] as? String) { "'$key' must be a string" }

private fun int(m: Map<String, Any?>, key: String): Int {
    val d = requireNotNull(m[key] as? Double) { "'$key' must be a number" }
    require(d == Math.rint(d) && d >= 1 && d <= Int.MAX_VALUE) { "'$key' must be a positive integer" }
    return d.toInt()
}

private fun list(m: Map<String, Any?>, key: String): List<Any?> =
    requireNotNull(m[key] as? List<*>) { "'$key' must be an array" }

private fun <E : Enum<E>> enumOf(value: String, entries: List<E>): E =
    requireNotNull(entries.firstOrNull { it.name == value }) { "'$value' is not one of ${entries.map { it.name }}" }

private fun <E : Enum<E>> enumSet(m: Map<String, Any?>, key: String, entries: List<E>): Set<E> {
    val names = list(m, key).map { requireNotNull(it as? String) { "'$key' entries must be strings" } }
    require(names.toSet().size == names.size) { "'$key' must not repeat a value" }
    return names.map { enumOf(it, entries) }.toSet()
}
