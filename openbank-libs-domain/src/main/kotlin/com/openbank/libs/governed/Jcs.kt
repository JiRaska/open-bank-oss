// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.governed

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * RFC 8785 JSON Canonicalization Scheme (JCS), the canonical form behind [Rfc8785HashProfile].
 *
 * Deliberately NOT [com.openbank.libs.audit.CanonicalJson] and NOT the product-IR canonicaliser:
 * those write numbers as `BigDecimal.toPlainString` (so `1E30` becomes thirty digits and `4.50`
 * stays `4.50`), and their hashes are already signed and pinned, so they can never be changed to
 * match RFC 8785. This is a separate, fully specified form:
 *
 * - object members sorted by their names as UTF-16 code-unit sequences (RFC 8785 §3.2.3);
 * - strings escaped per §3.2.2.2: `"` and `\` escaped, U+0008/0009/000A/000C/000D as the short
 *   escapes, every other control character below U+0020 as a lower-case `\u00xx`, everything else
 *   literal; a lone surrogate is refused (I-JSON);
 * - numbers are IEEE-754 doubles serialised as ECMAScript `Number.prototype.toString` (§3.2.2.3);
 *   NaN and the infinities are refused;
 * - no whitespace; output is UTF-8.
 *
 * Accepted Kotlin values: `null`, [Boolean], [String], [Int]/[Short]/[Byte], [Long] within ±2^53,
 * finite [Double], [Map] with [String] keys, [List]. [BigDecimal], [java.math.BigInteger] and
 * [Float] are REFUSED: a governed payload carries money and rates as fixed-scale decimal STRINGS
 * ([DecimalString]), never as a JSON number, because a double cannot hold `0.10` and RFC 8785 would
 * write `4.50` as `4.5`.
 */
object Jcs {
    private const val SAFE_INTEGER_BITS = 53
    private val MAX_SAFE_INTEGER = (1L shl SAFE_INTEGER_BITS)
    private const val MAX_SIGNIFICANT_DIGITS = 17
    private const val PLAIN_NOTATION_MAX_EXPONENT = 21
    private const val PLAIN_NOTATION_MIN_EXPONENT = -6
    private const val FIRST_NON_CONTROL = 0x20
    private const val HEX_WIDTH = 4
    private const val HEX_RADIX = 16

    /**
     * Maximum container nesting (objects + arrays) accepted by both [Jcs] and [JcsParser]; the
     * outermost container is depth 1. Bounds recursion so hostile input is refused with
     * [JcsLimitExceeded] instead of a `StackOverflowError`.
     */
    const val MAX_DEPTH = 256

    /** Maximum size of a serialised document accepted by [canonicalizeJson] / `hashBytes`: 4 MiB. */
    const val MAX_INPUT_BYTES = 4 * 1024 * 1024

    /** Canonical UTF-8 bytes of [value]. */
    fun canonicalBytes(value: Any?): ByteArray = canonicalString(value).toByteArray(Charsets.UTF_8)

    /** Canonical text of [value]; throws [IllegalArgumentException] for a value outside the model. */
    fun canonicalString(value: Any?): String = StringBuilder().also { append(it, value, 0) }.toString()

    /** Canonical UTF-8 bytes of a JSON document given as UTF-8 [json] (parsed with [JcsParser]). */
    fun canonicalizeJson(json: ByteArray): ByteArray {
        if (json.size > MAX_INPUT_BYTES) {
            throw JcsLimitExceeded(JcsLimit.INPUT_SIZE, "input of ${json.size} bytes exceeds $MAX_INPUT_BYTES")
        }
        return canonicalBytes(JcsParser.parse(decodeUtf8Strict(json)))
    }

    internal fun checkDepth(depth: Int) {
        if (depth > MAX_DEPTH) throw JcsLimitExceeded(JcsLimit.DEPTH, "nesting deeper than $MAX_DEPTH")
    }

    private fun append(sb: StringBuilder, value: Any?, depth: Int) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(value)
            is String -> appendString(sb, value)
            is Int, is Short, is Byte -> sb.append((value as Number).toLong())
            is Long -> {
                require(value in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER) {
                    "integer $value exceeds ±2^53 and has no exact IEEE-754 form - carry it as a string"
                }
                sb.append(value)
            }
            is Double -> sb.append(formatNumber(value))
            is Map<*, *> -> appendObject(sb, value, depth + 1)
            is List<*> -> {
                checkDepth(depth + 1)
                sb.append('[')
                value.forEachIndexed { i, v ->
                    if (i > 0) sb.append(',')
                    append(sb, v, depth + 1)
                }
                sb.append(']')
            }
            is Float, is BigDecimal, is java.math.BigInteger -> throw IllegalArgumentException(
                "${value::class.java.simpleName} is not a governed JSON number - carry money and rates " +
                    "as fixed-scale decimal strings (DecimalString)",
            )
            else -> throw IllegalArgumentException("unsupported value type ${value::class.java.name}")
        }
    }

    private fun appendObject(sb: StringBuilder, map: Map<*, *>, depth: Int) {
        checkDepth(depth)
        val entries = map.entries.map { (k, v) ->
            require(k is String) { "object member names must be strings, got ${k?.let { it::class.java.name }}" }
            k to v
        }.sortedWith { a, b -> a.first.compareTo(b.first) } // String.compareTo = UTF-16 code units
        sb.append('{')
        entries.forEachIndexed { i, (k, v) ->
            if (i > 0) sb.append(',')
            appendString(sb, k)
            sb.append(':')
            append(sb, v, depth)
        }
        sb.append('}')
    }

    private fun appendString(sb: StringBuilder, s: String) {
        sb.append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\b' -> sb.append("\\b")
                c == '\u000C' -> sb.append("\\f")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c.code < FIRST_NON_CONTROL -> sb.append(
                    "\\u",
                ).append(c.code.toString(HEX_RADIX).padStart(HEX_WIDTH, '0'))
                c.isHighSurrogate() -> {
                    require(i + 1 < s.length && s[i + 1].isLowSurrogate()) { "lone high surrogate at index $i" }
                    sb.append(c).append(s[i + 1])
                    i++
                }
                c.isLowSurrogate() -> throw IllegalArgumentException("lone low surrogate at index $i")
                else -> sb.append(c)
            }
            i++
        }
        sb.append('"')
    }

    /**
     * ECMAScript `Number.prototype.toString(x)` for a finite double (ECMA-262 Number::toString,
     * radix 10). The digit string is the SHORTEST that round-trips, ties broken toward the decimal
     * closest to the exact binary value and then toward an even last digit.
     */
    fun formatNumber(x: Double): String {
        require(x.isFinite()) { "NaN and Infinity are not valid JSON numbers" }
        if (x == 0.0) return "0" // also -0.0
        if (x < 0) return "-" + formatNumber(-x)
        val (digits, n) = shortestDigits(x)
        val k = digits.length
        return when {
            n in k..PLAIN_NOTATION_MAX_EXPONENT -> digits + "0".repeat(n - k)
            n in 1..PLAIN_NOTATION_MAX_EXPONENT -> digits.substring(0, n) + "." + digits.substring(n)
            n in (PLAIN_NOTATION_MIN_EXPONENT + 1)..0 -> "0." + "0".repeat(-n) + digits
            else -> {
                val e = n - 1
                val mantissa = if (k == 1) digits else digits[0] + "." + digits.substring(1)
                mantissa + "e" + (if (e >= 0) "+" else "-") + kotlin.math.abs(e)
            }
        }
    }

    /** Returns (digits without trailing zeros, n) with x = 0.digits × 10^n. */
    private fun shortestDigits(x: Double): Pair<String, Int> {
        val exact = BigDecimal(x)
        for (p in 1..MAX_SIGNIFICANT_DIGITS) {
            val candidates = listOf(RoundingMode.FLOOR, RoundingMode.CEILING)
                .map { exact.round(MathContext(p, it)) }
                .distinct()
                .filter { it.toDouble() == x }
            if (candidates.isNotEmpty()) {
                val best = candidates.sortedWith(
                    compareBy<BigDecimal> { (it - exact).abs() }.thenBy { lastDigitParity(it) },
                ).first()
                val stripped = best.stripTrailingZeros()
                val digits = stripped.unscaledValue().toString()
                return digits to (digits.length - stripped.scale())
            }
        }
        error("no round-tripping decimal of at most 17 digits for $x") // unreachable for a finite double
    }

    private fun lastDigitParity(d: BigDecimal): Int = d.unscaledValue().testBit(0).let { if (it) 1 else 0 }
}

/**
 * Strict RFC 8259 / I-JSON parser producing the value model [Jcs] canonicalises: objects as
 * insertion-ordered [Map], arrays as [List], every number as a [Double] (RFC 8785 §3.2.2.3 treats
 * JSON numbers as IEEE-754 doubles). Duplicate member names, lone surrogates, overflowing numbers
 * and trailing content are refused with [IllegalArgumentException].
 */
object JcsParser {
    private const val ESCAPE_HEX_DIGITS = 4
    private const val HEX_RADIX = 16
    private const val FIRST_NON_CONTROL = 0x20

    fun parse(text: String): Any? {
        val p = Cursor(text)
        p.skipWs()
        val v = p.value()
        p.skipWs()
        require(p.pos >= text.length) { "trailing content at offset ${p.pos}" }
        return v
    }

    private class Cursor(val s: String) {
        var pos = 0
        private var depth = 0

        fun skipWs() {
            while (pos < s.length && s[pos] in " \t\n\r") pos++
        }

        private fun peek(): Char {
            require(pos < s.length) { "unexpected end of input" }
            return s[pos]
        }

        private fun expect(c: Char) {
            require(peek() == c) { "expected '$c' at offset $pos" }
            pos++
        }

        fun value(): Any? = when (val c = peek()) {
            '{', '[' -> {
                // Checked BEFORE descending, so recursion depth is bounded by MAX_DEPTH.
                depth++
                Jcs.checkDepth(depth)
                val container: Any = if (c == '{') obj() else arr()
                depth--
                container
            }
            '"' -> str()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> {
                require(c == '-' || c.isAsciiDigit()) { "unexpected '$c' at offset $pos" }
                num()
            }
        }

        private fun literal(word: String, v: Any?): Any? {
            require(s.startsWith(word, pos)) { "invalid literal at offset $pos" }
            pos += word.length
            return v
        }

        private fun obj(): Map<String, Any?> {
            expect('{')
            val m = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                pos++
                return m
            }
            while (true) {
                skipWs()
                val k = str()
                require(!m.containsKey(k)) { "duplicate member name \"$k\"" }
                skipWs()
                expect(':')
                skipWs()
                m[k] = value()
                skipWs()
                if (peek() == ',') pos++ else break
            }
            expect('}')
            return m
        }

        private fun arr(): List<Any?> {
            expect('[')
            val l = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return l
            }
            while (true) {
                skipWs()
                l.add(value())
                skipWs()
                if (peek() == ',') pos++ else break
            }
            expect(']')
            return l
        }

        private fun str(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                val c = peek()
                pos++
                when {
                    c == '"' -> break
                    c == '\\' -> sb.append(escape())
                    c.code < FIRST_NON_CONTROL -> throw IllegalArgumentException(
                        "unescaped control character at offset ${pos - 1}",
                    )
                    else -> sb.append(c)
                }
            }
            val out = sb.toString()
            Jcs.canonicalString(out) // refuses lone surrogates
            return out
        }

        private fun escape(): Char {
            val c = peek()
            pos++
            return when (c) {
                '"' -> '"'
                '\\' -> '\\'
                '/' -> '/'
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    require(pos + ESCAPE_HEX_DIGITS <= s.length) { "truncated \\u escape" }
                    val hex = s.substring(pos, pos + ESCAPE_HEX_DIGITS)
                    require(hex.all { it.isAsciiHexDigit() }) { "invalid \\u escape at offset $pos" }
                    pos += ESCAPE_HEX_DIGITS
                    hex.toInt(HEX_RADIX).toChar()
                }
                else -> throw IllegalArgumentException("invalid escape '\\$c' at offset ${pos - 1}")
            }
        }

        private fun num(): Double {
            val start = pos
            if (s[pos] == '-') pos++
            require(pos < s.length && s[pos].isAsciiDigit()) { "invalid number at offset $start" }
            pos = if (s[pos] == '0') pos + 1 else digitsEnd(s, pos)
            if (pos < s.length && s[pos] == '.') {
                pos++
                require(pos < s.length && s[pos].isAsciiDigit()) { "invalid fraction at offset $start" }
                pos = digitsEnd(s, pos)
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                require(pos < s.length && s[pos].isAsciiDigit()) { "invalid exponent at offset $start" }
                pos = digitsEnd(s, pos)
            }
            val d = s.substring(start, pos).toDouble()
            require(d.isFinite()) { "number at offset $start overflows IEEE-754 double" }
            return d
        }
    }

    private fun digitsEnd(s: String, from: Int): Int {
        var i = from
        while (i < s.length && s[i].isAsciiDigit()) i++
        return i
    }

    private fun Char.isAsciiDigit() = this in '0'..'9'

    private fun Char.isAsciiHexDigit() = isAsciiDigit() || this in 'a'..'f' || this in 'A'..'F'
}

/** Why a document was refused before canonicalisation; [code] is stable. */
enum class JcsLimit(val code: String) {
    DEPTH("jcs.max_depth_exceeded"),
    INPUT_SIZE("jcs.max_input_size_exceeded"),
    INVALID_UTF8("jcs.invalid_utf8"),
}

/**
 * A canonicalisation input exceeded a resource bound ([Jcs.MAX_DEPTH], [Jcs.MAX_INPUT_BYTES]) or
 * was not well-formed UTF-8.
 */
class JcsLimitExceeded(val limit: JcsLimit, detail: String, cause: Throwable? = null) :
    IllegalArgumentException("${limit.code}: $detail", cause)

/**
 * Strict UTF-8 decode. `String(bytes, UTF_8)` silently replaces malformed sequences with U+FFFD,
 * so two different byte strings would canonicalise to one hash; refuse them instead.
 */
private fun decodeUtf8Strict(json: ByteArray): String = try {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(json))
        .toString()
} catch (e: CharacterCodingException) {
    throw JcsLimitExceeded(JcsLimit.INVALID_UTF8, "input is not well-formed UTF-8", e)
}
