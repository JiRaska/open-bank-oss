// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.kyb.application

import com.openbank.kyb.application.port.out.FactoringCases
import com.openbank.kyb.application.port.out.FactoringPartyCheck
import com.openbank.kyb.application.usecase.FactoringIdentity
import com.openbank.kyb.application.usecase.FactoringIdentityService
import com.openbank.kyb.domain.model.BusinessOnboardingCase
import com.openbank.kyb.domain.model.CaseMonitoring
import com.openbank.kyb.domain.model.CaseStatus
import com.openbank.kyb.domain.model.EntityStatus
import com.openbank.kyb.domain.model.ExtractVerification
import com.openbank.kyb.domain.model.IdentifierScheme
import com.openbank.kyb.domain.model.LegalEntityIdentifier
import com.openbank.kyb.domain.model.LegalFormClass
import com.openbank.kyb.domain.model.MonitoringFinding
import com.openbank.kyb.domain.model.RegistryExtract
import com.openbank.kyb.domain.model.RepresentationRule
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class FactoringIdentityServiceTest {
    private val now = Instant.parse("2026-01-01T00:00:00Z")
    private val party = UUID.randomUUID()
    private val identifier = LegalEntityIdentifier.of(IdentifierScheme.CZ_ICO, "00000001")
    private val record = RegistryExtract(
        identifier = identifier,
        legalName = "Synthetic entity",
        legalFormCode = null,
        legalFormClass = LegalFormClass.LIMITED_COMPANY,
        status = EntityStatus.ACTIVE,
        registeredAddress = null,
        incorporatedOn = null,
        taxId = null,
        representatives = emptyList(),
        representationRule = RepresentationRule.SOLE,
        source = "synthetic-fixture",
        sourceRef = null,
        verification = ExtractVerification.VERIFIED,
        fetchedAt = now,
    )
    private val active = BusinessOnboardingCase.start(UUID.randomUUID(), identifier, UUID.randomUUID(), now)
        .copy(
            status = CaseStatus.ACTIVE,
            entityPartyId = party,
            entityPartyActive = true,
            extract = record,
            version = 7L,
        )

    @Test
    fun `returns only the entity revision after matching its verified canonical registration`(): Unit = runBlocking {
        val service = FactoringIdentityService(
            FactoringCases { active },
            FactoringPartyCheck { id, ico, sole -> id == party && ico == identifier.value && !sole },
            { false },
        )
        assertThat(
            service.current(party),
        ).isEqualTo(FactoringIdentity(party, active.id, identifier.value, now, active.version))
        assertThat(service.current(active.initiatorPartyId)).isNull()
    }

    @Test
    fun `no case or ambiguous entity, registry mismatch or monitoring hold cannot reach the directory`(): Unit =
        runBlocking {
            val finding = MonitoringFinding(
                UUID.randomUUID(), "test", "SANCTIONS", "sample", "ref", "1", 1.0, "OPEN", "test", now,
            )
            val invalid = LegalEntityIdentifier.restore(IdentifierScheme.CZ_ICO, "00000002")
            val foreign = LegalEntityIdentifier.restore(IdentifierScheme.SK_ICO, identifier.value)
            val candidates = listOf(
                null,
                active.copy(entityPartyId = null),
                active.copy(entityPartyId = active.initiatorPartyId),
                active.copy(status = CaseStatus.SIGNED),
                active.copy(entityPartyActive = false),
                active.copy(extract = null),
                active.copy(extract = record.copy(verification = ExtractVerification.UNVERIFIED)),
                active.copy(extract = record.copy(status = EntityStatus.DISSOLVED)),
                active.copy(extract = record.copy(source = RegistryExtract.SANDBOX_DEMO_SOURCE)),
                active.copy(extract = record.copy(identifier = foreign)),
                active.copy(identifier = foreign, extract = record.copy(identifier = foreign)),
                active.copy(identifier = invalid, extract = record.copy(identifier = invalid)),
                active.copy(monitoring = CaseMonitoring(findings = listOf(finding))),
            )
            for (candidate in candidates) {
                val service = FactoringIdentityService(
                    FactoringCases { candidate },
                    FactoringPartyCheck { _, _, _ -> error("directory must not be consulted") },
                    { false },
                )
                assertThat(service.current(party)).isNull()
            }
        }

    @Test
    fun `rechecks the case revision after calling party-service`(): Unit = runBlocking {
        for (next in listOf(null, active.copy(id = UUID.randomUUID()), active.copy(version = active.version + 1))) {
            var reads = 0
            val service = FactoringIdentityService(
                FactoringCases { if (++reads == 1) active else next },
                FactoringPartyCheck { _, _, _ -> true },
                { false },
            )
            assertThat(service.current(party)).isNull()
        }
    }

    @Test
    fun `an accepted sandbox company still needs an active case and a matching directory entry`(): Unit = runBlocking {
        val demo = active.copy(extract = record.copy(source = RegistryExtract.SANDBOX_DEMO_SOURCE))
        suspend fun current(case: BusinessOnboardingCase, matches: Boolean) =
            FactoringIdentityService({ case }, { _, _, _ -> matches }, { true }).current(party)
        assertThat(current(demo, matches = true)?.evidenceId).isEqualTo(demo.id)
        assertThat(current(demo, matches = false)).isNull()
        assertThat(current(demo.copy(status = CaseStatus.SIGNED), matches = true)).isNull()
    }
}
