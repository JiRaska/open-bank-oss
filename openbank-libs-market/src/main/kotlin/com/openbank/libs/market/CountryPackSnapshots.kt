// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import com.openbank.libs.governed.Jcs
import com.openbank.libs.governed.JcsParser
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Strict, fail-closed reconstruction of the typed manifest from its persisted RFC 8785 snapshot. */
object CountryPackSnapshots {
    fun parse(snapshot: String): CountryPackManifest {
        val stored = snapshot.toByteArray(Charsets.UTF_8)
        require(Jcs.canonicalizeJson(stored).contentEquals(stored)) { "country-pack snapshot is not canonical JCS" }
        val root = JcsParser.parse(snapshot).objectValue("country-pack snapshot")
        root.requireKeys("content", "envelope", "market", "packs", "signature")
        val market = root.requiredMap("market").also {
            it.requireKeys(
                "bankId",
                "channel",
                "customerSegment",
                "establishmentId",
                "hostCountry",
                "mode",
                "offeringId",
            )
        }
        return CountryPackManifest(
            market = MarketKey(
                bankId = UUID.fromString(market.requiredString("bankId")),
                establishmentId = UUID.fromString(market.requiredString("establishmentId")),
                hostCountry = MarketCountry(market.requiredString("hostCountry")),
                mode = PassportMode.valueOf(market.requiredString("mode")),
                offeringId = UUID.fromString(market.requiredString("offeringId")),
                channel = market.requiredString("channel"),
                customerSegment = market.requiredString("customerSegment"),
            ),
            packs = root.requiredList("packs").map { value ->
                value.objectValue("pack reference").also { it.requireKeys("envelopeHash", "packId", "version") }.let {
                    PackReference(
                        it.requiredString("packId"),
                        it.requiredString("version"),
                        it.requiredString("envelopeHash"),
                    )
                }
            },
            content = root.requiredMap("content"),
            envelope = envelope(root.requiredMap("envelope")),
            signature = root.getValue("signature")?.let { value ->
                value.objectValue("signature").also {
                    it.requireKeys("algorithm", "keyId", "signingInputProfile", "value")
                }.let {
                    com.openbank.libs.governed.ArtifactSignature(
                        keyId = it.requiredString("keyId"),
                        algorithm = it.requiredString("algorithm"),
                        value = it.requiredString("value"),
                        signingInputProfile = it.requiredString("signingInputProfile"),
                    )
                }
            },
        )
    }

    private fun envelope(envelope: Map<String, Any?>): CountryPackEnvelope {
        envelope.also {
            it.requireKeys(
                "compatibility", "effectiveFrom", "effectiveUntil", "evidence", "owners",
                "requiredControls", "schemaVersion", "sources", "version",
            )
        }
        val compatibility = envelope.requiredMap("compatibility").also {
            it.requireKeys("maxSchemaVersion", "minSchemaVersion")
        }
        return CountryPackEnvelope(
            schemaVersion = envelope.requiredString("schemaVersion"),
            version = envelope.getValue("version").let { v ->
                require(v is Number) { "version must be an integer" }
                java.math.BigDecimal(v.toString()).intValueExact()
            },
            effectiveFrom = Instant.parse(envelope.requiredString("effectiveFrom")),
            effectiveUntil = envelope["effectiveUntil"]?.let { Instant.parse(it.stringValue("effectiveUntil")) },
            sources = envelope.requiredList("sources").map { value ->
                value.objectValue("source").also {
                    it.requireKeys("applicableFrom", "applicableUntil", "reference", "reviewedOn")
                }.let {
                    CountryPackSource(
                        reference = it.requiredString("reference"),
                        reviewedOn = LocalDate.parse(it.requiredString("reviewedOn")),
                        applicableFrom = LocalDate.parse(it.requiredString("applicableFrom")),
                        applicableUntil = it["applicableUntil"]?.let { date ->
                            LocalDate.parse(date.stringValue("applicableUntil"))
                        },
                    )
                }
            },
            owners = envelope.requiredList("owners").map { value ->
                value.objectValue("owner").also { it.requireKeys("ownerId", "role") }.let {
                    CountryPackOwner(it.requiredString("ownerId"), it.requiredString("role"))
                }
            },
            requiredControls = envelope.requiredList("requiredControls").map { it.stringValue("required control") },
            compatibility = CountryPackCompatibility(
                compatibility.requiredString("minSchemaVersion"),
                compatibility.requiredString("maxSchemaVersion"),
            ),
            evidence = envelope.requiredList("evidence").map { value ->
                value.objectValue("evidence").also { it.requireKeys("evidenceRef", "requirement") }.let {
                    CountryPackEvidence(it.requiredString("requirement"), it.requiredString("evidenceRef"))
                }
            },
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun Any?.objectValue(label: String): Map<String, Any?> =
        this as? Map<String, Any?> ?: throw IllegalArgumentException("$label must be an object")

    private fun Map<String, Any?>.requireKeys(vararg keys: String) {
        require(this.keys == keys.toSet()) {
            "unexpected or missing members: expected ${keys.toSet()}, got ${this.keys}"
        }
    }

    private fun Map<String, Any?>.requiredMap(key: String) = getValue(key).objectValue(key)

    private fun Map<String, Any?>.requiredList(key: String): List<Any?> =
        getValue(key) as? List<*> ?: throw IllegalArgumentException("$key must be an array")

    private fun Map<String, Any?>.requiredString(key: String) = getValue(key).stringValue(key)

    private fun Any?.stringValue(label: String): String =
        this as? String ?: throw IllegalArgumentException("$label must be a string")
}
