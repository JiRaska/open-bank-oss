// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class DocumentContentPolicyTest {
    @ParameterizedTest
    @MethodSource("supportedContent")
    fun `detects canonical MIME from bytes`(content: ByteArray, expected: String) {
        assertThat(DocumentContentPolicy.detectedMimeType(content)).isEqualTo(expected)
    }

    @Test
    fun `detected type does not trust declared MIME`() {
        assertThat(DocumentContentPolicy.detectedMimeType(PNG)).isEqualTo("image/png")
    }

    @ParameterizedTest
    @MethodSource("unsupportedContent")
    fun `rejects unknown and truncated content`(content: ByteArray) {
        assertThat(DocumentContentPolicy.detectedMimeType(content)).isNull()
    }

    companion object {
        private val PDF = "%PDF-1.7\nbody".toByteArray()
        private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 0xFF.toByte(), 0xD9.toByte())
        private val PNG = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0,
        )

        @JvmStatic
        fun supportedContent() = listOf(
            Arguments.of(PDF, "application/pdf"),
            Arguments.of(JPEG, "image/jpeg"),
            Arguments.of(PNG, "image/png"),
        )

        @JvmStatic
        fun unsupportedContent() = listOf(
            Arguments.of(byteArrayOf()),
            Arguments.of("%PDF".toByteArray()),
            Arguments.of(byteArrayOf(0xFF.toByte(), 0xD8.toByte())),
            Arguments.of(PNG.copyOf(7)),
            Arguments.of("not a document".toByteArray()),
        )
    }
}
