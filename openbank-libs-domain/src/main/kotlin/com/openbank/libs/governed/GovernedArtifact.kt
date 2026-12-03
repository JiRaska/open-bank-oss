// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.governed

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

private fun requireText(value: String, name: String) = require(value.isNotBlank()) { "$name must not be blank" }

private fun requireHash(value: String, name: String) =
    require(SHA256_HEX.matches(value)) { "$name must be 64 lower-case hex characters" }

/** Whether the end bound of an effective interval is itself inside the interval. */
enum class EndSemantics { EXCLUSIVE, INCLUSIVE }

/**
 * End of an artefact's effective interval, with its semantics always explicit (ADR-0394 D7).
 * A local date carries its zone; the interval never depends on the reader's default zone.
 */
sealed interface EffectiveUntil {
    val semantics: EndSemantics

    /** First instant NOT covered by the interval. */
    fun exclusiveEnd(): Instant

    fun canonicalValue(): Map<String, Any?>

    data class AtInstant(val instant: Instant, override val semantics: EndSemantics) : EffectiveUntil {
        override fun exclusiveEnd(): Instant =
            if (semantics == EndSemantics.EXCLUSIVE) instant else instant.plusNanos(1)

        override fun canonicalValue(): Map<String, Any?> =
            mapOf("kind" to "instant", "at" to instant.toString(), "semantics" to semantics.name)
    }

    /** EXCLUSIVE ends at the start of [date] in [zone]; INCLUSIVE covers the whole of [date]. */
    data class OnLocalDate(val date: LocalDate, val zone: ZoneId, override val semantics: EndSemantics) :
        EffectiveUntil {
        override fun exclusiveEnd(): Instant {
            val day = if (semantics == EndSemantics.EXCLUSIVE) date else date.plusDays(1)
            return day.atStartOfDay(zone).toInstant()
        }

        override fun canonicalValue(): Map<String, Any?> = mapOf(
            "kind" to "localDate",
            "date" to date.toString(),
            "zone" to zone.id,
            "semantics" to semantics.name,
        )
    }
}

/** Signature over the artefact's `envelopeHash`; the crypto lives behind [SignatureVerifier]. */
data class ArtifactSignature(
    val keyId: String,
    val algorithm: String,
    val value: String,
    val signingInputProfile: String = SIGNING_INPUT_ENVELOPE_HASH_V1,
) {
    init {
        requireText(keyId, "signature.keyId")
        requireText(algorithm, "signature.algorithm")
        requireText(value, "signature.value")
        requireText(signingInputProfile, "signature.signingInputProfile")
    }

    companion object {
        /** Signing input = UTF-8 bytes of the lower-case hex `envelopeHash` (governed-envelope-v1). */
        const val SIGNING_INPUT_ENVELOPE_HASH_V1 = "governed-envelope-v1/envelope-hash"
    }
}

/** Four-eyes approval record; the maker can never be the checker. */
data class ArtifactApproval(val policyRef: String, val maker: String, val checker: String, val decidedAt: Instant) {
    init {
        requireText(policyRef, "approval.policyRef")
        requireText(maker, "approval.maker")
        requireText(checker, "approval.checker")
        require(maker != checker) { "approval maker and checker must differ (four-eyes)" }
    }

    fun canonicalValue(): Map<String, Any?> =
        mapOf("policyRef" to policyRef, "maker" to maker, "checker" to checker, "decidedAt" to decidedAt.toString())
}

/** A pinned reference to another governed artefact, by its content hash and the profile that made it. */
data class ArtifactRef(
    val artifactType: String,
    val id: String,
    val version: Int,
    val contentHash: String,
    val hashProfile: String,
) {
    init {
        requireText(artifactType, "ref.artifactType")
        requireText(id, "ref.id")
        require(version >= 1) { "ref.version must be >= 1" }
        requireHash(contentHash, "ref.contentHash")
        requireText(hashProfile, "ref.hashProfile")
    }

    fun canonicalValue(): Map<String, Any?> = mapOf(
        "artifactType" to artifactType,
        "id" to id,
        "version" to version,
        "contentHash" to contentHash,
        "hashProfile" to hashProfile,
    )
}

/**
 * The shared governed-artifact envelope (ADR-0394 D7 "Common envelope wraps, never rehashes").
 *
 * Immutable and validated on construction; it reads no clock. `contentHash` is stored as given, so a
 * legacy family wraps its EXISTING hash under its own `hashProfile`; [GovernedArtifactVerifier]
 * recomputes it with that same profile. New artefacts use [seal].
 *
 * [envelopeHash] = `governed-rfc8785-v1` over every envelope field EXCEPT `payload` (represented by
 * `contentHash` + `hashProfile`), `signature` (it signs this hash) and `lifecycleState` (operational
 * state; a lifecycle transition does not re-sign). An `envelopeFormat` marker binds the field set.
 */
data class GovernedArtifact<P : GovernedPayload>(
    val artifactType: String,
    val id: String,
    val version: Int,
    val effectiveFrom: Instant,
    val contentHash: String,
    val hashProfile: String,
    val payload: P,
    val effectiveUntil: EffectiveUntil? = null,
    val schemaRef: String? = null,
    val signature: ArtifactSignature? = null,
    val approval: ArtifactApproval? = null,
    val approvalPolicy: String? = null,
    val legalSources: List<String> = emptyList(),
    val owner: String? = null,
    val lifecycleState: String? = null,
    val dependencies: List<ArtifactRef> = emptyList(),
) {
    init {
        requireText(artifactType, "artifactType")
        requireText(id, "id")
        require(version >= 1) { "version must be >= 1" }
        requireHash(contentHash, "contentHash")
        requireText(hashProfile, "hashProfile")
        effectiveUntil?.let {
            require(it.exclusiveEnd() > effectiveFrom) { "effectiveUntil must end after effectiveFrom" }
        }
        schemaRef?.let { requireText(it, "schemaRef") }
        approvalPolicy?.let { requireText(it, "approvalPolicy") }
        owner?.let { requireText(it, "owner") }
        lifecycleState?.let { requireText(it, "lifecycleState") }
        legalSources.forEach { requireText(it, "legalSources[]") }
        require(legalSources.toSet().size == legalSources.size) { "legalSources must not repeat" }
        val refKeys = dependencies.map { Triple(it.artifactType, it.id, it.version) }
        require(refKeys.toSet().size == refKeys.size) { "dependencies must not repeat an artefact version" }
    }

    /** True when [at] lies in [effectiveFrom, end) — the end per [EffectiveUntil.semantics]. */
    fun isEffectiveAt(at: Instant): Boolean =
        at >= effectiveFrom && (effectiveUntil == null || at < effectiveUntil.exclusiveEnd())

    /** The JSON value [envelopeHash] is computed over. */
    fun envelopeCanonicalValue(): Map<String, Any?> = buildMap {
        put("envelopeFormat", ENVELOPE_FORMAT_V1)
        put("artifactType", artifactType)
        put("id", id)
        put("version", version)
        put("effectiveFrom", effectiveFrom.toString())
        put("contentHash", contentHash)
        put("hashProfile", hashProfile)
        effectiveUntil?.let { put("effectiveUntil", it.canonicalValue()) }
        schemaRef?.let { put("schemaRef", it) }
        approval?.let { put("approval", it.canonicalValue()) }
        approvalPolicy?.let { put("approvalPolicy", it) }
        put("legalSources", legalSources)
        owner?.let { put("owner", it) }
        put("dependencies", dependencies.map { it.canonicalValue() })
    }

    /** `governed-rfc8785-v1` SHA-256 of [envelopeCanonicalValue]; the signing input. */
    fun envelopeHash(): String = sha256Hex(Jcs.canonicalBytes(envelopeCanonicalValue()))

    companion object {
        const val ENVELOPE_FORMAT_V1 = "governed-envelope-v1"

        /** Builds an artefact whose `contentHash` is computed from [payload] with [profile]. */
        fun <P : GovernedPayload> seal(
            artifactType: String,
            id: String,
            version: Int,
            effectiveFrom: Instant,
            payload: P,
            profile: HashProfile = Rfc8785HashProfile,
        ): GovernedArtifact<P> = GovernedArtifact(
            artifactType = artifactType,
            id = id,
            version = version,
            effectiveFrom = effectiveFrom,
            contentHash = profile.hash(payload),
            hashProfile = profile.id,
            payload = payload,
        )
    }
}
