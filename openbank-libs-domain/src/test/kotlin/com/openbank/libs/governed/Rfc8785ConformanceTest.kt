// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.governed

import io.kotest.property.Arb
import io.kotest.property.arbitrary.double
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.math.BigDecimal
import java.math.BigInteger

/**
 * RFC 8785 conformance of [Jcs] / `governed-rfc8785-v1`.
 *
 * Sources of the vectors:
 * - RFC 8785 Appendix B, "Number Serialization Samples" (IEEE-754 hex -> expected text),
 *   https://www.rfc-editor.org/rfc/rfc8785#appendix-B, each row also re-checked against V8.
 * - RFC 8785 §3.2.2 (whitespace/number/string example, expected UTF-8 per §3.2.4) and §3.2.3
 *   (sorting example), committed under `governed/rfc8785/` as input JSON + expected UTF-8 hex.
 * - 5000 pseudo-random IEEE-754 bit patterns whose expected text is ECMAScript
 *   `Number.prototype.toString` as computed by V8 — RFC 8785 §3.2.2.3 defines number serialisation
 *   as exactly that algorithm (`v8-random-doubles.txt`, generation recipe in its header).
 */
class Rfc8785ConformanceTest {
    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/governed/rfc8785/$name")) { "missing $name" }.readAllBytes()

    private fun hexToBytes(hex: String): ByteArray = hex.trim().chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @ParameterizedTest(name = "Appendix B {0} -> {1}")
    @CsvSource(
        "0000000000000000, 0",
        "8000000000000000, 0",
        "0000000000000001, 5e-324",
        "8000000000000001, -5e-324",
        "7fefffffffffffff, 1.7976931348623157e+308",
        "ffefffffffffffff, -1.7976931348623157e+308",
        "4340000000000000, 9007199254740992",
        "c340000000000000, -9007199254740992",
        "4430000000000000, 295147905179352830000",
        "44b52d02c7e14af5, 9.999999999999997e+22",
        "44b52d02c7e14af6, 1e+23",
        "44b52d02c7e14af7, 1.0000000000000001e+23",
        "444b1ae4d6e2ef4e, 999999999999999700000",
        "444b1ae4d6e2ef4f, 999999999999999900000",
        "444b1ae4d6e2ef50, 1e+21",
        "3eb0c6f7a0b5ed8c, 9.999999999999997e-7",
        "3eb0c6f7a0b5ed8d, 0.000001",
        "41b3de4355555553, 333333333.3333332",
        "41b3de4355555554, 333333333.33333325",
        "41b3de4355555555, 333333333.3333333",
        "41b3de4355555556, 333333333.3333334",
        "41b3de4355555557, 333333333.33333343",
        "becbf647612f3696, -0.0000033333333333333333",
        "43143ff3c1cb0959, 1424953923781206.2",
    )
    fun `appendix B number serialisation`(bits: String, expected: String) {
        val d = Double.fromBits(java.lang.Long.parseUnsignedLong(bits, 16))
        assertThat(Jcs.formatNumber(d)).isEqualTo(expected)
        assertThat(Jcs.canonicalString(d)).isEqualTo(expected)
    }

    @ParameterizedTest
    @CsvSource("7fffffffffffffff", "7ff0000000000000", "fff0000000000000")
    fun `appendix B NaN and Infinity are refused`(bits: String) {
        val d = Double.fromBits(java.lang.Long.parseUnsignedLong(bits, 16))
        assertThatThrownBy { Jcs.canonicalString(d) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `section 3_2_2 example canonicalises to the published UTF-8 bytes`() {
        val out = Jcs.canonicalizeJson(resource("sec-3.2.2-input.json"))
        assertThat(out).isEqualTo(hexToBytes(String(resource("sec-3.2.2-expected.hex"))))
        assertThat(String(out, Charsets.UTF_8))
            .startsWith("{\"literals\":[null,true,false],\"numbers\":[333333333.3333333,1e+30,4.5,0.002,1e-27],")
    }

    @Test
    fun `section 3_2_3 sorting example orders members by UTF-16 code units`() {
        val out = Jcs.canonicalizeJson(resource("sec-3.2.3-input.json"))
        assertThat(out).isEqualTo(hexToBytes(String(resource("sec-3.2.3-expected.hex"))))
        val keys = (JcsParser.parse(String(out, Charsets.UTF_8)) as Map<*, *>).keys.toList()
        assertThat(keys).containsExactly("\r", "1", "\u0080", "\u00f6", "\u20ac", "\ud83d\ude00", "\ufb33")
    }

    @Test
    fun `5000 random doubles serialise exactly as ECMAScript does`() {
        val rows = String(resource("v8-random-doubles.txt")).lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertThat(rows).hasSize(5000)
        val mismatches = rows.mapNotNull { row ->
            val (bits, expected) = row.split(' ')
            val actual = Jcs.formatNumber(Double.fromBits(java.lang.Long.parseUnsignedLong(bits, 16)))
            if (actual == expected) null else "$bits: expected $expected got $actual"
        }
        assertThat(mismatches).isEmpty()
    }

    @Test
    fun `number serialisation round-trips and is idempotent (property)`(): Unit = runBlocking {
        checkAll(2000, Arb.double(includeNonFiniteEdgeCases = false)) { d ->
            val text = Jcs.formatNumber(d)
            assertThat(text.toDouble()).isEqualTo(if (d == 0.0) 0.0 else d)
            assertThat(Jcs.canonicalString(JcsParser.parse(text))).isEqualTo(text)
        }
    }

    @Test
    fun `string escaping follows section 3_2_2_2`() {
        val controls = (0 until 0x20).map { it.toChar() }.joinToString("")
        val expected = buildString {
            append('"')
            for (c in controls) {
                append(
                    when (c) {
                        '\b' -> "\\b"
                        '\t' -> "\\t"
                        '\n' -> "\\n"
                        '\u000C' -> "\\f"
                        '\r' -> "\\r"
                        else -> "\\u" + c.code.toString(16).padStart(4, '0')
                    },
                )
            }
            append("\\\"\\\\/\u007f\u2028\ud83d\ude00\"")
        }
        assertThat(Jcs.canonicalString(controls + "\"\\/\u007f\u2028\ud83d\ude00")).isEqualTo(expected)
    }

    @Test
    fun `integers are exact within 2^53 and refused beyond`(): Unit = runBlocking {
        checkAll(500, Arb.long(-(1L shl 53), 1L shl 53)) { v ->
            assertThat(Jcs.canonicalString(v)).isEqualTo(v.toString())
        }
        assertThat(Jcs.canonicalString(listOf(1, 2.toShort(), 3.toByte()))).isEqualTo("[1,2,3]")
        assertThatThrownBy { Jcs.canonicalString((1L shl 53) + 1) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `money-shaped numbers are refused - they must be decimal strings`() {
        listOf<Any>(BigDecimal("12.50"), BigInteger.TEN, 0.1f, Any()).forEach { v ->
            assertThatThrownBy {
                Jcs.canonicalString(mapOf("amount" to v))
            }.isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThatThrownBy { Jcs.canonicalString(mapOf(1 to "x")) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `lone surrogates are refused in values and in parsed escapes`() {
        listOf("\ud83d", "\ude00", "a\ud83dz").forEach { s ->
            assertThatThrownBy { Jcs.canonicalString(s) }.isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThatThrownBy { JcsParser.parse("\"\\ud83d\"") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "{\"a\":1,\"a\":2}", "[1,]", "{\"a\" 1}", "01", "1.", "1e", "-", "+1", "1e999", "tru", "\"\\x\"",
            "\"\\u12\"", "\"\\u12g4\"", "[1] x", "{", "\"abc", "nul", "{\"a\":1,}", ".5",
        ],
    )
    fun `parser refuses malformed or ambiguous JSON`(text: String?) {
        assertThatThrownBy { JcsParser.parse(text ?: "") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `parser refuses raw control characters inside strings`() {
        assertThatThrownBy { JcsParser.parse("\"a\u0001b\"") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { JcsParser.parse("") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun nestedList(depth: Int): Any? {
        var v: Any? = 0
        repeat(depth) { v = listOf(v) }
        return v
    }

    private fun nestedObject(depth: Int): Any? {
        var v: Any? = "leaf"
        repeat(depth) { v = mapOf("k" to v) }
        return v
    }

    private fun limitOf(block: () -> Unit): JcsLimit? = try {
        block()
        null
    } catch (e: JcsLimitExceeded) {
        e.limit
    }

    @Test
    fun `serializer accepts nesting depth 256 and refuses 257`() {
        assertThat(Jcs.canonicalString(nestedList(Jcs.MAX_DEPTH)))
            .isEqualTo("[".repeat(Jcs.MAX_DEPTH) + "0" + "]".repeat(Jcs.MAX_DEPTH))
        assertThat(Jcs.canonicalString(nestedObject(Jcs.MAX_DEPTH))).startsWith("{\"k\":{")
        assertThat(limitOf { Jcs.canonicalString(nestedList(Jcs.MAX_DEPTH + 1)) }).isEqualTo(JcsLimit.DEPTH)
        assertThat(limitOf { Jcs.canonicalString(nestedObject(Jcs.MAX_DEPTH + 1)) }).isEqualTo(JcsLimit.DEPTH)
    }

    @Test
    fun `parser accepts nesting depth 256 and refuses 257`() {
        val ok = "[".repeat(Jcs.MAX_DEPTH) + "]".repeat(Jcs.MAX_DEPTH)
        assertThat(Jcs.canonicalString(JcsParser.parse(ok))).isEqualTo(ok)
        val objOk = "{\"k\":".repeat(Jcs.MAX_DEPTH - 1) + "{}" + "}".repeat(Jcs.MAX_DEPTH - 1)
        assertThat(Jcs.canonicalString(JcsParser.parse(objOk))).isEqualTo(objOk)
        val tooDeep = "[".repeat(Jcs.MAX_DEPTH + 1) + "]".repeat(Jcs.MAX_DEPTH + 1)
        assertThat(limitOf { JcsParser.parse(tooDeep) }).isEqualTo(JcsLimit.DEPTH)
    }

    /** Sabotage-verified: with the depth check removed this goes red with StackOverflowError. */
    @Test
    fun `depth 100000 is refused without a StackOverflowError`() {
        val deep = 100_000
        assertThat(limitOf { JcsParser.parse("[".repeat(deep) + "]".repeat(deep)) }).isEqualTo(JcsLimit.DEPTH)
        assertThat(limitOf { JcsParser.parse("{\"a\":".repeat(deep)) }).isEqualTo(JcsLimit.DEPTH)
        assertThat(limitOf { Jcs.canonicalString(nestedList(deep)) }).isEqualTo(JcsLimit.DEPTH)
        assertThat(limitOf { Rfc8785HashProfile.hashBytes(("[".repeat(deep) + "]".repeat(deep)).toByteArray()) })
            .isEqualTo(JcsLimit.DEPTH)
        val payload = GovernedPayload { nestedObject(deep) }
        val a = GovernedArtifact("t", "i", 1, java.time.Instant.EPOCH, "0".repeat(64), Rfc8785HashProfile.ID, payload)
        val alwaysValid = SignatureVerifier { _, _ -> SignatureVerdict.VALID }
        val r = GovernedArtifactVerifier.verify(a, HashProfileRegistry.governedDefault(), alwaysValid, a.effectiveFrom)
        assertThat(r)
            .isEqualTo(GovernedVerification.Refused(GovernedRefusal.PAYLOAD_LIMIT_EXCEEDED, JcsLimit.DEPTH.code))
    }

    @Test
    fun `input over 4 MiB is refused before parsing, input at the cap is read`() {
        val atCap = ByteArray(Jcs.MAX_INPUT_BYTES) { ' '.code.toByte() }.also { it[0] = '0'.code.toByte() }
        assertThat(Jcs.canonicalizeJson(atCap)).isEqualTo("0".toByteArray())
        val over = ByteArray(Jcs.MAX_INPUT_BYTES + 1) { ' '.code.toByte() }.also { it[0] = '0'.code.toByte() }
        assertThat(limitOf { Rfc8785HashProfile.hashBytes(over) }).isEqualTo(JcsLimit.INPUT_SIZE)
        assertThat(JcsLimitExceeded(JcsLimit.INPUT_SIZE, "x")).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(JcsLimit.entries.map { it.code })
            .containsExactly("jcs.max_depth_exceeded", "jcs.max_input_size_exceeded", "jcs.invalid_utf8")
    }

    /** Sabotage-verified: with `String(json, UTF_8)` restored this goes red (0xC3 becomes U+FFFD). */
    @Test
    fun `malformed UTF-8 is refused, never replaced with U+FFFD`() {
        val loneC3 = byteArrayOf(0x22, 0xC3.toByte(), 0x22) // "<0xC3>" - truncated 2-byte sequence
        assertThat(limitOf { Jcs.canonicalizeJson(loneC3) }).isEqualTo(JcsLimit.INVALID_UTF8)
        assertThat(
            limitOf {
                Rfc8785HashProfile.hashBytes(byteArrayOf(0xC3.toByte()))
            },
        ).isEqualTo(JcsLimit.INVALID_UTF8)
        // Without strict decoding these two distinct inputs would share one hash.
        val replacement = "\"�\"".toByteArray(Charsets.UTF_8)
        assertThat(Rfc8785HashProfile.hashBytes(replacement)).matches("^[0-9a-f]{64}$")
        // Well-formed multi-byte input is still accepted.
        assertThat(
            Jcs.canonicalizeJson("\"é\"".toByteArray(Charsets.UTF_8)),
        ).isEqualTo("\"é\"".toByteArray(Charsets.UTF_8))
    }

    @Test
    fun `malformed UTF-8 on the verify path is a refusal, not an exception`() {
        val bytesProfile = object : HashProfile {
            override val id = "test-bytes-v1"

            override fun hash(payload: GovernedPayload): String = hashBytes(payload.canonicalValue() as ByteArray)

            override fun hashBytes(bytes: ByteArray): String = Rfc8785HashProfile.hashBytes(bytes)
        }
        val payload = GovernedPayload { byteArrayOf(0x22, 0xC3.toByte(), 0x22) }
        val a = GovernedArtifact("t", "i", 1, java.time.Instant.EPOCH, "0".repeat(64), bytesProfile.id, payload)
        val r = GovernedArtifactVerifier.verify(
            a,
            HashProfileRegistry(listOf(bytesProfile)),
            SignatureVerifier { _, _ -> SignatureVerdict.VALID },
            a.effectiveFrom,
        )
        assertThat(r)
            .isEqualTo(
                GovernedVerification.Refused(GovernedRefusal.PAYLOAD_NOT_CANONICALISABLE, JcsLimit.INVALID_UTF8.code),
            )
    }

    @Test
    fun `parser accepts every RFC 8259 form`() {
        val v = JcsParser.parse(
            " { \"e\" : [ ] , \"o\":{}, \"s\":\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u0041\"," +
                " \"n\":-0.5E+2, \"z\":0, \"t\":true, \"f\":false, \"x\":null } ",
        )
        assertThat(Jcs.canonicalString(v))
            .isEqualTo(
                "{\"e\":[],\"f\":false,\"n\":-50,\"o\":{},\"s\":\"\\\"\\\\/\\b\\f\\n\\r\\tA\"," +
                    "\"t\":true,\"x\":null,\"z\":0}",
            )
    }

    @Test
    fun `hashBytes equals hash of the parsed value regardless of whitespace and order`() {
        val a = Rfc8785HashProfile.hashBytes("{ \"b\": [1, 2.50], \"a\": \"x\" }".toByteArray())
        val b = Rfc8785HashProfile.hashBytes("{\"a\":\"x\",\"b\":[1,2.5]}".toByteArray())
        assertThat(a).isEqualTo(b).matches("^[0-9a-f]{64}$")
    }
}
