// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.markets.manifest

import com.openbank.libs.governed.ArtifactApproval
import com.openbank.libs.governed.ArtifactRef
import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.governed.EffectiveUntil
import com.openbank.libs.governed.EndSemantics
import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.governed.JcsParser
import com.openbank.libs.market.DistributionArrangement
import com.openbank.libs.market.OperatingModel
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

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
    private val REQUIRED_ENVELOPE_KEYS =
        setOf("artifactType", "id", "version", "effectiveFrom", "hashProfile", "contentHash", "payload")
    private val OPTIONAL_ENVELOPE_KEYS = setOf(
        "envelopeFormat", "effectiveUntil", "schemaRef", "signature", "approval", "approvalPolicy",
        "legalSources", "owner", "lifecycleState", "dependencies",
    )
    private val INSTANT_END_KEYS = setOf("kind", "at", "semantics")
    private val LOCAL_DATE_END_KEYS = setOf("kind", "date", "zone", "semantics")
    private val SIGNATURE_KEYS = setOf("keyId", "algorithm", "value", "signingInputProfile")
    private val APPROVAL_KEYS = setOf("policyRef", "maker", "checker", "decidedAt")
    private val PAYLOAD_KEYS = setOf("entityRef", "homeCountry", "hostCountry", "layers", "packs")
    private val LAYER_KEYS = setOf("layer", "operatingModels", "distributionArrangements")
    private val REF_KEYS = setOf("artifactType", "id", "version", "contentHash", "hashProfile")
    private val COUNTRY = Regex("^[A-Z]{2}$")

    fun load(json: String): ManifestLoad = try {
        ManifestLoad.Loaded(parse(JcsParser.parse(json)))
    } catch (e: IllegalArgumentException) {
        ManifestLoad.Refused(ManifestFinding(ManifestRefusal.MALFORMED, e.message ?: "malformed manifest"))
    } catch (e: DateTimeException) {
        ManifestLoad.Refused(ManifestFinding(ManifestRefusal.MALFORMED, e.message ?: "malformed date or instant"))
    }

    private fun parse(tree: Any?): GovernedArtifact<MarketManifest> {
        val root = obj(tree, REQUIRED_ENVELOPE_KEYS, "manifest", OPTIONAL_ENVELOPE_KEYS)
        optionalText(root, "envelopeFormat")?.let {
            require(it == GovernedArtifact.ENVELOPE_FORMAT_V1) { "unknown envelope format '$it'" }
        }
        return GovernedArtifact(
            artifactType = text(root, "artifactType"),
            id = text(root, "id"),
            version = int(root, "version"),
            effectiveFrom = Instant.parse(text(root, "effectiveFrom")),
            contentHash = text(root, "contentHash"),
            hashProfile = text(root, "hashProfile"),
            payload = payload(obj(root["payload"], PAYLOAD_KEYS, "payload")),
            effectiveUntil = if ("effectiveUntil" in root) end(root["effectiveUntil"]) else null,
            schemaRef = optionalText(root, "schemaRef"),
            signature = optionalObject(root, "signature", SIGNATURE_KEYS)?.let(::signature),
            approval = optionalObject(root, "approval", APPROVAL_KEYS)?.let(::approval),
            approvalPolicy = optionalText(root, "approvalPolicy"),
            legalSources = optionalList(root, "legalSources").map {
                requireNotNull(it as? String) { "legalSources entries must be strings" }
            },
            owner = optionalText(root, "owner"),
            lifecycleState = optionalText(root, "lifecycleState"),
            dependencies = refs(optionalList(root, "dependencies"), "dependencies"),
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
            packs = refs(list(p, "packs"), "packs"),
        )
    }

    private fun layer(l: Map<String, Any?>) = LayerAxes(
        layer = enumOf(text(l, "layer"), MarketLayer.entries),
        operatingModels = enumSet(l, "operatingModels", OperatingModel.entries),
        distributionArrangements = enumSet(l, "distributionArrangements", DistributionArrangement.entries),
    )

    private fun end(value: Any?): EffectiveUntil {
        val fields = obj(value, setOf("kind", "semantics"), "effectiveUntil", setOf("at", "date", "zone"))
        val semantics = enumOf(text(fields, "semantics"), EndSemantics.entries)
        return when (text(fields, "kind")) {
            "instant" -> {
                obj(fields, INSTANT_END_KEYS, "effectiveUntil")
                EffectiveUntil.AtInstant(Instant.parse(text(fields, "at")), semantics)
            }
            "localDate" -> {
                obj(fields, LOCAL_DATE_END_KEYS, "effectiveUntil")
                EffectiveUntil.OnLocalDate(
                    LocalDate.parse(text(fields, "date")),
                    ZoneId.of(text(fields, "zone")),
                    semantics,
                )
            }
            else -> throw IllegalArgumentException("unknown effectiveUntil kind")
        }
    }

    private fun signature(s: Map<String, Any?>) = ArtifactSignature(
        keyId = text(s, "keyId"),
        algorithm = text(s, "algorithm"),
        value = text(s, "value"),
        signingInputProfile = text(s, "signingInputProfile"),
    )

    private fun approval(a: Map<String, Any?>) = ArtifactApproval(
        policyRef = text(a, "policyRef"),
        maker = text(a, "maker"),
        checker = text(a, "checker"),
        decidedAt = Instant.parse(text(a, "decidedAt")),
    )

    private fun refs(values: List<Any?>, key: String) = values.map { ref(obj(it, REF_KEYS, key)) }

    private fun ref(r: Map<String, Any?>) = ArtifactRef(
        artifactType = text(r, "artifactType"),
        id = text(r, "id"),
        version = int(r, "version"),
        contentHash = text(r, "contentHash"),
        hashProfile = text(r, "hashProfile"),
    )
}

private fun obj(value: Any?, keys: Set<String>, where: String, optional: Set<String> = emptySet()): Map<String, Any?> {
    require(value is Map<*, *>) { "$where must be an object" }
    val actual = value.keys.map { it.toString() }.toSet()
    val unknown = actual - keys - optional
    require(unknown.isEmpty()) { "$where has unknown members $unknown" }
    val missing = keys - actual
    require(missing.isEmpty()) { "$where is missing $missing" }
    @Suppress("UNCHECKED_CAST")
    return value as Map<String, Any?>
}

private fun text(m: Map<String, Any?>, key: String): String =
    requireNotNull(m[key] as? String) { "'$key' must be a string" }

private fun optionalText(m: Map<String, Any?>, key: String): String? = if (key in m) text(m, key) else null

private fun optionalList(m: Map<String, Any?>, key: String): List<Any?> = if (key in m) list(m, key) else emptyList()

private fun optionalObject(m: Map<String, Any?>, key: String, fields: Set<String>): Map<String, Any?>? =
    if (key in m) obj(m[key], fields, key) else null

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
