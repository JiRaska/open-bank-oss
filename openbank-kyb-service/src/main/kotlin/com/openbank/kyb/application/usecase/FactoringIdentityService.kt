// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.kyb.application.usecase

import com.openbank.kyb.application.port.out.FactoringCases
import com.openbank.kyb.application.port.out.FactoringPartyCheck
import com.openbank.kyb.application.port.out.FactoringSandboxEvidence
import com.openbank.kyb.domain.model.BusinessOnboardingCase
import com.openbank.kyb.domain.model.CaseStatus
import com.openbank.kyb.domain.model.EntityStatus
import com.openbank.kyb.domain.model.ExtractVerification
import com.openbank.kyb.domain.model.IdentifierScheme
import com.openbank.kyb.domain.model.LegalEntityIdentifier
import com.openbank.kyb.domain.model.RegistryExtract
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.util.UUID

/** A read-time attestation only. No representatives, seller names or invoice contents leave KYB. */
data class FactoringIdentity(
    val partyId: UUID,
    val evidenceId: UUID,
    val debtorIco: String,
    val verifiedAt: Instant,
    val version: Long,
)

@ApplicationScoped
class FactoringIdentityService(
    private val cases: FactoringCases,
    private val parties: FactoringPartyCheck,
    private val sandbox: FactoringSandboxEvidence,
) {
    suspend fun current(partyId: UUID): FactoringIdentity? {
        val candidate = cases.uniqueEntityCase(partyId) ?: return null
        val record = candidate.extract ?: return null
        val evidence = candidate.evidenceFor(partyId) ?: return null
        if (!parties.matchesActiveEntity(partyId, evidence.debtorIco, record.isSoleTrader)) {
            return null
        }
        // Never hold a database lock across a remote call. A new review, identity or monitoring
        // revision during that call invalidates the first snapshot, even for the same party.
        val current = cases.uniqueEntityCase(partyId) ?: return null
        return evidence.takeIf { current.evidenceFor(partyId) == it && current.extract == candidate.extract }
    }

    private fun BusinessOnboardingCase.evidenceFor(partyId: UUID): FactoringIdentity? {
        if (!isEligibleForFactoring(partyId)) return null
        val record = extract ?: return null
        if (!hasVerifiedExtract(record)) return null
        // Persistence restores historical identifiers without a checksum. A new attestation must
        // satisfy today's validator, including the scheme and the leading zeroes of the exact IČO.
        if (!hasCurrentIdentifier()) return null
        return FactoringIdentity(partyId, id, identifier.value, updatedAt, version)
    }

    private fun BusinessOnboardingCase.isEligibleForFactoring(partyId: UUID): Boolean = entityPartyId == partyId &&
        status == CaseStatus.ACTIVE &&
        entityPartyActive &&
        !monitoring.blocksActivation &&
        monitoring.exitCompleted == null

    private fun BusinessOnboardingCase.hasVerifiedExtract(record: RegistryExtract): Boolean =
        record.verification == ExtractVerification.VERIFIED &&
            record.status == EntityStatus.ACTIVE &&
            record.identifier == identifier &&
            (record.source != RegistryExtract.SANDBOX_DEMO_SOURCE || sandbox.accepts(record)) &&
            record.registeredAddress?.countryCode?.let { it != "CZ" } != true

    private fun BusinessOnboardingCase.hasCurrentIdentifier(): Boolean = identifier.scheme == IdentifierScheme.CZ_ICO &&
        identifier.country == "CZ" &&
        LegalEntityIdentifier.parse(IdentifierScheme.CZ_ICO, identifier.value).getOrNull() == identifier
}
