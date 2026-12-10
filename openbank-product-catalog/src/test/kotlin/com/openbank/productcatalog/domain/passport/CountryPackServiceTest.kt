// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.domain.passport

import com.openbank.libs.market.CountryPackManifest
import com.openbank.libs.market.MarketKey
import com.openbank.libs.market.PackReference
import com.openbank.libs.market.PassportMode
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class CountryPackServiceTest {
    private val manifest = CountryPackManifest(
        MarketKey(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "CZ",
            PassportMode.FOS,
            UUID.randomUUID(),
            "ONLINE",
            "RETAIL",
        ),
        listOf(PackReference("cz-core", "1", "a".repeat(64))),
        mapOf("rule" to "value"),
    )

    @Test
    fun `maker cannot approve and arbitrary digest cannot activate`() {
        val service = CountryPackService(InMemoryCountryPackRepository())
        val proposed = service.propose(manifest, "maker")
        assertThrows(IllegalArgumentException::class.java) { service.approve(proposed.id, "maker") }
        val approved = service.approve(proposed.id, "checker")
        assertTrue(service.isApprovedExactScope(manifest.market, approved.digest))
        assertFalse(service.isApprovedExactScope(manifest.market.copy(hostCountry = "DE"), approved.digest))
        assertFalse(service.isApprovedExactScope(manifest.market, "f".repeat(64)))
    }

    @Test
    fun `approved snapshot is immutable and tamper cannot activate`() {
        val repository = InMemoryCountryPackRepository()
        val service = CountryPackService(repository)
        val approved = service.approve(service.propose(manifest, "maker").id, "checker")
        assertThrows(IllegalArgumentException::class.java) { repository.save(approved.copy(snapshot = "{}")) }
        repository.replaceForTamperTest(approved.copy(snapshot = "{}"))
        assertFalse(service.isApprovedExactScope(manifest.market, approved.digest))
    }

    @Test
    fun `historical unreadable snapshot cannot activate`() {
        val repository = InMemoryCountryPackRepository()
        val service = CountryPackService(repository)
        val approved = service.approve(service.propose(manifest, "maker").id, "checker")
        repository.replaceForTamperTest(approved.copy(snapshot = "not-json"))
        assertFalse(service.isApprovedExactScope(manifest.market, approved.digest))
    }

    private class InMemoryCountryPackRepository : CountryPackRepository {
        val rows = linkedMapOf<UUID, ApprovedCountryPack>()
        override fun find(id: UUID) = rows[id]
        override fun findApproved(digest: String) = rows.values.singleOrNull { it.digest == digest }
        override fun save(record: ApprovedCountryPack) {
            require(!rows.containsKey(record.id)) { "approved snapshots are immutable" }
            rows[record.id] = record
        }
        fun replaceForTamperTest(record: ApprovedCountryPack) {
            rows[record.id] = record
        }
    }
}
