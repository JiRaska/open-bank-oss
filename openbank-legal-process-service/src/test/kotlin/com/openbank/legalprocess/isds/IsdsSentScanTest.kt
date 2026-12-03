// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import com.openbank.legalprocess.TestPki
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

class IsdsSentScanTest {
    private val from = Instant.parse("2026-12-01T10:00:00Z")
    private val to = Instant.parse("2026-12-01T10:20:00Z")

    private fun page(records: List<Pair<String, String>>) = TestPki.soap(
        "GetListOfSentMessages",
        records.joinToString("", "<v:dmRecords>", "</v:dmRecords>") { (id, ident) ->
            "<v:dmRecord><v:dmID>$id</v:dmID><v:dmSenderIdent>$ident</v:dmSenderIdent></v:dmRecord>"
        },
    )

    @Test
    fun `a complete scan with no match is the only null`() {
        val isds = IsdsSoapDownloads.usingTransport { _, _ -> page(listOf("11" to "OB-other")) }
        assertNull(isds.sentMessageBySenderIdent(from, to, "OB-mine"))
        val found = IsdsSoapDownloads.usingTransport { _, _ -> page(listOf("11" to "OB-other", "12" to "OB-mine")) }
        assertEquals("12", found.sentMessageBySenderIdent(from, to, "OB-mine"))
    }

    @Test
    fun `a truncated scan is unknown, never absent`() {
        // Every page is full, so the scan hits its cap without reaching the end of the window.
        val full = page((1..100).map { "${it + 10}" to "OB-other" })
        val isds = IsdsSoapDownloads.usingTransport { _, _ -> full }
        val failure = assertThrows<IsdsCallException> { isds.sentMessageBySenderIdent(from, to, "OB-mine") }
        assertEquals(IsdsFailureKind.PROTOCOL, failure.kind)
    }

    @Test
    fun `two sent messages carrying one ident are refused, not picked`() {
        val isds = IsdsSoapDownloads.usingTransport { _, _ -> page(listOf("11" to "OB-mine", "12" to "OB-mine")) }
        assertThrows<IsdsCallException> { isds.sentMessageBySenderIdent(from, to, "OB-mine") }
    }
}
