// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.infrastructure.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.analytics.application.ErasureOutcome
import com.openbank.analytics.application.ErasureService
import com.openbank.analytics.application.mcp.McpChannel
import com.openbank.analytics.application.port.out.CryptoErasure
import com.openbank.libs.analytics.AggregateKey
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.Base64
import java.util.Optional

/**
 * Security-review findings 2 and 3 on #18007, without a Vault: an in-memory Transit stands in for
 * the HTTP seam, so the ORDER of tombstone, cache and key operations is what is under test.
 */
class VaultPartyRefDeriverTest {

    /** In-memory Transit: key existence + a deterministic "hmac". Records every key creation. */
    private class FakeTransit : VaultPartyRefDeriver() {
        val keys = mutableSetOf<String>()
        val created = mutableListOf<String>()

        override suspend fun vaultRequest(method: String, path: String, body: String?): Pair<Int, String> {
            val name = path.substringAfter("/keys/", path.substringAfter("/hmac/")).substringBefore("/")
            return when {
                method == "POST" && path.contains("/keys/") && !path.endsWith("/config") -> {
                    keys += name
                    created += name
                    204 to ""
                }
                method == "GET" && path.contains("/keys/") -> if (name in keys) 200 to "{}" else 404 to ""
                path.contains("/hmac/") -> if (name in keys) {
                    200 to """{"data":{"hmac":"vault:v1:${Base64.getEncoder().encodeToString(name.toByteArray())}"}}"""
                } else {
                    400 to "no existing key"
                }
                else -> 500 to ""
            }
        }
    }

    private val tombstones = InMemoryErasedSubjects()
    private val transit = FakeTransit()

    private val shred = object : CryptoErasure {
        override suspend fun erase(key: AggregateKey): Long {
            val name = transit.keyName(key.aggregateId)
            return if (transit.keys.remove(name)) 1 else 0
        }
    }

    private val deriver = transit.apply {
        url = "http://unused"
        token = Optional.empty()
        mount = "transit"
        keyPrefix = "analytics"
        erasedSubjects = tombstones
        cryptoErasure = shred
        mapper = ObjectMapper()
        clock = Clock.systemUTC()
    }

    private val erasure = ErasureService().apply {
        cryptoErasure = shred
        clock = Clock.systemUTC()
        erasedSubjects = tombstones
        partyRefs = deriver
    }

    private val lower = "7f9c2ba4-e88f-4c1a-9c55-3b0f1d2e4a61"
    private val upper = lower.uppercase()

    @Test
    fun `a warm cache does not outlive an erasure (finding 3)`() = runBlocking<Unit> {
        assertThat(deriver.deriveOrCreate(lower)).isNotNull()
        // Tombstone written behind the deriver's back, cache NOT evicted: the tombstone alone must win.
        tombstones.record(McpChannel.SUBJECT_TYPE, lower)
        assertThat(deriver.deriveOrCreate(lower)).isNull()
    }

    @Test
    fun `erase in UPPER case, ingest in lower case - one key, no resurrection (finding 2)`() = runBlocking<Unit> {
        assertThat(deriver.deriveOrCreate(lower)).isNotNull()
        assertThat(erasure.erase(McpChannel.SUBJECT_TYPE, upper, "t").outcome).isEqualTo(ErasureOutcome.ERASED)
        assertThat(transit.keys).isEmpty()
        transit.created.clear()
        assertThat(deriver.deriveOrCreate(lower)).isNull()
        assertThat(transit.created).isEmpty()
    }

    @Test
    fun `erase in lower case, ingest in UPPER case - same (finding 2)`() = runBlocking<Unit> {
        assertThat(erasure.erase(McpChannel.SUBJECT_TYPE, lower, "t").outcome).isEqualTo(ErasureOutcome.ERASED)
        assertThat(deriver.deriveOrCreate(upper)).isNull()
        assertThat(transit.created).isEmpty()
    }

    @Test
    fun `both spellings address the one key`() {
        assertThat(deriver.keyName(upper)).isEqualTo(deriver.keyName(lower)).isEqualTo("analytics-mcp_party-$lower")
    }

    @Test
    fun `derive-only never creates a key`() = runBlocking<Unit> {
        assertThat(deriver.deriveExisting(lower)).isNull()
        assertThat(transit.created).isEmpty()
    }
}
