// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application

import com.openbank.analytics.application.mcp.McpChannel
import com.openbank.analytics.application.port.out.CryptoErasure
import com.openbank.analytics.application.port.out.ErasedSubjects
import com.openbank.analytics.application.port.out.PartyRefDeriver
import com.openbank.libs.analytics.AggregateKey
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock

/**
 * PARTY_ERASED -> crypto-shred of the MCP channel pseudonym key, in the ONE order that cannot be
 * undone by a racing ingest: tombstone, evict, destroy (ADR-0384 D3).
 */
class McpPartyErasureTest {

    private val log = mutableListOf<String>()
    private val party = "7f9c2ba4-e88f-4c1a-9c55-3b0f1d2e4a61"

    private inner class Tombstones(private val fail: Boolean = false) : ErasedSubjects {
        override val durable = true
        override suspend fun isErased(aggregateType: String, subjectId: String) = false
        override suspend fun record(aggregateType: String, subjectId: String) {
            if (fail) error("warehouse down")
            log += "tombstone:$aggregateType"
        }
    }

    private inner class Refs : PartyRefDeriver {
        override val available = true
        override suspend fun deriveOrCreate(partyId: String): String? = null
        override suspend fun deriveExisting(partyId: String): String? = null
        override fun evict(partyId: String) {
            log += "evict"
        }
    }

    private inner class Shred : CryptoErasure {
        override suspend fun erase(key: AggregateKey): Long {
            log += "destroy:${key.aggregateType}"
            return 1
        }
    }

    private fun hook(tombstones: ErasedSubjects = Tombstones()) = McpPartyErasure().apply {
        erasureService = ErasureService().apply {
            cryptoErasure = Shred()
            clock = Clock.systemUTC()
            erasedSubjects = tombstones
            partyRefs = Refs()
        }
    }

    @Test
    fun `PARTY_ERASED shreds the MCP_PARTY key after writing the tombstone and evicting the cache`() =
        runBlocking<Unit> {
            val d = hook().onPartyErased(party)
            assertThat(d!!.outcome).isEqualTo(ErasureOutcome.ERASED)
            assertThat(d.aggregateType).isEqualTo(McpChannel.SUBJECT_TYPE)
            assertThat(log).containsExactly("tombstone:MCP_PARTY", "evict", "destroy:MCP_PARTY")
        }

    @Test
    fun `no tombstone, no shred - the failure surfaces so the event is redelivered`() = runBlocking<Unit> {
        assertThatThrownBy {
            runBlocking { hook(Tombstones(fail = true)).onPartyErased(party) }
        }.hasMessageContaining("warehouse down")
        assertThat(log).doesNotContain("destroy:MCP_PARTY")
    }

    @Test
    fun `a malformed party id shreds nothing`() = runBlocking<Unit> {
        assertThat(hook().onPartyErased("not-a-uuid")).isNull()
        assertThat(hook().onPartyErased(null)).isNull()
        assertThat(log).isEmpty()
    }
}
