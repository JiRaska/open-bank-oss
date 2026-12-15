// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.domain.passport

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.governed.Jcs
import com.openbank.libs.market.CanonicalPackHash
import com.openbank.libs.market.CountryPackManifest
import com.openbank.libs.market.CountryPackSnapshots
import com.openbank.libs.market.MarketKey
import java.util.UUID

data class ProposedCountryPack(val id: UUID, val manifest: CountryPackManifest, val proposedBy: String)

data class ApprovedCountryPack(
    val id: UUID,
    val market: MarketKey,
    val digest: String,
    val snapshot: String,
    val proposedBy: String,
    val approvedBy: String,
)

interface CountryPackRepository {
    fun find(id: UUID): ApprovedCountryPack?
    fun findApproved(digest: String): ApprovedCountryPack?
    fun save(record: ApprovedCountryPack)
}

class CountryPackService(private val repository: CountryPackRepository, private val admission: CountryPackAdmission) {
    private val proposed = mutableMapOf<UUID, ProposedCountryPack>()

    fun propose(manifest: CountryPackManifest, maker: String): ProposedCountryPack {
        require(maker.isNotBlank()) { "maker is required" }
        admission.verify(manifest)
        return ProposedCountryPack(Ids.newId(), manifest, maker).also { proposed[it.id] = it }
    }

    fun approve(id: UUID, checker: String): ApprovedCountryPack {
        val proposal = proposed[id] ?: throw NoSuchElementException("country-pack proposal not found")
        require(checker.isNotBlank() && checker != proposal.proposedBy) { "maker and checker must differ" }
        admission.verify(proposal.manifest, proposal.manifest.digest())
        return ApprovedCountryPack(
            id,
            proposal.manifest.market,
            proposal.manifest.digest(),
            String(CanonicalPackHash.canonicalBytes(proposal.manifest), Charsets.UTF_8),
            proposal.proposedBy,
            checker,
        ).also(repository::save)
    }

    /** Fail closed on unreadable historical rows, altered snapshots and every non-exact scope. */
    fun isApprovedExactScope(market: MarketKey, digest: String): Boolean {
        val approved = repository.findApproved(digest) ?: return false
        if (approved.market != market || approved.proposedBy == approved.approvedBy) return false
        return try {
            val canonical = Jcs.canonicalizeJson(approved.snapshot.toByteArray(Charsets.UTF_8))
            String(canonical, Charsets.UTF_8) == approved.snapshot &&
                CountryPackSnapshots.parse(approved.snapshot).also { admission.verify(it, digest) }.digest() == digest
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
