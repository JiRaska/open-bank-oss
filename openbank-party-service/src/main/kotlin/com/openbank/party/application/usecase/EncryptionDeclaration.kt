// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

/**
 * Finds the name `/Encrypt`. A PDF is encrypted only if its trailer or cross-reference stream has
 * that entry, and both are always stored as plain text. The whole content is searched, whatever its
 * format, so the answer does not depend on how a reader finds its way through the document.
 *
 * Any character of a name may be written as `#` and two hex digits. A `#` without two hex digits has
 * no defined meaning, so every reading of it counts.
 */
internal object EncryptionDeclaration {
    private const val NAME = "Encrypt"
    private const val SLASH = '/'.code.toByte()
    private const val ESCAPE = '#'.code.toByte()
    private const val HEX = 16
    private const val ESCAPE_LENGTH = 3
    private const val BYTE_VALUES = 256
    private const val COMPLETE = 1 shl NAME.length

    /** For each byte value, the positions in [NAME] where it occurs, as bits. */
    private val POSITIONS = IntArray(BYTE_VALUES).also { positions ->
        NAME.forEachIndexed { index, char -> positions[char.code] = positions[char.code] or (1 shl index) }
    }

    fun isPresentIn(content: ByteArray): Boolean =
        content.indices.any { content[it] == SLASH && isNameAt(content, it + 1) }

    /**
     * Bit `n` of `readings[k]` means that `n` characters of [NAME] are matched by a reading that
     * continues `k` bytes ahead. All readings advance together, and each byte or escape either moves
     * them towards the end of the short name or ends them, so the work is linear.
     */
    private fun isNameAt(content: ByteArray, start: Int): Boolean {
        val readings = IntArray(ESCAPE_LENGTH + 1)
        readings[0] = 1
        var position = start
        while (position < content.size && readings.any { it != 0 }) {
            advance(readings, content, position++)
            if (readings.any { it and COMPLETE != 0 }) return true
        }
        return false
    }

    private fun advance(readings: IntArray, content: ByteArray, position: Int) {
        val current = readings[0]
        readings.copyInto(readings, destinationOffset = 0, startIndex = 1)
        readings[ESCAPE_LENGTH] = 0
        if (content[position] != ESCAPE) {
            readings[0] = readings[0] or next(current, content[position].toInt())
            return
        }
        val high = hexDigit(content, position + 1)
        val low = hexDigit(content, position + 2)
        if (high >= 0 && low >= 0) {
            readings[ESCAPE_LENGTH - 1] = next(current, high * HEX + low)
        } else {
            for (ahead in 0 until ESCAPE_LENGTH) readings[ahead] = readings[ahead] or current or (current shl 1)
        }
    }

    private fun next(current: Int, value: Int): Int = (current and POSITIONS[value and (BYTE_VALUES - 1)]) shl 1

    private fun hexDigit(content: ByteArray, position: Int): Int =
        if (position < content.size) Character.digit(content[position].toInt().toChar(), HEX) else -1
}
