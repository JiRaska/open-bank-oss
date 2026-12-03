// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.governed

import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest

/**
 * A payload that can be hashed by a [HashProfile]: it exposes the JSON value model (`Map`, `List`,
 * `String`, `Boolean`, integers, finite `Double`, `null`) the profile canonicalises. A payload type
 * carries money and rates as [DecimalString], never as a number.
 */
fun interface GovernedPayload {
    fun canonicalValue(): Any?
}

/**
 * A named, pure hashing rule (ADR-0394 D7 "Hash and signature"). The id is stored next to every
 * hash so a verifier recomputes a hash with the SAME rule that produced it; an existing pack family
 * adopts the envelope by registering its own legacy profile, never by being rehashed with this one.
 */
interface HashProfile {
    val id: String

    /** Lower-case SHA-256 hex of the profile's canonical form of [payload]. */
    fun hash(payload: GovernedPayload): String

    /**
     * Lower-case SHA-256 hex of the profile's canonical form of the serialised document [bytes].
     * `governed-rfc8785-v1` refuses input over [Jcs.MAX_INPUT_BYTES] or nested deeper than
     * [Jcs.MAX_DEPTH] with [JcsLimitExceeded].
     */
    fun hashBytes(bytes: ByteArray): String
}

/** `governed-rfc8785-v1`: SHA-256 over the RFC 8785 (JCS) canonical UTF-8 form, see [Jcs]. */
object Rfc8785HashProfile : HashProfile {
    const val ID = "governed-rfc8785-v1"

    override val id: String = ID

    override fun hash(payload: GovernedPayload): String = sha256Hex(Jcs.canonicalBytes(payload.canonicalValue()))

    override fun hashBytes(bytes: ByteArray): String = sha256Hex(Jcs.canonicalizeJson(bytes))
}

/**
 * Explicit set of the hash profiles a verifier accepts. Built by the caller (no global mutable
 * state); a profile id that is not registered is refused by [GovernedArtifactVerifier].
 */
class HashProfileRegistry(profiles: Collection<HashProfile>) {
    private val byId: Map<String, HashProfile> = profiles.associateBy { it.id }

    init {
        require(byId.size == profiles.size) { "duplicate hash profile id in ${profiles.map { it.id }}" }
        byId.keys.forEach { require(it.isNotBlank()) { "hash profile id must not be blank" } }
    }

    fun find(id: String): HashProfile? = byId[id]

    val ids: Set<String> get() = byId.keys

    companion object {
        /** A registry holding only [Rfc8785HashProfile]. */
        fun governedDefault(): HashProfileRegistry = HashProfileRegistry(listOf(Rfc8785HashProfile))
    }
}

/**
 * A fixed-scale decimal carried as a JSON STRING (e.g. `"12.50"`, `"0.0350"`), the only way money
 * and rates enter a governed payload. The scale is part of the value: `"4.50"` and `"4.5"` are
 * different strings and hash differently, which is intended.
 */
@JvmInline
value class DecimalString private constructor(val value: String) {
    fun toBigDecimal(): BigDecimal = BigDecimal(value)

    override fun toString(): String = value

    companion object {
        private val SHAPE = Regex("^-?(0|[1-9][0-9]*)(\\.[0-9]+)?$")

        /** Parses an already-fixed-scale literal; refuses exponents, `+`, leading zeros and `-0`. */
        fun parse(literal: String): DecimalString {
            require(SHAPE.matches(literal)) { "not a plain fixed-scale decimal: \"$literal\"" }
            require(BigDecimal(literal).signum() != 0 || !literal.startsWith("-")) { "negative zero: \"$literal\"" }
            return DecimalString(literal)
        }

        /** [amount] at exactly [scale] fractional digits; refuses a value that would need rounding. */
        fun of(amount: BigDecimal, scale: Int): DecimalString {
            require(scale >= 0) { "scale must be >= 0" }
            val scaled = requireNotNull(runCatching { amount.setScale(scale, RoundingMode.UNNECESSARY) }.getOrNull()) {
                "$amount does not fit scale $scale without rounding"
            }
            return parse(if (scaled.signum() == 0) scaled.abs().toPlainString() else scaled.toPlainString())
        }
    }
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
