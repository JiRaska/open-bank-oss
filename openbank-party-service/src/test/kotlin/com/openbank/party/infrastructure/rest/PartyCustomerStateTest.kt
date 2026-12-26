// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.party.application.port.`in`.ActingForProfile
import com.openbank.party.domain.model.AmlStatus
import com.openbank.party.domain.model.KycStatus
import com.openbank.party.domain.model.Party
import com.openbank.party.domain.model.PartyMandate
import com.openbank.party.domain.model.PartyStatus
import com.openbank.party.domain.model.PartyType
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** The routes a customer reads carry named fields only. */
class PartyCustomerStateTest {

    private val at = Instant.parse("2026-12-01T10:00:00Z")
    private val clear = Party(
        id = UUID.randomUUID(), partyType = PartyType.INDIVIDUAL, status = PartyStatus.ACTIVE,
        legalName = "Jana Example", tradingName = null, dateOfBirth = null, nationality = null,
        taxId = null, registrationNumber = null, email = "jana@example.test", phone = null, address = null,
        kycStatus = KycStatus.APPROVED, createdAt = at, updatedAt = at, amlStatus = AmlStatus.CLEARED,
    )
    private val hit = clear.copy(
        amlStatus = AmlStatus.BLOCKED,
        pepFlag = true,
        pepCategory = "marker",
        updatedAt = at.plusSeconds(5),
    )
    private val suspended = KycStatus.entries.flatMap { kyc ->
        AmlStatus.entries.map { aml ->
            hit.copy(status = PartyStatus.SUSPENDED, kycStatus = kyc, amlStatus = aml, updatedAt = at.plusSeconds(9))
        }
    } + clear.copy(status = PartyStatus.SUSPENDED)
    private val waiting = listOf(
        clear.copy(status = PartyStatus.PENDING_KYC, kycStatus = KycStatus.NOT_STARTED),
        clear.copy(status = PartyStatus.PENDING_KYC, kycStatus = KycStatus.IN_PROGRESS),
        clear.copy(status = PartyStatus.PENDING_KYC, amlStatus = AmlStatus.BLOCKED, updatedAt = at.plusSeconds(5)),
    )

    private fun actingFor(party: Party): Any? = runBlocking {
        val mandate = mockk<PartyMandate>(relaxed = true)
        PartyMandateResource().apply {
            partyUseCase = mockk { coEvery { actingFor(any()) } returns listOf(ActingForProfile(party, mandate)) }
        }.actingFor(UUID.randomUUID()).entity.let { rows -> ((rows as List<*>).single() as Map<*, *>) - "mandate" }
    }

    @Test
    fun `the own profile carries named fields only`() {
        assertThat(hit.toSubjectProfile()).isEqualTo(clear.toSubjectProfile())
        assertThat(waiting.map { it.toSubjectProfile() }.toSet()).hasSize(1)
        assertThat(hit.toSubjectProfile())
            .containsEntry("kycStatus", KycStatus.APPROVED)
            .doesNotContainKeys("updatedAt", "pepFlag", "pepCategory", "amlStatus", "fatcaStatus", "crsStatus")
    }

    @Test
    fun `a suspended customer reads one state`() {
        assertThat(suspended.map { it.toSubjectProfile() }.toSet()).hasSize(1)
        assertThat(suspended.map(::actingFor).toSet()).hasSize(1)
        assertThat(suspended.first().toSubjectProfile()).containsEntry("kycStatus", KycStatus.IN_PROGRESS)
        assertThat(suspended.first().toSubjectProfile().keys).isEqualTo(clear.toSubjectProfile().keys)
    }

    @Test
    fun `a closed or merged party reads one state`() {
        listOf(PartyStatus.CLOSED, PartyStatus.MERGED).forEach { status ->
            val ended = suspended.map { it.copy(status = status) }
            assertThat(ended.map { it.toSubjectProfile() }.toSet()).hasSize(1)
            assertThat(ended.map(::actingFor).toSet()).hasSize(1)
            assertThat(ended.first().toSubjectProfile()).containsEntry("kycStatus", KycStatus.NOT_STARTED)
            assertThat((actingFor(ended.first()) as Map<*, *>)["kycStatus"]).isEqualTo(KycStatus.NOT_STARTED)
        }
    }

    @Test
    fun `the profile switcher carries named fields only`() {
        assertThat(actingFor(hit)).isEqualTo(actingFor(clear))
        assertThat(waiting.map(::actingFor).toSet()).hasSize(1)
    }
}
