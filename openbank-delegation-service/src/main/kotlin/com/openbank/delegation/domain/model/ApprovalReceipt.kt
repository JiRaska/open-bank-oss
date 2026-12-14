// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.domain.model

import java.math.BigInteger
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID

/**
 * The signed statement of ADR-0401 D1: what the bank approved, and where that approval sits in
 * delegation-service's audit chain. Bank-defined values only — the instruction is bound through
 * [payloadSha256], never repeated.
 */
data class ApprovalReceiptStatement(
    val receiptId: UUID,
    val proposalId: UUID,
    val payloadSha256: String,
    val mcpClientId: String,
    val grantId: UUID,
    val approvedAt: Instant,
    val auditProducer: String,
    val auditSeq: Long,
    val auditHash: String,
) {
    /** The object that is signed, for the key [kid]: every field, `signature` excluded. */
    fun body(kid: String): Map<String, Any> = mapOf(
        "type" to ApprovalReceipts.TYPE,
        "v" to ApprovalReceipts.VERSION,
        "receiptId" to receiptId.toString(),
        "proposalId" to proposalId.toString(),
        "payloadSha256" to payloadSha256,
        "mcpClientId" to mcpClientId,
        "grantId" to grantId.toString(),
        "approvedAt" to DateTimeFormatter.ISO_INSTANT.format(approvedAt),
        "auditRef" to mapOf("producer" to auditProducer, "seq" to auditSeq, "hash" to auditHash),
        "kid" to kid,
        "alg" to ApprovalReceipts.ALG,
    )
}

/** Canonical form, signing input and signature encoding of ADR-0401 D1. Pure. */
object ApprovalReceipts {
    const val TYPE = "openbank.mcp.proposal.receipt"
    const val VERSION = 1
    const val ALG = "ES256"

    /** Domain separation: no signature by the receipt key can be replayed as any other statement. */
    private val PREFIX: ByteArray = "openbank.mcp.proposal.receipt.v1".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)

    fun signingInput(body: Map<String, Any>): ByteArray = PREFIX + Jcs.canonicalize(body).toByteArray(Charsets.UTF_8)

    /** The published receipt: the signed body plus its JOSE ES256 signature. */
    fun published(body: Map<String, Any>, joseSignature: String): String =
        Jcs.canonicalize(body + ("signature" to joseSignature))

    private const val COORDINATE_BYTES = 32
    private const val SEQUENCE = 0x30
    private const val INTEGER = 0x02

    /** DER length octet: high bit set = long form, low seven bits = number of length octets. */
    private const val LONG_FORM = 0x80
    private const val LENGTH_BITS = 0x7f
    private const val BYTE_MASK = 0xff

    /**
     * DER `SEQUENCE { INTEGER r, INTEGER s }` (what a managed key and the JCA return) to JOSE
     * ES256: base64url, no padding, of the fixed-width 64-byte `r || s` (RFC 7518 §3.4).
     */
    fun derToJose(der: ByteArray): String {
        require(der.size > 2 && der[0].toInt() == SEQUENCE) { "not a DER ECDSA signature" }
        var i = if ((der[1].toInt() and LONG_FORM) != 0) 2 + (der[1].toInt() and LENGTH_BITS) else 2
        fun integer(): ByteArray {
            require(der[i].toInt() == INTEGER) { "not a DER ECDSA signature" }
            val len = der[i + 1].toInt() and BYTE_MASK
            val value = der.copyOfRange(i + 2, i + 2 + len)
            i += 2 + len
            val magnitude = BigInteger(1, value)
            require(magnitude.bitLength() <= COORDINATE_BYTES * Byte.SIZE_BITS) {
                "ECDSA coordinate exceeds P-256 width"
            }
            // toByteArray() may carry one leading sign byte; drop it, then left-pad to the fixed width.
            val unsigned = magnitude.toByteArray()
                .let { if (it.size > COORDINATE_BYTES) it.copyOfRange(1, it.size) else it }
            return ByteArray(COORDINATE_BYTES - unsigned.size) + unsigned
        }
        val rs = integer() + integer()
        return Base64.getUrlEncoder().withoutPadding().encodeToString(rs)
    }

    /** JOSE `r || s` back to DER, for JCA verification. */
    fun joseToDer(jose: String): ByteArray {
        val rs = Base64.getUrlDecoder().decode(jose)
        require(rs.size == 2 * COORDINATE_BYTES) { "ES256 signature must be 64 bytes" }
        fun encode(part: ByteArray): ByteArray {
            val v = BigInteger(1, part).toByteArray()
            return byteArrayOf(INTEGER.toByte(), v.size.toByte()) + v
        }
        val body = encode(rs.copyOfRange(0, COORDINATE_BYTES)) + encode(rs.copyOfRange(COORDINATE_BYTES, rs.size))
        return byteArrayOf(SEQUENCE.toByte(), body.size.toByte()) + body
    }
}

/**
 * RFC 8785 JSON Canonicalization Scheme, for the value kinds a receipt contains: objects with
 * string keys, strings, and integers. Anything else is refused rather than serialised in a form
 * JCS might define differently (e.g. non-integral numbers), so a receipt can never be signed in a
 * shape an independent JCS verifier would canonicalise otherwise.
 */
object Jcs {
    private const val DEFAULT_MAX_CHARS = 65_536
    private const val MAX_DEPTH = 64
    private const val INITIAL_BUILDER_CAPACITY = 256

    /** Canonicalize without allocating past the caller's bound or recursing without limit. */
    fun canonicalize(value: Any?, maxChars: Int = DEFAULT_MAX_CHARS): String {
        require(maxChars >= 0) { "JCS output bound must not be negative" }
        return Writer(maxChars).also { it.write(value, 0) }.out.toString()
    }

    private class Writer(val maxChars: Int) {
        val out = StringBuilder(minOf(maxChars, INITIAL_BUILDER_CAPACITY))

        fun append(text: String) {
            require(out.length + text.length <= maxChars) { "JCS output exceeds $maxChars characters" }
            out.append(text)
        }

        fun write(value: Any?, depth: Int) {
            require(depth <= MAX_DEPTH) { "JCS nesting exceeds $MAX_DEPTH levels" }
            when (value) {
                is String -> string(value)
                is Int, is Long -> append(value.toString())
                is Map<*, *> -> {
                    // RFC 8785 §3.2.3: members sorted by their names as UTF-16 code units, which is
                    // exactly Kotlin's String ordering.
                    val keys = value.keys.map { requireNotNull(it as? String) { "JCS keys must be strings" } }
                    append("{")
                    keys.sorted().forEachIndexed { n, key ->
                        if (n > 0) append(",")
                        string(key)
                        append(":")
                        write(value[key], depth + 1)
                    }
                    append("}")
                }
                else -> throw IllegalArgumentException(
                    "JCS value not supported in a receipt: ${value?.javaClass?.simpleName}",
                )
            }
        }

        /** ECMAScript JSON.stringify string escaping (RFC 8785 §3.2.2.2), rejecting malformed UTF-16. */
        private fun string(s: String) {
            append("\"")
            var i = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c.isHighSurrogate() -> {
                        require(i + 1 < s.length && s[i + 1].isLowSurrogate()) { "JCS string has a lone surrogate" }
                        append(c.toString() + s[i + 1])
                        i++
                    }
                    c.isLowSurrogate() -> throw IllegalArgumentException("JCS string has a lone surrogate")
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c == '\b' -> append("\\b")
                    c == '\u000C' -> append("\\f")
                    c == '\n' -> append("\\n")
                    c == '\r' -> append("\\r")
                    c == '\t' -> append("\\t")
                    c < ' ' -> append("\\u%04x".format(c.code))
                    else -> append(c.toString())
                }
                i++
            }
            append("\"")
        }
    }
}
