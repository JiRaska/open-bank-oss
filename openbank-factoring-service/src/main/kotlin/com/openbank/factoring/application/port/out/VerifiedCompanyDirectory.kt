// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application.port.out

import java.time.Instant
import java.util.UUID

/** An authoritative, point-in-time registry match for the entity itself. Never a signer or introducer. */
data class VerifiedCompany(
    val partyId: UUID,
    val evidenceId: UUID,
    val debtorIco: String,
    val verifiedAt: Instant,
    val version: Long,
) {
    init {
        require(debtorIco.matches(Regex("[0-9]{8}")) && version >= 0) { "Invalid KYB identity" }
    }
}

/** No current evidence is distinct from an unavailable authority. */
fun interface VerifiedCompanyDirectory {
    fun resolve(partyId: UUID): VerifiedCompany?
}
