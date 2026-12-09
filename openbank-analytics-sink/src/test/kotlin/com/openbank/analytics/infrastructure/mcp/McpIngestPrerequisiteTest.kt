// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.infrastructure.mcp

import com.openbank.analytics.application.mcp.McpToolCallRow
import com.openbank.analytics.application.port.out.CryptoErasure
import com.openbank.analytics.application.port.out.ErasedSubjects
import com.openbank.analytics.application.port.out.McpToolCallSink
import com.openbank.analytics.application.port.out.PartyRefDeriver
import com.openbank.analytics.infrastructure.erasure.NoOpCryptoErasure
import com.openbank.libs.analytics.AggregateKey
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * ADR-0384 D3: "a NO_BACKEND sink must not start collecting party-keyed channel history". The
 * deployed default bindings with the channel ON must refuse to boot; with it OFF they boot.
 */
class McpIngestPrerequisiteTest {

    private object Real : PartyRefDeriver {
        override val available = true
        override suspend fun deriveOrCreate(partyId: String): String? = "r"
        override suspend fun deriveExisting(partyId: String): String? = "r"
        override fun evict(partyId: String) = Unit
    }

    private object Shred : CryptoErasure {
        override suspend fun erase(key: AggregateKey): Long = 1
    }

    private object Durable : ErasedSubjects, McpToolCallSink {
        override val durable = true
        override suspend fun isErased(aggregateType: String, subjectId: String) = false
        override suspend fun record(aggregateType: String, subjectId: String) = Unit
        override suspend fun write(rows: List<McpToolCallRow>) = Unit
    }

    private fun guard(
        enabled: Boolean,
        refs: PartyRefDeriver = UnavailablePartyRefDeriver(),
        shred: CryptoErasure = NoOpCryptoErasure(),
        tombstones: ErasedSubjects = InMemoryErasedSubjects(),
        calls: McpToolCallSink = LoggingMcpToolCallSink(),
    ) = McpIngestPrerequisite().apply {
        channelEnabled = enabled
        partyRefs = refs
        cryptoErasure = shred
        erasedSubjects = tombstones
        toolCalls = calls
    }

    @Test
    fun `the default build with the channel enabled refuses to start, naming all four gaps`() {
        assertThatThrownBy { guard(enabled = true).verify() }
            .hasMessageContaining("party-ref key holder")
            .hasMessageContaining("crypto-shred backend")
            .hasMessageContaining("durable erased_subjects")
            .hasMessageContaining("durable tool-call table")
    }

    @Test
    fun `the default build with the channel disabled boots`() {
        guard(enabled = false).verify()
    }

    @Test
    fun `each prerequisite alone is enough to refuse`() {
        assertThatThrownBy {
            guard(true, Real, Shred, Durable, LoggingMcpToolCallSink()).verify()
        }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            guard(true, Real, Shred, InMemoryErasedSubjects(), Durable).verify()
        }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            guard(true, Real, NoOpCryptoErasure(), Durable, Durable).verify()
        }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            guard(true, UnavailablePartyRefDeriver(), Shred, Durable, Durable).verify()
        }.isInstanceOf(IllegalStateException::class.java)
        assertThat(guard(true, Real, Shred, Durable, Durable).missingPrerequisites()).isEmpty()
        guard(true, Real, Shred, Durable, Durable).verify()
    }
}
