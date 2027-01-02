// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode
import com.openbank.libs.domain.error.RuleViolation
import com.openbank.libs.domain.error.Unavailable

/** Minimal bounded format checks; malware scanning does not make active content safe to render. */
@Suppress("MagicNumber") // Byte-level file signatures are protocol constants, not business numbers.
object DocumentContentPolicy {
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(),
        0x50,
        0x4E,
        0x47,
        0x0D,
        0x0A,
        0x1A,
        0x0A,
    )
    private val PDF_SIGNATURE = "%PDF-".toByteArray()

    fun detectedMimeType(content: ByteArray): String? = when {
        content.startsWith(PDF_SIGNATURE) -> "application/pdf"
        content.size >= 4 &&
            content[0] == 0xFF.toByte() &&
            content[1] == 0xD8.toByte() &&
            content[content.size - 2] == 0xFF.toByte() &&
            content.last() == 0xD9.toByte() -> "image/jpeg"
        content.startsWith(PNG_SIGNATURE) -> "image/png"
        else -> null
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
}

private enum class DocumentScanError(override val category: ErrorCategory, override val title: String) : ErrorCode {
    MALWARE_DETECTED(ErrorCategory.RULE_VIOLATION, "Document rejected by malware scanning"),
    DOCUMENT_NOT_FULLY_SCANNABLE(
        ErrorCategory.RULE_VIOLATION,
        "Document could not be fully checked; upload it without encryption or password protection, or as a simpler file",
    ),
    MALWARE_SCAN_UNAVAILABLE(ErrorCategory.UNAVAILABLE, "Document malware scanning is temporarily unavailable"),
    UNSUPPORTED_DOCUMENT_CONTENT(ErrorCategory.RULE_VIOLATION, "Only PDF, JPEG and PNG document content is supported"),
    ;

    override val code: String get() = name
}

class MalwareDetectedException :
    RuleViolation(
        DocumentScanError.MALWARE_DETECTED.title,
        errorCode = DocumentScanError.MALWARE_DETECTED,
    )

class DocumentNotFullyScannableException :
    RuleViolation(
        DocumentScanError.DOCUMENT_NOT_FULLY_SCANNABLE.title,
        errorCode = DocumentScanError.DOCUMENT_NOT_FULLY_SCANNABLE,
    )

class DocumentScanUnavailableException :
    Unavailable(
        DocumentScanError.MALWARE_SCAN_UNAVAILABLE.title,
        errorCode = DocumentScanError.MALWARE_SCAN_UNAVAILABLE,
    )
class UnsupportedDocumentContentException : RuntimeException("Unsupported document content")

/** A stored document that is not released because its bytes are not a supported format. */
class UnreleasableDocumentContentException :
    RuleViolation(
        DocumentScanError.UNSUPPORTED_DOCUMENT_CONTENT.title,
        errorCode = DocumentScanError.UNSUPPORTED_DOCUMENT_CONTENT,
    )
